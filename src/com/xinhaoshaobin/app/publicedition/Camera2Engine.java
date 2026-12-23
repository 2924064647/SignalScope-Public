package com.xinhaoshaobin.app.publicedition;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;
import android.util.Size;
import android.view.Surface;
import android.view.TextureView;
import android.view.WindowManager;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Native Camera2 viewfinder for the watermark camera: back camera only, full-screen
 * TextureView preview (portrait-locked Activity), tap to focus / meter, pinch or
 * 1x/2x digital zoom through SCALER_CROP_REGION, flash OFF/AUTO/ON for stills, and
 * JPEG capture through an ImageReader into the app cache directory.
 *
 * <p>Everything here is API 21-24 only (minSdk 24): no CameraControl, no
 * SCALER_ZOOM_RATIO, no SessionConfiguration, no OutputConfiguration.  All Camera2
 * objects are created, used and closed on one dedicated HandlerThread; every callback
 * exposed to the Activity is posted to the main thread.  The Activity owns CAMERA
 * permission and must call {@link #stop()} from onPause/onDestroy.
 *
 * <p>Threading contract: {@link #start()}, {@link #stop()}, {@link #takePicture()},
 * {@link #setZoom(float)}, {@link #setFlashMode(int)}, {@link #cycleFlash()},
 * {@link #focusAt(float, float)} and all getters are meant to be called on the main
 * thread.  {@code start()} returns false (without callback) unless CAMERA is granted
 * and the TextureView is usable.  {@code takePicture()} returns true only when the
 * capture was accepted; every accepted capture ends in exactly one of
 * onJpegReady / onCaptureFailed (unless the Activity calls stop() in between, in
 * which case no callback is delivered and the temp file is removed).
 */
final class Camera2Engine {
    private static final String TAG = "SignalScope.Camera2";

    static final int FLASH_OFF = 0;
    static final int FLASH_AUTO = 1;
    static final int FLASH_ON = 2;

    private static final long CAPTURE_TIMEOUT_MS = 10000L;
    private static final long FOCUS_RESET_MS = 1500L;
    private static final long OPEN_TIMEOUT_MS = 6000L;
    private static final int JPEG_QUALITY = 95;

    interface Callback {
        void onCameraReady(boolean flashAvailable, float maxZoom);

        void onCameraError(String message);

        void onJpegReady(File jpegFile);

        void onCaptureFailed(String message);
    }

    private final Context ctx;
    private final TextureView previewView;
    private final Callback cb;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();
    private final AtomicLong captureSeq = new AtomicLong();
    private final AtomicInteger stopEpoch = new AtomicInteger();

    /** The live camera session, or null when stopped / after a fatal error. */
    private volatile CameraSession current;
    /** A previous camera thread that may still be closing; joined before the next start. */
    private volatile HandlerThread retiringThread;
    private volatile boolean capturing;
    private volatile float requestedZoom = 1f;
    private volatile float maxZoom = 1f;
    private volatile int flashMode = FLASH_OFF;
    private volatile boolean flashAvailable;
    private volatile int[] previewPx;
    private volatile int[] jpegPx;
    private volatile int sensorRot;
    private volatile Rect activeArray;
    /** Guarded by {@link #lock}. */
    private Pending pending;

    private final CameraCaptureSession.CaptureCallback noopCallback =
            new CameraCaptureSession.CaptureCallback() { };

    private final TextureView.SurfaceTextureListener textureListener =
            new TextureView.SurfaceTextureListener() {
                @Override
                public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
                    CameraSession s = current;
                    if (s != null) s.onSurfaceAvailable(surface);
                }

                @Override
                public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
                    CameraSession s = current;
                    if (s != null) s.onSizeChanged();
                }

                @Override
                public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
                    CameraSession s = current;
                    if (s != null) s.onSurfaceDestroyed();
                    return true;
                }

                @Override
                public void onSurfaceTextureUpdated(SurfaceTexture surface) {
                }
            };

    Camera2Engine(Context ctx, TextureView previewView, Callback cb) {
        this.ctx = ctx;
        this.previewView = previewView;
        this.cb = cb;
    }

    // ------------------------------------------------------------ public API

    /**
     * Starts the back-camera preview.  Idempotent: calling it again while the engine
     * is starting/ready returns true.  If the SurfaceTexture is not available yet the
     * engine waits for the TextureView callback before opening the camera.  Returns
     * false without a callback when CAMERA is not granted or the TextureView is null.
     */
    boolean start() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Log.w(TAG, "start() must be called on the main thread");
            return false;
        }
        if (ctx == null || previewView == null || cb == null) return false;
        if (ctx.checkSelfPermission(Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "start() denied: CAMERA permission not granted");
            return false;
        }
        final CameraSession s;
        synchronized (lock) {
            if (current != null) return true;
            s = new CameraSession();
            current = s;
        }
        // A previous session may still be closing its CameraDevice; wait briefly so
        // the new openCamera does not race it and fail with CAMERA_IN_USE.
        HandlerThread old = retiringThread;
        if (old != null) {
            joinQuietly(old, 1200L);
            if (!old.isAlive()) retiringThread = null;
        }
        s.startThread();
        try {
            previewView.setSurfaceTextureListener(textureListener);
        } catch (Throwable t) {
            Log.w(TAG, "setSurfaceTextureListener failed", t);
        }
        if (previewView.isAvailable()) {
            SurfaceTexture texture = previewView.getSurfaceTexture();
            if (texture != null) {
                s.onSurfaceAvailable(texture);
            } else {
                s.failAsync("预览界面尚未就绪");
            }
        }
        return true;
    }

    /**
     * Releases the camera, ImageReader, session and camera thread.  Idempotent and
     * safe to call even if start() was never called.  No callback is delivered after
     * stop() returns; an in-flight capture is cancelled and its temp file removed.
     */
    void stop() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    stop();
                }
            });
            return;
        }
        stopEpoch.incrementAndGet();
        final CameraSession s;
        File deleteFile = null;
        synchronized (lock) {
            s = current;
            current = null;
            Pending p = pending;
            pending = null;
            capturing = false;
            if (p != null) {
                mainHandler.removeCallbacks(p.timeout);
                if (!p.fileKept.get() && p.finished.compareAndSet(false, true)) {
                    deleteFile = p.file;
                }
            }
        }
        if (deleteFile != null) deleteQuietly(deleteFile);
        if (previewView != null) {
            try {
                previewView.setSurfaceTextureListener(null);
            } catch (Throwable ignored) {
            }
        }
        if (s != null) {
            s.shutdown();
            HandlerThread th = s.thread;
            if (th != null && th.isAlive()) {
                joinQuietly(th, 900L);
                if (th.isAlive()) retiringThread = th;
            }
        }
    }

    /**
     * Requests one JPEG still.  Returns false when the camera is not ready or a
     * capture is already in flight (no callback in that case).  On success the
     * result arrives as onJpegReady(file) or onCaptureFailed(message), on the main
     * thread; a ~10 s watchdog fails a capture whose image never arrives.
     */
    boolean takePicture() {
        final CameraSession s = current;
        if (s == null || !s.ready) return false;
        final Pending p;
        synchronized (lock) {
            if (current != s || !s.ready || capturing || pending != null) return false;
            File dir = ctx.getCacheDir();
            if (dir == null) return false;
            long now = System.currentTimeMillis();
            File file = null;
            for (int attempt = 0; attempt < 32; attempt++) {
                long seq = captureSeq.incrementAndGet();
                File candidate = new File(dir, "wmcap_" + now + "_" + seq + ".jpg");
                if (!candidate.exists()) {
                    file = candidate;
                    break;
                }
            }
            if (file == null) return false;
            p = new Pending(s, file);
            p.timeout = new Runnable() {
                @Override
                public void run() {
                    finishCaptureFailure(p, "拍摄超时，请重试");
                }
            };
            pending = p;
            capturing = true;
        }
        mainHandler.postDelayed(p.timeout, CAPTURE_TIMEOUT_MS);
        boolean posted = s.post(new Runnable() {
            @Override
            public void run() {
                s.captureStill(p);
            }
        });
        if (!posted) {
            // Thread already gone: finish the accepted capture as a failure once.
            finishCaptureFailure(p, "相机已关闭");
        }
        return true;
    }

    /** Current effective zoom in [1, getMaxZoom()]. */
    float getZoom() {
        return Camera2Policy.clampZoom(requestedZoom, maxZoom);
    }

    /** Maximum digital zoom for the current camera: min(available, 8), at least 1. */
    float getMaxZoom() {
        return maxZoom;
    }

    /**
     * Sets the desired zoom (clamped to [1, getMaxZoom()] when read back).  The
     * preview and subsequent still captures use SCALER_CROP_REGION; the capture
     * session is not recreated.  Safe to call before the camera is ready.
     */
    void setZoom(float zoom) {
        float z = Camera2Policy.clampZoom(zoom, Camera2Policy.MAX_ZOOM_CAP);
        if (z == requestedZoom) return;
        requestedZoom = z;
        CameraSession s = current;
        if (s != null) s.requestPreviewRefresh();
    }

    /** Requested flash mode after capability fallback: OFF, AUTO or ON. */
    int getFlashMode() {
        CameraSession s = current;
        if (s != null) return s.effectiveFlashMode();
        return flashAvailable ? flashMode : FLASH_OFF;
    }

    /** True when the back camera has a flash unit. */
    boolean isFlashAvailable() {
        return flashAvailable;
    }

    /**
     * Sets the still-capture flash mode.  Unknown values become OFF; unavailable
     * modes degrade to the nearest supported one (ON -> AUTO -> OFF, AUTO -> OFF).
     */
    void setFlashMode(int mode) {
        if (mode != FLASH_OFF && mode != FLASH_AUTO && mode != FLASH_ON) mode = FLASH_OFF;
        flashMode = mode;
        CameraSession s = current;
        if (s != null) s.requestPreviewRefresh();
    }

    /**
     * Cycles OFF -> AUTO -> ON -> OFF, skipping modes the camera cannot do.  Without
     * a flash unit the mode stays OFF.
     */
    void cycleFlash() {
        CameraSession s = current;
        if (s == null || !s.ready || !s.flashAvailable) {
            flashMode = FLASH_OFF;
            return;
        }
        int cur = s.effectiveFlashMode();
        int next;
        if (cur == FLASH_OFF) {
            if (s.supportsAe(CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)) {
                next = FLASH_AUTO;
            } else if (s.supportsAe(CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)) {
                next = FLASH_ON;
            } else {
                next = FLASH_OFF;
            }
        } else if (cur == FLASH_AUTO) {
            next = s.supportsAe(CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH) ? FLASH_ON : FLASH_OFF;
        } else {
            next = FLASH_OFF;
        }
        setFlashMode(next);
    }

    /**
     * Tap-to-focus / tap-to-meter at {@code (viewX, viewY)} in previewView pixels.
     * The point is mapped through {@link Camera2Policy#focusSensorPoint} into the
     * active array (honouring zoom crop and sensor rotation).  AF and AE regions are
     * updated when the camera supports metering regions; an AF trigger is issued and
     * cancelled after ~1.5 s to restore continuous autofocus.  Ignored while not
     * ready; errors are logged and swallowed.
     */
    void focusAt(float viewX, float viewY) {
        CameraSession s = current;
        if (s == null || !s.ready || previewView == null) return;
        int vw = previewView.getWidth();
        int vh = previewView.getHeight();
        if (vw <= 0 || vh <= 0) return;
        s.requestFocus(viewX, viewY, vw, vh);
    }

    /** Preview stream size in sensor orientation, or null before the camera is opened. */
    int[] getPreviewSize() {
        int[] p = previewPx;
        return p == null ? null : new int[]{p[0], p[1]};
    }

    /** JPEG stream size in sensor orientation, or null before the camera is opened. */
    int[] getJpegSize() {
        int[] p = jpegPx;
        return p == null ? null : new int[]{p[0], p[1]};
    }

    /** Normalized sensor orientation (0/90/180/270), 0 until the camera is opened. */
    int getSensorOrientation() {
        return sensorRot;
    }

    /** True once the repeating preview request is running. */
    boolean isReady() {
        CameraSession s = current;
        return s != null && s.ready;
    }

    /** True between an accepted takePicture() and its terminal callback/stop(). */
    boolean isCapturing() {
        return capturing;
    }

    // ------------------------------------------------------- capture bookkeeping

    /** One accepted still capture; its temp file and single-shot terminal state. */
    static final class Pending {
        final CameraSession session;
        final File file;
        final AtomicBoolean finished = new AtomicBoolean(false);
        final AtomicBoolean fileKept = new AtomicBoolean(false);
        volatile Runnable timeout;

        Pending(CameraSession session, File file) {
            this.session = session;
            this.file = file;
        }
    }

    private Pending pendingFor(CameraSession s) {
        synchronized (lock) {
            return (pending != null && pending.session == s) ? pending : null;
        }
    }

    /** Marks the capture successful and posts onJpegReady (or deletes the file if stopped). */
    private boolean finishCaptureSuccess(final Pending p) {
        synchronized (lock) {
            if (pending != p || p.finished.get()) return false;
            if (!p.finished.compareAndSet(false, true)) return false;
            p.fileKept.set(true);
            pending = null;
            capturing = false;
            mainHandler.removeCallbacks(p.timeout);
        }
        final CameraSession s = p.session;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (current == s) {
                    Log.i(TAG, "jpeg ready: " + p.file.getName()
                            + " (" + p.file.length() + " bytes)");
                    try {
                        cb.onJpegReady(p.file);
                    } catch (Throwable t) {
                        Log.w(TAG, "onJpegReady listener failed", t);
                    }
                } else {
                    deleteQuietly(p.file);
                }
            }
        });
        return true;
    }

    /**
     * Ends a pending capture as failed exactly once: removes the state and temp file,
     * then posts onCaptureFailed on the main thread if the session is still current.
     */
    private boolean finishCaptureFailure(final Pending p, final String message) {
        boolean mine = false;
        boolean delete = false;
        synchronized (lock) {
            if (!p.fileKept.get()) {
                delete = true;
                if (pending == p && !p.finished.get()
                        && p.finished.compareAndSet(false, true)) {
                    pending = null;
                    capturing = false;
                    mainHandler.removeCallbacks(p.timeout);
                    mine = true;
                }
            }
        }
        if (delete) deleteQuietly(p.file);
        if (!mine) return false;
        final CameraSession s = p.session;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (current == s) {
                    try {
                        cb.onCaptureFailed(message);
                    } catch (Throwable t) {
                        Log.w(TAG, "onCaptureFailed listener failed", t);
                    }
                }
            }
        });
        return true;
    }

    /**
     * Called on the camera thread when a session hits a fatal error: clears the
     * session as current (so a later start() can retry), fails any in-flight capture
     * and posts onCameraError.  Suppressed if the Activity already called stop().
     */
    private void onSessionFatal(CameraSession s, final String message) {
        final int epoch = stopEpoch.get();
        Pending failed = null;
        synchronized (lock) {
            if (current == s) current = null;
            if (pending != null && pending.session == s && !pending.fileKept.get()
                    && pending.finished.compareAndSet(false, true)) {
                failed = pending;
                pending = null;
                capturing = false;
                mainHandler.removeCallbacks(failed.timeout);
            }
            if (s.thread != null) retiringThread = s.thread;
        }
        final Pending fp = failed;
        Log.w(TAG, "camera error: " + message);
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                boolean live = stopEpoch.get() == epoch;
                if (fp != null) {
                    deleteQuietly(fp.file);
                    if (live) {
                        try {
                            cb.onCaptureFailed("相机异常");
                        } catch (Throwable t) {
                            Log.w(TAG, "onCaptureFailed listener failed", t);
                        }
                    }
                }
                if (live) {
                    try {
                        cb.onCameraError(message);
                    } catch (Throwable t) {
                        Log.w(TAG, "onCameraError listener failed", t);
                    }
                }
            }
        });
    }

    // ------------------------------------------------------------------ helpers

    @SuppressWarnings("deprecation")
    private int readDisplayRotation() {
        try {
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                int r = wm.getDefaultDisplay().getRotation();
                if (r == Surface.ROTATION_90 || r == Surface.ROTATION_180
                        || r == Surface.ROTATION_270) {
                    return r;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "display rotation unavailable", t);
        }
        return Surface.ROTATION_0;
    }

    private static void joinQuietly(HandlerThread t, long ms) {
        if (t == null) return;
        try {
            t.join(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean contains(int[] values, int value) {
        if (values == null) return false;
        for (int v : values) {
            if (v == value) return true;
        }
        return false;
    }

    private static List<int[]> toPairs(Size[] sizes) {
        List<int[]> list = new ArrayList<int[]>();
        if (sizes != null) {
            for (Size size : sizes) {
                if (size != null) list.add(new int[]{size.getWidth(), size.getHeight()});
            }
        }
        return list;
    }

    private static int clampInt(int value, int lo, int hi) {
        if (value < lo) return lo;
        return value > hi ? hi : value;
    }

    private static void deleteQuietly(File file) {
        if (file == null) return;
        try {
            if (file.exists() && !file.delete() && file.exists()) {
                Log.w(TAG, "could not delete temp file " + file.getName());
            }
        } catch (Throwable t) {
            Log.w(TAG, "could not delete temp file", t);
        }
    }

    // ---------------------------------------------------------- camera session

    /**
     * One start()..stop() lifetime: owns the HandlerThread and all Camera2 objects.
     * Camera2 state below is touched only on that thread; the volatile / atomic
     * fields are the cross-thread handshake.
     */
    private final class CameraSession {
        final HandlerThread thread = new HandlerThread("SignalScope-Camera2");
        volatile Handler handler;
        volatile boolean ready;
        volatile boolean stopped;
        volatile boolean closing;
        volatile SurfaceTexture surfaceTexture;
        final AtomicBoolean refreshScheduled = new AtomicBoolean(false);
        final AtomicBoolean errorReported = new AtomicBoolean(false);

        // Camera-thread confined.
        CameraManager manager;
        CameraDevice device;
        CameraCaptureSession session;
        ImageReader imageReader;
        Surface previewSurface;
        String cameraId;
        boolean opening;
        boolean configured;
        boolean threadQuit;

        int sensorOrientation = 90;
        Rect activeRect;
        int[] previewSize;
        int[] jpegSize;
        boolean flashAvailable;
        int[] supportedAeModes = new int[0];
        int[] supportedAwbModes = new int[0];
        int afMode = CaptureRequest.CONTROL_AF_MODE_OFF;
        boolean afRegionSupported;
        boolean aeRegionSupported;
        boolean aeOnSupported;
        boolean awbAutoSupported;
        MeteringRectangle[] afRegions;
        MeteringRectangle[] aeRegions;

        // ---------------------------------------------------------- lifecycle

        void startThread() {
            thread.start();
            handler = new Handler(thread.getLooper());
        }

        boolean post(Runnable r) {
            Handler h = handler;
            if (h == null) return false;
            try {
                return h.post(r);
            } catch (Throwable t) {
                Log.w(TAG, "camera handler post failed", t);
                return false;
            }
        }

        void failAsync(final String message) {
            post(new Runnable() {
                @Override
                public void run() {
                    handleFatal(message);
                }
            });
        }

        /** Called on the main thread from the TextureView listener or start(). */
        void onSurfaceAvailable(SurfaceTexture st) {
            if (stopped || closing) return;
            surfaceTexture = st;
            post(new Runnable() {
                @Override
                public void run() {
                    openIfNeeded();
                }
            });
        }

        /** Called on the main thread from the TextureView listener. */
        void onSurfaceDestroyed() {
            surfaceTexture = null;
            if (stopped || closing) return;
            post(new Runnable() {
                @Override
                public void run() {
                    handleSurfaceLost();
                }
            });
        }

        /** Called on the main thread from the TextureView listener. */
        void onSizeChanged() {
            if (stopped || closing || current != this) return;
            applyTransform();
        }

        /** Called from stop() on the main thread. */
        void shutdown() {
            stopped = true;
            ready = false;
            closing = true;
            refreshScheduled.set(false);
            Handler h = handler;
            if (h == null) {
                doShutdown();
            } else {
                boolean posted;
                try {
                    posted = h.post(new Runnable() {
                        @Override
                        public void run() {
                            doShutdown();
                        }
                    });
                } catch (Throwable t) {
                    posted = false;
                }
                if (!posted) doShutdown();
            }
        }

        // -------------------------------------------------- camera thread work

        private void openIfNeeded() {
            if (stopped || closing || current != this) return;
            if (opening || device != null || configured || ready) return;
            if (surfaceTexture == null) return; // wait for the TextureView surface
            try {
                if (manager == null) {
                    manager = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
                }
                if (manager == null) {
                    handleFatal("相机服务不可用");
                    return;
                }
                String id = chooseCameraId();
                if (id == null) {
                    handleFatal("未找到后置摄像头");
                    return;
                }
                cameraId = id;
                opening = true;
                scheduleOpenTimeout();
                manager.openCamera(id, deviceCallback, handler);
            } catch (CameraAccessException e) {
                opening = false;
                Log.w(TAG, "openCamera failed", e);
                handleFatal("无法打开相机，请稍后重试");
            } catch (SecurityException e) {
                opening = false;
                Log.w(TAG, "openCamera denied", e);
                handleFatal("未授予相机权限");
            } catch (Throwable t) {
                opening = false;
                Log.w(TAG, "openCamera failed", t);
                handleFatal("无法打开相机，请稍后重试");
            }
        }

        /** First back-facing camera that advertises BACKWARD_COMPATIBLE. */
        private String chooseCameraId() throws CameraAccessException {
            String[] ids = manager.getCameraIdList();
            if (ids == null) return null;
            for (String id : ids) {
                CameraCharacteristics ch = manager.getCameraCharacteristics(id);
                Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
                if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) continue;
                int[] caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
                if (!contains(caps,
                        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)) {
                    continue;
                }
                return id;
            }
            return null;
        }

        private final Runnable openTimeout = new Runnable() {
            @Override
            public void run() {
                if (!opening || device != null || stopped || closing) return;
                Log.w(TAG, "openCamera timed out");
                handleFatal("相机启动超时，请重试");
            }
        };

        private void scheduleOpenTimeout() {
            Handler h = handler;
            if (h != null) {
                h.removeCallbacks(openTimeout);
                h.postDelayed(openTimeout, OPEN_TIMEOUT_MS);
            }
        }

        private void cancelOpenTimeout() {
            Handler h = handler;
            if (h != null) h.removeCallbacks(openTimeout);
        }

        private final CameraDevice.StateCallback deviceCallback =
                new CameraDevice.StateCallback() {
                    @Override
                    public void onOpened(CameraDevice camera) {
                        cancelOpenTimeout();
                        opening = false;
                        if (stopped || closing || current != CameraSession.this) {
                            closeQuietly(camera);
                            releaseCamera();
                            if (stopped || closing) finishThread();
                            return;
                        }
                        if (surfaceTexture == null) {
                            // The TextureView surface disappeared while opening; keep the
                            // thread alive and re-open when a new surface arrives.
                            closeQuietly(camera);
                            releaseCamera();
                            return;
                        }
                        device = camera;
                        try {
                            readCapabilities();
                            postTransformToMain();
                            createPreviewSession();
                        } catch (Throwable t) {
                            Log.w(TAG, "camera configuration failed", t);
                            handleFatal("读取相机参数失败");
                        }
                    }

                    @Override
                    public void onDisconnected(CameraDevice camera) {
                        cancelOpenTimeout();
                        boolean wasCurrent = device == camera || opening;
                        opening = false;
                        if (device == camera) device = null;
                        closeQuietly(camera);
                        if (stopped || closing) {
                            releaseCamera();
                            finishThread();
                            return;
                        }
                        if (!wasCurrent) return; // echo for a device we already released
                        handleFatal("相机连接已断开");
                    }

                    @Override
                    public void onError(CameraDevice camera, int error) {
                        cancelOpenTimeout();
                        boolean wasCurrent = device == camera || opening;
                        opening = false;
                        if (device == camera) device = null;
                        closeQuietly(camera);
                        if (stopped || closing) {
                            releaseCamera();
                            finishThread();
                            return;
                        }
                        if (!wasCurrent) return; // echo for a device we already released
                        handleFatal("相机打开失败（错误码 " + error + "）");
                    }
                };

        /** Reads characteristics, chooses stream sizes and publishes them to the engine. */
        private void readCapabilities() throws CameraAccessException {
            CameraCharacteristics ch = manager.getCameraCharacteristics(cameraId);
            Integer so = ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
            int soDeg = so == null ? 90 : so;

            StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) throw new IllegalStateException("no stream configuration map");
            int[] ps = Camera2Policy.choosePreviewSize(
                    toPairs(map.getOutputSizes(SurfaceTexture.class)));
            int[] js = Camera2Policy.chooseJpegSize(
                    toPairs(map.getOutputSizes(ImageFormat.JPEG)));
            if (ps == null) throw new IllegalStateException("no preview size");
            if (js == null) throw new IllegalStateException("no JPEG size");

            Rect ar = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            if (ar == null || ar.width() <= 0 || ar.height() <= 0) {
                ar = new Rect(0, 0, ps[0], ps[1]);
            }
            Float rawMax = ch.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            float mz = Camera2Policy.clampZoom(Camera2Policy.MAX_ZOOM_CAP,
                    rawMax == null ? 1f : rawMax);
            Boolean fa = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
            boolean flash = fa != null && fa.booleanValue();

            int[] afModes = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
            int af = CaptureRequest.CONTROL_AF_MODE_OFF;
            if (contains(afModes, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)) {
                af = CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE;
            } else if (contains(afModes, CaptureRequest.CONTROL_AF_MODE_AUTO)) {
                af = CaptureRequest.CONTROL_AF_MODE_AUTO;
            }

            int[] aeModes = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES);
            if (aeModes == null) aeModes = new int[0];
            int[] awbModes = ch.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES);
            if (awbModes == null) awbModes = new int[0];
            Integer maxAf = ch.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
            Integer maxAe = ch.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
            int afRegionCount = maxAf == null ? 0 : maxAf;
            int aeRegionCount = maxAe == null ? 0 : maxAe;

            sensorOrientation = Camera2Policy.previewRotationDegrees(soDeg);
            activeRect = ar;
            previewSize = ps;
            jpegSize = js;
            flashAvailable = flash;
            supportedAeModes = aeModes;
            supportedAwbModes = awbModes;
            afMode = af;
            afRegionSupported = afRegionCount > 0 && af != CaptureRequest.CONTROL_AF_MODE_OFF;
            aeRegionSupported = aeRegionCount > 0;
            aeOnSupported = contains(aeModes, CaptureRequest.CONTROL_AE_MODE_ON);
            awbAutoSupported = contains(awbModes, CaptureRequest.CONTROL_AWB_MODE_AUTO);
            afRegions = null;
            aeRegions = null;

            // Publish so getters, getZoom()/getMaxZoom() and getFlashMode() are valid.
            Camera2Engine.this.previewPx = new int[]{ps[0], ps[1]};
            Camera2Engine.this.jpegPx = new int[]{js[0], js[1]};
            Camera2Engine.this.sensorRot = sensorOrientation;
            Camera2Engine.this.activeArray = ar;
            Camera2Engine.this.maxZoom = mz;
            Camera2Engine.this.flashAvailable = flash;
            Log.i(TAG, "camera " + cameraId + " sensor=" + soDeg
                    + " preview=" + ps[0] + "x" + ps[1]
                    + " jpeg=" + js[0] + "x" + js[1]
                    + " active=" + ar.toShortString()
                    + " maxZoom=" + mz + " flash=" + flash
                    + " afMode=" + af + " afRegions=" + afRegionCount
                    + " aeRegions=" + aeRegionCount);
        }

        private void createPreviewSession() {
            SurfaceTexture st = surfaceTexture;
            if (st == null || device == null || stopped || closing) return;
            try {
                st.setDefaultBufferSize(previewSize[0], previewSize[1]);
                Surface surface = new Surface(st);
                previewSurface = surface;
                ImageReader reader = ImageReader.newInstance(
                        jpegSize[0], jpegSize[1], ImageFormat.JPEG, 2);
                imageReader = reader;
                reader.setOnImageAvailableListener(imageListener, handler);
                initMeteringRegion();
                List<Surface> outputs = new ArrayList<Surface>(2);
                outputs.add(surface);
                outputs.add(reader.getSurface());
                device.createCaptureSession(outputs, sessionCallback, handler);
            } catch (Throwable t) {
                Log.w(TAG, "createCaptureSession failed", t);
                handleFatal("无法创建相机预览");
            }
        }

        private final CameraCaptureSession.StateCallback sessionCallback =
                new CameraCaptureSession.StateCallback() {
                    @Override
                    public void onConfigured(CameraCaptureSession cs) {
                        if (stopped || closing || current != CameraSession.this
                                || surfaceTexture == null) {
                            closeQuietly(cs);
                            releaseCamera();
                            if (stopped || closing) finishThread();
                            return;
                        }
                        session = cs;
                        configured = true;
                        try {
                            setRepeatingPreview();
                        } catch (Throwable t) {
                            Log.w(TAG, "setRepeatingRequest failed", t);
                            handleFatal("无法启动相机预览");
                            return;
                        }
                        ready = true;
                        Log.i(TAG, "camera ready");
                        postTransformToMain();
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (current == CameraSession.this) {
                                    try {
                                        cb.onCameraReady(flashAvailable, maxZoom);
                                    } catch (Throwable t) {
                                        Log.w(TAG, "onCameraReady listener failed", t);
                                    }
                                }
                            }
                        });
                    }

                    @Override
                    public void onConfigureFailed(CameraCaptureSession cs) {
                        if (stopped || closing) {
                            releaseCamera();
                            finishThread();
                            return;
                        }
                        handleFatal("相机预览配置失败");
                    }
                };

        /** Builds a TEMPLATE_PREVIEW request for the current zoom / AF / AE regions. */
        private CaptureRequest.Builder buildPreviewBuilder() throws CameraAccessException {
            if (device == null || previewSurface == null) {
                throw new IllegalStateException("preview surface not ready");
            }
            CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            b.addTarget(previewSurface);
            b.set(CaptureRequest.CONTROL_AF_MODE, afMode);
            if (aeOnSupported) {
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            } else if (contains(supportedAeModes, CaptureRequest.CONTROL_AE_MODE_OFF)) {
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
            }
            if (awbAutoSupported) {
                b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO);
            }
            b.set(CaptureRequest.SCALER_CROP_REGION, currentCropRect());
            if (afRegionSupported && afRegions != null && afRegions.length > 0) {
                b.set(CaptureRequest.CONTROL_AF_REGIONS, afRegions);
            }
            if (aeRegionSupported && aeRegions != null && aeRegions.length > 0) {
                b.set(CaptureRequest.CONTROL_AE_REGIONS, aeRegions);
            }
            return b;
        }

        private void setRepeatingPreview() throws CameraAccessException {
            if (session == null) throw new IllegalStateException("capture session not ready");
            session.setRepeatingRequest(buildPreviewBuilder().build(), noopCallback, handler);
        }

        /** Current zoom crop in SCALER_CROP_REGION coordinates (absolute active array). */
        private Rect currentCropRect() {
            if (activeRect == null) return new Rect(0, 0, 1, 1);
            int[] c = Camera2Policy.zoomCropRect(getZoom(), activeRect.width(), activeRect.height());
            return new Rect(activeRect.left + c[0], activeRect.top + c[1],
                    activeRect.left + c[2], activeRect.top + c[3]);
        }

        private void initMeteringRegion() {
            if (activeRect == null) return;
            setMeteringRegionAt(activeRect.left + activeRect.width() / 2,
                    activeRect.top + activeRect.height() / 2);
        }

        /**
         * Builds a square metering region (10% of the shorter crop side, weight 1000)
         * centred on (cx, cy), clamped inside the current crop region.  Updates the
         * AF and/or AE region arrays according to capability.
         */
        private void setMeteringRegionAt(int cx, int cy) {
            if (activeRect == null || (!afRegionSupported && !aeRegionSupported)) return;
            Rect crop = currentCropRect();
            cx = clampInt(cx, crop.left, crop.right - 1);
            cy = clampInt(cy, crop.top, crop.bottom - 1);
            int side = Math.max(2, Math.min(crop.width(), crop.height()) / 10);
            int half = Math.max(1, side / 2);
            int l = clampInt(cx - half, crop.left, crop.right - 1);
            int t = clampInt(cy - half, crop.top, crop.bottom - 1);
            int r = clampInt(cx + half, l + 1, crop.right);
            int b = clampInt(cy + half, t + 1, crop.bottom);
            MeteringRectangle mr = new MeteringRectangle(l, t, r - l, b - t,
                    MeteringRectangle.METERING_WEIGHT_MAX);
            if (afRegionSupported) afRegions = new MeteringRectangle[]{mr};
            if (aeRegionSupported) aeRegions = new MeteringRectangle[]{mr};
        }

        // ------------------------------------------------------- zoom / flash

        void requestPreviewRefresh() {
            if (stopped || closing) return;
            if (!refreshScheduled.compareAndSet(false, true)) return;
            boolean posted;
            try {
                posted = post(new Runnable() {
                    @Override
                    public void run() {
                        refreshScheduled.set(false);
                        refreshPreview();
                    }
                });
            } catch (Throwable t) {
                posted = false;
            }
            if (!posted) refreshScheduled.set(false);
        }

        /**
         * Re-sends the repeating preview request with the current zoom crop, flash
         * state and metering regions.  Does not recreate the session.
         */
        private void refreshPreview() {
            if (stopped || closing || !configured || session == null || device == null) return;
            try {
                // Keep a previous tap region inside the new (possibly smaller) crop.
                int cx = -1;
                int cy = -1;
                if (afRegions != null && afRegions.length > 0) {
                    cx = afRegions[0].getX() + afRegions[0].getWidth() / 2;
                    cy = afRegions[0].getY() + afRegions[0].getHeight() / 2;
                } else if (aeRegions != null && aeRegions.length > 0) {
                    cx = aeRegions[0].getX() + aeRegions[0].getWidth() / 2;
                    cy = aeRegions[0].getY() + aeRegions[0].getHeight() / 2;
                }
                if (cx >= 0 && activeRect != null) setMeteringRegionAt(cx, cy);
                setRepeatingPreview();
            } catch (Throwable t) {
                Log.w(TAG, "refresh preview failed", t);
                if (!closing && current == this) handleFatal("相机预览刷新失败");
            }
        }

        int effectiveFlashMode() {
            if (!flashAvailable) return FLASH_OFF;
            int m = flashMode;
            if (m == FLASH_AUTO) {
                return supportsAe(CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)
                        ? FLASH_AUTO : FLASH_OFF;
            }
            if (m == FLASH_ON) {
                if (supportsAe(CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)) return FLASH_ON;
                if (supportsAe(CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)) return FLASH_AUTO;
                return FLASH_OFF;
            }
            return FLASH_OFF;
        }

        boolean supportsAe(int mode) {
            return contains(supportedAeModes, mode);
        }

        // --------------------------------------------------------------- focus

        void requestFocus(final float viewX, final float viewY,
                          final int viewW, final int viewH) {
            post(new Runnable() {
                @Override
                public void run() {
                    doFocus(viewX, viewY, viewW, viewH);
                }
            });
        }

        private void doFocus(float viewX, float viewY, int viewW, int viewH) {
            if (stopped || closing || !configured || session == null
                    || previewSize == null || activeRect == null) {
                return;
            }
            try {
                int[] cropArr = Camera2Policy.zoomCropRect(getZoom(),
                        activeRect.width(), activeRect.height());
                int[] pt = Camera2Policy.focusSensorPoint(viewX, viewY, viewW, viewH,
                        previewSize[0], previewSize[1],
                        activeRect.width(), activeRect.height(),
                        Camera2Policy.previewRotationDegrees(sensorOrientation), cropArr);
                if (pt == null) return;
                int cx = activeRect.left + pt[0];
                int cy = activeRect.top + pt[1];
                boolean canAf = afMode != CaptureRequest.CONTROL_AF_MODE_OFF;
                if (!canAf && !aeRegionSupported) return;
                if (afRegionSupported || aeRegionSupported) {
                    // Move the AF/AE metering regions to the tap point (within the crop).
                    setMeteringRegionAt(cx, cy);
                    setRepeatingPreview();
                }
                if (canAf) {
                    // Even when the camera reports no metering-region support, an AF
                    // trigger still gives centre autofocus; then restore continuous AF.
                    Handler h = handler;
                    if (h != null) h.removeCallbacks(focusResetRunnable);
                    sendAfTrigger(CaptureRequest.CONTROL_AF_TRIGGER_START);
                    if (h != null) h.postDelayed(focusResetRunnable, FOCUS_RESET_MS);
                }
            } catch (Throwable t) {
                Log.w(TAG, "focusAt failed", t);
            }
        }

        private final Runnable focusResetRunnable = new Runnable() {
            @Override
            public void run() {
                if (stopped || closing || !configured || session == null) return;
                try {
                    sendAfTrigger(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
                    setRepeatingPreview();
                } catch (Throwable t) {
                    Log.w(TAG, "AF reset failed", t);
                }
            }
        };

        private void sendAfTrigger(int trigger) {
            try {
                if (session == null || device == null || previewSurface == null) return;
                CaptureRequest.Builder b = buildPreviewBuilder();
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, trigger);
                session.capture(b.build(), noopCallback, handler);
            } catch (Throwable t) {
                Log.w(TAG, "AF trigger " + trigger + " failed", t);
            }
        }

        // -------------------------------------------------------------- stills

        void captureStill(final Pending p) {
            if (stopped || closing || current != this || session == null
                    || !configured || device == null || imageReader == null) {
                finishCaptureFailure(p, "相机尚未就绪");
                return;
            }
            try {
                // Drop any stale image left over from an earlier timed-out request so
                // it cannot be mistaken for this capture.
                drainImages();
                Log.i(TAG, "takePicture file=" + p.file.getName()
                        + " zoom=" + getZoom() + " flash=" + effectiveFlashMode());
                CaptureRequest.Builder b =
                        device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
                b.addTarget(imageReader.getSurface());
                b.set(CaptureRequest.CONTROL_AF_MODE, afMode);
                applyCaptureFlash(b);
                b.set(CaptureRequest.SCALER_CROP_REGION, currentCropRect());
                b.set(CaptureRequest.JPEG_ORIENTATION,
                        Camera2Policy.jpegOrientationDegrees(sensorOrientation));
                b.set(CaptureRequest.JPEG_QUALITY, (byte) JPEG_QUALITY);
                if (afRegionSupported && afRegions != null && afRegions.length > 0) {
                    b.set(CaptureRequest.CONTROL_AF_REGIONS, afRegions);
                }
                if (aeRegionSupported && aeRegions != null && aeRegions.length > 0) {
                    b.set(CaptureRequest.CONTROL_AE_REGIONS, aeRegions);
                }
                session.capture(b.build(), new CameraCaptureSession.CaptureCallback() {
                    @Override
                    public void onCaptureFailed(CameraCaptureSession cs,
                                                CaptureRequest request, CaptureFailure failure) {
                        Log.w(TAG, "still capture failed, reason=" + failure.getReason());
                        finishCaptureFailure(p, "请重试");
                    }
                }, handler);
            } catch (CameraAccessException e) {
                Log.w(TAG, "takePicture failed", e);
                finishCaptureFailure(p, "请稍后重试");
            } catch (Throwable t) {
                Log.w(TAG, "takePicture failed", t);
                finishCaptureFailure(p, "请重试");
            }
        }

        /**
         * Still-capture AE/flash: OFF -> AE_MODE_ON; AUTO -> AE_MODE_ON_AUTO_FLASH +
         * FLASH_MODE_SINGLE; ON -> AE_MODE_ON_ALWAYS_FLASH + FLASH_MODE_SINGLE.  Modes
         * the camera does not list are downgraded (the effective flash mode already
         * accounts for that); the fallback never sets FLASH_MODE_SINGLE without a
         * supported flash AE mode, and at worst uses plain AE_MODE_ON (flash off).
         */
        private void applyCaptureFlash(CaptureRequest.Builder b) {
            int mode = effectiveFlashMode();
            int aeMode = -1;
            boolean single = false;
            if (mode == FLASH_ON && flashAvailable && supportsAe(CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)) {
                aeMode = CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH;
                single = true;
            } else if (mode == FLASH_AUTO && flashAvailable && supportsAe(CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)) {
                aeMode = CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH;
                single = true;
            }
            if (aeMode == -1) {
                if (aeOnSupported) {
                    aeMode = CaptureRequest.CONTROL_AE_MODE_ON;
                } else if (contains(supportedAeModes, CaptureRequest.CONTROL_AE_MODE_OFF)) {
                    aeMode = CaptureRequest.CONTROL_AE_MODE_OFF;
                }
            }
            if (aeMode != -1) b.set(CaptureRequest.CONTROL_AE_MODE, aeMode);
            if (single) {
                b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_SINGLE);
            } else {
                b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF);
            }
        }

        private void drainImages() {
            ImageReader r = imageReader;
            if (r == null) return;
            try {
                Image stale = r.acquireNextImage();
                while (stale != null) {
                    try {
                        stale.close();
                    } catch (Throwable ignored) {
                    }
                    stale = r.acquireNextImage();
                }
            } catch (Throwable t) {
                Log.w(TAG, "draining stale images failed", t);
            }
        }

        private final ImageReader.OnImageAvailableListener imageListener =
                new ImageReader.OnImageAvailableListener() {
                    @Override
                    public void onImageAvailable(ImageReader reader) {
                        Pending p = pendingFor(CameraSession.this);
                        Image image = null;
                        byte[] bytes = null;
                        try {
                            image = reader.acquireNextImage();
                            if (image == null) return;
                            if (p == null || p.finished.get()) {
                                return; // late/stale image: finally closes it and drops it
                            }
                            if (image.getFormat() != ImageFormat.JPEG) {
                                Log.w(TAG, "unexpected image format " + image.getFormat());
                                finishCaptureFailure(p, "图像格式异常");
                                p = null;
                                return;
                            }
                            Image.Plane[] planes = image.getPlanes();
                            if (planes == null || planes.length == 0 || planes[0] == null) {
                                finishCaptureFailure(p, "图像数据为空");
                                p = null;
                                return;
                            }
                            ByteBuffer buffer = planes[0].getBuffer();
                            if (buffer == null || buffer.remaining() <= 0) {
                                finishCaptureFailure(p, "图像数据为空");
                                p = null;
                                return;
                            }
                            bytes = new byte[buffer.remaining()];
                            buffer.get(bytes);
                        } catch (Throwable t) {
                            Log.w(TAG, "reading JPEG image failed", t);
                            if (p != null) finishCaptureFailure(p, "请重试");
                            return;
                        } finally {
                            if (image != null) {
                                try {
                                    image.close();
                                } catch (Throwable t) {
                                    Log.w(TAG, "closing image failed", t);
                                }
                            }
                        }
                        if (p == null || bytes == null || bytes.length == 0) {
                            if (p != null) finishCaptureFailure(p, "图像数据为空");
                            return;
                        }
                        // File IO stays on the camera background thread.
                        FileOutputStream out = null;
                        boolean ok = false;
                        try {
                            out = new FileOutputStream(p.file);
                            out.write(bytes);
                            out.flush();
                            ok = true;
                        } catch (Throwable t) {
                            Log.w(TAG, "writing JPEG file failed", t);
                        } finally {
                            if (out != null) {
                                try {
                                    out.close();
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                        if (!ok) {
                            finishCaptureFailure(p, "无法保存照片，请检查存储空间");
                            return;
                        }
                        if (!finishCaptureSuccess(p)) {
                            // A timeout/stop already ended this capture; remove our file
                            // unless a successful delivery owns it.
                            if (!p.fileKept.get()) deleteQuietly(p.file);
                        }
                    }
                };

        // --------------------------------------------------- transform / error

        /** Posts applyTransform() to the main thread for this live session. */
        void postTransformToMain() {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (current == CameraSession.this && !stopped) applyTransform();
                }
            });
        }

        /**
         * Full-screen portrait center-crop for the TextureView.  On the portrait-locked
         * Activity (display rotation ROTATION_0) the camera service has already applied
         * the SENSOR_ORIENTATION buffer transform, so TextureView content is upright in
         * the natural orientation; TextureView stretches that content to the view, so a
         * uniform cover-scale about the centre gives an undistorted center-cropped
         * full-screen preview.  Non-zero display rotations are handled as a fallback
         * (not exercised by the portrait-locked Activity).
         */
        private void applyTransform() {
            if (previewView == null || previewSize == null) return;
            int vw = previewView.getWidth();
            int vh = previewView.getHeight();
            if (vw <= 0 || vh <= 0) return;
            int pw = previewSize[0];
            int ph = previewSize[1];
            int rot = Camera2Policy.previewRotationDegrees(sensorOrientation);
            boolean swapped = rot == 90 || rot == 270;
            float cw = swapped ? ph : pw; // upright content size in natural orientation
            float ch = swapped ? pw : ph;
            float cx = vw / 2f;
            float cy = vh / 2f;
            int displayRot = readDisplayRotation();
            Matrix matrix = new Matrix();
            if (displayRot == Surface.ROTATION_90 || displayRot == Surface.ROTATION_270) {
                RectF viewRect = new RectF(0, 0, vw, vh);
                RectF bufferRect = new RectF(0, 0, ph, pw);
                bufferRect.offset(cx - bufferRect.centerX(), cy - bufferRect.centerY());
                matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL);
                float scale = Math.max((float) vh / ph, (float) vw / pw);
                matrix.postScale(scale, scale, cx, cy);
                matrix.postRotate(90 * (displayRot - 2), cx, cy);
            } else {
                float s = Math.max(vw / cw, vh / ch);
                matrix.postScale(s * cw / vw, s * ch / vh, cx, cy);
                if (displayRot == Surface.ROTATION_180) matrix.postRotate(180f, cx, cy);
                Log.i(TAG, "preview transform: view=" + vw + "x" + vh
                        + " content=" + (int) cw + "x" + (int) ch
                        + " scale=(" + (s * cw / vw) + "," + (s * ch / vh) + ")"
                        + " displayRot=" + displayRot);
            }
            previewView.setTransform(matrix);
        }

        /**
         * SurfaceTexture went away: tear the camera down but keep the thread alive so a
         * later onSurfaceTextureAvailable can re-open.  A capture in flight is failed.
         */
        private void handleSurfaceLost() {
            if (stopped || closing) return;
            if (opening && device == null) return; // onOpened sees surfaceTexture == null
            Pending p = pendingFor(this);
            if (p != null) finishCaptureFailure(p, "已取消");
            releaseCamera();
        }

        /**
         * Fatal error on this session: report once, release everything and quit the
         * thread (or let an in-flight openCamera callback do the final close/quit).
         */
        private void handleFatal(final String message) {
            if (stopped || closing) return;
            if (!errorReported.compareAndSet(false, true)) return;
            if (current != this) {
                closing = true;
                releaseCamera();
                finishThread();
                return;
            }
            closing = true;
            ready = false;
            boolean openStillPending = opening && device == null;
            onSessionFatal(this, message);
            releaseCamera();
            if (openStillPending) return;
            finishThread();
        }

        /**
         * stop() on the camera thread: close everything and quit, unless an openCamera
         * call is still in flight (its callback will close the late device and quit).
         */
        private void doShutdown() {
            if (opening && device == null) return;
            releaseCamera();
            finishThread();
        }

        /** Closes session, ImageReader, preview Surface and CameraDevice (camera thread). */
        private void releaseCamera() {
            ready = false;
            configured = false;
            afRegions = null;
            aeRegions = null;
            Handler h = handler;
            if (h != null) {
                h.removeCallbacks(focusResetRunnable);
                h.removeCallbacks(openTimeout);
            }
            CameraCaptureSession cs = session;
            session = null;
            if (cs != null) {
                try {
                    cs.close();
                } catch (Throwable t) {
                    Log.w(TAG, "closing capture session failed", t);
                }
            }
            ImageReader r = imageReader;
            imageReader = null;
            if (r != null) {
                try {
                    r.setOnImageAvailableListener(null, null);
                } catch (Throwable ignored) {
                }
                try {
                    r.close();
                } catch (Throwable t) {
                    Log.w(TAG, "closing ImageReader failed", t);
                }
            }
            Surface ps = previewSurface;
            previewSurface = null;
            if (ps != null) {
                try {
                    ps.release();
                } catch (Throwable ignored) {
                }
            }
            CameraDevice d = device;
            device = null;
            if (d != null) {
                try {
                    d.close();
                } catch (Throwable t) {
                    Log.w(TAG, "closing camera failed", t);
                }
            }
        }

        /** Quits this session's thread safely (idempotent, callable from that thread). */
        private void finishThread() {
            if (threadQuit) return;
            threadQuit = true;
            ready = false;
            Handler h = handler;
            if (h != null) h.removeCallbacksAndMessages(null);
            try {
                thread.quitSafely();
            } catch (Throwable t) {
                Log.w(TAG, "quitSafely failed", t);
            }
        }

        private void closeQuietly(CameraDevice camera) {
            if (camera == null) return;
            try {
                camera.close();
            } catch (Throwable t) {
                Log.w(TAG, "closing camera failed", t);
            }
        }

        private void closeQuietly(CameraCaptureSession cs) {
            if (cs == null) return;
            try {
                cs.close();
            } catch (Throwable t) {
                Log.w(TAG, "closing capture session failed", t);
            }
        }
    }
}
