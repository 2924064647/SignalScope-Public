package com.xinhaoshaobin.app.publicedition;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Main screen: 3 swipeable tabs (two SIM slots, Wi-Fi) refreshed at 1 Hz.
 * Location, device and every secondary page live under the More menu.
 */
public class MainActivity extends Activity implements SignalPage.MetricToggle {

    private static final String[] TAB_NAMES = {"\u5361\u69fd1", "\u5361\u69fd2", "WiFi"};
    private static final int REQ_PERM = 1001;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final CellReader.Slot[] slots = new CellReader.Slot[2];
    private TrackRecorder rec;
    private Prefs prefs;
    private Geo geo;
    private WifiReader.Snap wifi;
    private SiteDb siteDb;
    private final Map<String, SiteMatch> siteCache = new HashMap<>();

    private SignalPage slot0Page;
    private SignalPage slot1Page;
    private WifiPage wifiPage;
    private LocationPage dialogLocPage;
    private DevicePage dialogDevPage;

    private FrameLayout content;
    private final List<View> pages = new ArrayList<>();
    private final List<TextView> tabTexts = new ArrayList<>();
    private final List<View> tabBars = new ArrayList<>();
    private TextView status;
    private TextView liveToggle;
    private int tab;
    private float swipeStartX;
    private float swipeStartY;
    private boolean swipeInContent;
    private boolean draggingPage;
    private int dragTarget = -1;
    private float dragDx;
    private int touchSlop;
    private VelocityTracker velocityTracker;
    private ValueAnimator tabAnimator;
    /** Debug hook: {@code --ei zoom 16} is forwarded to the track map. */
    private int startZoom;
    private boolean live = true;
    private long lastBackPress;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refresh(false);
            ui.postDelayed(this, 1000L); // 1 s: the level must update every second
        }
    };

    /**
     * One process-wide collector feeds every screen.  It owns both SIM workers and the
     * foreground-service lease; this activity only holds a lease while it is visible.
     */
    private SignalEngine engine;
    private boolean engineListening;
    /** Wall elapsed of the last signal-driven repaint; caps signal UI work at 2 Hz. */
    private long lastSignalUiAt;
    /** Minimum gap between signal-driven UI passes (below the 500 ms poll period). */
    private static final long UI_MIN_INTERVAL_MS = 400L;
    /** Visible-side signal repaints coalesced by the UI gate, for the diagnostics export. */
    private final java.util.concurrent.atomic.AtomicInteger skippedUpdates =
            new java.util.concurrent.atomic.AtomicInteger();
    /** v2: the probe waits for READ_PHONE_STATE and runs once more after upgrade. */
    private static final int PERSUB_PROBE_VERSION = 2;
    private volatile boolean perSubProbing;
    private final java.util.concurrent.ExecutorService probeIo =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private final java.util.concurrent.ExecutorService wifiIo =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private boolean wifiLoading;
    private boolean wifiScanRequestPending;
    private boolean active;
    private final WifiRefreshGate wifiGate = new WifiRefreshGate();
    private long wifiManualRequestedUs;
    private static final long WIFI_SCAN_TIMEOUT_MS = 10_000;
    private final Runnable wifiManualPoll = () -> requestWifiRefresh(true, false);
    private final SignalEngine.Listener engineListener = () -> {
        if (live && engine != null) {
            long now = android.os.SystemClock.elapsedRealtime();
            if (now - lastSignalUiAt < UI_MIN_INTERVAL_MS) {
                // Diagnostics: count signal pushes coalesced by the 2 Hz UI gate so
                // skippedSignalUpdates is not permanently 0.
                skippedUpdates.incrementAndGet();
                return;
            }
            lastSignalUiAt = now;
            applyRead(engine.snapshotSlots(), true);
        }
    };

    /** TrackRecorder restores/repairs its log on a background thread and reports back here. */
    private final TrackRecorder.Listener trackListener = new TrackRecorder.Listener() {
        @Override
        public void onTrackLoaded(int count, boolean warning) {
            if (!active || isFinishing() || isDestroyed()) {
                return;
            }
            if (warning) {
                toast("\u5df2\u6062\u590d\u8f68\u8ff9\u8bb0\u5f55\uff08\u90e8\u5206\u635f\u574f\u884c\u5df2\u8df3\u8fc7\uff09");
            }
            updateStatus();
        }

        @Override
        public void onPersistError(String message) {
            // Only the foreground page shows the toast; the other activity would duplicate it.
            if (!active || isFinishing() || isDestroyed()) {
                return;
            }
            Toast.makeText(MainActivity.this, message, Toast.LENGTH_LONG).show();
            updateStatus();
        }
    };

    private void acquireSignalEngine() {
        if (engine == null) {
            engine = SignalEngine.get(this);
        }
        if (engineListening) {
            return;
        }
        if (!engine.acquire("main")) {
            return;
        }
        engine.addListener(engineListener);
        engineListening = true;
    }

    private void releaseSignalEngine() {
        if (engine != null && engineListening) {
            engine.removeListener(engineListener);
            engine.release("main");
            engineListening = false;
        }
    }

    private boolean exporting;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        prefs = new Prefs(this);
        rec = TrackRecorder.shared(this);
        rec.addListener(trackListener);
        siteDb = new SiteDb(this);
        engine = SignalEngine.get(this);
        probePerSubOnce();
        // Debug/screenshot helpers: `am start ... --ez pause true --ei tab 1`
        Intent it = getIntent();
        if (it != null) {
            if (it.getBooleanExtra("pause", false)) {
                live = false;
            }
            startZoom = it.getIntExtra("zoom", 0);
        }
        int initialTab = it == null ? 0 : it.getIntExtra("tab", 0);
        if (savedInstanceState != null) {
            live = savedInstanceState.getBoolean("live", live);
            initialTab = savedInstanceState.getInt("tab", initialTab);
        }
        tab = initialTab >= 0 && initialTab < TAB_NAMES.length ? initialTab : 0;
        buildUi();
        geo = new Geo();
        startGeo();
        requestNeededPermissions();
        refresh(true); // 即使以暂停模式启动也先取一次数据

    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("live", live);
        state.putInt("tab", tab);
    }

    @Override
    protected void onResume() {
        super.onResume();
        active = true;
        siteCache.clear(); // 工参可能刚被重新导入
        if (live) {
            acquireSignalEngine();
        }
        // A user may grant location in system Settings (no permission callback) and
        // come back here.  Geo is idempotent and only actually registers when needed.
        startGeo();
        probePerSubOnce();
        lastSignalUiAt = 0;
        ui.removeCallbacks(tick);
        if (live) ui.postDelayed(tick, 300);
        else if (tab == 2 && wifi == null) requestWifiRefresh(false, false);
    }

    @Override
    protected void onPause() {
        super.onPause();
        active = false;
        wifiGate.leaveScreen();
        wifiManualRequestedUs = 0;
        wifiScanRequestPending = false;
        ui.removeCallbacks(wifiManualPoll);
        wifiPage.setScanStatus("");
        ui.removeCallbacks(tick);
        if (draggingPage) {
            abortPageDrag();
        }
        if (tabAnimator != null) {
            snapTabAnimation();
        }
        // Stop GPS/NETWORK/GNSS callbacks while another page covers this one.
        if (geo != null) {
            geo.stop();
        }
        releaseSignalEngine();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacksAndMessages(null);
        if (rec != null) {
            rec.removeListener(trackListener);
        }
        if (dialogDevPage != null) {
            dialogDevPage.dispose();
            dialogDevPage = null;
        }
        if (geo != null) {
            geo.stop();
            geo = null;
        }
        probeIo.shutdownNow();

        wifiIo.shutdownNow();
        releaseSignalEngine();
    }

    // ------------------------------------------------------------------ UI

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.bg_app);

        root.addView(buildHeader());
        root.addView(buildTabs());

        content = new FrameLayout(this);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(content, clp);

        slot0Page = new SignalPage(this, 0, prefs.metric(), this);
        slot1Page = new SignalPage(this, 1, prefs.metric(), this);
        wifiPage = new WifiPage(this, this::requestManualWifiScan);
        pages.add(slot0Page.view());
        pages.add(slot1Page.view());
        pages.add(wifiPage.view());
        for (View v : pages) {
            v.setVisibility(View.GONE);
            content.addView(v, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        pages.get(tab).setVisibility(View.VISIBLE);
        updateTabIndicator(tab);

        root.addView(buildFooter());
        setContentView(root);
    }

    private Intent trackIntent() {
        Intent i = new Intent(this, TrackActivity.class);
        if (startZoom > 0) {
            i.putExtra("zoom", startZoom);
        }
        return i;
    }

    private View buildHeader() {
        LinearLayout bar = Ui.horizontal(this);
        bar.setBackgroundResource(R.drawable.bg_header);
        bar.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 4));
        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        TextView title = Ui.text(this, "\u4fe1\u53f7\u54e8\u5175", 17f, getColor(R.color.text));
        title.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                android.graphics.Typeface.BOLD));
        title.setLetterSpacing(0.04f);
        TextView sub = Ui.text(this, "SignalScope 1.25.1", 10f,
                getColor(R.color.text_dim));
        titleBox.addView(title);
        titleBox.addView(sub);
        LinearLayout brand = Ui.horizontal(this);
        android.widget.ImageView logo = new android.widget.ImageView(this);
        logo.setImageResource(R.drawable.ic_logo);
        brand.addView(logo, new LinearLayout.LayoutParams(
                Ui.dp(this, 30), Ui.dp(this, 30)));
        LinearLayout.LayoutParams brandTextLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        brandTextLp.leftMargin = Ui.dp(this, 8);
        brand.addView(titleBox, brandTextLp);
        bar.addView(brand);
        View spacer = new View(this);
        bar.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
        addHeaderAction(bar, "\u76f8\u673a", v -> openWatermarkCamera());
        addHeaderAction(bar, "\u5730\u56fe", v -> startActivity(trackIntent()));
        addHeaderAction(bar, "\u6d4b\u901f",
                v -> startActivity(new Intent(this, SpeedTestActivity.class)));
        addHeaderAction(bar, "\u66f4\u591a", v -> showTools());
        return bar;
    }

    private void addHeaderAction(LinearLayout bar, String label, View.OnClickListener click) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = Ui.dp(this, 6);
        bar.addView(Ui.chipGhost(this, label, click), lp);
    }

    /** v1.25: the integrated network-optimisation watermark camera. */
    private void openWatermarkCamera() {
        Intent i = new Intent(this, WatermarkCameraActivity.class);
        // Open on the SIM the user is currently looking at (when a SIM tab is visible).
        // From the Wi-Fi tab the camera falls back to the stable default-data slot.
        if (tab <= 1) {
            i.putExtra("slot", tab);
        }
        startActivity(i);
    }

    private void showTools() {
        String perSub = prefs.perSubQuery() ? "\u5f00" : "\u5173";
        String[] items = {"\u7f51\u4f18\u6c34\u5370\u76f8\u673a",
                "\u5de5\u53c2\u5bfc\u5165\uff08CSV\uff09",
                "\u57fa\u7ad9\u5730\u56fe", "\u5ba4\u5185\u8986\u76d6\u6d4b\u8bd5",
                "\u9891\u70b9\u8ba1\u7b97\u5668", "\u4f4d\u7f6e", "\u8bbe\u5907",
                "\u6309\u5361\u5c0f\u533a\u67e5\u8be2\uff1a" + perSub + "\uff08\u5b9e\u9a8c\uff09",
                "\u8bca\u65ad\u4fe1\u606f\uff08\u53cc\u5361\u6392\u67e5\uff09", "\u5173\u4e8e"};
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(Ui.dp(this, 14), Ui.dp(this, 2), Ui.dp(this, 14), Ui.dp(this, 6));
        ScrollView toolScroll = new ScrollView(this);
        toolScroll.addView(list);
        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("\u5de5\u5177")
                .setView(toolScroll)
                .setNegativeButton("\u5173\u95ed", null)
                .create();
        for (int i = 0; i < items.length; i++) {
            final int which = i;
            LinearLayout row = Ui.horizontal(this);
            row.setClickable(true);
            row.setFocusable(true);
            row.setPadding(Ui.dp(this, 4), Ui.dp(this, 13), Ui.dp(this, 4), Ui.dp(this, 13));
            TextView label = Ui.text(this, items[i], 14.5f, getColor(R.color.text));
            label.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                    android.graphics.Typeface.NORMAL));
            row.addView(label, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(Ui.text(this, "\u203a", 19f, getColor(R.color.accent)));
            row.setOnClickListener(v -> {
                dialog.dismiss();
                onToolChosen(which);
            });
            list.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            if (i < items.length - 1) {
                View line = new View(this);
                line.setBackgroundColor(getColor(R.color.divider));
                list.addView(line, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dp(this, 1))));
            }
        }
        dialog.show();
    }

    private void onToolChosen(int which) {
        switch (which) {
            case 0:
                openWatermarkCamera();
                break;
            case 1:
                startActivity(new Intent(this, SiteImportActivity.class));
                break;
            case 2:
                startActivity(new Intent(this, SiteMapActivity.class));
                break;
            case 3:
                startActivity(new Intent(this, IndoorActivity.class));
                break;
            case 4:
                startActivity(new Intent(this, ArfcnActivity.class));
                break;
            case 5:
                showLocationPage();
                break;
            case 6:
                showDevicePage();
                break;
            case 7:
                togglePerSub();
                break;
            case 8:
                exportDiagnose();
                break;
            default:
                showAbout();
                break;
        }
    }

    /** Location used to be a tab; it is now a secondary page opened from More. */
    private void showLocationPage() {
        final LocationPage page = new LocationPage(this);
        dialogLocPage = page;
        page.refresh(geo);
        new AlertDialog.Builder(this)
                .setTitle("\u4f4d\u7f6e")
                .setView(page.view())
                .setPositiveButton("\u5173\u95ed", null)
                .setOnDismissListener(d -> {
                    if (dialogLocPage == page) {
                        dialogLocPage = null;
                    }
                })
                .show();
    }

    /** Device facts used to be a tab; keep the same live page under More. */
    private void showDevicePage() {
        final DevicePage page = new DevicePage(this);
        dialogDevPage = page;
        new AlertDialog.Builder(this)
                .setTitle("\u8bbe\u5907")
                .setView(page.view())
                .setPositiveButton("\u5173\u95ed", null)
                .setOnDismissListener(d -> {
                    if (dialogDevPage == page) {
                        dialogDevPage = null;
                    }
                    page.dispose();
                })
                .show();
    }

    /**
     * Experimental switch: ask each SIM for its own cell list. Tries the public
     * requestCellInfoUpdate() first, then the hidden getAllCellInfo(subId).
     */
    private void togglePerSub() {
        boolean on = !prefs.perSubQuery();
        prefs.perSubQuery(on);
        prefs.perSubDecided(true);
        prefs.perSubProbeVersion(PERSUB_PROBE_VERSION);
        toast(on ? "\u5df2\u5f00\u542f\u6309\u5361\u5c0f\u533a\u67e5\u8be2\uff0c\u4e0b\u4e00\u6b21\u5237\u65b0\u751f\u6548"
                : "\u5df2\u5173\u95ed\uff0c\u56de\u5230\u5171\u4eab\u5217\u8868\u63a8\u65ad");
        refresh(true);
    }

    private View buildTabs() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < TAB_NAMES.length; i++) {
            final int index = i;
            LinearLayout cell = new LinearLayout(this);
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setMinimumHeight(Ui.dp(this, 48));
            cell.setGravity(Gravity.CENTER_VERTICAL);
            cell.setFocusable(true);
            TextView t = Ui.text(this, TAB_NAMES[i], 12.5f, getColor(R.color.text_dim));
            t.setGravity(Gravity.CENTER);
            t.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                    android.graphics.Typeface.NORMAL));
            t.setLetterSpacing(0.06f);
            t.setPadding(0, Ui.dp(this, 7), 0, Ui.dp(this, 7));
            cell.addView(t, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            View underline = new View(this);
            underline.setBackgroundResource(R.drawable.bg_tab_indicator);
            underline.setVisibility(View.GONE);
            cell.addView(underline, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 4)));
            cell.setOnClickListener(v -> selectTab(index));
            bar.addView(cell, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            tabTexts.add(t);
            tabBars.add(underline);
        }
        return bar;
    }

    private View buildFooter() {
        LinearLayout bar = Ui.horizontal(this);
        bar.setBackgroundResource(R.drawable.bg_footer);
        bar.setPadding(Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 8), Ui.dp(this, 4));

        liveToggle = Ui.text(this, "", 12f, getColor(R.color.accent));
        liveToggle.setPadding(Ui.dp(this, 2), Ui.dp(this, 4), Ui.dp(this, 8), Ui.dp(this, 4));
        Ui.accessibleButton(liveToggle, this);
        liveToggle.setGravity(Gravity.CENTER_VERTICAL);
        liveToggle.setOnClickListener(v -> {
            live = !live;
            updateLiveToggle();
            if (live) {
                acquireSignalEngine();
                ui.removeCallbacks(tick);
                ui.post(tick);
            } else {
                wifiGate.pauseAutomatic();
                releaseSignalEngine();
                ui.removeCallbacks(tick);
            }
        });
        bar.addView(liveToggle);
        updateLiveToggle();

        status = Ui.text(this, "", 10.5f, getColor(R.color.text_faint));
        status.setSingleLine(true);
        status.setEllipsize(TextUtils.TruncateAt.END);
        bar.addView(status, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        bar.addView(Ui.chipGhost(this, "\u5bfc\u51fa", v -> exportCurrent()));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = Ui.dp(this, 6);
        bar.addView(Ui.chipGhost(this, "\u6e05\u7a7a", v -> confirmClear()), lp);
        return bar;
    }

    private void updateLiveToggle() {
        liveToggle.setText((live ? "\u25cf \u5b9e\u65f6\u5237\u65b0" : "\u25cb \u5df2\u6682\u505c"));
        liveToggle.setTextColor(getColor(live ? R.color.accent : R.color.text_faint));
    }

    private void selectTab(int index) {
        selectTab(index, true);
    }

    private void selectTab(int index, boolean animate) {
        if (index < 0 || index >= pages.size()) {
            return;
        }
        if (draggingPage) {
            abortPageDrag();
        }
        int from = tab;
        if (tabAnimator != null) {
            snapTabAnimation();
        }
        tab = index;
        updateTabIndicator(index);
        if (animate && from != index && content != null && content.getWidth() > 0) {
            animateTabSwitch(from, index);
        } else {
            showOnlyTab(index);
        }
        refresh(true);
    }

    private void updateTabIndicator(int index) {
        for (int i = 0; i < tabTexts.size(); i++) {
            ((View) tabTexts.get(i).getParent()).setSelected(i == index);
            tabTexts.get(i).setTextColor(getColor(i == index ? R.color.accent
                    : R.color.text_dim));
            tabBars.get(i).setVisibility(i == index ? View.VISIBLE : View.GONE);
        }
    }

    private void showOnlyTab(int index) {
        for (int i = 0; i < pages.size(); i++) {
            View page = pages.get(i);
            page.setTranslationX(0f);
            page.setVisibility(i == index ? View.VISIBLE : View.GONE);
        }
    }

    /** Finish an in-flight slide immediately; the destination tab is already committed. */
    private void snapTabAnimation() {
        if (tabAnimator != null) {
            ValueAnimator running = tabAnimator;
            tabAnimator = null;
            running.cancel();
        }
        showOnlyTab(tab);
    }

    /**
     * Horizontal page slide using the Android framework animator and its Material
     * fast-out/slow-in curve. Both pages are driven by one animator so their edges
     * meet exactly: no gap, no cross-fade flicker.
     */
    private void animateTabSwitch(int from, int to) {
        final View oldPage = pages.get(from);
        final View newPage = pages.get(to);
        final float offset = (to > from ? 1f : -1f) * content.getWidth();
        for (int i = 0; i < pages.size(); i++) {
            View page = pages.get(i);
            page.setTranslationX(0f);
            page.setVisibility(i == from || i == to ? View.VISIBLE : View.GONE);
        }
        newPage.setTranslationX(offset);
        final ValueAnimator slide = ValueAnimator.ofFloat(0f, 1f);
        slide.setDuration(240L);
        slide.setInterpolator(new PathInterpolator(0.4f, 0f, 0.2f, 1f));
        slide.addUpdateListener(a -> {
            float f = (Float) a.getAnimatedValue();
            float tx = -offset * f;
            oldPage.setTranslationX(tx);
            newPage.setTranslationX(tx + offset);
        });
        slide.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (tabAnimator != slide) {
                    return;
                }
                tabAnimator = null;
                oldPage.setTranslationX(0f);
                oldPage.setVisibility(View.GONE);
                newPage.setTranslationX(0f);
                newPage.setVisibility(View.VISIBLE);
            }
        });
        tabAnimator = slide;
        slide.start();
    }

    /**
     * Interactive horizontal page drag.  The current page follows the finger and the
     * adjacent page is revealed from the edge, while the header/tab strip stays fixed.
     * Vertical movement is still handed to the ScrollView inside each page.
     */
    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            recycleVelocityTracker();
            if (tabAnimator != null) {
                snapTabAnimation();
            }
            swipeStartX = ev.getX();
            swipeStartY = ev.getY();
            swipeInContent = content != null && ev.getY() >= content.getTop()
                    && ev.getY() <= content.getBottom();
            if (swipeInContent) {
                velocityTracker = VelocityTracker.obtain();
                velocityTracker.addMovement(ev);
            }
        } else if (action == MotionEvent.ACTION_MOVE) {
            if (swipeInContent && velocityTracker != null) {
                velocityTracker.addMovement(ev);
            }
            if (swipeInContent && !draggingPage) {
                float dx = ev.getX() - swipeStartX;
                float dy = ev.getY() - swipeStartY;
                if (Math.abs(dx) > touchSlop && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                    startPageDrag(ev);
                    return true;
                }
            }
            if (draggingPage) {
                updatePageDrag(ev.getX() - swipeStartX);
                return true;
            }
        } else if (action == MotionEvent.ACTION_UP) {
            if (draggingPage) {
                finishPageDrag(ev);
                return true;
            }
            boolean cancel = false;
            if (swipeInContent) {
                float dx = ev.getX() - swipeStartX;
                float dy = ev.getY() - swipeStartY;
                // A very short injected/quick gesture may have no usable MOVE event.
                // Keep the old release-only threshold as a fallback for that case.
                float min = Math.max(Ui.dp(this, 64), Math.abs(dy) * 1.5f);
                if (Math.abs(dx) >= min) {
                    cancel = true;
                    int next = dx < 0 ? tab + 1 : tab - 1;
                    cancelChildTouch(ev);
                    if (next >= 0 && next < pages.size()) {
                        selectTab(next);
                    }
                }
            }
            swipeInContent = false;
            recycleVelocityTracker();
            if (cancel) {
                return true;
            }
            return super.dispatchTouchEvent(ev);
        } else if (action == MotionEvent.ACTION_CANCEL) {
            if (draggingPage) {
                settlePageDrag(false);
                return true;
            }
            swipeInContent = false;
            recycleVelocityTracker();
        }
        return super.dispatchTouchEvent(ev);
    }

    private void cancelChildTouch(MotionEvent ev) {
        MotionEvent cancel = MotionEvent.obtain(ev);
        cancel.setAction(MotionEvent.ACTION_CANCEL);
        super.dispatchTouchEvent(cancel);
        cancel.recycle();
    }

    private void startPageDrag(MotionEvent ev) {
        draggingPage = true;
        dragTarget = -1;
        dragDx = 0f;
        // Stop the ScrollView/KvView from treating the horizontal move as a tap,
        // a long press or a text selection.
        cancelChildTouch(ev);
        updatePageDrag(ev.getX() - swipeStartX);
    }

    /** Position the current page and, when valid, the adjacent page at the finger offset. */
    private void updatePageDrag(float dx) {
        int width = content.getWidth();
        if (width <= 0) {
            return;
        }
        float clamped = Math.max(-width, Math.min(width, dx));
        int target = PageSwipePolicy.targetFor(tab, pages.size(), clamped);
        dragTarget = target;
        if (target >= 0) {
            dragDx = clamped;
        } else {
            // No adjacent page: allow a small rubber-band tip, then spring back.
            dragDx = clamped * 0.28f;
        }
        for (int i = 0; i < pages.size(); i++) {
            View page = pages.get(i);
            if (i == tab) {
                page.setVisibility(View.VISIBLE);
                page.setTranslationX(dragDx);
            } else if (i == target) {
                page.setVisibility(View.VISIBLE);
                page.setTranslationX(dragDx + (target > tab ? width : -width));
            } else {
                page.setVisibility(View.GONE);
                page.setTranslationX(0f);
            }
        }
    }

    private void finishPageDrag(MotionEvent ev) {
        float velocity = 0f;
        if (velocityTracker != null) {
            velocityTracker.addMovement(ev);
            velocityTracker.computeCurrentVelocity(1000);
            velocity = velocityTracker.getXVelocity();
        }
        boolean commit = PageSwipePolicy.shouldCommit(dragTarget, dragDx,
                content.getWidth(), velocity, Ui.dp(this, 400));
        settlePageDrag(commit);
    }

    /**
     * Finish a drag from its current offset.  A committed page is moved off-screen
     * while its neighbour lands at x=0; an uncommitted one springs back.
     */
    private void settlePageDrag(boolean commit) {
        draggingPage = false;
        swipeInContent = false;
        recycleVelocityTracker();
        final int from = tab;
        final int target = dragTarget;
        dragTarget = -1;
        dragDx = 0f;
        final float width = content.getWidth();
        if (target < 0) {
            final View page = pages.get(from);
            final float start = page.getTranslationX();
            if (Math.abs(start) < 0.5f) {
                showOnlyTab(from);
                return;
            }
            ValueAnimator back = ValueAnimator.ofFloat(0f, 1f);
            back.setDuration(160L);
            back.setInterpolator(new PathInterpolator(0.4f, 0f, 0.2f, 1f));
            back.addUpdateListener(a -> page.setTranslationX(
                    start * (1f - (Float) a.getAnimatedValue())));
            back.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator animation) {
                    if (tabAnimator != back) {
                        return;
                    }
                    tabAnimator = null;
                    showOnlyTab(from);
                }
            });
            tabAnimator = back;
            back.start();
            return;
        }
        final View oldPage = pages.get(from);
        final View targetPage = pages.get(target);
        final float oldFrom = oldPage.getTranslationX();
        final float targetFrom = targetPage.getTranslationX();
        final boolean forward = target > from;
        final float oldTo = commit ? (forward ? -width : width) : 0f;
        final float targetTo = commit ? 0f : (forward ? width : -width);
        if (commit) {
            tab = target;
            updateTabIndicator(target);
            refresh(true);
        }
        ValueAnimator slide = ValueAnimator.ofFloat(0f, 1f);
        slide.setDuration(commit ? 220L : 180L);
        slide.setInterpolator(new PathInterpolator(0.4f, 0f, 0.2f, 1f));
        slide.addUpdateListener(a -> {
            float f = (Float) a.getAnimatedValue();
            oldPage.setTranslationX(oldFrom + (oldTo - oldFrom) * f);
            targetPage.setTranslationX(targetFrom + (targetTo - targetFrom) * f);
        });
        slide.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (tabAnimator != slide) {
                    return;
                }
                tabAnimator = null;
                showOnlyTab(tab);
            }
        });
        tabAnimator = slide;
        slide.start();
    }

    private void abortPageDrag() {
        draggingPage = false;
        dragTarget = -1;
        dragDx = 0f;
        swipeInContent = false;
        recycleVelocityTracker();
        showOnlyTab(tab);
    }

    private void recycleVelocityTracker() {
        if (velocityTracker != null) {
            velocityTracker.recycle();
            velocityTracker = null;
        }
    }

    // ------------------------------------------------------------- refresh

    private void refresh() {
        refresh(false);
    }

    private void refresh(boolean force) {
        if (!live && !force) {
            return;
        }
        if (engine != null) {
            long now = android.os.SystemClock.elapsedRealtime();
            // The engine pushes at most every 500 ms; the 1 s tick also pulls the same
            // snapshot.  Keep a small guard so the two paths do not repaint back-to-back,
            // but stay below the poll period so every poll can reach the screen.
            // A manual/forced refresh is always allowed through.
            if (force || now - lastSignalUiAt >= UI_MIN_INTERVAL_MS) {
                lastSignalUiAt = now;
                applyRead(engine.snapshotSlots(), false);
            }
        }
        if (tab == 2 && (live || wifi == null)) {
            requestWifiRefresh(false);
        }
        if (dialogLocPage != null) {
            dialogLocPage.refresh(geo);
        }
        if (dialogDevPage != null) {
            dialogDevPage.rebuild();
        }
        updateStatus();
    }

    private void requestManualWifiScan() {
        if (!active || wifiManualRequestedUs != 0) return;
        wifiManualRequestedUs = SystemClock.elapsedRealtimeNanos() / 1000;
        wifiScanRequestPending = true;
        wifiPage.setScanStatus("正在向系统请求扫描…");
        requestWifiRefresh(true, true);
    }

    /** Periodic refresh reads cache only; only an explicit button press requests a scan. */
    private void requestWifiRefresh(boolean manual) {
        requestWifiRefresh(manual, false);
    }

    private void requestWifiRefresh(boolean manual, boolean requestScan) {
        if (!active || isFinishing() || isDestroyed() || (!manual && wifiManualRequestedUs != 0)) {
            return;
        }
        if (wifiLoading) {
            if (manual) scheduleWifiManualPoll(500);
            return;
        }
        wifiLoading = true;
        final WifiRefreshGate.Read token = wifiGate.begin(manual);
        final long requestedUs = wifiManualRequestedUs;
        final boolean shouldRequestScan = requestScan || wifiScanRequestPending;
        wifiScanRequestPending = false;
        wifiIo.execute(() -> {
            WifiReader.Snap got = null;
            WifiReader.ScanRequest scanResult = null;
            try {
                if (shouldRequestScan) scanResult = WifiReader.triggerScan(getApplicationContext());
                got = WifiReader.read(getApplicationContext());
            } catch (Throwable t) {
                android.util.Log.w("SignalScope", "wifi read failed", t);
            }
            final WifiReader.Snap snap = got;
            final WifiReader.ScanRequest requestResult = scanResult;
            ui.post(() -> {
                wifiLoading = false;
                if (!active || isFinishing() || isDestroyed() || !wifiGate.accepts(token)) {
                    return;
                }
                if (snap != null) {
                    wifi = snap;
                    wifiPage.update(snap);
                    updateStatus();
                }
                if (shouldRequestScan && requestedUs == wifiManualRequestedUs
                        && requestResult != WifiReader.ScanRequest.ACCEPTED) {
                    wifiManualRequestedUs = 0;
                    wifiPage.setScanStatus(requestResult == WifiReader.ScanRequest.NOT_ACCEPTED
                            ? "系统未接受扫描（可能限流），仅显示已有结果"
                            : "暂无法请求扫描，请检查 Wi-Fi、定位及权限");
                    return;
                }
                if (manual && wifiManualRequestedUs != 0) {
                    if (snap != null && WifiRefreshGate.hasNewScan(wifiManualRequestedUs, snap.newestScanUs)) {
                        wifiManualRequestedUs = 0;
                        wifiPage.setScanStatus("已收到新热点观测");
                    } else if (SystemClock.elapsedRealtime() - wifiManualRequestedUs / 1000
                            >= WIFI_SCAN_TIMEOUT_MS) {
                        wifiManualRequestedUs = 0;
                        wifiPage.setScanStatus("未收到新热点观测，仅显示已有结果");
                    } else {
                        scheduleWifiManualPoll(1000);
                    }
                }
            });
        });
    }

    private void scheduleWifiManualPoll(long delayMs) {
        ui.removeCallbacks(wifiManualPoll);
        ui.postDelayed(wifiManualPoll, delayMs);
    }

    /** Per-slot change detector: the two pages must never compare against each other. */
    private final String[] lastSlotSig = {"", ""};

    /** True when the visible numbers changed; avoids a full page redraw every second. */
    private boolean sigChanged(int slotIndex, CellReader.Slot s) {
        String sig;
        if (s == null) {
            sig = "null";
        } else {
            StringBuilder b = new StringBuilder(256);
            b.append(s.present).append('|').append(s.subId).append('|')
                    .append(s.noService).append('|')
                    .append(s.hasCell).append('|').append(s.signalOnly).append('|')
                    .append(s.inferred).append('|').append(s.sharedCell).append('|')
                    .append(s.plmnMismatch).append('|').append(s.tech).append('|')
                    .append(s.pci).append('|').append(s.arfcn).append('|').append(s.cellId)
                    .append('|').append(s.rsrp).append('|').append(s.rsrq).append('|')
                    .append(SignalPage.sinrText(s)).append('|')
                    .append(s.rssi).append('|').append(s.level)
                    .append('|').append(s.ta).append('|').append(s.netType).append('|')
                    .append(s.operator).append('|').append(s.bandwidthKhz).append('|')
                    .append(s.stale).append('|').append(s.signalSource).append('|')
                    .append(s.networkMode).append('|').append(s.simState).append('|')
                    .append(s.roaming).append('|').append(s.mcc).append('|').append(s.mnc)
                    .append('|').append(s.simMcc).append('|').append(s.simMnc).append('|')
                    .append(s.simOperator).append('|').append(s.defaultData).append('|')
                    .append(s.band).append('|').append(s.dlFreq).append('|').append(s.tac)
                    .append('|').append(s.tdd).append('|').append(s.duplexKnown).append('|')
                    .append(s.rawRsrp).append('|').append(s.rawRsrq).append('|')
                    .append(s.rawSinr).append('|').append(s.rawRssi).append('|')
                    .append(s.rawLteRsrp).append('|').append(s.rawLteRsrq).append('|')
                    .append(s.rawLteSinr).append('|').append(s.rawLteRssi).append('|')
                    .append(s.rawNrRsrp).append('|').append(s.rawNrRsrq).append('|')
                    .append(s.rawNrSinr);
            for (CellReader.Neighbor n : s.neighbors) {
                b.append(';').append(n.tech).append(',').append(n.band).append(',')
                        .append(n.pci).append(',').append(n.arfcn).append(',')
                        .append(n.cellId).append(',').append(n.rsrp).append(',')
                        .append(n.rsrq).append(',').append(n.sinr);
            }
            sig = b.toString();
        }
        int i = slotIndex == 1 ? 1 : 0;
        if (sig.equals(lastSlotSig[i])) {
            return false;
        }
        lastSlotSig[i] = sig;
        return true;
    }

    /** 现网小区名称 comes only from imported CSV layers; no match shows "-". */
    private void applyGongcan(CellReader.Slot s, SignalPage page) {
        if (page == null) {
            return;
        }
        String name = null;
        if (s != null && s.hasCell) {
            SiteMatch m = lookupSite(s);
            if (m.ok && m.name != null && m.name.length() > 0) {
                name = m.name;
            }
        }
        page.setGongcanName(name);
    }

    private SiteMatch lookupSite(CellReader.Slot s) {
        String key = s.tech + "|" + s.pci + "|" + s.arfcn + "|" + s.cellId;
        SiteMatch m = siteCache.get(key);
        if (m == null) {
            m = new SiteMatch();
            try {
                Site site = siteDb.match(s.tech, s.pci, s.arfcn, s.cellId);
                if (site != null) {
                    m.ok = true;
                    m.name = site.shortName();
                    m.detail = site.detail();
                    m.lat = site.lat;
                    m.lon = site.lon;
                    m.hasPos = site.hasPosition();
                }
            } catch (Exception ignored) {
            }
            if (siteCache.size() > 100) {
                siteCache.clear();
            }
            siteCache.put(key, m);
        }
        return m;
    }

    /**
     * Pure decision table for P1-05 (host-tested without Android).
     *
     * <p>A read is either a list of real {@link CellReader.Slot}s (including
     * {@code present=false}, which genuinely means "no SIM"), or nothing at all.
     * An empty read means the workers were just restarted or the read failed
     * transiently; it must never be interpreted as "no SIM card".
     */
    static final class SnapshotMerge {
        private SnapshotMerge() {
        }

        /** @return per-slot incoming values, or null when the whole read must be ignored. */
        static CellReader.Slot[] incoming(List<CellReader.Slot> read) {
            if (read == null || read.isEmpty()) {
                return null;
            }
            CellReader.Slot[] in = new CellReader.Slot[2];
            boolean any = false;
            for (CellReader.Slot s : read) {
                if (s == null) {
                    continue;
                }
                int idx = s.slotIndex;
                if (idx >= 0 && idx < 2 && in[idx] == null) {
                    in[idx] = s;
                    any = true;
                }
            }
            return any ? in : null;
        }

        /**
         * Real Slots replace the current value. An index missing from a non-empty
         * read is not evidence of "no SIM": keep the previous snapshot (and with it
         * the page, chart, previous serving cell and neighbours).
         */
        static void merge(CellReader.Slot[] current, CellReader.Slot[] incoming) {
            if (current == null || incoming == null) {
                return;
            }
            for (int i = 0; i < current.length && i < incoming.length; i++) {
                if (incoming[i] != null) {
                    current[i] = incoming[i];
                }
            }
        }
    }

    /** Applies a cell snapshot produced on the worker thread. */
    private void applyRead(List<CellReader.Slot> read, boolean freshDelivery) {
        CellReader.Slot[] incoming = SnapshotMerge.incoming(read);
        if (incoming == null) {
            // Cold start / onResume / live resume / tab switch can all see an empty
            // snapshot before the first worker poll lands. Keep the last values and
            // charts; only paint the initial "waiting" hint on a never-filled page.
            if (tab <= 1) {
                SignalPage page = tab == 0 ? slot0Page : slot1Page;
                page.showWaiting();
            }
            updateStatus();
            return;
        }
        SnapshotMerge.merge(slots, incoming);
        if (tab <= 1) {
            // Never fall back to the other SIM: an empty slot stays empty so the page
            // can say "no SIM" instead of showing slot 1's data twice.
            markSharedSlots();
            CellReader.Slot own = slots[tab];
            SignalPage page = tab == 0 ? slot0Page : slot1Page;
            if (own == null) {
                page.showWaiting();
            } else {
                if (own.present) {
                    // One line per refresh: proves which SIM's data the visible page is fed.
                    android.util.Log.d("SignalScope", "show tab=" + tab + " sub=" + own.subId
                            + " slot=" + own.slotIndex + " tech=" + own.tech
                            + " op=" + own.operator + " ci=" + own.cellId);
                }
                if (sigChanged(tab, own)) {
                    page.update(own);
                    android.util.Log.d("SignalScope", "paint tab=" + tab
                            + " tech=" + own.tech
                            + " pci=" + own.pci
                            + " ci=" + own.cellId
                            + " op=" + own.operator);
                }
                page.updateChart(own);
                // Location and imported-site distance must refresh even when the cell
                // identity/signal signature did not change (e.g. the user is moving).
                applySite(own, page);
                applyGongcan(own, page);
            }
        }
        updateStatus();
    }

    static final class SiteMatch {
        boolean ok;
        String name = "";
        String detail = "";
        double lat;
        double lon;
        boolean hasPos;
    }

    /** Looks up the serving cell in the imported 工参 and shows it on the page. */
    private void applySite(CellReader.Slot s, SignalPage page) {
        if (page == null) {
            return;
        }
        if (s == null || !s.hasCell) {
            page.setSite(null, null);
            return;
        }
        SiteMatch m = lookupSite(s);
        if (!m.ok) {
            page.setSite(null, null);
            return;
        }
        String detail = m.detail;
        if (m.hasPos && geo != null && geo.hasFix()) {
            double d = Site.distanceMeters(geo.last.getLatitude(), geo.last.getLongitude(),
                    m.lat, m.lon);
            detail = detail + "  \u00b7 " + Site.distanceText(d) + "  \u00b7 "
                    + Site.bearingDegrees(geo.last.getLatitude(), geo.last.getLongitude(),
                    m.lat, m.lon) + "\u00b0";
        }
        page.setSite(m.name, detail);
    }

    /**
     * One-time probe: if the ROM supports per-SIM cell queries, switch to them
     * automatically. Without this the app has to guess which cell belongs to which SIM
     * from a shared list, which can put the other SIM's cell on the visible page.
     */
    private void probePerSubOnce() {
        if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE)
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        if (prefs.perSubDecided()
                && prefs.perSubProbeVersion() >= PERSUB_PROBE_VERSION) {
            return;
        }
        if (perSubProbing) {
            return;
        }
        if (Build.VERSION.SDK_INT < 29) {
            prefs.perSubDecided(true);
            prefs.perSubProbeVersion(PERSUB_PROBE_VERSION);
            return;
        }
        perSubProbing = true;
        final android.content.Context app = getApplicationContext();
        probeIo.execute(() -> {
            java.util.List<CellReader.Slot> probe;
            try {
                probe = CellReader.read(app, true);
            } catch (Throwable t) {
                probe = new java.util.ArrayList<>();
            }
            final boolean ok = CellReader.perSubWorked && probe.size() >= 1;
            prefs.perSubDecided(true);
            prefs.perSubProbeVersion(PERSUB_PROBE_VERSION);
            if (ok) {
                prefs.perSubQuery(true);
            }
            android.util.Log.i("SignalScope.UI", "\u6309\u5361\u5c0f\u533a\u67e5\u8be2\u81ea\u52a8\u63a2\u6d4b ok=" + ok
                    + " size=" + probe.size() + " perSub=" + prefs.perSubQuery()
                    + " status=" + CellReader.perSubStatus);
            ui.post(() -> {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                perSubProbing = false;
                if (ok) {
                    toast("\u5df2\u81ea\u52a8\u542f\u7528\u6309\u5361\u5c0f\u533a\u67e5\u8be2");
                    refresh(true);
                }
            });
        });
    }

    private void updateStatus() {
        String time = new SimpleDateFormat(tab == 2 ? "HH:mm" : "HH:mm:ss", Locale.US).format(new Date());
        CellReader.Slot s = tab <= 1 ? slots[tab] : null;
        StringBuilder sb = new StringBuilder(time);
        if (rec.recording()) {
            sb.append("  \u25cf REC ").append(rec.size());
        }
        if (rec.limitReached()) {
            sb.append("（已满 / 停止采样）");
        }
        if (rec.hasPersistError()) {
            sb.append("  \u26a0 \u8f68\u8ff9\u5199\u5165\u5931\u8d25");
        }
        if (tab == 2) {
            sb.append(wifi == null ? "  等待 Wi-Fi 状态"
                    : wifi.enabled ? "  Wi-Fi · " + wifi.aps.size() + " 个热点"
                    : wifi.scanAccess == WifiReader.ScanAccess.WIFI_OFF ? "  Wi-Fi 已关闭"
                    : "  无法读取 Wi-Fi 状态");
        } else if (s == null) {
            // No Slot has arrived yet (cold start / workers restarting). Do not claim
            // "no SIM": that state is only shown for a real Slot with present=false.
            sb.append("  \u7b49\u5f85\u6570\u636e");
        } else if (!s.present) {
            sb.append("  \u5361\u69fd").append(tab + 1).append(" \u65e0 SIM \u5361");
        } else if (s != null && s.hasCell) {
            sb.append("  ").append(s.tech);
            if (s.networkMode != null && s.networkMode.length() > 0
                    && !s.networkMode.equals(s.tech)) {
                sb.append(" ").append(s.networkMode);
            }
            if (s.rsrp != CellReader.NA) {
                sb.append(" ").append(CellReader.signalLabel(s.tech))
                        .append(" ").append(s.rsrp).append(" dBm");
            }
        } else {
            sb.append("  \u65e0\u5c0f\u533a\u6570\u636e");
        }
        if (tab <= 1 && prefs.perSubQuery()) {
            String st = CellReader.perSubStatus;
            if (st != null && st.length() > 0) {
                sb.append("  [").append(st.length() > 16 ? st.substring(0, 16) + "\u2026" : st)
                        .append("]");
            }
        }
        if (!sb.toString().contentEquals(status.getText())) status.setText(sb.toString());
    }

    @Override
    public void onMetric(String metric) {
        prefs.metric(metric);
        slot0Page.setMetric(metric);
        slot1Page.setMetric(metric);
    }

    // ----------------------------------------------------------- actions

    private void exportCurrent() {
        if (tab == 2) {
            wifiPage.export();
            return;
        }
        if (rec.size() > 0) {
            if (exporting) {
                toast("正在导出，请稍候");
                return;
            }
            exporting = true;
            final int count = rec.size();
            new Thread(() -> {
                try {
                    File f = Csv.write(getApplicationContext(), "track", rec.toCsv());
                    ui.post(() -> {
                        exporting = false;
                        if (isFinishing() || isDestroyed()) return;
                        showExportDialog("已导出 " + count + " 个点", f);
                    });
                } catch (Exception e) {
                    ui.post(() -> {
                        exporting = false;
                        if (!isFinishing() && !isDestroyed()) {
                            Toast.makeText(MainActivity.this,
                                    "导出失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
                        }
                    });
                }
            }, "track-export").start();
            return;
        }
        try {
            File f = Csv.write(this, "state", stateCsv(tab));
            showExportDialog("已导出", f);
        } catch (Exception e) {
            Toast.makeText(this, "导出失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void showExportDialog(String title, File f) {
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(f.getAbsolutePath())
                .setPositiveButton("分享", (d, w) -> Csv.share(this, f))
                .setNegativeButton("关闭", null)
                .show();
    }

    private String stateCsv(int tabIndex) {
        StringBuilder sb = new StringBuilder();
        sb.append(Csv.line("\u5b57\u6bb5", "\u503c"));
        CellReader.Slot s = slots[tabIndex <= 1 ? tabIndex : 0];
        if (s != null) {
            sb.append(Csv.line("\u7f51\u7edc\u7c7b\u578b", s.netType));
            sb.append(Csv.line("\u8fd0\u8425\u5546", s.operator));
            sb.append(Csv.line("MCC/MNC", s.mcc + "/" + s.mnc));
            sb.append(Csv.line("\u5236\u5f0f", s.tech));
            sb.append(Csv.line("\u9891\u6bb5", s.band));
            sb.append(Csv.line("\u9891\u70b9", String.valueOf(s.arfcn)));
            sb.append(Csv.line("\u9891\u7387", String.format(Locale.US, "%.3f", s.dlFreq)));
            sb.append(Csv.line("\u5e26\u5bbd", String.valueOf(s.bandwidthKhz)));
            sb.append(Csv.line("PCI", String.valueOf(s.pci)));
            sb.append(Csv.line("\u5c0f\u533a ID", String.valueOf(s.cellId)));
            sb.append(Csv.line("TAC", String.valueOf(s.tac)));
            sb.append(Csv.line("RSRP", String.valueOf(s.rsrp)));
            sb.append(Csv.line("RSRQ", String.valueOf(s.rsrq)));
            sb.append(Csv.line("SINR", String.valueOf(s.sinr)));
        }
        sb.append(Csv.line("\u7eac\u5ea6", geo == null ? "" : geo.lat()));
        sb.append(Csv.line("\u7ecf\u5ea6", geo == null ? "" : geo.lon()));
        sb.append(Csv.line("\u65f6\u95f4", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                Locale.US).format(new Date())));
        return sb.toString();
    }

    private void confirmClear() {
        new AlertDialog.Builder(this)
                .setTitle("\u6e05\u7a7a\u8f68\u8ff9\uff1f")
                .setMessage("\u5df2\u8bb0\u5f55 " + rec.size() + " \u4e2a\u70b9\uff0c\u6e05\u7a7a\u540e\u4e0d\u53ef\u6062\u590d\u3002")
                .setPositiveButton("\u6e05\u7a7a", (d, w) -> {
                    rec.clear();
                    toast("\u5df2\u6e05\u7a7a");
                    refresh();
                })
                .setNegativeButton("\u53d6\u6d88", null)
                .show();
    }

    /**
     * Some ROMs return the default data SIM's cells for every TelephonyManager, so both
     * slots show the same PCI/ARFCN/CI. Flag it instead of silently duplicating.
     */
    private void markSharedSlots() {
        CellReader.Slot a = slots[0];
        CellReader.Slot b = slots[1];
        if (a != null) a.sharedCell = false;
        if (b != null) b.sharedCell = false;
        if (a == null || b == null || !a.hasCell || !b.hasCell) {
            return;
        }
        boolean same = a.pci == b.pci && a.arfcn == b.arfcn && a.cellId == b.cellId;
        a.sharedCell = same;
        b.sharedCell = same;
    }

    private void exportDiagnose() {
        final android.content.Context app = getApplicationContext();
        final boolean perSub = prefs.perSubQuery();
        final String snapshot = "\n---- ui ----\nskippedSignalUpdates=" + skippedUpdates.get() + "\n"
                + (engine == null ? "" : engine.diagnostics());
        // The existing diagnostic export does synchronous Telephony reads; keep all of
        // that work off the UI thread just like the regular collection path.
        probeIo.execute(() -> {
            try {
                final String diag = CellReader.diagnose(app, perSub) + snapshot;
                final File f = Csv.write(app, "diag", diag);
                ui.post(() -> {
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    new AlertDialog.Builder(MainActivity.this)
                            .setTitle("\u8bca\u65ad\u4fe1\u606f")
                            .setMessage(f.getAbsolutePath())
                            .setPositiveButton("\u5206\u4eab", (d, w) -> Csv.share(MainActivity.this, f))
                            .setNegativeButton("\u5173\u95ed", null)
                            .show();
                });
            } catch (Exception e) {
                final String message = e.getMessage();
                ui.post(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        toast("\u5bfc\u51fa\u5931\u8d25\uff1a" + message);
                    }
                });
            }
        });
    }

    private void showAbout() {
        ScrollView sv = new ScrollView(this);
        TextView t = Ui.text(this, getString(R.string.about_text)
                        + "\n\n\u53cd\u9988\u90ae\u7bb1\uff1a2924064647@qq.com", 13f,
                getColor(R.color.text));
        t.setLineSpacing(Ui.dp(this, 4), 1f);
        int p = Ui.dp(this, 20);
        t.setPadding(p, p, p, p);
        sv.addView(t);
        new AlertDialog.Builder(this)
                .setTitle("\u5173\u4e8e\u4fe1\u53f7\u54e8\u5175")
                .setView(sv)
                .setPositiveButton("\u77e5\u9053\u4e86", null)
                .show();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    // -------------------------------------------------------- permissions

    private void requestNeededPermissions() {
        List<String> need = new ArrayList<>();
        addIfMissing(need, Manifest.permission.READ_PHONE_STATE);
        addIfMissing(need, Manifest.permission.ACCESS_FINE_LOCATION);
        addIfMissing(need, Manifest.permission.ACCESS_COARSE_LOCATION);
        if (!need.isEmpty()) {
            requestPermissions(need.toArray(new String[0]), REQ_PERM);
            return;
        }
    }

    private void addIfMissing(List<String> out, String p) {
        if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
            out.add(p);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERM) {
            boolean phone = checkSelfPermission(Manifest.permission.READ_PHONE_STATE)
                    == PackageManager.PERMISSION_GRANTED;
            boolean loc = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED;
            if (!phone || !loc) {
                toast("\u672a\u6388\u6743\uff1a\u5c0f\u533a\u4e0e WiFi \u4fe1\u606f\u5c06\u4e0d\u53ef\u7528");
            }
            onPermissionStateChanged();
        }
    }

    private void startGeo() {
        if (geo == null) {
            return;
        }
        geo.start(this, g -> {
            if (dialogLocPage != null) {
                dialogLocPage.refresh(g);
            }
        });
    }

    private void onPermissionStateChanged() {
        if (geo != null) {
            geo.stop();
            startGeo();
        }
        if (live) {
            acquireSignalEngine();
        }
        probePerSubOnce();
        refresh();
    }

    @Override
    public void onBackPressed() {
        long now = System.currentTimeMillis();
        if (now - lastBackPress < 2000) {
            super.onBackPressed();
        } else {
            lastBackPress = now;
            toast("\u518d\u6309\u4e00\u6b21\u9000\u51fa");
        }
    }
}
