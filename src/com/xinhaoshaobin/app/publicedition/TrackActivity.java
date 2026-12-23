package com.xinhaoshaobin.app.publicedition;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.pm.PackageManager;
import android.graphics.drawable.GradientDrawable;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Signal track on the AutoNavi (高德) online tile map: records one sample per
 * second, colours the polyline by RSRP and exports CSV.
 *
 * <p>v1.9 adds the 工参 sector layer (each cell drawn as a 65° wedge by its azimuth),
 * my own position marker and a link from me to the serving cell with its distance.
 * 工参 coordinates are used as stored (GCJ-02/高德), because that is the tile system.
 */
public class TrackActivity extends Activity implements LocationListener {

    private static final int NEARBY_CELL_COUNT = 5;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TrackRecorder rec;
    private TileMapView map;
    private TextView info;
    private TextView recordBtn;
    private TextView followBtn;
    private TextView styleBtn;
    private LocationManager lm;
    private Location lastFix;
    private CellReader.Slot current;
    private boolean centeredOnce;
    private SignalEngine engine;
    private boolean viewLease;
    private boolean recordLease;
    private boolean limitNoticeShown;
    private boolean exporting;
    private boolean resumed;
    private boolean locationRequested;
    private boolean locationPermissionWarned;
    private int recordBtnState = -1;

    /** TrackRecorder restores its log on a background thread; refresh the map when done. */
    private final TrackRecorder.Listener trackListener = new TrackRecorder.Listener() {
        @Override
        public void onTrackLoaded(int count, boolean warning) {
            if (!resumed || isFinishing() || isDestroyed()) {
                return;
            }
            if (count > 0) {
                map.setTrack(rec.points());
            }
            if (warning) {
                toast("\u90e8\u5206\u8f68\u8ff9\u8bb0\u5f55\u635f\u574f\u5df2\u8df3\u8fc7\uff0c\u5176\u4f59\u6709\u6548\u70b9\u5df2\u6062\u590d");
            }
            updateRecordBtn();
            updateInfo();
        }

        @Override
        public void onPersistError(String message) {
            if (!resumed || isFinishing() || isDestroyed()) {
                return;
            }
            toast(message);
            updateInfo();
        }
    };

    // ---- 工参层 ----
    private SiteDb siteDb;
    private SiteGeo cellGeo = SiteGeo.empty();
    private List<SiteDb.Layer> layers = new ArrayList<>();
    private boolean layersLoaded;
    private int layerGeneration;
    private String geoNote = "工参图层加载中…";
    private int servingIdx = -1;
    private int selectedIdx = -1;
    private String servingKey = "";
    private String servingName;
    private AlertDialog layerDialog;
    private LinearLayout layerListBox;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            poll();
            ui.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        rec = TrackRecorder.shared(this);
        siteDb = new SiteDb(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.bg_app);

        LinearLayout bar = Ui.horizontal(this);
        bar.setPadding(Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 4));
        bar.setBackgroundResource(R.drawable.bg_header);
        bar.addView(Ui.chipGhost(this, "‹ 返回", v -> finish()));
        TextView title = Ui.text(this, "  轨迹地图", 15f, getColor(R.color.text));
        title.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                android.graphics.Typeface.BOLD));
        bar.addView(title);
        View spacer = new View(this);
        bar.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
        recordBtn = Ui.chip(this, "● 开始", v -> toggleRecord());
        bar.addView(recordBtn);
        root.addView(bar);

        FrameLayout mapBox = new FrameLayout(this);
        map = new TileMapView(this);
        mapBox.addView(map, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        followBtn = Ui.text(this, "◎", 24f, getColor(R.color.text_dim));
        followBtn.setGravity(Gravity.CENTER);
        followBtn.setContentDescription("定位跟随");
        GradientDrawable locateBg = new GradientDrawable();
        locateBg.setShape(GradientDrawable.OVAL);
        locateBg.setColor(0xE61E2024);
        locateBg.setStroke(Ui.dp(this, 1), getColor(R.color.accent_dim));
        followBtn.setBackground(locateBg);
        followBtn.setElevation(Ui.dp(this, 4));
        followBtn.setOnClickListener(v -> toggleFollow());
        FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(Ui.dp(this, 44),
                Ui.dp(this, 44), Gravity.END | Gravity.BOTTOM);
        flp.rightMargin = Ui.dp(this, 14);
        flp.bottomMargin = Ui.dp(this, 16);
        mapBox.addView(followBtn, flp);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        int m = Ui.dp(this, 8);
        mlp.setMargins(m, 0, m, Ui.dp(this, 4));
        root.addView(mapBox, mlp);

        // 工具条：按钮多了以后一行放不下，放进横向滚动条（360dp 屏仍能全部显示）
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        LinearLayout tools = Ui.horizontal(this);
        tools.setPadding(Ui.dp(this, 10), 0, Ui.dp(this, 10), Ui.dp(this, 2));
        tools.addView(Ui.chipGhost(this, "图层", v -> showLayerPanel()));
        styleBtn = Ui.chipGhost(this, "标准", v -> toggleLayer());
        tools.addView(styleBtn, margin(this));
        tools.addView(Ui.chipGhost(this, "全景", v -> map.fitBounds()), margin(this));
        tools.addView(Ui.chipGhost(this, "导出", v -> export()), margin(this));
        tools.addView(Ui.chipGhost(this, "清空", v -> clear()), margin(this));
        hs.addView(tools);
        root.addView(hs);

        // 图例悬浮在地图左上角。RSRP 四级的颜色必须和 TileMapView.colorOf 相同。
        LinearLayout legend = new LinearLayout(this);
        legend.setOrientation(LinearLayout.VERTICAL);
        legend.setBackgroundResource(R.drawable.bg_card);
        legend.setPadding(Ui.dp(this, 8), Ui.dp(this, 5), Ui.dp(this, 8), Ui.dp(this, 5));
        legend.setAlpha(0.96f);
        legend.addView(Ui.text(this, "RSRP 图例 · dBm", 9.5f, getColor(R.color.accent)));
        LinearLayout legendRow1 = Ui.horizontal(this);
        legendRow1.addView(legendItem("≥-85", getColor(R.color.good)));
        legendRow1.addView(legendItem("-85~-95", getColor(R.color.fair)));
        legend.addView(legendRow1);
        LinearLayout legendRow2 = Ui.horizontal(this);
        legendRow2.addView(legendItem("-95~-105", getColor(R.color.warn)));
        legendRow2.addView(legendItem("<-105", getColor(R.color.bad)));
        legend.addView(legendRow2);
        LinearLayout legendRow3 = Ui.horizontal(this);
        legendRow3.addView(legendItem("5G扇区", 0xFF008000));
        legendRow3.addView(legendItem("4G扇区", 0xFF0050C7));
        legend.addView(legendRow3);
        FrameLayout.LayoutParams legendLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        legendLp.leftMargin = Ui.dp(this, 10);
        legendLp.topMargin = Ui.dp(this, 10);
        mapBox.addView(legend, legendLp);

        info = Ui.text(this, "", 11f, getColor(R.color.text_dim));
        info.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 12), Ui.dp(this, 6));
        root.addView(info);

        setContentView(root);
        // 调试：`am start ... --ei zoom 16` 可指定初始层级（截图/排查用）
        int startZoom = getIntent().getIntExtra("zoom", 0);
        if (startZoom > 0) {
            map.setZoom(startZoom);
        }
        map.setCellTapListener(this::showCell);
        map.setCellData(cellGeo);
        map.setSectorsVisible(true);
        map.setSectorNames(true);
        updateRecordBtn();
        map.setTrack(rec.points());
        rec.addListener(trackListener);
    }

    private static LinearLayout.LayoutParams margin(Activity a) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = Ui.dp(a, 6);
        return lp;
    }

    private View legendItem(String label, int color) {
        LinearLayout box = Ui.horizontal(this);
        View dot = new View(this);
        dot.setBackgroundColor(color);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(Ui.dp(this, 8),
                Ui.dp(this, 8));
        dlp.rightMargin = Ui.dp(this, 3);
        box.addView(dot, dlp);
        box.addView(Ui.text(this, label, 9.5f, getColor(R.color.text_dim)));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.rightMargin = Ui.dp(this, 9);
        box.setLayoutParams(blp);
        return box;
    }

    /** 每次都用可见导入图层重建地图索引；数据库离开 UI 线程读取。 */
    private void loadLayers() {
        final int gen = ++layerGeneration;
        new Thread(() -> {
            final List<SiteDb.Layer> gotLayers = siteDb.layers();
            final SiteGeo got = SiteGeo.fromSites(siteDb.visibleSites());
            runOnUiThread(() -> {
                if (gen != layerGeneration || isFinishing() || isDestroyed()) {
                    return;
                }
                layers = gotLayers;
                layersLoaded = true;
                int oldIdx = selectedIdx >= 0 && selectedIdx < cellGeo.n ? selectedIdx : -1;
                long keepId = oldIdx >= 0 ? cellGeo.cellId[oldIdx] : -1;
                boolean keepNr = oldIdx >= 0 && cellGeo.isNr(oldIdx);
                int keepPci = oldIdx >= 0 ? cellGeo.pci[oldIdx] : -1;
                cellGeo = got;
                map.setCellData(got);
                // The layer rebuild creates new arrays: keep the red selection on the same
                // cell while it is still visible, and clear it when the layer was hidden.
                selectedIdx = keepId > 0 ? got.findCell(keepNr ? "NR" : "LTE", keepId, keepPci) : -1;
                map.setSelectedCell(selectedIdx);
                map.setSectorsVisible(true);
                map.setSectorNames(true);
                int visibleLayers = 0;
                for (SiteDb.Layer l : gotLayers) {
                    if (l.visible) visibleLayers++;
                }
                geoNote = gotLayers.isEmpty() ? "尚未导入工参图层"
                        : String.format(Locale.US, "工参图层 %d · 可见 %d · %,d 小区",
                        gotLayers.size(), visibleLayers, got.n);
                servingKey = "";
                updateServing();
                updateInfo();
                if (layerDialog != null && layerDialog.isShowing() && layerListBox != null) {
                    rebuildLayerList();
                }
            });
        }, "site-layers").start();
    }

    /** 图层面板：每份导入工参单独一行，可切换可见性或删除整层。 */
    private void showLayerPanel() {
        layerListBox = new LinearLayout(this);
        layerListBox.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(this, 10);
        layerListBox.setPadding(p, 0, p, p);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(layerListBox);
        rebuildLayerList();
        layerDialog = new AlertDialog.Builder(this)
                .setTitle("图层")
                .setView(scroll)
                .setNegativeButton("关闭", null)
                .setOnDismissListener(d -> {
                    layerDialog = null;
                    layerListBox = null;
                })
                .show();
        loadLayers();
    }

    private void rebuildLayerList() {
        if (layerListBox == null) return;
        layerListBox.removeAllViews();
        if (layers.isEmpty()) {
            TextView empty = Ui.text(this, layersLoaded ? "还没有导入工参图层" : "正在加载图层…",
                    13f, getColor(R.color.text_dim));
            empty.setPadding(Ui.dp(this, 4), Ui.dp(this, 20), Ui.dp(this, 4), Ui.dp(this, 20));
            layerListBox.addView(empty);
            return;
        }
        for (final SiteDb.Layer l : layers) {
            LinearLayout row = Ui.horizontal(this);
            row.setPadding(Ui.dp(this, 2), Ui.dp(this, 8), Ui.dp(this, 2), Ui.dp(this, 8));

            ImageView eye = new ImageView(this);
            eye.setImageResource(l.visible ? R.drawable.ic_eye_on : R.drawable.ic_eye_off);
            eye.setColorFilter(getColor(l.visible ? R.color.accent : R.color.text_faint));
            eye.setContentDescription((l.visible ? "隐藏图层 " : "显示图层 ") + l.name);
            eye.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            eye.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8));
            eye.setOnClickListener(v -> {
                l.visible = !l.visible;
                siteDb.setLayerVisible(l.id, l.visible);
                rebuildLayerList();
                loadLayers();
            });
            row.addView(eye, new LinearLayout.LayoutParams(Ui.dp(this, 40), Ui.dp(this, 40)));

            LinearLayout texts = new LinearLayout(this);
            texts.setOrientation(LinearLayout.VERTICAL);
            TextView name = Ui.text(this, l.name, 14f, getColor(R.color.text));
            name.setMaxLines(2);
            texts.addView(name);
            String stat = "4G " + l.lte + " · 5G " + l.nr + " · " + l.count + " 小区";
            texts.addView(Ui.text(this, stat, 11f, getColor(R.color.text_dim)));
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            tlp.leftMargin = Ui.dp(this, 4);
            row.addView(texts, tlp);

            ImageView del = new ImageView(this);
            del.setImageResource(R.drawable.ic_delete);
            del.setColorFilter(getColor(R.color.text_dim));
            del.setContentDescription("删除图层 " + l.name);
            del.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            del.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8));
            del.setOnClickListener(v -> confirmDeleteLayer(l));
            row.addView(del, new LinearLayout.LayoutParams(Ui.dp(this, 40), Ui.dp(this, 40)));
            layerListBox.addView(row);
            View line = new View(this);
            line.setBackgroundColor(getColor(R.color.divider));
            layerListBox.addView(line, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dp(this, 1))));
        }
    }

    private void confirmDeleteLayer(final SiteDb.Layer l) {
        new AlertDialog.Builder(this)
                .setTitle("删除图层？")
                .setMessage("将删除「" + l.name + "」的 " + l.count + " 条工参，不影响其他图层。")
                .setPositiveButton("删除", (d, w) -> {
                    siteDb.deleteLayer(l.id);
                    layers.remove(l);
                    rebuildLayerList();
                    loadLayers();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void startLocation() {
        if (locationRequested) {
            return;
        }
        boolean fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        boolean coarse = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        if (!fine && !coarse) {
            if (!locationPermissionWarned) {
                locationPermissionWarned = true;
                toast("未授予定位权限，无法记录轨迹");
            }
            return;
        }
        if (lm == null) {
            lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        }
        if (lm == null) {
            return;
        }
        boolean any = false;
        // GPS needs the precise permission; approximate-only (Android 12+) still gets NETWORK.
        if (fine) {
            try {
                if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                    lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f,
                            this, Looper.getMainLooper());
                    any = true;
                    readLastKnown(LocationManager.GPS_PROVIDER);
                }
            } catch (Exception ignored) {
            }
        }
        try {
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 1000L, 0f,
                        this, Looper.getMainLooper());
                any = true;
                readLastKnown(LocationManager.NETWORK_PROVIDER);
            }
        } catch (Exception ignored) {
        }
        locationRequested = any;
    }

    private void readLastKnown(String provider) {
        try {
            Location known = lm.getLastKnownLocation(provider);
            if (known != null && (lastFix == null || known.getTime() > lastFix.getTime())) {
                lastFix = known;
            }
        } catch (Exception ignored) {
        }
    }

    /** Stop only this page's own location callbacks; the service keeps its own while recording. */
    private void stopLocation() {
        if (lm != null && locationRequested) {
            try {
                lm.removeUpdates(this);
            } catch (Exception ignored) {
            }
        }
        locationRequested = false;
    }

    /** While recording, SignalCollectionService is the single locator. */
    private boolean isRecordingActive() {
        return engine != null && engine.hasRecordingOwner() && rec.recording()
                && !rec.limitReached();
    }

    private void updateLocationMode() {
        if (!resumed) {
            return;
        }
        if (isRecordingActive()) {
            stopLocation();
        } else {
            startLocation();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        engine = SignalEngine.get(this);
        if (!viewLease && engine.acquire("track_view")) {
            viewLease = true;
        }
        // A recording started here keeps its track_record lease while this activity is
        // gone (main page / Home).  A fresh TrackActivity instance takes the lease
        // handle back so pressing Stop still releases it.
        recordLease = engine.hasRecordingOwner();
        if (rec.recording() && !recordLease) rec.stop();
        updateLocationMode();
        loadLayers();
        updateRecordBtn();
        ui.removeCallbacks(tick);
        ui.post(tick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        ui.removeCallbacks(tick);
        // Never keep 1 Hz GPS/NETWORK callbacks alive behind another page or Home.
        stopLocation();
        // Recording is deliberately kept alive when leaving this page or pressing
        // Home: SignalCollectionService samples the track while track_record is held.
        // Only the page's view lease ends here.
        if (engine != null && viewLease) {
            engine.release("track_view");
            viewLease = false;
        }
        updateRecordBtn();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        rec.removeListener(trackListener);
        if (engine != null) {
            if (viewLease) {
                engine.release("track_view");
                viewLease = false;
            }
        }
        stopLocation();
        lm = null;
    }

    @Override
    public void onLocationChanged(Location location) {
        lastFix = location;
    }

    @Override
    public void onStatusChanged(String provider, int status, Bundle extras) {
    }

    @Override
    public void onProviderEnabled(String provider) {
    }

    @Override
    public void onProviderDisabled(String provider) {
    }

    private void poll() {
        if (engine == null) {
            engine = SignalEngine.get(this);
        }
        // An empty snapshot means the workers were just (re)started after onPause, not
        // that the serving cell disappeared: keep the last snapshot until a real read
        // arrives. Never switch SIMs just because the value is flat (stale).
        List<CellReader.Slot> snapshot = engine.snapshotSlots();
        if (!snapshot.isEmpty()) {
            current = SignalEngine.pickServingSlot(snapshot);
        }
        // While recording, the foreground service owns location; reuse its fix so the
        // map marker keeps moving without registering a second 1 Hz locator here.
        Location svcFix = SignalCollectionService.latestFix();
        if (svcFix != null && (lastFix == null || svcFix.getTime() > lastFix.getTime())) {
            lastFix = svcFix;
        }
        if (lastFix != null) {
            boolean moving = lastFix.hasSpeed() && lastFix.getSpeed() > 1.5f;
            map.setMyLocation(lastFix.getLatitude(), lastFix.getLongitude(),
                    lastFix.hasAccuracy() ? lastFix.getAccuracy() : -1f,
                    lastFix.hasBearing() && moving ? lastFix.getBearing() : -1f);
        }
        if (lastFix != null && !centeredOnce) {
            centeredOnce = true;
            map.centerOn(lastFix.getLatitude(), lastFix.getLongitude());
            map.setFollow(true);
            updateFollowBtn();
        }
        // Sampling lives in SignalCollectionService so returning to the main page or
        // the launcher keeps the track running.  Here we only refresh the drawn copy.
        map.setTrack(rec.points());
        if (lastFix != null && map.follow()) {
            map.centerOn(lastFix.getLatitude(), lastFix.getLongitude());
        }
        updateFollowBtn();   // 手动拖动地图会把跟随关掉，按钮颜色要跟着变
        updateServing();
        // The service may stop recording on its own (location off / limit reached):
        // keep button state, local locator and warnings in sync with rec.recording().
        updateLocationMode();
        updateRecordBtn();
        updateInfo();
        if (rec.limitReached() && !limitNoticeShown) {
            limitNoticeShown = true;
            toast("轨迹已达 20000 点上限，已停止采样；请导出后清空");
        } else if (!rec.limitReached()) {
            limitNoticeShown = false;
        }
    }

    /** 占用小区 -> 工参里的索引（找不到就 -1，地图上不画连线）。 */
    private void updateServing() {
        if (current == null || !current.hasCell || current.cellId <= 0) {
            if (servingIdx != -1 || servingKey.length() > 0 || servingName != null) {
                servingIdx = -1;
                servingKey = "";
                servingName = null;
                map.setServingCell(-1, null);
            }
            return;
        }
        String key = current.tech + "|" + current.cellId + "|" + current.pci;
        if (key.equals(servingKey)) {
            return;
        }
        servingKey = key;
        servingIdx = cellGeo.findCell(current.tech, current.cellId, current.pci);
        Site matched = siteDb.match(current.tech, current.pci, current.arfcn, current.cellId);
        if (matched != null) {
            servingName = matched.name;
        } else {
            servingName = servingIdx >= 0 ? cellGeo.nameOf(servingIdx) : null;
        }
        map.setServingCell(servingIdx, servingName);
    }

    private String lastInfo = "";

    private void updateInfo() {
        double d = -1;
        int az = -1;
        if (servingIdx >= 0 && cellGeo != null && map.hasMyLocation()) {
            d = Site.distanceMeters(map.myLatGcj(), map.myLonGcj(),
                    cellGeo.lat[servingIdx], cellGeo.lon[servingIdx]);
            az = cellGeo.az[servingIdx];
        }
        StringBuilder sb = new StringBuilder();
        sb.append("轨迹点 ").append(rec.size());
        if (rec.limitReached()) {
            sb.append("（已达 20000 点上限，停止采样）");
        }
        if (rec.hasPersistError()) {
            sb.append("  \u26a0 \u8f68\u8ff9\u5199\u5165\u5931\u8d25\uff08\u4ec5\u4fdd\u5b58\u5728\u5185\u5b58\uff09");
        }
        sb.append("   距离 ").append(String.format(Locale.US, "%.2f km", distanceKm()));
        sb.append("   z").append(String.format(Locale.US, "%.1f", map.zoom()));
        if (current != null && current.rsrp != CellReader.NA) {
            sb.append("   ").append(CellReader.labelRsrp(current.tech)).append(' ')
                    .append(current.rsrp).append(" dBm");
            if (current.networkMode != null && current.networkMode.length() > 0) {
                sb.append(" ").append(current.networkMode);
            }
        }
        if (lastFix != null) {
            sb.append("   ").append(String.format(Locale.US, "%.1f km/h",
                    lastFix.getSpeed() * 3.6));
        }
        if (lastFix == null) {
            sb.append("   等待定位…");
        }
        sb.append('\n');

        // 第二行：服务小区名称（工参匹配结果）
        sb.append("服务小区 ");
        if (current != null && current.hasCell) {
            if (servingName != null) {
                sb.append(servingName.length() == 0 ? "已匹配（无名称）" : servingName);
            } else {
                sb.append("未匹配工参 (PCI ").append(current.pci).append(')');
            }
        } else {
            sb.append("—");
        }
        sb.append('\n');

        // 第三行：距服务小区的距离/方位 + 工参与视野统计
        if (d >= 0) {
            sb.append("距我 ").append(Site.distanceText(d));
            if (az >= 0) {
                sb.append("  ·  方位 ").append(az).append("°");
            }
            sb.append("  ·  ");
        }
        sb.append(geoNote);
        if (cellGeo.n > 0) {
            sb.append("  ·  视野 ").append(map.visibleCells());
        }
        sb.append('\n');

        // 第四行：GPS(WGS-84) vs 高德(GCJ-02)，方便直接看到偏移量
        double wlat = map.centerLat();
        double wlon = map.centerLon();
        sb.append(String.format(Locale.US, "GPS %.5f,%.5f  ·  高德 %.5f,%.5f"
                        + "  ·  偏移 %.0f m",
                wlat, wlon, map.centerLatGcj(), map.centerLonGcj(),
                Coord.offsetMeters(wlat, wlon)));
        String s = sb.toString();
        if (!s.equals(lastInfo)) {
            lastInfo = s;
            info.setText(s);
            info.setTextColor(getColor(R.color.text_dim));
        }
    }

    private double distanceKm() {
        List<TrackRecorder.Point> pts = rec.points();
        double sum = 0;
        for (int i = 1; i < pts.size(); i++) {
            sum += haversine(pts.get(i - 1), pts.get(i));
        }
        return sum / 1000.0;
    }

    private static double haversine(TrackRecorder.Point a, TrackRecorder.Point b) {
        double r = 6371000;
        double dLat = Math.toRadians(b.lat - a.lat);
        double dLon = Math.toRadians(b.lon - a.lon);
        double la1 = Math.toRadians(a.lat);
        double la2 = Math.toRadians(b.lat);
        double h = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(la1) * Math.cos(la2) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * r * Math.asin(Math.min(1, Math.sqrt(h)));
    }

    private void toggleRecord() {
        if (rec.recording()) {
            rec.stop();
            if (engine != null && recordLease) {
                engine.release("track_record");
                recordLease = false;
            }
            // P2-12: keep the "track_view" lease while this page is visible. Releasing
            // it here stopped the workers, wiped the last serving-cell snapshot and
            // made the still-running 1 Hz tick clear the sector link. onPause/onDestroy
            // release track_view; stopping a run only ends the RF recording.
            if (resumed) {
                startLocation();
            }
            toast("已停止记录");
        } else {
            if (engine == null) {
                engine = SignalEngine.get(this);
            }
            if (rec.limitReached()) {
                toast("轨迹已达 20000 点上限，请先导出并清空");
                return;
            }
            if (!Geo.providerEnabled(this)) {
                toast("请先开启 GPS 定位");
                return;
            }
            if (!engine.hasRecordingOwner()) {
                if (!engine.acquire("track_record")) {
                    toast("无法启动轨迹服务，请检查电话、精确定位权限和系统限制");
                    return;
                }
                recordLease = true;
            }
            if (!rec.start()) {
                engine.release("track_record");
                recordLease = false;
                toast("轨迹已达 20000 点上限，请先导出并清空");
                return;
            }
            // Recording is active: the foreground service is the only locator now.
            stopLocation();
            if (lastFix != null) {
                map.setFollow(true);
                updateFollowBtn();
            }
        }
        updateRecordBtn();
    }

    private void updateRecordBtn() {
        if (recordBtn == null) {
            return;
        }
        boolean on = rec.recording();
        boolean full = rec.limitReached();
        int state = (on ? 1 : 0) | (full ? 2 : 0);
        if (state == recordBtnState) {
            return;
        }
        recordBtnState = state;
        recordBtn.setText(on ? (full ? "■ 已满 / 停止" : "■ 停止") : "● 开始");
        recordBtn.setTextColor(getColor(on ? R.color.bad : R.color.accent));
    }

    private void toggleFollow() {
        map.setFollow(!map.follow());
        updateFollowBtn();
    }

    private void updateFollowBtn() {
        boolean on = map.follow();
        followBtn.setTextColor(getColor(on ? R.color.good : R.color.text_dim));
    }

    private void toggleLayer() {
        boolean sat = map.style() == TileLoader.STYLE_SATELLITE;
        map.setStyle(sat ? TileLoader.STYLE_STANDARD : TileLoader.STYLE_SATELLITE);
        // 只显示当前图层（"卫星"/"标准"），长标签会把工具条撑出屏幕
        styleBtn.setText(sat ? "标准" : "卫星");
        styleBtn.setTextColor(getColor(sat ? R.color.text_dim : R.color.gold));
    }

    /** 点扇形看工参详情（名称/PCI/频点/方位角/距我）。 */
    private void showCell(int index) {
        if (cellGeo == null || index < 0 || index >= cellGeo.n) return;
        // Remember which exact sector was tapped: the red highlight is driven by this
        // SiteGeo index, never by finding the lat/lon nearest to the tap point.
        selectedIdx = index;
        map.setSelectedCell(index);

        boolean nr = cellGeo.isNr(index);
        long cellId = cellGeo.cellId[index];
        int pci = cellGeo.pci[index];
        Site clicked = siteDb.visibleCell(nr ? "NR" : "LTE", cellId, pci);
        int[] nearby = cellGeo.nearest(index, NEARBY_CELL_COUNT);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int hp = Ui.dp(this, 16);
        box.setPadding(hp, Ui.dp(this, 2), hp, Ui.dp(this, 4));

        box.addView(cellDetailCaption("点击的小区"));
        if (clicked != null) {
            addCellHeading(box, "●", clicked.name, true);
            addDetailLine(box, cellSpec(clicked), 13f, getColor(R.color.text_dim));
            addDetailLine(box, cellIdLine(clicked), 13f, getColor(R.color.text_dim));
            if (clicked.hasPosition() && map.hasMyLocation()) {
                double[] g = Coord.wgs2gcj(clicked.lat, clicked.lon);
                double d = Site.distanceMeters(map.myLatGcj(), map.myLonGcj(), g[0], g[1]);
                addDetailLine(box, "距我 " + Site.distanceText(d) + "  ·  方位 "
                        + Site.bearingDegrees(map.myLatGcj(), map.myLonGcj(),
                        g[0], g[1]) + "°", 12.5f, getColor(R.color.accent));
            }
        } else {
            String name = cellGeo.nameOf(index);
            if (name == null || name.length() == 0) {
                name = (nr ? "5G" : "4G") + " PCI " + pci;
            }
            addCellHeading(box, "●", name, true);
            addDetailLine(box, (nr ? "NR" : "LTE") + "  ·  PCI " + pci,
                    13f, getColor(R.color.text_dim));
            addDetailLine(box, "CI " + cellId, 13f, getColor(R.color.text_dim));
            addDetailLine(box, "（不在当前可见工参图层中）", 12f, getColor(R.color.text_faint));
        }
        if (servingIdx >= 0 && cellGeo.cellId[servingIdx] == cellId
                && cellGeo.isNr(servingIdx) == nr) {
            addDetailLine(box, "◆ 当前占用小区", 12.5f, getColor(R.color.gold));
        }

        if (nearby.length > 0) {
            addDetailRule(box);
            box.addView(cellDetailCaption("附近小区 · 最近 " + nearby.length + " 个"));
            for (int z = 0; z < nearby.length; z++) {
                int ni = nearby[z];
                boolean nnr = cellGeo.isNr(ni);
                Site n = siteDb.visibleCell(nnr ? "NR" : "LTE", cellGeo.cellId[ni],
                        cellGeo.pci[ni]);
                String nname = n != null ? n.name : cellGeo.nameOf(ni);
                if (nname == null || nname.length() == 0) {
                    nname = (nnr ? "5G" : "4G") + " PCI " + cellGeo.pci[ni];
                }
                if (z > 0) {
                    addDetailRule(box);
                }
                addCellHeading(box, String.valueOf(z + 1), nname, false);
                if (n != null) {
                    addDetailLine(box, cellSpec(n), 13f, getColor(R.color.text_dim));
                    addDetailLine(box, cellIdLine(n), 13f, getColor(R.color.text_dim));
                } else {
                    addDetailLine(box, (nnr ? "NR" : "LTE") + "  ·  PCI " + cellGeo.pci[ni],
                            13f, getColor(R.color.text_dim));
                    addDetailLine(box, "CI " + cellGeo.cellId[ni], 13f,
                            getColor(R.color.text_dim));
                    addDetailLine(box, "（工参详情不可用）", 12f, getColor(R.color.text_faint));
                }
                double d = Site.distanceMeters(cellGeo.lat[index], cellGeo.lon[index],
                        cellGeo.lat[ni], cellGeo.lon[ni]);
                String dist = "距点击小区 " + Site.distanceText(d);
                if (clicked != null && n != null && n.enodeb == clicked.enodeb) {
                    dist += "  ·  同站";
                }
                addDetailLine(box, dist, 12.5f, getColor(R.color.accent));
            }
        }

        ScrollView sv = new ScrollView(this);
        sv.addView(box, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        new AlertDialog.Builder(this)
                .setTitle("小区详情")
                .setView(sv)
                .setNegativeButton("关闭", null)
                .show();
    }

    /** Section caption inside the cell-details dialog. */
    private TextView cellDetailCaption(String text) {
        TextView t = Ui.text(this, text, 11.5f, getColor(R.color.accent));
        t.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                android.graphics.Typeface.BOLD));
        t.setLetterSpacing(0.08f);
        t.setPadding(0, Ui.dp(this, 1), 0, Ui.dp(this, 3));
        return t;
    }

    /** Number/name line: accent index on the left and a wrapped name on the right. */
    private void addCellHeading(LinearLayout box, String index, String name, boolean primary) {
        LinearLayout row = Ui.horizontal(this);
        TextView num = Ui.text(this, index, 13f, getColor(R.color.accent));
        num.setTypeface(android.graphics.Typeface.create("monospace",
                android.graphics.Typeface.BOLD));
        row.addView(num, new LinearLayout.LayoutParams(Ui.dp(this, 27),
                ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView title = Ui.text(this, name, primary ? 16f : 14.5f,
                getColor(R.color.text));
        title.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                primary ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL));
        title.setLineSpacing(0, 1.15f);
        row.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        box.addView(row);
    }

    private void addDetailLine(LinearLayout box, String text, float size, int color) {
        TextView t = Ui.text(this, text, size, color);
        t.setLineSpacing(0, 1.12f);
        box.addView(t);
    }

    /** A thin cyan rule separating two cell records. */
    private void addDetailRule(LinearLayout box) {
        View line = new View(this);
        line.setBackgroundColor(getColor(R.color.divider_strong));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dp(this, 1)));
        lp.topMargin = Ui.dp(this, 8);
        lp.bottomMargin = Ui.dp(this, 8);
        box.addView(line, lp);
    }

    private static void appendField(StringBuilder sb, String part) {
        if (part == null || part.length() == 0) {
            return;
        }
        if (sb.length() > 0) {
            sb.append("  ·  ");
        }
        sb.append(part);
    }

    private static String cellSpec(Site s) {
        StringBuilder sb = new StringBuilder();
        appendField(sb, s.tech);
        appendField(sb, s.band);
        if (s.pci >= 0) {
            appendField(sb, "PCI " + s.pci);
        }
        if (s.arfcn > 0) {
            appendField(sb, "#" + s.arfcn);
        }
        return sb.toString();
    }

    private static String cellIdLine(Site s) {
        StringBuilder sb = new StringBuilder();
        if (s.enodeb >= 0) {
            appendField(sb, (Site.isNr(s.tech) ? "gNB " : "eNB ") + s.enodeb);
        }
        if (s.cellid > 0) {
            appendField(sb, "CI " + s.cellid);
        }
        if (s.azimuth >= 0) {
            appendField(sb, "方位角 " + s.azimuth + "°");
        }
        return sb.toString();
    }

    private void export() {
        if (rec.size() == 0) {
            toast("暂无轨迹数据，请先开始记录");
            return;
        }
        if (exporting) {
            toast("正在导出，请稍候");
            return;
        }
        exporting = true;
        final int count = rec.size();
        new Thread(() -> {
            try {
                File f = Csv.write(getApplicationContext(), "track", rec.toCsv());
                runOnUiThread(() -> {
                    exporting = false;
                    if (isFinishing() || isDestroyed()) return;
                    new AlertDialog.Builder(TrackActivity.this)
                            .setTitle("已导出 " + count + " 个点")
                            .setMessage(f.getAbsolutePath())
                            .setPositiveButton("分享", (d, w) -> Csv.share(TrackActivity.this, f))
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
        }, "track-export").start();
    }

    private void clear() {
        new AlertDialog.Builder(this)
                .setTitle("清空轨迹？")
                .setMessage("共 " + rec.size() + " 个点，不可恢复")
                .setPositiveButton("清空", (d, w) -> {
                    rec.clear();
                    map.setTrack(rec.points());
                    updateInfo();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
