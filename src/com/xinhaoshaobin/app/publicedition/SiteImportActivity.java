package com.xinhaoshaobin.app.publicedition;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.FileInputStream;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * CSV engineering-parameter import: pick a file, pair the columns with the
 * fields we need, then store everything in the local SQLite database.
 * Mirrors Cellular-Z's "工参导入" flow.
 *
 * Threading contract: every database call and every file parse runs on the
 * single-threaded {@link #io} executor. UI callbacks are posted through
 * {@link #postUi(Runnable)}, which drops them when the activity is finishing or
 * destroyed. {@link #onDestroy()} cancels the executor (a running import notices the
 * interrupt, rolls back and leaves no half-written layer).
 */
public class SiteImportActivity extends Activity {

    private static final int REQ_OPEN = 2001;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private ExecutorService io;
    private SiteDb db;
    private SiteCsv.Table table;
    private int[] map = new int[SiteCsv.FIELD_KEYS.length];
    private final TextView[] fieldValues = new TextView[SiteCsv.FIELD_KEYS.length];
    private TextView fileInfo;
    private TextView preview;
    private TextView status;
    private LinearLayout fieldsBox;
    private TextView pickChip;
    private TextView localChip;
    private TextView clearChip;
    private TextView importChip;
    private AlertDialog clearDialog;
    private String sourceName = "";

    /** Parsing / importing / clearing is in flight: all mutating controls are disabled. */
    private boolean parsing;
    /** Covers import and clear (including the background count before the confirm dialog). */
    private boolean importing;
    private volatile boolean destroyed;
    /** Bumped for every parse (and on invalidation); stale background results are dropped. */
    private int generation;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        io = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "site-import-io");
            t.setDaemon(true);
            return t;
        });
        db = new SiteDb(this);
        for (int i = 0; i < map.length; i++) {
            map[i] = -1;
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.bg_app);

        LinearLayout bar = Ui.horizontal(this);
        bar.setPadding(Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 4));
        bar.setBackgroundResource(R.drawable.bg_header);
        bar.addView(Ui.chipGhost(this, "\u2039 \u8fd4\u56de", v -> finish()));
        TextView title = Ui.text(this, "  \u5de5\u53c2\u5bfc\u5165", 15f, getColor(R.color.text));
        title.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                android.graphics.Typeface.BOLD));
        bar.addView(title);
        root.addView(bar);

        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(this, 8);
        box.setPadding(p, p, p, p);

        LinearLayout pickCard = Ui.card(this);
        pickCard.addView(Ui.section(this, "\u9009\u62e9\u6587\u4ef6"));
        LinearLayout pickRow = Ui.horizontal(this);
        pickChip = Ui.chip(this, "\u9009\u62e9 CSV", v -> openPicker());
        pickRow.addView(pickChip);
        localChip = Ui.chipGhost(this, "\u5e94\u7528\u76ee\u5f55", v -> {
            if (isBusy()) {
                toast("\u6b63\u5728\u5904\u7406\uff0c\u8bf7\u7a0d\u5019");
                return;
            }
            LocalPicker.show(this, new String[]{".csv", ".txt"}, "\u9009\u62e9 CSV",
                    this::loadFile);
        });
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.leftMargin = Ui.dp(this, 6);
        pickRow.addView(localChip, llp);
        clearChip = Ui.chipGhost(this, "\u6e05\u7a7a\u5de5\u53c2", v -> confirmClear());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = Ui.dp(this, 8);
        pickRow.addView(clearChip, lp);
        pickCard.addView(pickRow);
        fileInfo = Ui.text(this, "\u672a\u9009\u62e9\u6587\u4ef6 \u00b7 \u6b63\u5728\u8bfb\u53d6\u5df2\u5b58\u5de5\u53c2\u2026",
                11f, getColor(R.color.text_dim));
        fileInfo.setPadding(0, Ui.dp(this, 4), 0, 0);
        pickCard.addView(fileInfo);
        box.addView(pickCard);

        LinearLayout fieldCard = Ui.card(this);
        fieldCard.addView(Ui.section(this, "\u5b57\u6bb5\u914d\u5bf9\uff08\u70b9\u51fb\u9009\u62e9\u5217\uff09"));
        fieldsBox = new LinearLayout(this);
        fieldsBox.setOrientation(LinearLayout.VERTICAL);
        fieldCard.addView(fieldsBox);
        TextView hint = Ui.text(this,
                "\u81ea\u52a8\u8bc6\u522b\u4e0d\u51c6\u65f6\u8bf7\u624b\u52a8\u914d\u5bf9\uff1b"
                        + "\u7eac\u5ea6/\u7ecf\u5ea6\u4e3a\u5fc5\u586b\u3002",
                10.5f, getColor(R.color.text_faint));
        hint.setPadding(0, Ui.dp(this, 4), 0, 0);
        fieldCard.addView(hint);
        box.addView(fieldCard);

        LinearLayout previewCard = Ui.card(this);
        previewCard.addView(Ui.section(this, "\u6570\u636e\u9884\u89c8"));
        preview = Ui.text(this, "\u2014", 10.5f, getColor(R.color.text_dim));
        previewCard.addView(preview);
        box.addView(previewCard);

        status = Ui.text(this, "", 11.5f, getColor(R.color.text));
        status.setPadding(Ui.dp(this, 2), 0, Ui.dp(this, 2), Ui.dp(this, 4));
        box.addView(status);

        LinearLayout actions = Ui.horizontal(this);
        importChip = Ui.chip(this, "\u5f00\u59cb\u5bfc\u5165", v -> importNow());
        actions.addView(importChip);
        box.addView(actions);

        LinearLayout tips = Ui.card(this);
        tips.addView(Ui.section(this, "\u5de5\u53c2\u8bf4\u660e"));
        tips.addView(Ui.text(this, "\u652f\u6301 UTF-8 / GBK \u7f16\u7801\uff0c"
                + "\u9017\u53f7\u6216 Tab \u5206\u9694\uff0c\u9996\u884c\u4e3a\u8868\u5934\u3002\n"
                + "\u81ea\u52a8\u533a\u5206 4G/5G\uff1a\u4f18\u5148\u770b\u300c\u5236\u5f0f\u300d\uff0c\u7f3a\u5931\u65f6\u6309 BAND\u3001\u9891\u70b9\u548c\u6587\u4ef6\u540d\u5224\u65ad\u3002\n"
                + "\u6bcf\u6b21\u5bfc\u5165\u4fdd\u5b58\u4e3a\u72ec\u7acb\u56fe\u5c42\uff1b\u5bfc\u5165\u540e\u9996\u9875\u81ea\u52a8\u5339\u914d\u670d\u52a1\u5c0f\u533a\uff0c"
                + "\u5e76\u5728\u8f68\u8ff9\u5730\u56fe\u7684\u300c\u56fe\u5c42\u300d\u9762\u677f\u4e2d\u663e\u793a\u3001\u9690\u85cf\u6216\u5220\u9664\u3002",
                11f, getColor(R.color.text_dim)));
        box.addView(tips);

        sv.addView(box);
        root.addView(sv);
        setContentView(root);
        rebuildFields();
        loadStoredSummary();
    }

    // ------------------------------------------------------------ lifecycle

    private boolean isBusy() {
        return parsing || importing;
    }

    private boolean alive() {
        return !destroyed && !isFinishing() && !isDestroyed();
    }

    /** Every background-to-UI hop goes through here and re-checks the lifecycle. */
    private void postUi(Runnable r) {
        ui.post(() -> {
            if (destroyed || isFinishing() || isDestroyed()) {
                return;
            }
            r.run();
        });
    }

    private static void setChipEnabled(TextView v, boolean enabled) {
        if (v == null) {
            return;
        }
        v.setEnabled(enabled);
        v.setAlpha(enabled ? 1f : 0.45f);
    }

    private void updateBusyUi() {
        boolean busy = isBusy();
        setChipEnabled(pickChip, !busy);
        setChipEnabled(localChip, !busy);
        setChipEnabled(clearChip, !busy);
        setChipEnabled(importChip, !busy);
        for (TextView v : fieldValues) {
            if (v != null) {
                v.setEnabled(!busy);
                v.setAlpha(busy ? 0.45f : 1f);
            }
        }
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        ui.removeCallbacksAndMessages(null);
        if (clearDialog != null) {
            try {
                clearDialog.dismiss();
            } catch (Exception ignored) {
            }
            clearDialog = null;
        }
        if (io != null) {
            // Interrupts a running import; SiteDb.importTable() rolls its transaction back.
            io.shutdownNow();
            // Close the helper once the cancelled worker has actually terminated, off the
            // UI thread (closing while a statement is still executing could block or throw).
            final ExecutorService executor = io;
            final SiteDb helper = db;
            try {
                Thread closer = new Thread(() -> {
                    try {
                        executor.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                    if (helper != null) {
                        try {
                            helper.close();
                        } catch (Throwable ignored) {
                        }
                    }
                }, "site-import-close");
                closer.setDaemon(true);
                closer.start();
            } catch (Throwable ignored) {
            }
        }
        super.onDestroy();
    }

    // --------------------------------------------------------------- UI text

    private void loadStoredSummary() {
        final int gen = generation;
        io.execute(() -> {
            int stored = -1;
            int layers = -1;
            try {
                stored = db.count();
                layers = db.layers().size();
            } catch (Throwable ignored) {
            }
            final int total = stored;
            final int layerCount = layers;
            postUi(() -> {
                if (gen != generation || table != null || isBusy()) {
                    return;
                }
                if (total >= 0) {
                    fileInfo.setText("\u672a\u9009\u62e9\u6587\u4ef6 \u00b7 \u5df2\u5b58\u5165 "
                            + total + " \u6761\u5de5\u53c2"
                            + (layerCount >= 0 ? " \u00b7 " + layerCount + " \u4e2a\u56fe\u5c42" : ""));
                } else {
                    fileInfo.setText("\u672a\u9009\u62e9\u6587\u4ef6");
                }
            });
        });
    }

    private void applyParsed(SiteCsv.Table t, String name, int stored, int layerCount) {
        table = t;
        sourceName = name == null ? "" : name;
        map = SiteCsv.autoMap(t.header);
        updateFileInfo(stored, layerCount);
        preview.setText(SiteCsv.preview(t, 3));
        rebuildFields();
        status.setText(t.rows.isEmpty() ? "\u672a\u8bfb\u5230\u6570\u636e\u884c"
                : "\u5df2\u8bc6\u522b " + t.header.size() + " \u5217\uff0c"
                + "\u8bf7\u6838\u5bf9\u5b57\u6bb5\u540e\u5f00\u59cb\u5bfc\u5165"
                + (t.truncated ? "\uff08\u6587\u4ef6\u8d85\u8fc7 200000 \u884c\uff0c\u4ec5\u4fdd\u7559\u524d 200000 \u884c\uff09" : ""));
    }

    /** File summary line: never touches the DB (counts are passed in from the io thread). */
    private void updateFileInfo(int stored, int layerCount) {
        if (table == null) {
            if (stored >= 0) {
                fileInfo.setText("\u672a\u9009\u62e9\u6587\u4ef6 \u00b7 \u5df2\u5b58\u5165 "
                        + stored + " \u6761\u5de5\u53c2"
                        + (layerCount >= 0 ? " \u00b7 " + layerCount + " \u4e2a\u56fe\u5c42" : ""));
            }
            return;
        }
        SiteCsv.Table t = table;
        StringBuilder info = new StringBuilder();
        info.append(sourceName).append(" \u00b7 ").append(t.rows.size()).append(" \u884c \u00b7 ")
                .append(t.header.size()).append(" \u5217 \u00b7 \u5206\u9694\u7b26\u300c")
                .append(t.delimiter.equals("\t") ? "Tab" : t.delimiter).append("\u300d");
        if (t.truncated) {
            info.append(" \u00b7 \u5df2\u622a\u65ad\uff08\u4ec5\u524d 200000 \u884c\uff09");
        }
        if (stored >= 0) {
            info.append(" \u00b7 \u5df2\u5b58\u5165 ").append(stored).append(" \u6761");
        }
        if (layerCount >= 0) {
            info.append(" \u00b7 ").append(layerCount).append(" \u4e2a\u56fe\u5c42");
        }
        fileInfo.setText(info.toString());
    }

    private String errorText(String prefix, Throwable t) {
        if (t instanceof OutOfMemoryError) {
            return prefix + "\uff1a\u6587\u4ef6\u8fc7\u5927\u6216\u5185\u5b58\u4e0d\u8db3\uff0c\u8bf7\u62c6\u5206\u540e\u91cd\u8bd5";
        }
        if (t instanceof StackOverflowError) {
            return prefix + "\uff1a\u6587\u4ef6\u7ed3\u6784\u5f02\u5e38\uff0c\u8bf7\u68c0\u67e5\u540e\u91cd\u8bd5";
        }
        String msg = t == null ? null : t.getMessage();
        if (msg == null || msg.trim().isEmpty()) {
            msg = t == null ? "\u672a\u77e5\u9519\u8bef" : t.getClass().getSimpleName();
        }
        return prefix + "\uff1a" + msg;
    }

    // ------------------------------------------------------------- file pick

    private void openPicker() {
        if (isBusy()) {
            toast("\u6b63\u5728\u5904\u7406\uff0c\u8bf7\u7a0d\u5019");
            return;
        }
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"text/csv", "text/comma-separated-values",
                "text/plain", "application/csv", "application/vnd.ms-excel"});
        try {
            startActivityForResult(i, REQ_OPEN);
        } catch (Exception e) {
            toast("\u65e0\u6cd5\u6253\u5f00\u6587\u4ef6\u9009\u62e9\u5668");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_OPEN || resultCode != RESULT_OK || data == null
                || data.getData() == null) {
            return;
        }
        if (isBusy()) {
            toast("\u6b63\u5728\u5904\u7406\uff0c\u8bf7\u7a0d\u5019");
            return;
        }
        final Uri uri = data.getData();
        final String name = displayName(uri);
        startParse(() -> getContentResolver().openInputStream(uri), name);
    }

    /** Loads a CSV copied into Android/data/com.xinhaoshaobin.app.publicedition/files. */
    private void loadFile(final java.io.File f) {
        if (f == null) {
            return;
        }
        if (isBusy()) {
            toast("\u6b63\u5728\u5904\u7406\uff0c\u8bf7\u7a0d\u5019");
            return;
        }
        startParse(() -> new FileInputStream(f), f.getName());
    }

    /**
     * Parses on the IO executor. A new parse invalidates the previous selection and
     * increments the generation, so a slow earlier parse can never overwrite the
     * newer file's table/name (P1-11). The name is captured here, not read from the
     * mutable field by the background thread.
     */
    private void startParse(final SiteCsv.Opener opener, final String name) {
        if (isBusy()) {
            toast("\u6b63\u5728\u5904\u7406\uff0c\u8bf7\u7a0d\u5019");
            return;
        }
        final int gen = ++generation;
        parsing = true;
        table = null;
        sourceName = "";
        Arrays.fill(map, -1);
        rebuildFields();
        preview.setText("\u2014");
        status.setText("\u89e3\u6790\u4e2d\u2026");
        fileInfo.setText((name == null ? "" : name) + " \u00b7 \u89e3\u6790\u4e2d\u2026");
        updateBusyUi();
        io.execute(() -> {
            SiteCsv.Table parsed = null;
            Throwable failure = null;
            int stored = -1;
            int layerCount = -1;
            try {
                parsed = SiteCsv.parseStream(opener, SiteCsv.maxReadBytes());
                try {
                    stored = db.count();
                    layerCount = db.layers().size();
                } catch (Throwable ignored) {
                }
            } catch (Throwable t) {
                // Catch Throwable: OutOfMemoryError/StackOverflowError are Errors and used
                // to escape catch(Exception) straight into a process crash (P1-09).
                failure = t;
            }
            final SiteCsv.Table result = parsed;
            final Throwable error = failure;
            final int storedCount = stored;
            final int layers = layerCount;
            postUi(() -> {
                if (gen != generation) {
                    return;
                }
                parsing = false;
                if (error != null) {
                    updateBusyUi();
                    status.setText(errorText("\u8bfb\u53d6\u5931\u8d25", error));
                    fileInfo.setText("\u672a\u9009\u62e9\u6587\u4ef6");
                    return;
                }
                applyParsed(result, name, storedCount, layers);
                updateBusyUi();
            });
        });
    }

    private String displayName(Uri uri) {
        try (android.database.Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    return c.getString(idx);
                }
            }
        } catch (Exception ignored) {
        }
        return uri.getLastPathSegment() == null ? "CSV" : uri.getLastPathSegment();
    }

    // ------------------------------------------------------------- field pair

    private void rebuildFields() {
        fieldsBox.removeAllViews();
        for (int f = 0; f < SiteCsv.FIELD_KEYS.length; f++) {
            final int field = f;
            LinearLayout row = Ui.horizontal(this);
            row.setPadding(0, Ui.dp(this, 2), 0, Ui.dp(this, 2));
            TextView label = Ui.text(this, SiteCsv.FIELD_LABELS[f], 11.5f,
                    getColor(R.color.text_dim));
            row.addView(label, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 0.42f));
            TextView value = Ui.text(this, columnName(map[f]), 11.5f,
                    getColor(map[f] >= 0 ? R.color.accent : R.color.text_faint));
            value.setPadding(0, Ui.dp(this, 2), 0, Ui.dp(this, 2));
            value.setOnClickListener(v -> chooseColumn(field));
            row.addView(value, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 0.58f));
            fieldValues[f] = value;
            fieldsBox.addView(row);
        }
        updateBusyUi();
    }

    private String columnName(int idx) {
        if (table == null) {
            return "\u672a\u9009\u62e9";
        }
        if (idx < 0 || idx >= table.header.size()) {
            return "\u672a\u914d\u5bf9";
        }
        return idx + ": " + table.header.get(idx);
    }

    private void chooseColumn(int field) {
        if (isBusy()) {
            return;
        }
        if (table == null) {
            toast("\u8bf7\u5148\u9009\u62e9 CSV \u6587\u4ef6");
            return;
        }
        String[] items = new String[table.header.size() + 1];
        items[0] = "\u4e0d\u4f7f\u7528";
        for (int i = 0; i < table.header.size(); i++) {
            items[i + 1] = i + ": " + table.header.get(i);
        }
        new AlertDialog.Builder(this)
                .setTitle(SiteCsv.FIELD_LABELS[field])
                .setItems(items, (d, which) -> {
                    if (isBusy()) {
                        return;
                    }
                    map[field] = which - 1;
                    fieldValues[field].setText(columnName(map[field]));
                    fieldValues[field].setTextColor(getColor(map[field] >= 0
                            ? R.color.accent : R.color.text_faint));
                })
                .show();
    }

    // ------------------------------------------------------------- import

    private void importNow() {
        if (isBusy()) {
            toast("\u6b63\u5728\u5904\u7406\uff0c\u8bf7\u7a0d\u5019");
            return;
        }
        if (table == null) {
            toast("\u8bf7\u5148\u9009\u62e9 CSV \u6587\u4ef6");
            return;
        }
        if (map[5] < 0 || map[6] < 0) {
            toast("\u8bf7\u5148\u914d\u5bf9\u7eac\u5ea6\u4e0e\u7ecf\u5ea6\u5217");
            return;
        }
        final SiteCsv.Table t = table;
        final int[] m = map.clone();
        // Capture the display/source name now; the field may change if the user picks
        // another file later (the buttons are disabled, but never rely on that alone).
        final String name = sourceName == null ? "" : sourceName;
        final String layerName = layerNameFor(name);
        final int gen = generation;
        importing = true;
        status.setText("\u5bfc\u5165\u4e2d\u2026");
        updateBusyUi();
        io.execute(() -> {
            SiteDb.ImportResult result = null;
            Throwable failure = null;
            int stored = -1;
            int layerCount = -1;
            try {
                result = db.importTable(layerName, t, m, name, (done, rows) -> {
                    if (done == rows || done % 5000 == 0) {
                        final int d = done;
                        final int all = rows;
                        postUi(() -> {
                            if (gen == generation && importing) {
                                status.setText("\u5bfc\u5165\u4e2d\u2026 " + d + " / " + all);
                            }
                        });
                    }
                });
                if (result.inserted > 0) {
                    stored = db.count();
                    layerCount = db.layers().size();
                }
            } catch (Throwable e) {
                failure = e;
            }
            final SiteDb.ImportResult r = result;
            final Throwable error = failure;
            final int total = stored;
            final int layers = layerCount;
            postUi(() -> {
                if (gen != generation) {
                    return;
                }
                importing = false;
                if (error != null) {
                    updateBusyUi();
                    status.setText(errorText("\u5bfc\u5165\u5931\u8d25", error));
                    return;
                }
                if (r == null || r.inserted <= 0) {
                    updateBusyUi();
                    status.setText(noRowsText(r));
                    return;
                }
                // Successful import: release the parsed table so the same rows cannot be
                // imported twice by an accidental second tap and the memory is returned.
                table = null;
                sourceName = "";
                Arrays.fill(map, -1);
                preview.setText("\u2014");
                rebuildFields();
                updateBusyUi();
                fileInfo.setText("\u5df2\u5b58\u5165 " + Math.max(0, total)
                        + " \u6761\u5de5\u53c2 \u00b7 " + Math.max(0, layers)
                        + " \u4e2a\u56fe\u5c42 \u00b7 " + name);
                status.setText(importDoneText(r));
            });
        });
    }

    /** Layer title keeps the old behaviour: file name without ".csv", or 工参 图层. */
    private static String layerNameFor(String source) {
        String ln = source == null ? "" : source.trim();
        if (ln.toLowerCase(Locale.US).endsWith(".csv")) {
            ln = ln.substring(0, ln.length() - 4);
        }
        if (ln.length() == 0) {
            ln = "\u5de5\u53c2 \u56fe\u5c42";
        }
        return ln;
    }

    private static String noRowsText(SiteDb.ImportResult r) {
        if (r == null) {
            return "\u6ca1\u6709\u53ef\u5bfc\u5165\u7684\u5c0f\u533a\uff08\u8bf7\u68c0\u67e5\u7eac\u5ea6/\u7ecf\u5ea6\u5217\uff09";
        }
        if (r.total <= 0) {
            return "\u6ca1\u6709\u53ef\u5bfc\u5165\u7684\u6570\u636e\u884c";
        }
        StringBuilder sb = new StringBuilder("\u6ca1\u6709\u53ef\u5bfc\u5165\u7684\u5c0f\u533a\uff1a\u6709\u6548 0 \u6761");
        if (r.invalid > 0) {
            sb.append("\uff0c\u65e0\u6548 ").append(r.invalid).append(" \u884c");
        }
        if (r.swappedLikely) {
            sb.append("\uff1b\u7ecf\u7eac\u5ea6\u5217\u53ef\u80fd\u914d\u53cd\uff0c\u8bf7\u68c0\u67e5");
        } else {
            sb.append("\uff1b\u8bf7\u68c0\u67e5\u7eac\u5ea6/\u7ecf\u5ea6\u5217");
        }
        if (r.truncated) {
            sb.append("\uff08\u4ec5\u524d 200000 \u884c\uff09");
        }
        return sb.toString();
    }

    private static String importDoneText(SiteDb.ImportResult r) {
        StringBuilder sb = new StringBuilder();
        sb.append("\u5bfc\u5165\u5b8c\u6210\uff1a").append(r.inserted)
                .append(" \u6761\uff08\u56fe\u5c42 #").append(r.layerId)
                .append("\uff0c4G ").append(r.lte).append(" / 5G ").append(r.nr).append("\uff09");
        if (r.invalid > 0) {
            sb.append("\uff1b\u6709\u6548 ").append(r.valid)
                    .append("\uff0c\u65e0\u6548 ").append(r.invalid).append(" \u884c");
        }
        if (r.swappedLikely) {
            sb.append("\uff1b\u7ecf\u7eac\u5ea6\u5217\u53ef\u80fd\u914d\u53cd\uff0c\u8bf7\u68c0\u67e5");
        }
        if (r.truncated) {
            sb.append("\uff1b\u4ec5\u524d 200000 \u884c");
        }
        return sb.toString();
    }

    // -------------------------------------------------------------- clear

    /**
     * Destructive action: first count layers/rows on the io thread, then ask for
     * confirmation with those numbers, then clear on the io thread. Previously a single
     * tap on the adjacent "清空工参" chip deleted everything on the UI thread with no
     * confirmation at all (P1-08).
     */
    private void confirmClear() {
        if (isBusy()) {
            toast("\u6b63\u5728\u5904\u7406\uff0c\u8bf7\u7a0d\u5019");
            return;
        }
        importing = true;
        updateBusyUi();
        status.setText("\u6b63\u5728\u7edf\u8ba1\u5df2\u5b58\u5de5\u53c2\u2026");
        io.execute(() -> {
            int stored = -1;
            int layerCount = -1;
            Throwable failure = null;
            try {
                stored = db.count();
                layerCount = db.layers().size();
            } catch (Throwable t) {
                failure = t;
            }
            final int total = stored;
            final int layers = layerCount;
            final Throwable error = failure;
            postUi(() -> {
                if (error != null) {
                    importing = false;
                    updateBusyUi();
                    status.setText(errorText("\u8bfb\u53d6\u5de5\u53c2\u7edf\u8ba1\u5931\u8d25", error));
                    return;
                }
                if (total <= 0 && layers <= 0) {
                    importing = false;
                    updateBusyUi();
                    status.setText("\u5f53\u524d\u6ca1\u6709\u5df2\u5bfc\u5165\u7684\u5de5\u53c2\u56fe\u5c42");
                    return;
                }
                status.setText("");
                showClearDialog(total, layers);
            });
        });
    }

    private void showClearDialog(final int total, final int layers) {
        if (!alive()) {
            importing = false;
            return;
        }
        String msg = "\u5c06\u5220\u9664\u5168\u90e8 " + layers + " \u4e2a\u5de5\u53c2\u56fe\u5c42\u3001\u5171 "
                + total + " \u6761\u5de5\u53c2\uff0c\u4e14\u4e0d\u53ef\u6062\u590d\u3002\u786e\u5b9a\u6e05\u7a7a\uff1f";
        clearDialog = new AlertDialog.Builder(this)
                .setTitle("\u6e05\u7a7a\u5de5\u53c2\uff1f")
                .setMessage(msg)
                .setPositiveButton("\u6e05\u7a7a", (d, w) -> doClear())
                .setNegativeButton("\u53d6\u6d88", (d, w) -> cancelClear())
                .setOnCancelListener(d -> cancelClear())
                .show();
    }

    private void cancelClear() {
        if (destroyed) {
            return;
        }
        importing = false;
        updateBusyUi();
        status.setText("");
    }

    private void doClear() {
        status.setText("\u6b63\u5728\u6e05\u7a7a\u5de5\u53c2\u2026");
        final int gen = generation;
        io.execute(() -> {
            int afterCount = -1;
            int afterLayers = -1;
            Throwable failure = null;
            try {
                db.clear();
                afterCount = db.count();
                afterLayers = db.layers().size();
            } catch (Throwable t) {
                failure = t;
            }
            final int total = afterCount;
            final int layers = afterLayers;
            final Throwable error = failure;
            postUi(() -> {
                if (gen != generation) {
                    return;
                }
                importing = false;
                updateBusyUi();
                if (error != null) {
                    status.setText(errorText("\u6e05\u7a7a\u5931\u8d25", error));
                    return;
                }
                updateFileInfo(total, layers);
                status.setText("\u5df2\u6e05\u7a7a\u5168\u90e8\u5de5\u53c2\u56fe\u5c42");
            });
        });
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
