package com.xinhaoshaobin.app.publicedition;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;

import java.util.List;

/** Keeps the shared dual-SIM SignalEngine alive while a slot, track or indoor collection lease exists. */
public class SignalCollectionService extends Service {
    private static final String TAG = SignalEngine.TAG;
    private static final String CHANNEL = "signal_collect";
    private static final int NOTIF_ID = 4101;
    private static final long TRACK_SAMPLE_MS = 1000L;
    /** A fix older than this must never be replayed as a fresh track sample. */
    static final long MAX_FIX_AGE_MS = 3000L;
    /** Maximum allowed age difference between the GPS fix and the RF sample it is paired with. */
    static final long MAX_SIGNAL_FIX_SKEW_MS = 1500L;
    /** Renewed on every sample; if the sampler dies the wake lock expires on its own. */
    static final long WAKE_TIMEOUT_MS = 15_000L;

    private Handler handler;
    private LocationManager locationManager;
    private Location lastFix;
    private boolean locationUpdates;
    /** Bit mask of providers currently registered: 1 = GPS, 2 = NETWORK. */
    private int registeredMask;
    private PowerManager.WakeLock trackWake;
    private long locationRun = -1L;
    private long locationWarnedRun = -1L;
    private boolean destroyed;
    /** Latest accepted fix, readable by the visible TrackActivity (service is the sole locator while recording). */
    private static volatile Location latestFix;

    private final LocationListener locationListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location location) {
            offerFix(location);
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
    };

    /**
     * The single track sampler.  It runs in this foreground service rather than in
     * TrackActivity, so the 1 Hz sampling continues after Back to the main page and
     * after Home.  The activity only holds/releases the "track_record" lease and
     * redraws the list of samples.
     */
    private final Runnable trackSampler = new Runnable() {
        @Override
        public void run() {
            try {
                TrackRecorder rec = TrackRecorder.shared(getApplicationContext());
                long run = rec.recordingRun();
                if (run >= 0L) {
                    if (rec.limitReached()) {
                        // 20k cap: keep the recorded points untouched, stop the expensive
                        // keepalives and sampling.  The UI shows the "full" warning until
                        // the user exports and clears.
                        releaseTrackWake();
                        stopLocation();
                    } else {
                        if (locationRun != run) {
                            stopLocation();
                            locationRun = run;
                        }
                        long nowElapsed = SystemClock.elapsedRealtimeNanos();
                        long nowWall = System.currentTimeMillis();
                        if (lastFix != null && !fixFresh(lastFix.getElapsedRealtimeNanos(),
                                lastFix.getTime(), nowElapsed, nowWall)) {
                            // GPS went quiet (tunnel/indoors): do not copy the old fix with
                            // a new System.currentTimeMillis() timestamp every second.
                            lastFix = null;
                        }
                        if (!ensureLocation()) {
                            // Permission revoked or both providers disabled: release the
                            // wake lock, stop recording and release the FGS lease instead
                            // of sampling nothing while pretending to record.
                            releaseTrackWake();
                            stopLocation();
                            rec.stop();
                            SignalEngine.get(getApplicationContext()).release("track_record");
                            if (locationWarnedRun != run) {
                                locationWarnedRun = run;
                                Toast.makeText(getApplicationContext(),
                                        "\u5b9a\u4f4d\u6743\u9650\u5df2\u5931\u6548\u6216\u5b9a\u4f4d\u5df2\u5173\u95ed\uff0c\u5df2\u505c\u6b62\u8f68\u8ff9\u8bb0\u5f55",
                                        Toast.LENGTH_LONG).show();
                            }
                        } else {
                            ensureTrackWake();
                            SignalEngine engine = SignalEngine.get(getApplicationContext());
                            long fixElapsedMs = fixElapsedMsOf(lastFix, nowElapsed, nowWall);
                            CellReader.Slot s = pickTrackSlot(engine.snapshotSlots(),
                                    nowElapsed / 1_000_000L, fixElapsedMs);
                            if (lastFix != null) {
                                rec.offer(pointOf(s, lastFix, nowElapsed / 1_000_000L,
                                        fixElapsedMs), run,
                                        lastFix.getElapsedRealtimeNanos(), lastFix.getTime());
                            }
                        }
                    }
                } else {
                    releaseTrackWake();
                    stopLocation();
                }
            } catch (Throwable t) {
                Log.w(TAG, "track sampler failed", t);
            }
            if (!destroyed && handler != null) {
                handler.postDelayed(this, TRACK_SAMPLE_MS);
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL,
                        "信号采集", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("双卡独立采集信号，保持卡槽、轨迹与室内测试及时更新");
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        }
        handler = new Handler(Looper.getMainLooper());
        handler.postDelayed(trackSampler, TRACK_SAMPLE_MS);
    }

    /** A partial wake lock also keeps OEM background-freeze heuristics from suspending us. */
    private void ensureTrackWake() {
        if (trackWake == null) {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null) {
                return;
            }
            trackWake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SignalScope:track");
            trackWake.setReferenceCounted(false);
        }
        // Always renew with a timeout. If the sampler dies or is killed the wake lock
        // expires within WAKE_TIMEOUT_MS instead of being held forever.
        trackWake.acquire(WAKE_TIMEOUT_MS);
    }

    private void releaseTrackWake() {
        if (trackWake != null && trackWake.isHeld()) {
            trackWake.release();
        }
    }

    /**
     * Registers location updates only while a recording is active and location is
     * actually available. Returns false when permission is missing or both providers
     * are disabled, so the caller can stop recording instead of holding a wake lock
     * for nothing.
     */
    private boolean ensureLocation() {
        boolean fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        boolean coarse = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        if (!fine && !coarse) {
            stopLocation();
            return false;
        }
        if (locationManager == null) {
            locationManager = (LocationManager) getSystemService(LOCATION_SERVICE);
        }
        if (locationManager == null) {
            return false;
        }
        boolean gpsOn = false;
        boolean netOn = false;
        try {
            gpsOn = fine && locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER);
            netOn = locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
        } catch (Throwable t) {
            Log.w(TAG, "location provider state failed", t);
        }
        int want = (gpsOn ? 1 : 0) | (netOn ? 2 : 0);
        if (want == 0) {
            stopLocation();
            return false;
        }
        if (locationUpdates && registeredMask == want) {
            return true;
        }
        if (locationUpdates) {
            // The provider set changed: drop the old registrations and re-add below.
            stopLocationUpdates();
        }
        int mask = 0;
        if (gpsOn && requestUpdates(LocationManager.GPS_PROVIDER)) {
            mask |= 1;
        }
        if (netOn && requestUpdates(LocationManager.NETWORK_PROVIDER)) {
            mask |= 2;
        }
        registeredMask = mask;
        locationUpdates = mask != 0;
        return locationUpdates;
    }

    /** One provider per try/catch so a GPS failure cannot skip the NETWORK fallback. */
    private boolean requestUpdates(String provider) {
        try {
            locationManager.requestLocationUpdates(provider, 1000L, 0f,
                    locationListener, Looper.getMainLooper());
            Location known = locationManager.getLastKnownLocation(provider);
            offerFix(known);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "track location request failed provider=" + provider, t);
            return false;
        }
    }

    private void stopLocationUpdates() {
        registeredMask = 0;
        if (!locationUpdates || locationManager == null) {
            locationUpdates = false;
            return;
        }
        try {
            locationManager.removeUpdates(locationListener);
        } catch (Throwable ignored) {
        }
        locationUpdates = false;
    }

    private void stopLocation() {
        stopLocationUpdates();
        lastFix = null;
        latestFix = null;
        locationRun = -1L;
    }

    private void offerFix(Location location) {
        if (location == null || locationRun < 0L
                || locationRun != TrackRecorder.shared(getApplicationContext()).recordingRun()) {
            return;
        }
        long nowElapsed = SystemClock.elapsedRealtimeNanos();
        long nowWall = System.currentTimeMillis();
        if (!fixFresh(location.getElapsedRealtimeNanos(), location.getTime(),
                nowElapsed, nowWall)) {
            return;
        }
        if (lastFix != null && !fixNewer(location.getElapsedRealtimeNanos(), location.getTime(),
                lastFix.getElapsedRealtimeNanos(), lastFix.getTime())) {
            return;
        }
        lastFix = new Location(location);
        latestFix = new Location(lastFix);
    }

    /** Latest accepted fix for the visible track page; null when location is not running. */
    static Location latestFix() {
        Location l = latestFix;
        return l == null ? null : new Location(l);
    }

    /** Elapsed-realtime ms of a fix, estimating from wall time if the provider omitted it. */
    static long fixElapsedMsOf(Location fix, long nowElapsedNs, long nowWallMs) {
        if (fix == null) {
            return -1L;
        }
        long elapsedNs = fix.getElapsedRealtimeNanos();
        if (elapsedNs > 0L) {
            return elapsedNs / 1_000_000L;
        }
        long ageMs = Math.max(0L, nowWallMs - fix.getTime());
        return Math.max(0L, nowElapsedNs / 1_000_000L - ageMs);
    }

    /** Pure age test (elapsedRealtimeNanos is preferred; wall time is the fallback). */
    static boolean fixFresh(long fixElapsedNs, long fixWallMs,
                            long nowElapsedNs, long nowWallMs) {
        long ageMs = fixElapsedNs > 0
                ? (nowElapsedNs - fixElapsedNs) / 1_000_000L
                : nowWallMs - fixWallMs;
        return fixElapsedNs > 0 || fixWallMs > 0
                ? ageMs <= MAX_FIX_AGE_MS && ageMs >= -MAX_FIX_AGE_MS
                : false;
    }

    /** Pure ordering test; a late-arriving older network fix must not replace a GPS fix. */
    static boolean fixNewer(long newElapsedNs, long newWallMs,
                            long oldElapsedNs, long oldWallMs) {
        if (newElapsedNs > 0 && oldElapsedNs > 0) {
            return newElapsedNs > oldElapsedNs;
        }
        return newWallMs > oldWallMs;
    }

    static boolean hasFreshTrackSignal(CellReader.Slot s, long nowElapsedMs) {
        return s != null && s.present && s.hasCell && s.rsrp != CellReader.NA
                && SignalEngine.measurementAgeMs(s.measurementElapsedRealtimeMs, nowElapsedMs)
                < SignalEngine.UI_STALE_MS;
    }

    /**
     * P2-16: the RF sample must also be close in time to the fix it is paired with.
     * A 2.9 s old signal paired with a brand-new fix would put the RSRP ~100 m away
     * at driving speed; require |fixElapsed - measurementElapsed| within the skew budget.
     */
    static boolean signalAlignedWithFix(CellReader.Slot s, long nowElapsedMs, long fixElapsedMs) {
        if (!hasFreshTrackSignal(s, nowElapsedMs)) {
            return false;
        }
        if (fixElapsedMs <= 0L || s.measurementElapsedRealtimeMs <= 0L) {
            return false;
        }
        return Math.abs(fixElapsedMs - s.measurementElapsedRealtimeMs)
                <= MAX_SIGNAL_FIX_SKEW_MS;
    }

    /**
     * P2-17: previously the default-data SIM was always paired even when its reading
     * was stale while the other SIM was fresh. Now only slots with a fresh, time-aligned
     * measurement can contribute RF fields (default-data preferred among them). If none
     * qualifies, fall back to the old stable pick so the position is still recorded,
     * marked {@code stale=1} by {@link #pointOf}.
     */
    static CellReader.Slot pickTrackSlot(List<CellReader.Slot> list, long nowElapsedMs,
                                         long fixElapsedMs) {
        if (list == null || list.isEmpty()) {
            return null;
        }
        CellReader.Slot firstFresh = null;
        for (CellReader.Slot s : list) {
            if (s == null || !s.present || !s.hasCell) {
                continue;
            }
            if (!signalAlignedWithFix(s, nowElapsedMs, fixElapsedMs)) {
                continue;
            }
            if (s.defaultData) {
                return s;
            }
            if (firstFresh == null) {
                firstFresh = s;
            }
        }
        if (firstFresh != null) {
            return firstFresh;
        }
        return SignalEngine.pickServingSlot(list);
    }

    /** Same fields as the old TrackActivity sampler; writes one point at a time. */
    private static TrackRecorder.Point pointOf(CellReader.Slot s, Location fix, long nowElapsedMs,
                                               long fixElapsedMs) {
        TrackRecorder.Point p = new TrackRecorder.Point();
        p.time = fix.getTime() > 0 ? fix.getTime() : System.currentTimeMillis();
        p.lat = fix.getLatitude();
        p.lon = fix.getLongitude();
        p.speed = fix.hasSpeed() ? fix.getSpeed() : 0;
        p.fixElapsedMs = fixElapsedMs;
        p.rfElapsedMs = s == null ? -1L : s.measurementElapsedRealtimeMs;
        p.stale = !signalAlignedWithFix(s, nowElapsedMs, fixElapsedMs);
        if (p.stale) return p; // Keep the position, but never export stale RF metrics or cell metadata.
        p.rsrp = s.rsrp;
        p.rsrq = s.rsrq;
        p.sinr = s.sinr;
        p.tech = s.tech;
        p.band = s.band == null ? "" : s.band;
        p.arfcn = s.arfcn;
        p.pci = s.pci;
        p.cellId = s.cellId;
        p.netType = s.netType;
        p.rawRsrp = s.rawRsrp;
        p.rawRsrq = s.rawRsrq;
        p.rawSinr = s.rawSinr;
        p.rawRssi = s.rawRssi;
        p.rawLteRsrp = s.rawLteRsrp;
        p.rawLteRsrq = s.rawLteRsrq;
        p.rawLteSinr = s.rawLteSinr;
        p.rawLteRssi = s.rawLteRssi;
        p.rawNrRsrp = s.rawNrRsrp;
        p.rawNrRsrq = s.rawNrRsrq;
        p.rawNrSinr = s.rawNrSinr;
        p.networkMode = s.networkMode == null ? "" : s.networkMode;
        p.source = s.signalSource == null ? "" : s.signalSource;
        return p;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Always satisfy the startForegroundService() contract first.  The
        // activity may release its lease before this callback is delivered
        // (screen off, fast back/Home): returning early without
        // startForeground() makes Android throw
        // ForegroundServiceDidNotStartInTimeException and restart the sticky
        // service in a crash loop.  stopSelf(startId) below then ends the
        // empty service cleanly.
        try {
            startForeground(NOTIF_ID, buildNotification());
        } catch (Throwable t) {
            Log.w(TAG, "无法启动前台通知", t);
            TrackRecorder.shared(getApplicationContext()).stop();
            SignalEngine.get(getApplicationContext()).release("track_record");
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        SignalEngine engine = SignalEngine.get(getApplicationContext());
        if (!engine.hasRecordingOwner()) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        // Leases live only in this process; a restart with no owners cannot
        // resume collection, so do not ask the system for a sticky restart.
        return START_NOT_STICKY;
    }

    private Notification buildNotification() {
        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        return b.setSmallIcon(R.drawable.ic_signal_collect)
                .setContentTitle("信号哨兵正在采集信号")
                .setContentText("双卡独立采集 · 系统回调优先，轮询兜底")
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        TrackRecorder.shared(getApplicationContext()).stop();
        SignalEngine.get(getApplicationContext()).releaseAll();
        stopSelf();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        if (handler != null) {
            handler.removeCallbacks(trackSampler);
        }
        releaseTrackWake();
        stopLocation();
        stopForeground(true);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
