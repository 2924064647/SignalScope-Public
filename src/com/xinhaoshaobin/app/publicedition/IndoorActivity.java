package com.xinhaoshaobin.app.publicedition;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Indoor coverage test on a fixed white canvas: drag to position the current walk
 * marker; while testing one real sample is automatically taken every second.
 * Interpolated dots exist only inside IndoorView and never enter this activity's
 * sample list, statistics or CSV export.
 */
public class IndoorActivity extends Activity {

    private static final long SAMPLE_PERIOD_MS = 1000L;
    private static final String INDOOR_FILE = "indoor_active.log";
    private static final String TAG = "SignalScope.Indoor";
    /** Hard cap on real samples, matching the track recorder's 20k limit. */
    static final int MAX_POINTS = 20000;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private IndoorView view;
    private TextView stats;
    private TextView startBtn;
    /** Real samples only: used for statistics, undo and CSV export. */
    private final List<IndoorPoint> points = new ArrayList<>();
    private boolean testing;
    private CellReader.Slot current;
    private SignalEngine engine;
    private boolean lease;
    private File storeFile;
    private boolean exporting;
    private boolean loaded;
    private boolean persistenceError;
    private boolean destroyed;
    private int skippedBadLines;
    /** Single thread owns load/append/rewrite so writes are ordered and never touch the UI thread. */
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "indoor-io");
        t.setDaemon(true);
        return t;
    });

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            pollCell();
            if (testing) {
                autoSample();
                // Only keep the 1 Hz sampler alive while testing; an idle page must not
                // deep-copy the slot snapshot every second forever.
                if (testing) {
                    ui.postDelayed(this, SAMPLE_PERIOD_MS);
                }
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.bg_app);

        LinearLayout bar = Ui.horizontal(this);
        bar.setPadding(Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 4));
        bar.setBackgroundResource(R.drawable.bg_header);
        bar.addView(Ui.chipGhost(this, "‹ 返回", v -> finish()));
        TextView title = Ui.text(this, "  室内覆盖", 15f, getColor(R.color.text));
        title.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                android.graphics.Typeface.BOLD));
        bar.addView(title);
        View spacer = new View(this);
        bar.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
        bar.addView(Ui.text(this, "采样周期 1s", 10.5f, getColor(R.color.text_faint)));
        root.addView(bar);

        view = new IndoorView(this);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        int m = Ui.dp(this, 8);
        vlp.setMargins(m, 0, m, Ui.dp(this, 4));
        root.addView(view, vlp);

        LinearLayout tools = Ui.horizontal(this);
        tools.setPadding(Ui.dp(this, 10), 0, Ui.dp(this, 10), Ui.dp(this, 2));
        startBtn = Ui.chipGhost(this, "开始测试", v -> toggleTest());
        tools.addView(startBtn);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = Ui.dp(this, 6);
        tools.addView(Ui.chipGhost(this, "撤销", v -> undo()), lp);
        tools.addView(Ui.chipGhost(this, "清空", v -> clearAll()), lp);
        tools.addView(Ui.chipGhost(this, "导出", v -> export()), lp);
        root.addView(tools);

        LinearLayout legend = Ui.horizontal(this);
        legend.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 12), Ui.dp(this, 2));
        legend.addView(legendItem("≥-85", R.color.good));
        legend.addView(legendItem("-85~-95", R.color.fair));
        legend.addView(legendItem("-95~-105", R.color.warn));
        legend.addView(legendItem("<-105", R.color.bad));
        root.addView(legend);

        TextView hint = Ui.text(this,
                "拖动橙色圆点定位行走位置 · 每秒自动采样\n均匀小点按相邻实测 RSRP 插值着色，不计入实测、统计与导出",
                10f, getColor(R.color.text_faint));
        hint.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 12), Ui.dp(this, 2));
        hint.setLineSpacing(0, 1.15f);
        root.addView(hint);

        stats = Ui.text(this, "", 11f, getColor(R.color.text_dim));
        stats.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 12), Ui.dp(this, 6));
        root.addView(stats);

        setContentView(root);
        storeFile = new File(getFilesDir(), INDOOR_FILE);
        // Never parse the whole log on the UI thread: restore on the io executor and
        // push the samples back on the main thread when ready.
        loadStored();
        view.setPoints(points);
        updateStats();
    }

    private View legendItem(String label, int color) {
        LinearLayout box = Ui.horizontal(this);
        View dot = new View(this);
        dot.setBackgroundColor(getColor(color));
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(Ui.dp(this, 7),
                Ui.dp(this, 7));
        dlp.rightMargin = Ui.dp(this, 3);
        box.addView(dot, dlp);
        box.addView(Ui.text(this, label, 9.5f, getColor(R.color.text_faint)));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.rightMargin = Ui.dp(this, 10);
        box.setLayoutParams(blp);
        return box;
    }

    private void toggleTest() {
        if (!testing) {
            if (!loaded) {
                toast("\u6b63\u5728\u6062\u590d\u5386\u53f2\u6837\u672c\uff0c\u8bf7\u7a0d\u5019");
                return;
            }
            if (points.size() >= MAX_POINTS) {
                toast("\u5ba4\u5185\u6837\u672c\u5df2\u8fbe " + MAX_POINTS
                        + " \u70b9\u4e0a\u9650\uff0c\u8bf7\u5148\u5bfc\u51fa\u5e76\u6e05\u7a7a");
                return;
            }
            if (engine == null) {
                engine = SignalEngine.get(this);
            }
            if (!lease) {
                if (!engine.acquire("indoor")) {
                    toast("\u672a\u6388\u6743\u7535\u8bdd\u6743\u9650\uff0c\u65e0\u6cd5\u91c7\u96c6\u4fe1\u53f7");
                    return;
                }
                lease = true;
            }
            testing = true;
            updateTestButton();
            ui.removeCallbacks(tick);
            pollCell();
            updateStats();
            ui.postDelayed(tick, SAMPLE_PERIOD_MS);
        } else {
            testing = false;
            stopCollection();
            updateTestButton();
            ui.removeCallbacks(tick);
            updateStats();
        }
    }

    private void updateTestButton() {
        if (startBtn == null) {
            return;
        }
        startBtn.setText(testing ? "\u25a0 \u505c\u6b62\u6d4b\u8bd5" : "\u5f00\u59cb\u6d4b\u8bd5");
        startBtn.setTextColor(getColor(testing ? R.color.bad : R.color.text_dim));
    }

    private void stopCollection() {
        if (engine != null && lease) {
            engine.release("indoor");
            lease = false;
        }
    }

    /** Adds one actual measurement at the marker. Only this path adds real samples. */
    private void autoSample() {
        if (!view.hasCursor()) {
            return;
        }
        if (!loaded) {
            return;
        }
        if (points.size() >= MAX_POINTS) {
            // Graceful stop: keep every recorded sample, release the engine lease and
            // tell the user why sampling stopped. Export + clear resumes testing.
            stopAtLimit();
            return;
        }
        // A stable value marked stale is still the latest real measurement.  Do not
        // turn it into NA or stop sampling: stale only greys the live UI and flags CSV.
        boolean valid = current != null;
        int rsrp = valid ? current.rsrp : CellReader.NA;
        int pci = valid ? current.pci : CellReader.NA;
        String tech = valid ? current.tech : "";
        IndoorPoint point = new IndoorPoint(view.getCursorX(), view.getCursorY(),
                rsrp, pci, tech);
        if (valid) {
            point.rawRsrp = current.rawRsrp;
            point.rawLteRsrp = current.rawLteRsrp;
            point.rawLteRsrq = current.rawLteRsrq;
            point.rawLteSinr = current.rawLteSinr;
            point.rawLteRssi = current.rawLteRssi;
            point.rawNrRsrp = current.rawNrRsrp;
            point.rawNrRsrq = current.rawNrRsrq;
            point.rawNrSinr = current.rawNrSinr;
            point.networkMode = current.networkMode == null ? "" : current.networkMode;
            point.source = current.signalSource == null ? "" : current.signalSource;
            point.stale = current.stale;
        }
        points.add(point);
        view.addPoint(point);
        appendStored(point);
        updateStats();
    }

    private void stopAtLimit() {
        testing = false;
        stopCollection();
        updateTestButton();
        ui.removeCallbacks(tick);
        toast("\u5ba4\u5185\u6837\u672c\u5df2\u8fbe " + MAX_POINTS
                + " \u70b9\u4e0a\u9650\uff0c\u5df2\u505c\u6b62\u6d4b\u8bd5\uff1b\u8bf7\u5bfc\u51fa\u540e\u6e05\u7a7a");
        updateStats();
    }

    private void undo() {
        if (points.isEmpty()) {
            return;
        }
        points.remove(points.size() - 1);
        rewriteStored();
        view.setPoints(points);
        updateStats();
    }

    private void clearAll() {
        if (points.isEmpty()) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("清空所有测试点？")
                .setMessage("共 " + points.size() + " 个实测样本")
                .setPositiveButton("清空", (d, w) -> {
                    points.clear();
                    rewriteStored();
                    view.setPoints(points);
                    updateStats();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void pollCell() {
        if (engine == null) {
            engine = SignalEngine.get(this);
        }
        // A transient empty snapshot (workers just restarted) is not "no signal":
        // keep the previous reading instead of blanking the live stats.
        List<CellReader.Slot> snap = engine.snapshotSlots();
        if (!snap.isEmpty()) {
            current = SignalEngine.pickServingSlot(snap);
        }
        if (testing) {
            updateStats();
        }
    }

    private void updateStats() {
        StringBuilder sb = new StringBuilder();
        sb.append("实测样本 ").append(points.size());
        if (points.size() >= MAX_POINTS) {
            sb.append("（已达 ").append(MAX_POINTS).append(" 点上限）");
        }
        if (!loaded) {
            sb.append("   正在恢复历史样本…");
        }
        if (persistenceError) {
            sb.append("   \u26a0 \u65e5\u5fd7\u5199\u5165\u5931\u8d25\uff08\u4ec5\u4fdd\u5b58\u5728\u5185\u5b58\uff09");
        }
        if (!points.isEmpty()) {
            int sum = 0;
            int n = 0;
            int min = Integer.MAX_VALUE;
            int ok = 0;
            for (IndoorPoint p : points) {
                if (p.rsrp == CellReader.NA) {
                    continue;
                }
                sum += p.rsrp;
                n++;
                min = Math.min(min, p.rsrp);
                if (p.rsrp >= -105) {
                    ok++;
                }
            }
            if (n > 0) {
                sb.append("   平均 ").append(sum / n).append(" dBm");
                sb.append("   最差 ").append(min).append(" dBm");
                sb.append(String.format(Locale.US, "   覆盖率 %.0f%%",
                        ok * 100.0 / n));
            }
        }
        if (current != null && current.rsrp != CellReader.NA) {
            sb.append("   当前 ").append(CellReader.labelRsrp(current.tech))
                    .append(' ').append(current.rsrp).append(" dBm");
            if (current.networkMode != null && current.networkMode.length() > 0) {
                sb.append(' ').append(current.networkMode);
            }
            if (current.stale) {
                sb.append("  \u3010\u6570\u636e\u672a\u66f4\u65b0\u3011");
            }
        } else if (testing) {
            sb.append("   等待小区数据…");
        }
        stats.setText(sb.toString());
        stats.setTextColor(getColor(current != null && current.stale
                ? R.color.text_faint : R.color.text_dim));
    }

    private void export() {
        if (points.isEmpty()) {
            toast("暂无测试点");
            return;
        }
        if (exporting) {
            toast("正在导出，请稍候");
            return;
        }
        exporting = true;
        final List<IndoorPoint> snapshot = new ArrayList<>(points);
        final int cw = Math.max(1, view.worldWidth());
        final int ch = Math.max(1, view.worldHeight());
        new Thread(() -> {
            try {
                SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
                StringBuilder sb = new StringBuilder();
                sb.append(Csv.line("x_px", "y_px", "x_pct", "y_pct", "rsrp_dbm", "pci", "tech",
                        "time", "value_mode", "network_mode", "signal_source",
                        "data_stale",
                        "Raw_RSRP", "Raw_SS_RSRP", "Raw_SINR", "Raw_SS_SINR",
                        "Raw_RSRQ", "Raw_SS_RSRQ", "Raw_RSSI", "Raw_SS_RSSI"));
                for (IndoorPoint p : snapshot) {
                    sb.append(Csv.line(
                            String.format(Locale.US, "%.0f", p.x),
                            String.format(Locale.US, "%.0f", p.y),
                            String.format(Locale.US, "%.1f", p.x * 100.0 / cw),
                            String.format(Locale.US, "%.1f", p.y * 100.0 / ch),
                            p.rsrp == CellReader.NA ? "" : String.valueOf(p.rsrp),
                            p.pci == CellReader.NA ? "" : String.valueOf(p.pci),
                            p.tech,
                            f.format(new Date(p.time)),
                            "\u5e73\u6ed1",
                            p.networkMode,
                            p.source,
                            p.stale ? "1" : "0",
                            num(p.rawLteRsrp),
                            num(p.rawNrRsrp),
                            num(p.rawLteSinr),
                            num(p.rawNrSinr),
                            num(p.rawLteRsrq),
                            num(p.rawNrRsrq),
                            num(p.rawLteRssi),
                            num(p.rawRsrp)));
                }
                final File file = Csv.write(getApplicationContext(), "indoor", sb.toString());
                runOnUiThread(() -> {
                    exporting = false;
                    if (isFinishing() || isDestroyed()) return;
                    new AlertDialog.Builder(IndoorActivity.this)
                            .setTitle("已导出 " + snapshot.size() + " 个实测样本")
                            .setMessage(file.getAbsolutePath())
                            .setPositiveButton("分享", (d, w) -> Csv.share(IndoorActivity.this, file))
                            .setNegativeButton("关闭", null)
                            .show();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    exporting = false;
                    if (!isFinishing() && !isDestroyed()) {
                        toast("导出失败：" + e.getMessage());
                    }
                });
            }
        }, "indoor-export").start();
    }

    @Override
    protected void onResume() {
        super.onResume();
        engine = SignalEngine.get(this);
        ui.removeCallbacks(tick);
        ui.post(tick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        ui.removeCallbacks(tick);
        if (testing) {
            testing = false;
            updateTestButton();
            updateStats();
        }
        stopCollection();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        destroyed = true;
        stopCollection();
        ui.removeCallbacksAndMessages(null);
        // Let already queued append/rewrite tasks finish; they are tiny (one line)
        // and the UI callbacks they post are ignored once destroyed.
        io.shutdown();
    }

    private static String num(int v) {
        return v == CellReader.NA ? "" : String.valueOf(v);
    }

    // ------------------------------------------------------------ persistence

    private static final TrackRecorder.LogFile.Codec<IndoorPoint> CODEC =
            new TrackRecorder.LogFile.Codec<IndoorPoint>() {
                @Override
                public String encode(IndoorPoint value) {
                    return encodePoint(value);
                }

                @Override
                public IndoorPoint decode(String line) throws Exception {
                    return decodePoint(line);
                }
            };

    /** Runs on the io thread: restores history, skipping corrupt rows, then compacts. */
    private void loadStored() {
        if (storeFile == null) {
            loaded = true;
            return;
        }
        final File f = storeFile;
        io.execute(() -> {
            TrackRecorder.LogFile.LoadResult<IndoorPoint> res;
            try {
                res = TrackRecorder.LogFile.readWithBackup(f, CODEC);
            } catch (Throwable t) {
                Log.w(TAG, "indoor log read failed", t);
                res = new TrackRecorder.LogFile.LoadResult<>(new ArrayList<>(), 0, true, false);
            }
            List<IndoorPoint> restored = new ArrayList<>(res.items);
            boolean truncated = false;
            if (restored.size() > MAX_POINTS) {
                // Keep the newest samples when an older build wrote more than the cap.
                restored = new ArrayList<>(
                        restored.subList(restored.size() - MAX_POINTS, restored.size()));
                truncated = true;
            }
            String repairError = null;
            if (truncated || res.badLines > 0 || res.usedBackup) {
                // Safe to compact: bad rows are skipped but every valid row is kept.
                repairError = TrackRecorder.LogFile.rewrite(f, restored, CODEC);
            }
            final List<IndoorPoint> got = restored;
            final TrackRecorder.LogFile.LoadResult<IndoorPoint> result = res;
            final boolean cut = truncated;
            final String repair = repairError;
            ui.post(() -> {
                if (destroyed || isFinishing() || isDestroyed()) {
                    return;
                }
                // Sampling is blocked until !loaded, so history goes in front safely.
                points.addAll(0, got);
                loaded = true;
                skippedBadLines = result.badLines;
                if (cut) {
                    toast("\u5ba4\u5185\u5386\u53f2\u8d85\u8fc7 " + MAX_POINTS
                            + " \u70b9\uff0c\u4ec5\u4fdd\u7559\u6700\u8fd1 " + MAX_POINTS + " \u70b9");
                } else if (result.badLines > 0) {
                    toast("\u5df2\u8df3\u8fc7 " + result.badLines
                            + " \u6761\u635f\u574f\u7684\u5ba4\u5185\u8bb0\u5f55\uff08\u5176\u4f59\u6709\u6548\u6837\u672c\u5df2\u6062\u590d\uff09");
                }
                if (result.readError) {
                    toast("\u5ba4\u5185\u5386\u53f2\u65e5\u5fd7\u8bfb\u53d6\u5931\u8d25\uff0c\u672c\u6b21\u4ee5\u7a7a\u5217\u8868\u5f00\u59cb");
                }
                if (repair != null) {
                    onPersistFailure("\u5ba4\u5185\u5386\u53f2\u65e5\u5fd7\u4fee\u590d\u5199\u5165\u5931\u8d25\uff1a" + repair);
                }
                view.setPoints(points);
                updateStats();
            });
        });
    }

    /** Appends one encoded line on the io thread; failures are surfaced on the UI. */
    private void appendStored(IndoorPoint p) {
        if (storeFile == null) return;
        final File f = storeFile;
        final String line;
        try {
            line = encodePoint(p);
        } catch (Throwable t) {
            Log.w(TAG, "indoor encode failed", t);
            onPersistFailure("\u5ba4\u5185\u6837\u672c\u7f16\u7801\u5931\u8d25");
            return;
        }
        io.execute(() -> {
            boolean ok = false;
            try {
                ok = TrackRecorder.LogFile.append(f, line);
            } catch (Throwable t) {
                Log.w(TAG, "indoor log append threw", t);
            }
            final boolean success = ok;
            ui.post(() -> onAppendResult(success));
        });
    }

    private void onAppendResult(boolean ok) {
        if (destroyed || isFinishing() || isDestroyed()) {
            return;
        }
        if (ok) {
            if (persistenceError) {
                persistenceError = false;
                updateStats();
            }
        } else {
            onPersistFailure("\u5ba4\u5185\u65e5\u5fd7\u5199\u5165\u5931\u8d25");
        }
    }

    /** Rewrites the whole log atomically from a main-thread snapshot on the io thread. */
    private void rewriteStored() {
        if (storeFile == null) return;
        final File f = storeFile;
        final List<IndoorPoint> snapshot = new ArrayList<>(points);
        io.execute(() -> {
            String error;
            try {
                error = TrackRecorder.LogFile.rewrite(f, snapshot, CODEC);
            } catch (Throwable t) {
                error = String.valueOf(t.getMessage());
            }
            final String err = error;
            ui.post(() -> onRewriteResult(err));
        });
    }

    private void onRewriteResult(String error) {
        if (destroyed || isFinishing() || isDestroyed()) {
            return;
        }
        if (error == null) {
            if (persistenceError) {
                persistenceError = false;
                updateStats();
            }
        } else {
            onPersistFailure("\u5ba4\u5185\u65e5\u5fd7\u91cd\u5199\u5931\u8d25\uff1a" + error);
        }
    }

    /** Main thread only. Shows the failure once per episode and keeps the memory-only state visible. */
    private void onPersistFailure(String message) {
        boolean first;
        synchronized (this) {
            first = !persistenceError;
            persistenceError = true;
        }
        Log.w(TAG, message);
        if (first && !destroyed && !isFinishing() && !isDestroyed()) {
            toast(message + "\uff0c\u6570\u636e\u4ec5\u4fdd\u5b58\u5728\u5185\u5b58\uff0c\u8bf7\u5c3d\u5feb\u5bfc\u51fa");
            updateStats();
        }
    }

    private static String encodePoint(IndoorPoint p) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(192);
            DataOutputStream d = new DataOutputStream(bos);
            d.writeFloat(p.x);
            d.writeFloat(p.y);
            d.writeInt(p.rsrp);
            d.writeInt(p.pci);
            d.writeUTF(p.tech == null ? "" : p.tech);
            d.writeLong(p.time);
            d.writeInt(p.rawRsrp);
            d.writeInt(p.rawLteRsrp);
            d.writeInt(p.rawLteRsrq);
            d.writeInt(p.rawLteSinr);
            d.writeInt(p.rawLteRssi);
            d.writeInt(p.rawNrRsrp);
            d.writeInt(p.rawNrRsrq);
            d.writeInt(p.rawNrSinr);
            d.writeUTF(p.networkMode == null ? "" : p.networkMode);
            d.writeUTF(p.source == null ? "" : p.source);
            d.writeBoolean(p.stale);
            d.flush();
            return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static IndoorPoint decodePoint(String line) throws Exception {
        byte[] bytes = Base64.decode(line, Base64.DEFAULT);
        DataInputStream d = new DataInputStream(new ByteArrayInputStream(bytes));
        float x = d.readFloat();
        float y = d.readFloat();
        int rsrp = d.readInt();
        int pci = d.readInt();
        String tech = d.readUTF();
        long time = d.readLong();
        int rawRsrp = d.readInt();
        int rawLteRsrp = d.readInt();
        int rawLteRsrq = d.readInt();
        int rawLteSinr = d.readInt();
        int rawLteRssi = d.readInt();
        int rawNrRsrp = d.readInt();
        int rawNrRsrq = d.readInt();
        int rawNrSinr = d.readInt();
        String networkMode = d.readUTF();
        String source = d.readUTF();
        boolean stale = d.readBoolean();
        if (d.read() != -1) {
            throw new IllegalStateException("trailing bytes");
        }
        IndoorPoint p = new IndoorPoint(x, y, rsrp, pci, tech);
        p.time = time;
        p.rawRsrp = rawRsrp;
        p.rawLteRsrp = rawLteRsrp;
        p.rawLteRsrq = rawLteRsrq;
        p.rawLteSinr = rawLteSinr;
        p.rawLteRssi = rawLteRssi;
        p.rawNrRsrp = rawNrRsrp;
        p.rawNrRsrq = rawNrRsrq;
        p.rawNrSinr = rawNrSinr;
        p.networkMode = networkMode;
        p.source = source;
        p.stale = stale;
        return p;
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
