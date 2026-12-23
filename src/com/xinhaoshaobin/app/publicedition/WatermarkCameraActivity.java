package com.xinhaoshaobin.app.publicedition;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.location.Location;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.TextureView;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 网优水印相机 (v1.25).
 *
 * <p>A self-contained Camera2 page that samples the same process-wide
 * {@link SignalEngine}, {@link Geo} and {@link SiteDb} as the rest of SignalScope,
 * renders a live watermark over the viewfinder and burns the same layout into the
 * full-resolution JPEG before inserting it into DCIM/信号哨兵.
 *
 * <p>The project intentionally has no Gradle/AndroidX: using CameraX would drag in
 * androidx.core, lifecycle, camera-view and a resource merge that the offline
 * aapt2+javac+d8 pipeline cannot consume. Camera2 is the platform API underneath
 * CameraX and gives us preview, focus/metering, crop-region zoom, flash and JPEG
 * capture without adding a single dependency (and keeps the API 24 guarantee).
 */
public class WatermarkCameraActivity extends Activity implements Camera2Engine.Callback {

    private static final int REQ_PERMISSIONS = 4101;
    private static final int REQ_STORAGE = 4102;
    private static final long TICK_MS = 500L;
    private static final long COMPASS_UI_GAP_MS = 120L;
    private static final String UI_PREFS = "signalscope_camera_ui";
    private static final String UI_LAST_URI = "last_uri";
    private static final String UI_LAST_PATH = "last_path";
    private static final String UI_LAST_NAME = "last_name";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final WatermarkData previewData = new WatermarkData();

    private WatermarkPrefs wmPrefs;
    private SignalEngine engine;
    private SiteDb siteDb;
    private Geo geo;
    private CompassSensor compass;
    private Camera2Engine camera;
    private ExecutorService worker;

    // views
    private FrameLayout root;
    private TextureView preview;
    private WatermarkOverlayView overlay;
    private View focusRing;
    private LinearLayout topArea;
    private LinearLayout bottomArea;
    private TextView infoChip;
    private TextView flashChip;
    private TextView zoom1x;
    private TextView zoom2x;
    private TextView shutter;
    private TextView busyView;
    private FrameLayout galleryBox;
    private ImageView thumbImage;
    private TextView thumbPlaceholder;
    private FrameLayout permissionPanel;

    // lifecycle / permissions
    private boolean resumed;
    private boolean askedPermissions;
    private boolean cameraDeniedOnce;
    private boolean pendingCaptureAfterStorage;
    private boolean destroyed;

    // camera state
    private boolean cameraReady;
    private float zoomAtScaleStart = 1f;
    private float downX;
    private float downY;
    private boolean movedDuringTouch;
    private boolean scaledDuringTouch;
    private final Runnable hideFocus = new Runnable() {
        @Override
        public void run() {
            focusRing.animate().cancel();
            focusRing.animate().alpha(0f).setDuration(220L)
                    .withEndAction(() -> focusRing.setVisibility(View.GONE)).start();
        }
    };
    private ScaleGestureDetector scaleDetector;
    private int touchSlop;

    // watermark data
    private Site previewSite;
    private String previewSiteKey = "";
    private long previewSiteSeq;
    private long lastCompassUiAt;
    private WatermarkData pendingData;
    private long pendingCaptureAt;
    private boolean busy;

    // engine / data sources
    private boolean engineListening;
    private int requestedSlot = -1;
    private final SignalEngine.Listener engineListener = new SignalEngine.Listener() {
        @Override
        public void onSignalUpdate() {
            if (resumed && !isFinishing()) {
                refreshPreview();
            }
        }
    };
    private final Geo.Listener geoListener = new Geo.Listener() {
        @Override
        public void onGeoChanged(Geo g) {
            if (resumed) {
                refreshPreview();
            }
        }
    };
    private CompassSensor.Listener compassListener;

    // last photo
    private Uri lastPhotoUri;
    private String lastPhotoPath = "";
    private String lastPhotoName = "";

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!resumed) {
                return;
            }
            refreshPreview();
            ui.postDelayed(this, TICK_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        wmPrefs = WatermarkPrefs.load(this);
        if (getIntent() != null) {
            requestedSlot = getIntent().getIntExtra("slot", -1);
        }
        uiPrefsLoad();
        siteDb = new SiteDb(this);
        engine = SignalEngine.get(this);
        geo = new Geo();
        compass = new CompassSensor(this);
        worker = Executors.newFixedThreadPool(2);
        touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        buildUi();
        loadLastThumbnail();
    }

    // ------------------------------------------------------------- lifecycle

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        ensureStartPermissions();
        if (resumed) {
            acquireSignalEngine();
            ui.removeCallbacks(tick);
            ui.post(tick);
            refreshPreview();
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        ui.removeCallbacks(tick);
        ui.removeCallbacks(hideFocus);
        if (focusRing != null) {
            focusRing.animate().cancel();
            focusRing.setVisibility(View.GONE);
        }
        if (compass != null) {
            compass.stop();
        }
        if (geo != null) {
            geo.stop();
        }
        releaseSignalEngine();
        if (camera != null) {
            camera.stop();
        }
        cameraReady = false;
        pendingData = null;
        pendingCaptureAt = 0L;
        pendingCaptureAfterStorage = false;
        setBusy(false, "");
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        ui.removeCallbacksAndMessages(null);
        if (compass != null) {
            compass.stop();
        }
        if (geo != null) {
            geo.stop();
        }
        releaseSignalEngine();
        if (camera != null) {
            camera.stop();
        }
        if (worker != null) {
            worker.shutdownNow();
        }
        if (siteDb != null) {
            try {
                siteDb.close();
            } catch (Throwable ignored) {
            }
        }
        super.onDestroy();
    }

    // ------------------------------------------------------------- UI build

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF02060D);

        preview = new TextureView(this);
        preview.setContentDescription("相机预览");
        root.addView(preview, match());

        overlay = new WatermarkOverlayView(this);
        overlay.setPrefs(wmPrefs);
        overlay.setData(previewData);
        overlay.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        root.addView(overlay, match());

        focusRing = new View(this);
        focusRing.setBackgroundResource(R.drawable.bg_cam_focus_ring);
        focusRing.setVisibility(View.GONE);
        focusRing.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        root.addView(focusRing, new FrameLayout.LayoutParams(Ui.dp(this, 56), Ui.dp(this, 56)));

        buildTopArea();
        buildBottomArea();
        buildBusyView();
        buildPermissionPanel();
        setContentView(root);

        // Keep the watermark card above the control deck, not underneath it.
        bottomArea.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop,
                                               oldRight, oldBottom) -> {
            int h = overlay.getHeight();
            if (h > 0) {
                int inset = h - top + Ui.dp(this, 8);
                if (inset != overlay.getBottomInsetPx()) {
                    overlay.setBottomInsetPx(inset);
                }
            }
        });

        setupPreviewGestures();
        updateFlashUi();
        updateZoomUi();
    }

    private static FrameLayout.LayoutParams match() {
        return new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT);
    }

    private void buildTopArea() {
        topArea = new LinearLayout(this);
        topArea.setOrientation(LinearLayout.VERTICAL);
        topArea.setBackgroundResource(R.drawable.bg_cam_top);
        topArea.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12));

        LinearLayout row = Ui.horizontal(this);
        TextView back = pill("\u2039 \u8fd4\u56de", 12.5f);
        back.setContentDescription("\u8fd4\u56de");
        back.setMinWidth(Ui.dp(this, 60));
        back.setOnClickListener(v -> finish());
        row.addView(back);

        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = Ui.dp(this, 12);
        TextView title = Ui.text(this, "\u7f51\u4f18\u6c34\u5370\u76f8\u673a", 18f, getColor(R.color.text));
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        title.setLetterSpacing(0.02f);
        TextView sub = Ui.text(this, "SignalScope \u00b7 4G/5G \u73b0\u573a\u8bb0\u5f55", 10f,
                getColor(R.color.text_dim));
        titleBox.addView(title);
        titleBox.addView(sub);
        row.addView(titleBox, tlp);

        flashChip = pill("\u95ea\u5149 \u5173", 12f);
        flashChip.setContentDescription("\u95ea\u5149\u706f\u5207\u6362");
        flashChip.setMinWidth(Ui.dp(this, 76));
        flashChip.setOnClickListener(v -> onFlashClick());
        row.addView(flashChip);
        topArea.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        infoChip = Ui.text(this, "\u6b63\u5728\u8bfb\u53d6\u4fe1\u53f7\u4e0e\u5b9a\u4f4d\u2026", 11f,
                getColor(R.color.text_dim));
        infoChip.setBackgroundResource(R.drawable.bg_cam_pill);
        infoChip.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
        infoChip.setSingleLine(true);
        infoChip.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ilp.topMargin = Ui.dp(this, 9);
        topArea.addView(infoChip, ilp);

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP;
        root.addView(topArea, lp);
    }

    private void buildBottomArea() {
        bottomArea = new LinearLayout(this);
        bottomArea.setOrientation(LinearLayout.VERTICAL);
        bottomArea.setGravity(Gravity.CENTER_HORIZONTAL);
        bottomArea.setBackgroundResource(R.drawable.bg_cam_bottom);
        bottomArea.setPadding(Ui.dp(this, 16), Ui.dp(this, 54), Ui.dp(this, 16), Ui.dp(this, 12));

        LinearLayout zoomRow = Ui.horizontal(this);
        zoomRow.setGravity(Gravity.CENTER);
        zoom1x = pill("1x", 12.5f);
        zoom1x.setMinWidth(Ui.dp(this, 52));
        zoom1x.setContentDescription("\u53d8\u7126 1x");
        zoom1x.setOnClickListener(v -> selectZoom(1f));
        zoomRow.addView(zoom1x);
        zoom2x = pill("2x", 12.5f);
        zoom2x.setMinWidth(Ui.dp(this, 52));
        zoom2x.setContentDescription("\u53d8\u7126 2x");
        zoom2x.setOnClickListener(v -> selectZoom(2f));
        LinearLayout.LayoutParams z2lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        z2lp.leftMargin = Ui.dp(this, 8);
        zoomRow.addView(zoom2x, z2lp);
        TextView zoomHint = Ui.text(this, "\u53cc\u6307\u7f29\u653e \u00b7 \u70b9\u51fb\u5bf9\u7126", 10.5f,
                getColor(R.color.text_dim));
        LinearLayout.LayoutParams zhlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        zhlp.leftMargin = Ui.dp(this, 12);
        zoomRow.addView(zoomHint, zhlp);
        bottomArea.addView(zoomRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout mainRow = Ui.horizontal(this);
        mainRow.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = Ui.dp(this, 10);

        LinearLayout leftCol = new LinearLayout(this);
        leftCol.setOrientation(LinearLayout.VERTICAL);
        leftCol.setGravity(Gravity.CENTER_HORIZONTAL);
        galleryBox = new FrameLayout(this);
        galleryBox.setBackgroundResource(R.drawable.bg_cam_thumb);
        galleryBox.setClipToOutline(true);
        galleryBox.setClickable(true);
        galleryBox.setFocusable(true);
        galleryBox.setContentDescription("\u76f8\u518c\uff0c\u67e5\u770b\u521a\u62cd\u7684\u7167\u7247");
        thumbImage = new ImageView(this);
        thumbImage.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumbImage.setVisibility(View.GONE);
        galleryBox.addView(thumbImage, match());
        thumbPlaceholder = Ui.text(this, "\u76f8\u518c", 11.5f, getColor(R.color.text_dim));
        thumbPlaceholder.setGravity(Gravity.CENTER);
        galleryBox.addView(thumbPlaceholder, match());
        galleryBox.setOnClickListener(v -> openGallery());
        leftCol.addView(galleryBox, new LinearLayout.LayoutParams(
                Ui.dp(this, 58), Ui.dp(this, 58)));
        leftCol.addView(caption("\u76f8\u518c"));
        mainRow.addView(leftCol, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        shutter = Ui.text(this, "\u62cd\u7167", 15f, 0xFF06121F);
        shutter.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        shutter.setGravity(Gravity.CENTER);
        shutter.setBackgroundResource(R.drawable.bg_cam_shutter);
        shutter.setContentDescription("\u62cd\u7167");
        shutter.setClickable(true);
        shutter.setFocusable(true);
        shutter.setOnClickListener(v -> onShutterClick());
        mainRow.addView(shutter, new LinearLayout.LayoutParams(
                Ui.dp(this, 82), Ui.dp(this, 82)));

        LinearLayout rightCol = new LinearLayout(this);
        rightCol.setOrientation(LinearLayout.VERTICAL);
        rightCol.setGravity(Gravity.CENTER_HORIZONTAL);
        FrameLayout settingsBox = new FrameLayout(this);
        settingsBox.setBackgroundResource(R.drawable.bg_cam_round);
        settingsBox.setClickable(true);
        settingsBox.setFocusable(true);
        settingsBox.setContentDescription("\u6c34\u5370\u5185\u5bb9\u8bbe\u7f6e");
        TextView gear = Ui.text(this, "\u6c34\u5370", 13f, getColor(R.color.accent));
        gear.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        gear.setGravity(Gravity.CENTER);
        settingsBox.addView(gear, match());
        settingsBox.setOnClickListener(v -> showSettingsDialog());
        rightCol.addView(settingsBox, new LinearLayout.LayoutParams(
                Ui.dp(this, 58), Ui.dp(this, 58)));
        rightCol.addView(caption("\u5185\u5bb9\u8bbe\u7f6e"));
        mainRow.addView(rightCol, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        bottomArea.addView(mainRow, mlp);
        TextView hint = Ui.text(this, "\u6c34\u5370\u5b9e\u65f6\u9884\u89c8 \u00b7 \u6210\u7247\u81ea\u52a8\u4fdd\u5b58\u5230 DCIM/\u4fe1\u53f7\u54e8\u5175", 10f,
                getColor(R.color.text_faint));
        hint.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = Ui.dp(this, 9);
        bottomArea.addView(hint, hlp);

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM;
        root.addView(bottomArea, lp);
    }

    private TextView caption(String text) {
        TextView t = Ui.text(this, text, 10.5f, getColor(R.color.text_dim));
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, Ui.dp(this, 5), 0, 0);
        return t;
    }

    private TextView pill(String text, float sp) {
        TextView t = Ui.text(this, text, sp, getColor(R.color.text));
        t.setBackgroundResource(R.drawable.bg_cam_pill);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        t.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
        t.setMinHeight(Ui.dp(this, 40));
        t.setClickable(true);
        t.setFocusable(true);
        return t;
    }

    private void buildBusyView() {
        busyView = Ui.text(this, "", 13f, getColor(R.color.text));
        busyView.setBackgroundResource(R.drawable.bg_cam_pill);
        busyView.setGravity(Gravity.CENTER);
        busyView.setPadding(Ui.dp(this, 20), Ui.dp(this, 12), Ui.dp(this, 20), Ui.dp(this, 12));
        busyView.setGravity(Gravity.CENTER);
        busyView.setVisibility(View.GONE);
        busyView.setClickable(true);
        busyView.setOnClickListener(v -> {
            if (!busy && !cameraReady && resumed && hasPermission(Manifest.permission.CAMERA)) {
                busyView.setVisibility(View.GONE);
                startCamera();
            }
        });
        root.addView(busyView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));
    }

    private void buildPermissionPanel() {
        permissionPanel = new FrameLayout(this);
        permissionPanel.setBackgroundColor(0xF2050A16);
        permissionPanel.setVisibility(View.GONE);
        // Swallow taps outside the card so hidden camera/watermark controls underneath
        // cannot be triggered while access is being requested.
        permissionPanel.setClickable(true);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_card);
        card.setPadding(Ui.dp(this, 22), Ui.dp(this, 22), Ui.dp(this, 22), Ui.dp(this, 18));

        TextView title = Ui.text(this, "\u9700\u8981\u76f8\u673a\u6743\u9650", 19f,
                getColor(R.color.text));
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        card.addView(title);

        TextView body = Ui.text(this,
                "\u7f51\u4f18\u6c34\u5370\u76f8\u673a\u4f7f\u7528\u540e\u7f6e\u76f8\u673a\u53d6\u666f\u548c\u62cd\u7167\u3002\n"
                        + "\u5b9a\u4f4d\u7528\u4e8e\u6c34\u5370\u4e2d\u7684\u7ecf\u7eac\u5ea6\u3001\u6d77\u62d4\u548c\u57fa\u7ad9\u76f4\u7ebf\u8ddd\u79bb\uff1b"
                        + "\u7535\u8bdd\u72b6\u6001\u7528\u4e8e\u590d\u7528\u4e3b\u9875\u7684\u670d\u52a1\u5c0f\u533a/\u4fe1\u53f7\u6570\u636e\u3002\n\n"
                        + "\u672a\u6388\u6743\u5b9a\u4f4d\u6216\u7535\u8bdd\u72b6\u6001\u65f6\u7167\u6837\u53ef\u4ee5\u62cd\u7167\uff0c"
                        + "\u5bf9\u5e94\u6c34\u5370\u5b57\u6bb5\u663e\u793a \u2014\u3002\n"
                        + "\u7167\u7247\u53ea\u4fdd\u5b58\u5230\u672c\u673a\u76f8\u518c\u7684 DCIM/\u4fe1\u53f7\u54e8\u5175\uff0c"
                        + "\u4e0d\u4e0a\u4f20\u3001\u4e0d\u4fee\u6539\u539f\u56fe\u3002", 13f,
                getColor(R.color.text_dim));
        body.setLineSpacing(0f, 1.25f);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = Ui.dp(this, 12);
        card.addView(body, blp);

        TextView grant = pill("\u6388\u6743\u4f7f\u7528\u76f8\u673a", 14f);
        grant.setBackgroundResource(R.drawable.bg_cam_pill_on);
        grant.setTextColor(0xFF06121F);
        grant.setGravity(Gravity.CENTER);
        grant.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        grant.setMinHeight(Ui.dp(this, 48));
        grant.setOnClickListener(v -> requestPermissionsFromPanel());
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        glp.topMargin = Ui.dp(this, 18);
        card.addView(grant, glp);

        TextView back = pill("\u8fd4\u56de\u4e3b\u9875", 13f);
        back.setGravity(Gravity.CENTER);
        back.setMinHeight(Ui.dp(this, 48));
        back.setOnClickListener(v -> finish());
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = Ui.dp(this, 8);
        card.addView(back, rlp);

        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        clp.setMargins(Ui.dp(this, 22), Ui.dp(this, 110), Ui.dp(this, 22), 0);
        permissionPanel.addView(card, clp);
        root.addView(permissionPanel, match());
    }

    // ------------------------------------------------------------- permission flow

    private boolean hasPermission(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasLocationPermission() {
        return hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                || hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION);
    }

    private void ensureStartPermissions() {
        boolean cam = hasPermission(Manifest.permission.CAMERA);
        List<String> need = new ArrayList<>();
        if (!cam) {
            need.add(Manifest.permission.CAMERA);
        }
        if (!hasLocationPermission()) {
            need.add(Manifest.permission.ACCESS_FINE_LOCATION);
            need.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        if (!need.isEmpty() && !askedPermissions) {
            askedPermissions = true;
            requestPermissions(need.toArray(new String[0]), REQ_PERMISSIONS);
            if (cam && resumed) {
                beginSession();
            }
            return;
        }
        if (cam) {
            showPermissionPanel(false);
            beginSession();
        } else {
            showPermissionPanel(true);
        }
    }

    private void requestPermissionsFromPanel() {
        if (cameraDeniedOnce
                && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            openAppSettings();
            return;
        }
        List<String> need = new ArrayList<>();
        need.add(Manifest.permission.CAMERA);
        if (!hasLocationPermission()) {
            need.add(Manifest.permission.ACCESS_FINE_LOCATION);
            need.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        askedPermissions = true;
        requestPermissions(need.toArray(new String[0]), REQ_PERMISSIONS);
    }

    private void openAppSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Throwable t) {
            Toast.makeText(this, "\u65e0\u6cd5\u6253\u5f00\u7cfb\u7edf\u8bbe\u7f6e\uff0c\u8bf7\u624b\u52a8\u6388\u6743\u76f8\u673a", Toast.LENGTH_LONG).show();
        }
    }

    private void showPermissionPanel(boolean show) {
        if (permissionPanel != null) {
            permissionPanel.setVisibility(show ? View.VISIBLE : View.GONE);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMISSIONS) {
            boolean cam = hasPermission(Manifest.permission.CAMERA);
            if (!cam) {
                cameraDeniedOnce = true;
                showPermissionPanel(true);
            } else {
                cameraDeniedOnce = false;
                showPermissionPanel(false);
                if (resumed) {
                    beginSession();
                }
            }
            if (resumed) {
                refreshPreview();
            }
        } else if (requestCode == REQ_STORAGE) {
            if (pendingCaptureAfterStorage) {
                pendingCaptureAfterStorage = false;
                if (hasPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
                    beginCapture();
                } else {
                    Toast.makeText(this,
                            "\u672a\u6388\u4e88\u5b58\u50a8\u6743\u9650\uff0c\u65e0\u6cd5\u4fdd\u5b58\u5230\u76f8\u518c",
                            Toast.LENGTH_LONG).show();
                }
            }
        }
    }

    // ------------------------------------------------------------- session / data

    private void beginSession() {
        if (!resumed) {
            return;
        }
        startCompass();
        startGeoIfNeeded();
        acquireSignalEngine();
        ui.removeCallbacks(tick);
        ui.post(tick);
        startCamera();
        refreshPreview();
    }

    private void acquireSignalEngine() {
        if (engine == null) {
            engine = SignalEngine.get(this);
        }
        if (engineListening) {
            return;
        }
        if (!engine.acquire("watermark_camera")) {
            return;
        }
        engine.addListener(engineListener);
        engineListening = true;
    }

    private void releaseSignalEngine() {
        if (engine != null && engineListening) {
            engine.removeListener(engineListener);
            engine.release("watermark_camera");
            engineListening = false;
        }
    }

    private void startCompass() {
        if (compass == null) {
            return;
        }
        if (compassListener == null) {
            compassListener = new CompassSensor.Listener() {
                @Override
                public void onHeading(float degrees, boolean reliable) {
                    if (!resumed) {
                        return;
                    }
                    long now = SystemClock.elapsedRealtime();
                    if (now - lastCompassUiAt < COMPASS_UI_GAP_MS) {
                        return;
                    }
                    lastCompassUiAt = now;
                    previewData.hasHeading = !Float.isNaN(degrees);
                    previewData.headingDegrees = degrees;
                    overlay.setData(previewData);
                }
            };
        }
        compass.start(compassListener);
    }

    private void startGeoIfNeeded() {
        if (geo == null) {
            geo = new Geo();
        }
        geo.start(this, geoListener);
    }

    private void startCamera() {
        if (camera == null) {
            camera = new Camera2Engine(this, preview, this);
        }
        if (!hasPermission(Manifest.permission.CAMERA)) {
            return;
        }
        boolean started = camera.start();
        if (!started) {
            showCameraError("\u76f8\u673a\u542f\u52a8\u5931\u8d25\uff0c\u70b9\u51fb\u91cd\u8bd5");
        }
    }

    private static String cellKey(CellReader.Slot s) {
        if (s == null || !s.hasCell) {
            return "";
        }
        return s.tech + "|" + s.pci + "|" + s.arfcn + "|" + s.cellId;
    }

    private CellReader.Slot pickSlot() {
        if (engine == null) {
            return null;
        }
        List<CellReader.Slot> list = engine.snapshotSlots();
        if (requestedSlot >= 0) {
            // Prefer the SIM whose page the user came from, so the camera agrees with the
            // serving-cell card that was just on screen. Fall back to the shared picker
            // when that slot has no usable reading.
            for (CellReader.Slot s : list) {
                if (s != null && s.slotIndex == requestedSlot && s.hasCell) {
                    return s;
                }
            }
            for (CellReader.Slot s : list) {
                if (s != null && s.slotIndex == requestedSlot && s.present
                        && s.rsrp != CellReader.NA) {
                    return s;
                }
            }
        }
        CellReader.Slot slot = SignalEngine.pickServingSlot(list);
        if (slot != null) {
            return slot;
        }
        // Signal-only devices may not expose cell identity: still show RSRP etc.
        for (CellReader.Slot s : list) {
            if (s != null && s.present && s.rsrp != CellReader.NA) {
                return s;
            }
        }
        return null;
    }

    private void refreshPreview() {
        if (!resumed || isFinishing() || isDestroyed()) {
            return;
        }
        WatermarkData d = previewData;
        long now = System.currentTimeMillis();
        d.takenAtMs = now;

        Location loc = geo == null ? null : geo.last;
        d.hasLocation = loc != null;
        if (loc != null) {
            d.latitude = loc.getLatitude();
            d.longitude = loc.getLongitude();
            d.hasAltitude = loc.hasAltitude();
            d.altitudeMeters = loc.hasAltitude() ? loc.getAltitude() : 0d;
        } else {
            d.hasAltitude = false;
            d.altitudeMeters = 0d;
        }
        float heading = compass == null ? Float.NaN : compass.heading();
        d.hasHeading = !Float.isNaN(heading);
        d.headingDegrees = d.hasHeading ? heading : 0f;

        CellReader.Slot slot = pickSlot();
        d.hasCell = false;
        d.slotIndex = -1;
        d.cellId = -1L;
        d.tech = "";
        d.networkMode = "";
        d.band = "";
        d.arfcn = CellReader.NA;
        d.pci = CellReader.NA;
        d.rsrp = CellReader.NA;
        d.rsrq = CellReader.NA;
        d.sinr = CellReader.NA;
        d.hasReportedLteSinr = false;
        d.reportedLteSinr = CellReader.NA;
        d.siteMatched = false;
        d.siteName = "";
        d.hasDistance = false;
        d.distanceMeters = 0d;

        if (slot != null) {
            d.slotIndex = slot.slotIndex;
            d.hasCell = slot.hasCell;
            d.cellId = slot.cellId;
            d.tech = slot.tech == null ? "" : slot.tech;
            d.networkMode = CellReader.resolveNetworkMode(slot.networkMode, slot.tech,
                    slot.netTypeInt, slot.rawLteRsrp != CellReader.NA
                            || slot.rawLteSinr != CellReader.NA);
            d.band = slot.band == null ? "" : slot.band;
            d.arfcn = slot.arfcn;
            d.pci = slot.pci;
            d.rsrp = slot.rsrp;
            d.rsrq = slot.rsrq;
            d.sinr = slot.sinr;
            if (slot.sinr == CellReader.NA && "LTE".equals(slot.tech)
                    && slot.reportedLteSinr >= -30 && slot.reportedLteSinr <= 60) {
                d.hasReportedLteSinr = true;
                d.reportedLteSinr = slot.reportedLteSinr;
            }
        }
        String key = cellKey(slot);
        Site hit = (key.length() > 0 && key.equals(previewSiteKey)) ? previewSite : null;
        applySite(d, hit, loc);
        overlay.setData(d);
        updateInfoChip(d, slot, loc, key);
        scheduleSiteIfNeeded(slot, key);
    }

    private void scheduleSiteIfNeeded(final CellReader.Slot slot, final String key) {
        if (key.length() == 0) {
            previewSiteKey = "";
            previewSite = null;
            previewSiteSeq++;
            return;
        }
        if (key.equals(previewSiteKey)) {
            return;
        }
        previewSiteKey = key;
        previewSite = null;
        final long seq = ++previewSiteSeq;
        final CellReader.Slot snapshot = slot;
        if (worker == null || worker.isShutdown()) {
            return;
        }
        worker.execute(() -> {
            Site found = null;
            try {
                found = siteDb.match(snapshot.tech, snapshot.pci, snapshot.arfcn,
                        snapshot.cellId);
            } catch (Throwable ignored) {
            }
            final Site result = found;
            ui.post(() -> {
                if (!resumed || destroyed || seq != previewSiteSeq
                        || !key.equals(previewSiteKey)) {
                    return;
                }
                previewSite = result;
                refreshPreview();
            });
        });
    }

    private static void applySite(WatermarkData d, Site site, Location loc) {
        d.siteMatched = site != null;
        d.siteName = site == null ? "" : site.shortName();
        d.hasDistance = false;
        d.distanceMeters = 0d;
        if (site != null && site.hasPosition() && loc != null) {
            d.hasDistance = true;
            d.distanceMeters = Site.distanceMeters(loc.getLatitude(), loc.getLongitude(),
                    site.lat, site.lon);
        }
    }

    private void updateInfoChip(WatermarkData d, CellReader.Slot slot, Location loc,
                                String cellKey) {
        StringBuilder sb = new StringBuilder();
        if (slot != null && slot.hasCell) {
            sb.append("\u5361\u69fd").append(slot.slotIndex + 1).append(" \u00b7 ")
                    .append(WatermarkPolicy.techLabel(d.tech, d.networkMode));
        } else if (slot != null) {
            sb.append("\u5361\u69fd").append(slot.slotIndex + 1).append(" \u00b7 \u4ec5\u4fe1\u53f7\u5f3a\u5ea6");
        } else if (!hasPermission(Manifest.permission.READ_PHONE_STATE)) {
            sb.append("\u672a\u6388\u4e88\u7535\u8bdd\u72b6\u6001\u6743\u9650\uff0c\u65e0\u6cd5\u8bfb\u53d6\u4fe1\u53f7");
        } else {
            sb.append("\u7b49\u5f85\u4fe1\u53f7\u6570\u636e\u2026");
        }
        if (loc != null) {
            sb.append(" \u00b7 \u5b9a\u4f4d\u5c31\u7eea");
        } else if (hasLocationPermission()) {
            sb.append(" \u00b7 \u5b9a\u4f4d\u4e2d");
        } else {
            sb.append(" \u00b7 \u672a\u6388\u6743\u5b9a\u4f4d");
        }
        if (d.hasHeading) {
            sb.append(" \u00b7 \u65b9\u4f4d ").append(WatermarkPolicy.bearingText(d.headingDegrees));
        } else {
            sb.append(" \u00b7 \u65b9\u4f4d\u8bfb\u53d6\u4e2d");
        }
        infoChip.setText(sb.toString());
    }

    // ------------------------------------------------------------- camera callbacks

    @Override
    public void onCameraReady(boolean flashAvailable, float maxZoom) {
        if (destroyed || isFinishing()) {
            return;
        }
        cameraReady = true;
        busyView.setVisibility(View.GONE);
        updateFlashUi();
        updateZoomUi();
        refreshPreview();
    }

    @Override
    public void onCameraError(String message) {
        if (destroyed || isFinishing()) {
            return;
        }
        cameraReady = false;
        showCameraError(message == null || message.length() == 0
                ? "\u76f8\u673a\u4e0d\u53ef\u7528\uff0c\u70b9\u51fb\u91cd\u8bd5" : message);
    }

    private void showCameraError(String message) {
        cameraReady = false;
        setBusy(false, "");
        busyView.setText(message + "\n\u70b9\u51fb\u91cd\u8bd5");
        busyView.setVisibility(View.VISIBLE);
    }

    @Override
    public void onJpegReady(File jpegFile) {
        if (jpegFile == null) {
            setBusy(false, "");
            return;
        }
        final WatermarkData data = pendingData;
        final long takenAt = pendingCaptureAt;
        pendingData = null;
        pendingCaptureAt = 0L;
        if (data == null || destroyed || isFinishing()) {
            WatermarkUtils.deleteQuietly(jpegFile);
            setBusy(false, "");
            return;
        }
        setBusy(true, "\u6b63\u5728\u5408\u6210\u6c34\u5370\u2026");
        final Context app = getApplicationContext();
        final WatermarkPrefs cfg = wmPrefs.copy();
        if (worker == null || worker.isShutdown()) {
            WatermarkUtils.deleteQuietly(jpegFile);
            setBusy(false, "");
            return;
        }
        worker.execute(() -> {
            WatermarkUtils.SavedPhoto saved = null;
            try {
                fillSiteForCapture(data);
                saved = WatermarkUtils.processAndSave(app, jpegFile, data, cfg, takenAt);
            } catch (Throwable t) {
                final String msg = t.getMessage() == null
                        ? "\u672a\u77e5\u9519\u8bef" : t.getMessage();
                ui.post(() -> onPhotoSaveFailed(msg));
            } finally {
                WatermarkUtils.deleteQuietly(jpegFile);
            }
            if (saved != null) {
                final WatermarkUtils.SavedPhoto result = saved;
                ui.post(() -> onPhotoSaved(result));
            }
        });
    }

    @Override
    public void onCaptureFailed(String message) {
        if (destroyed || isFinishing()) {
            return;
        }
        pendingData = null;
        pendingCaptureAt = 0L;
        setBusy(false, "");
        Toast.makeText(this, "\u62cd\u7167\u5931\u8d25\uff1a"
                + (message == null || message.length() == 0 ? "\u672a\u77e5\u9519\u8bef" : message),
                Toast.LENGTH_LONG).show();
    }

    /** Last-chance site lookup on the worker thread; never touches SQLite on the UI thread. */
    private void fillSiteForCapture(WatermarkData d) {
        if (!d.hasCell || d.cellId < 0 || siteDb == null) {
            return;
        }
        try {
            Site site = siteDb.match(d.tech, d.pci, d.arfcn, d.cellId);
            if (site != null) {
                d.siteMatched = true;
                d.siteName = site.shortName();
                d.hasDistance = false;
                d.distanceMeters = 0d;
                if (site.hasPosition() && d.hasLocation) {
                    d.hasDistance = true;
                    d.distanceMeters = Site.distanceMeters(d.latitude, d.longitude,
                            site.lat, site.lon);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void onPhotoSaved(WatermarkUtils.SavedPhoto saved) {
        if (destroyed || isFinishing()) {
            if (saved != null && saved.thumbnail != null) {
                saved.thumbnail.recycle();
            }
            return;
        }
        setBusy(false, "");
        lastPhotoUri = saved.uri;
        lastPhotoPath = saved.absolutePath == null ? "" : saved.absolutePath;
        lastPhotoName = saved.displayName == null ? "" : saved.displayName;
        uiPrefsSave();
        if (saved.thumbnail != null) {
            thumbImage.setImageBitmap(saved.thumbnail);
            thumbImage.setVisibility(View.VISIBLE);
            thumbPlaceholder.setVisibility(View.GONE);
        }
        Toast.makeText(this, "\u5df2\u4fdd\u5b58\u5230\u76f8\u518c\uff1aDCIM/\u4fe1\u53f7\u54e8\u5175/"
                + lastPhotoName, Toast.LENGTH_LONG).show();
    }

    private void onPhotoSaveFailed(String message) {
        if (destroyed || isFinishing()) {
            return;
        }
        setBusy(false, "");
        Toast.makeText(this, "\u4fdd\u5b58\u5931\u8d25\uff1a" + message, Toast.LENGTH_LONG).show();
    }

    // ------------------------------------------------------------- shutter / capture

    private void onShutterClick() {
        if (!resumed) {
            return;
        }
        if (!hasPermission(Manifest.permission.CAMERA)) {
            showPermissionPanel(true);
            return;
        }
        if (!cameraReady || busy || camera == null) {
            if (busyView.getVisibility() != View.VISIBLE) {
                Toast.makeText(this, "\u76f8\u673a\u6b63\u5728\u542f\u52a8\uff0c\u8bf7\u7a0d\u5019", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        if (WatermarkUtils.needsLegacyStoragePermission()
                && !hasPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
            pendingCaptureAfterStorage = true;
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE},
                    REQ_STORAGE);
            return;
        }
        beginCapture();
    }

    private void beginCapture() {
        if (!resumed || busy || !cameraReady || camera == null) {
            return;
        }
        refreshPreview();
        final WatermarkData snapshot = previewData.copy();
        long now = System.currentTimeMillis();
        snapshot.takenAtMs = now;
        pendingData = snapshot;
        pendingCaptureAt = now;
        boolean accepted = camera.takePicture();
        if (!accepted) {
            pendingData = null;
            pendingCaptureAt = 0L;
            Toast.makeText(this, "\u76f8\u673a\u5c1a\u672a\u5c31\u7eea\uff0c\u8bf7\u7a0d\u5019\u91cd\u8bd5",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        setBusy(true, "\u6b63\u5728\u62cd\u7167\u2026");
    }

    private void setBusy(boolean value, String label) {
        busy = value;
        if (shutter != null) {
            shutter.setEnabled(!value);
            shutter.setAlpha(value ? 0.55f : 1f);
        }
        if (busyView != null) {
            if (value) {
                busyView.setText(label);
                busyView.setVisibility(View.VISIBLE);
            } else if (cameraReady || !resumed) {
                busyView.setVisibility(View.GONE);
            }
        }
    }

    // ------------------------------------------------------------- camera controls

    private void onFlashClick() {
        if (!cameraReady || camera == null || !camera.isFlashAvailable()) {
            return;
        }
        camera.cycleFlash();
        updateFlashUi();
    }

    private void updateFlashUi() {
        if (flashChip == null) {
            return;
        }
        boolean available = cameraReady && camera != null && camera.isFlashAvailable();
        int mode = cameraReady && camera != null ? camera.getFlashMode() : Camera2Engine.FLASH_OFF;
        String label = mode == Camera2Engine.FLASH_AUTO ? "\u95ea\u5149 \u81ea\u52a8"
                : mode == Camera2Engine.FLASH_ON ? "\u95ea\u5149 \u5f00" : "\u95ea\u5149 \u5173";
        flashChip.setText(available ? label : "\u65e0\u95ea\u5149\u706f");
        flashChip.setAlpha(available ? 1f : 0.45f);
        flashChip.setEnabled(available);
    }

    private void selectZoom(float ratio) {
        if (!cameraReady || camera == null) {
            return;
        }
        camera.setZoom(ratio);
        updateZoomUi();
    }

    private void updateZoomUi() {
        if (zoom1x == null || zoom2x == null) {
            return;
        }
        float zoom = cameraReady && camera != null ? camera.getZoom() : 1f;
        float max = cameraReady && camera != null ? camera.getMaxZoom() : 1f;
        boolean at1 = zoom <= 1.15f;
        boolean at2 = zoom >= 1.75f && zoom <= 2.35f;
        styleZoom(zoom1x, at1, cameraReady);
        styleZoom(zoom2x, at2, cameraReady && max >= 1.5f);
    }

    private void styleZoom(TextView chip, boolean selected, boolean enabled) {
        chip.setBackgroundResource(selected ? R.drawable.bg_cam_pill_on
                : R.drawable.bg_cam_pill);
        chip.setTextColor(selected ? 0xFF06121F : getColor(R.color.text));
        chip.setAlpha(enabled ? 1f : 0.45f);
        chip.setEnabled(enabled);
    }

    private void setupPreviewGestures() {
        scaleDetector = new ScaleGestureDetector(this,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScaleBegin(ScaleGestureDetector detector) {
                        zoomAtScaleStart = cameraReady && camera != null
                                ? camera.getZoom() : 1f;
                        scaledDuringTouch = true;
                        return cameraReady && camera != null;
                    }

                    @Override
                    public boolean onScale(ScaleGestureDetector detector) {
                        if (!cameraReady || camera == null) {
                            return false;
                        }
                        camera.setZoom(zoomAtScaleStart * detector.getScaleFactor());
                        updateZoomUi();
                        return true;
                    }

                    @Override
                    public void onScaleEnd(ScaleGestureDetector detector) {
                        updateZoomUi();
                    }
                });
        preview.setOnTouchListener((v, event) -> {
            scaleDetector.onTouchEvent(event);
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = event.getX();
                    downY = event.getY();
                    movedDuringTouch = false;
                    scaledDuringTouch = false;
                    break;
                case MotionEvent.ACTION_POINTER_DOWN:
                    scaledDuringTouch = true;
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (Math.hypot(event.getX() - downX, event.getY() - downY) > touchSlop) {
                        movedDuringTouch = true;
                    }
                    break;
                case MotionEvent.ACTION_UP:
                    if (!movedDuringTouch && !scaledDuringTouch
                            && !scaleDetector.isInProgress() && cameraReady && camera != null) {
                        float x = event.getX();
                        float y = event.getY();
                        camera.focusAt(x, y);
                        showFocusRing(x, y);
                    }
                    break;
                default:
                    break;
            }
            return true;
        });
    }

    private void showFocusRing(float x, float y) {
        int size = Ui.dp(this, 56);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) focusRing.getLayoutParams();
        if (lp == null) {
            lp = new FrameLayout.LayoutParams(size, size);
        }
        lp.width = size;
        lp.height = size;
        lp.leftMargin = clamp((int) x - size / 2, 0, Math.max(0, root.getWidth() - size));
        lp.topMargin = clamp((int) y - size / 2, 0, Math.max(0, root.getHeight() - size));
        focusRing.setLayoutParams(lp);
        focusRing.animate().cancel();
        focusRing.setAlpha(1f);
        focusRing.setVisibility(View.VISIBLE);
        ui.removeCallbacks(hideFocus);
        ui.postDelayed(hideFocus, 620L);
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    // ------------------------------------------------------------- watermark settings

    private static final class ToggleRow {
        final CheckBox box;
        final int key;

        ToggleRow(CheckBox box, int key) {
            this.box = box;
            this.key = key;
        }
    }

    private void showSettingsDialog() {
        final WatermarkPrefs tmp = wmPrefs.copy();
        final List<ToggleRow> rows = new ArrayList<>();
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(Ui.dp(this, 18), Ui.dp(this, 2), Ui.dp(this, 18), Ui.dp(this, 8));

        TextView intro = Ui.text(this,
                "\u52fe\u9009\u8981\u5728\u9884\u89c8\u548c\u6210\u7247\u4e2d\u663e\u793a\u7684\u5b57\u6bb5\uff1b"
                        + "\u6837\u5f0f\u53ef\u9009\u534a\u900f\u660e\u5361\u7247\u6216\u4e0d\u906e\u6321\u753b\u9762\u7684\u65e0\u5e95\u8272\u63cf\u8fb9\u3002"
                        + "\u4ec5\u5f71\u54cd\u6c34\u5370\uff0c"
                        + "\u4e0d\u5f71\u54cd\u7167\u7247\u753b\u8d28\u4e0e\u4fe1\u53f7\u91c7\u96c6\u3002", 12f,
                getColor(R.color.text_dim));
        intro.setLineSpacing(0f, 1.2f);
        list.addView(intro);

        LinearLayout quick = Ui.horizontal(this);
        TextView all = miniButton("\u5168\u9009");
        TextView none = miniButton("\u5168\u4e0d\u9009");
        all.setOnClickListener(v -> {
            for (ToggleRow r : rows) {
                r.box.setChecked(true);
            }
        });
        none.setOnClickListener(v -> {
            for (ToggleRow r : rows) {
                r.box.setChecked(false);
            }
        });
        quick.addView(all);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.leftMargin = Ui.dp(this, 8);
        quick.addView(none, nlp);
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qlp.topMargin = Ui.dp(this, 10);
        qlp.bottomMargin = Ui.dp(this, 2);
        list.addView(quick, qlp);

        // v1.25.1 style switch: translucent card (default) or no-background outlined text.
        final int cardStyleId = View.generateViewId();
        final int outlineStyleId = View.generateViewId();
        final RadioGroup styleGroup = new RadioGroup(this);
        addStyleGroup(list, styleGroup, cardStyleId, outlineStyleId, tmp.outlineStyle);

        addToggleGroup(list, rows, "\u57fa\u7840\u4fe1\u606f", new String[]{
                "\u65f6\u95f4\uff08\u7cbe\u786e\u5230\u79d2\uff09",
                "\u7ecf\u7eac\u5ea6\uff08\u4fdd\u7559 6 \u4f4d\u5c0f\u6570\uff09",
                "\u6d77\u62d4",
                "\u62cd\u6444\u65b9\u4f4d\u89d2\uff08\u78c1\u5317\uff09"
        }, new int[]{0, 1, 2, 3}, new boolean[]{
                tmp.showTime, tmp.showLocation, tmp.showAltitude, tmp.showHeading
        });
        addToggleGroup(list, rows, "\u65e0\u7ebf\u4fe1\u53f7", new String[]{
                "\u7f51\u7edc\u5236\u5f0f\uff084G/5G\uff09",
                "\u9891\u70b9 / Band",
                "PCI",
                "RSRP\uff08\u5f3a\u5ea6\u5206\u7ea7\u4e0a\u8272\uff09",
                "RSRQ",
                "SINR"
        }, new int[]{4, 5, 6, 7, 8, 9}, new boolean[]{
                tmp.showNetwork, tmp.showBand, tmp.showPci,
                tmp.showRsrp, tmp.showRsrq, tmp.showSinr
        });
        addToggleGroup(list, rows, "\u5de5\u53c2\u8054\u52a8", new String[]{
                "\u5339\u914d\u7684\u5c0f\u533a\u540d\u79f0",
                "\u8ddd\u57fa\u7ad9\u76f4\u7ebf\u8ddd\u79bb"
        }, new int[]{10, 11}, new boolean[]{
                tmp.showSiteName, tmp.showDistance
        });

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(list);

        new AlertDialog.Builder(this)
                .setTitle("\u6c34\u5370\u5185\u5bb9\u8bbe\u7f6e")
                .setView(scroll)
                .setNegativeButton("\u53d6\u6d88", null)
                .setPositiveButton("\u4fdd\u5b58", (dialog, which) -> {
                    for (ToggleRow r : rows) {
                        applyToggle(tmp, r.key, r.box.isChecked());
                    }
                    tmp.outlineStyle =
                            styleGroup.getCheckedRadioButtonId() == outlineStyleId;
                    tmp.save(this);
                    wmPrefs = tmp;
                    overlay.setPrefs(wmPrefs);
                    refreshPreview();
                })
                .show();
    }

    private void addStyleGroup(LinearLayout parent, RadioGroup group, int cardId,
                               int outlineId, boolean outlineSelected) {
        TextView header = Ui.section(this, "\u6c34\u5370\u6837\u5f0f");
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = Ui.dp(this, 8);
        parent.addView(header, hlp);
        group.setOrientation(LinearLayout.VERTICAL);
        group.addView(radioButton(cardId, "\u534a\u900f\u660e\u5361\u7247\uff08\u9ed8\u8ba4\uff09"));
        group.addView(radioButton(outlineId, "\u65e0\u5e95\u8272 \u00b7 \u767d\u5b57\u63cf\u8fb9\uff08\u4e0d\u906e\u6321\u753b\u9762\uff09"));
        group.check(outlineSelected ? outlineId : cardId);
        parent.addView(group, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView note = Ui.text(this,
                "\u534a\u900f\u660e\u5361\u7247\uff1a65% \u6df1\u8272\u5e95\uff1b\u65e0\u5e95\u8272\u63cf\u8fb9\uff1a"
                        + "\u767d\u5b57/\u5206\u7ea7\u8272 + \u9ed1\u8272\u63cf\u8fb9\uff0c\u4e0d\u906e\u6321\u753b\u9762\u3002",
                11f, getColor(R.color.text_faint));
        note.setLineSpacing(0f, 1.2f);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.bottomMargin = Ui.dp(this, 2);
        parent.addView(note, nlp);
    }

    private RadioButton radioButton(int id, String text) {
        RadioButton b = new RadioButton(this);
        b.setId(id);
        b.setText(text);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        b.setTextColor(getColor(R.color.text));
        b.setButtonTintList(ColorStateList.valueOf(getColor(R.color.accent)));
        b.setMinHeight(Ui.dp(this, 46));
        b.setGravity(Gravity.CENTER_VERTICAL);
        b.setPadding(Ui.dp(this, 2), Ui.dp(this, 1), Ui.dp(this, 2), Ui.dp(this, 1));
        return b;
    }

    private TextView miniButton(String text) {
        TextView t = Ui.text(this, text, 12f, getColor(R.color.accent));
        t.setBackgroundResource(R.drawable.bg_cam_pill);
        t.setGravity(Gravity.CENTER);
        t.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
        t.setMinHeight(Ui.dp(this, 40));
        t.setClickable(true);
        t.setFocusable(true);
        return t;
    }

    private void addToggleGroup(LinearLayout parent, List<ToggleRow> rows, String title,
                                String[] labels, int[] keys, boolean[] checked) {
        TextView header = Ui.section(this, title);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = Ui.dp(this, 8);
        parent.addView(header, hlp);
        for (int i = 0; i < labels.length; i++) {
            CheckBox box = new CheckBox(this);
            box.setText(labels[i]);
            box.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            box.setTextColor(getColor(R.color.text));
            box.setButtonTintList(ColorStateList.valueOf(getColor(R.color.accent)));
            box.setChecked(checked[i]);
            box.setMinHeight(Ui.dp(this, 46));
            box.setGravity(Gravity.CENTER_VERTICAL);
            box.setPadding(Ui.dp(this, 2), Ui.dp(this, 1), Ui.dp(this, 2), Ui.dp(this, 1));
            parent.addView(box, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            rows.add(new ToggleRow(box, keys[i]));
        }
    }

    private static void applyToggle(WatermarkPrefs p, int key, boolean on) {
        switch (key) {
            case 0:
                p.showTime = on;
                break;
            case 1:
                p.showLocation = on;
                break;
            case 2:
                p.showAltitude = on;
                break;
            case 3:
                p.showHeading = on;
                break;
            case 4:
                p.showNetwork = on;
                break;
            case 5:
                p.showBand = on;
                break;
            case 6:
                p.showPci = on;
                break;
            case 7:
                p.showRsrp = on;
                break;
            case 8:
                p.showRsrq = on;
                break;
            case 9:
                p.showSinr = on;
                break;
            case 10:
                p.showSiteName = on;
                break;
            case 11:
                p.showDistance = on;
                break;
            default:
                break;
        }
    }

    // ------------------------------------------------------------- gallery / thumbnail

    private SharedPreferences uiPrefs() {
        return getSharedPreferences(UI_PREFS, MODE_PRIVATE);
    }

    private void uiPrefsLoad() {
        SharedPreferences sp = uiPrefs();
        String u = sp.getString(UI_LAST_URI, "");
        lastPhotoUri = u == null || u.length() == 0 ? null : Uri.parse(u);
        lastPhotoPath = sp.getString(UI_LAST_PATH, "");
        lastPhotoName = sp.getString(UI_LAST_NAME, "");
    }

    private void uiPrefsSave() {
        SharedPreferences.Editor e = uiPrefs().edit();
        if (lastPhotoUri != null) {
            e.putString(UI_LAST_URI, lastPhotoUri.toString());
        } else {
            e.remove(UI_LAST_URI);
        }
        e.putString(UI_LAST_PATH, lastPhotoPath);
        e.putString(UI_LAST_NAME, lastPhotoName);
        e.apply();
    }

    private void loadLastThumbnail() {
        if (lastPhotoUri == null && (lastPhotoPath == null || lastPhotoPath.length() == 0)) {
            return;
        }
        if (worker == null || worker.isShutdown()) {
            return;
        }
        final Uri uri = lastPhotoUri;
        final String path = lastPhotoPath;
        worker.execute(() -> {
            Bitmap b = decodeThumbnail(uri, path);
            if (b != null) {
                ui.post(() -> {
                    if (destroyed || isFinishing()) {
                        b.recycle();
                        return;
                    }
                    thumbImage.setImageBitmap(b);
                    thumbImage.setVisibility(View.VISIBLE);
                    thumbPlaceholder.setVisibility(View.GONE);
                });
            }
        });
    }

    private Bitmap decodeThumbnail(Uri uri, String path) {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = 8;
        opts.inPreferredConfig = Bitmap.Config.RGB_565;
        if (uri != null) {
            InputStream in = null;
            try {
                ContentResolver cr = getContentResolver();
                in = cr.openInputStream(uri);
                if (in != null) {
                    Bitmap b = BitmapFactory.decodeStream(in, null, opts);
                    if (b != null) {
                        return b;
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (in != null) {
                    try {
                        in.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        if (path != null && path.length() > 0) {
            try {
                return BitmapFactory.decodeFile(path, opts);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private void openGallery() {
        if (lastPhotoUri != null) {
            try {
                Intent i = new Intent(Intent.ACTION_VIEW);
                i.setDataAndType(lastPhotoUri, "image/jpeg");
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(i);
                return;
            } catch (ActivityNotFoundException e) {
                Toast.makeText(this, "\u672a\u627e\u5230\u7cfb\u7edf\u76f8\u518c", Toast.LENGTH_SHORT).show();
                return;
            } catch (Throwable t) {
                Toast.makeText(this, "\u65e0\u6cd5\u6253\u5f00\u76f8\u518c", Toast.LENGTH_SHORT).show();
                return;
            }
        }
        Toast.makeText(this, "\u8fd8\u6ca1\u6709\u7167\u7247\uff0c\u5148\u62cd\u4e00\u5f20\u5427", Toast.LENGTH_SHORT).show();
    }
}
