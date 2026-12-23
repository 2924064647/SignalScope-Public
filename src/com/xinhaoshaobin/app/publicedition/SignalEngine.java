package com.xinhaoshaobin.app.publicedition;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.telephony.CellInfo;
import android.telephony.PhoneStateListener;
import android.telephony.ServiceState;
import android.telephony.SignalStrength;
import android.telephony.TelephonyManager;
import android.util.Log;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * One source of truth for both SIMs.  Each slot owns a poll worker, a callback executor
 * and its own low-pass filter; Activities only read immutable copies of the published Slot.
 * Callback is the primary path.  A poll every 500 ms fills in while callbacks are absent
 * and, after two callback gaps over 1.2 s, becomes the active fallback.  The active path,
 * raw sample, smoothed sample, network mode and staleness all travel together in Slot.
 */
final class SignalEngine {
    static final String TAG = "SignalScope.Collect";
    static final String SRC_CALLBACK = "【系统回调】";
    static final String SRC_POLL = "【轮询兜底】";
    static final long POLL_MS = 500L;
    static final long CALLBACK_GAP_MS = 1200L;
    static final long STALE_MS = 2500L;
    static final long UI_STALE_MS = 3000L;
    static final long MIN_NOTIFY_MS = 500L;
    private static final long REGISTER_RETRY_MS = 1000L;
    private static final long MAX_REGISTER_RETRY_MS = 30000L;
    static final float ALPHA = 0.35f;

    interface Listener { void onSignalUpdate(); }

    private static SignalEngine instance;
    static synchronized SignalEngine get(Context c) {
        if (instance == null) instance = new SignalEngine(c.getApplicationContext());
        return instance;
    }

    private final Context app;
    private final Object lock = new Object();
    private final Object uiLock = new Object();
    private final Object ownerLock = new Object();
    private final Stream[] streams = {new Stream(0), new Stream(1)};
    private final Set<String> owners = new LinkedHashSet<>();
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean notifyScheduled;
    private long lastNotifyAt;
    private volatile Worker[] workers;

    private static final class Stream {
        final int index;
        CellReader.Slot slot;
        long acceptedElapsed = -1L;
        long changedElapsed;
        long lastValidCallbackElapsed = -1L;
        // Active callback provenance (not the delivery time of a cached notification).
        long latestSignalEventMs = -1L;
        final LegacySignalClock legacyClock = new LegacySignalClock();
        int callbackMisses;
        boolean fallback;
        boolean coldStart;
        int sRsrp = CellReader.NA, sRsrq = CellReader.NA;
        int sSinr = CellReader.NA, sRssi = CellReader.NA;
        boolean initRsrp, initRsrq, initSinr, initRssi;
        String lastRawKey = "";
        boolean staleLogged;
        long lastRejectLog;
        Stream(int index) { this.index = index; }
    }

    /**
     * Arrival-time clock for {@code SignalStrength} callbacks on API 24-29, which expose no
     * public measurement timestamp. Before this existed only a changed signal value was
     * stamped; a steady signal that kept delivering identical callbacks was rejected as
     * "missing timestamp" forever, leaving callback-first devices with no samples at all.
     *
     * Rules (pure, deterministic, host-testable):
     * <ul>
     *   <li>the very first callback is a replay of the modem's cached value and only
     *       establishes a baseline - it is never stamped;</li>
     *   <li>a value change is a real event and is stamped with its arrival time;</li>
     *   <li>an unchanged value is stamped only after it has been observed stable for
     *       {@link #STABLE_MS} and no sample (accepted or stamped) is newer than that,
     *       which turns repeated same-value callbacks into ~1 Hz stable-period samples
     *       without reviving the first cached frame.</li>
     * </ul>
     */
    static final class LegacySignalClock {
        /** Minimum quiet period before a repeated identical callback counts as a sample. */
        static final long STABLE_MS = 1000L;
        private String lastKey;
        private long lastChangeElapsed = -1L;
        private long lastStampedElapsed = -1L;

        /**
         * @param key                    signal fields of this callback (change detector)
         * @param receivedElapsedMs      arrival time on the elapsedRealtime clock
         * @param lastAcceptedElapsedMs  stamp of the last accepted sample, or -1 if none
         * @return elapsedRealtime measurement stamp, or -1 when this frame must be dropped
         */
        long stamp(String key, long receivedElapsedMs, long lastAcceptedElapsedMs) {
            String k = key == null ? "" : key;
            if (lastKey == null) {
                lastKey = k;
                lastChangeElapsed = receivedElapsedMs;
                return -1L;
            }
            if (!lastKey.equals(k)) {
                lastKey = k;
                lastChangeElapsed = receivedElapsedMs;
                lastStampedElapsed = receivedElapsedMs;
                return receivedElapsedMs;
            }
            boolean stable = receivedElapsedMs - lastChangeElapsed >= STABLE_MS;
            boolean acceptedQuiet = lastAcceptedElapsedMs <= 0L
                    || receivedElapsedMs - lastAcceptedElapsedMs >= STABLE_MS;
            boolean stampedQuiet = lastStampedElapsed <= 0L
                    || receivedElapsedMs - lastStampedElapsed >= STABLE_MS;
            if (stable && acceptedQuiet && stampedQuiet) {
                lastStampedElapsed = receivedElapsedMs;
                return receivedElapsedMs;
            }
            return -1L;
        }
    }

    private final Runnable notifyRunnable = new Runnable() {
        @Override public void run() {
            synchronized (uiLock) {
                notifyScheduled = false;
                lastNotifyAt = SystemClock.elapsedRealtime();
            }
            for (Listener l : listeners.toArray(new Listener[0])) {
                try { l.onSignalUpdate(); } catch (Throwable t) {
                    Log.w(TAG, "listener failed", t);
                }
            }
        }
    };

    private SignalEngine(Context c) { app = c; }

    // ------------------------------------------------------------- leases

    /** Visible screens need workers only. A recording started in the foreground owns the FGS. */
    boolean acquire(String owner) {
        if (app.checkSelfPermission(Manifest.permission.READ_PHONE_STATE)
                != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "acquire(" + owner + ") denied: READ_PHONE_STATE not granted");
            return false;
        }
        synchronized (ownerLock) {
            boolean added = owners.add(owner);
            if (added && "track_record".equals(owner)
                    && (app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                    != PackageManager.PERMISSION_GRANTED || !startService())) {
                owners.remove(owner);
                return false;
            }
            if (added && owners.size() == 1) {
                Log.i(TAG, "采集启动 owner=" + owner);
                startWorkers();
            }
        }
        return true;
    }

    void release(String owner) {
        synchronized (ownerLock) {
            if (owners.remove(owner)) {
                Log.i(TAG, "释放采集租约 owner=" + owner + " remaining=" + owners);
                if ("track_record".equals(owner)) stopService();
                if (owners.isEmpty()) stopWorkers();
            }
        }
    }

    boolean hasOwners() {
        synchronized (ownerLock) { return !owners.isEmpty(); }
    }

    /** Called by the service when the task is removed from recents. */
    void releaseAll() {
        synchronized (ownerLock) {
            owners.clear();
            stopEverything();
        }
    }

    private void stopEverything() {
        Log.i(TAG, "采集停止（无持有者）");
        stopWorkers();
        stopService();
    }

    boolean hasRecordingOwner() {
        synchronized (ownerLock) { return owners.contains("track_record"); }
    }

    private boolean startService() {
        try {
            Intent i = new Intent(app, SignalCollectionService.class);
            return (Build.VERSION.SDK_INT >= 26 ? app.startForegroundService(i) : app.startService(i)) != null;
        } catch (Throwable t) {
            Log.w(TAG, "无法启动前台采集服务", t);
            return false;
        }
    }

    private void stopService() {
        try { app.stopService(new Intent(app, SignalCollectionService.class)); }
        catch (Throwable ignored) { }
    }

    // ---------------------------------------------------------- listeners

    void addListener(Listener l) {
        if (l == null) return;
        synchronized (uiLock) { if (!listeners.contains(l)) listeners.add(l); }
        requestNotify();
    }

    void removeListener(Listener l) { if (l != null) listeners.remove(l); }

    private void requestNotify() {
        long delay;
        synchronized (uiLock) {
            if (notifyScheduled || listeners.isEmpty()) return;
            long wait = MIN_NOTIFY_MS - (SystemClock.elapsedRealtime() - lastNotifyAt);
            delay = Math.max(0L, wait);
            notifyScheduled = true;
        }
        main.postDelayed(notifyRunnable, delay);
    }

    // --------------------------------------------------------- snapshots

    /** Deep copy: an Activity/worker can never mutate the engine’s state. */
    CellReader.Slot snapshotOf(int index) {
        if (index < 0 || index > 1) return null;
        synchronized (lock) {
            Stream st = streams[index];
            if (st.slot == null) return null;
            CellReader.Slot cp = copySlot(st.slot);
            long age = measurementAgeMs(cp.measurementElapsedRealtimeMs, SystemClock.elapsedRealtime());
            cp.dataAgeMs = age;
            cp.stale = age >= UI_STALE_MS;
            if (cp.measurementElapsedRealtimeMs > 0L && age >= STALE_MS && !st.staleLogged) {
                st.staleLogged = true;
                Log.w(TAG, "slot=" + index + " STALE ageMs=" + age
                        + " 无有效新样本超过2.5s source=" + cp.signalSource);
            }
            return cp;
        }
    }

    List<CellReader.Slot> snapshotSlots() {
        List<CellReader.Slot> out = new ArrayList<>();
        synchronized (lock) {
            for (int i = 0; i < 2; i++) {
                CellReader.Slot s = snapshotOf(i);
                if (s != null) out.add(s);
            }
        }
        return out;
    }

    /**
     * Stable serving cell for the map pages. Prefer the default-data SIM when it has a
     * cell, otherwise the first slot with a cell. Deliberately ignores {@code stale}:
     * switching on a flat reading made the map jump from SLOT1 5G to SLOT2 4G.
     */
    static CellReader.Slot pickServingSlot(List<CellReader.Slot> list) {
        if (list == null) return null;
        CellReader.Slot first = null;
        for (CellReader.Slot s : list) {
            if (s == null || !s.hasCell) continue;
            if (first == null) first = s;
            if (s.defaultData) return s;
        }
        return first;
    }

    String diagnostics() {
        StringBuilder b = new StringBuilder();
        synchronized (ownerLock) {
            b.append("engine owners=").append(owners).append("\n");
        }
        b.append("pollMs=").append(POLL_MS).append(" callbackGapMs=").append(CALLBACK_GAP_MS)
                .append(" staleMs=").append(STALE_MS).append(" uiStaleMs=").append(UI_STALE_MS)
                .append(" alpha=").append(ALPHA).append(" minUiNotifyMs=").append(MIN_NOTIFY_MS)
                .append("\n");
        synchronized (lock) {
            for (Stream st : streams) {
                CellReader.Slot s = st.slot;
                b.append("slot").append(st.index + 1).append(" source=")
                        .append(s == null ? "" : s.signalSource)
                        .append(" fallback=").append(st.fallback)
                        .append(" misses=").append(st.callbackMisses)
                        .append(" acceptedAgeMs=").append(s == null ? -1
                                : SystemClock.elapsedRealtime() - st.acceptedElapsed)
                        .append(" changedAgeMs=").append(s == null ? -1
                                : SystemClock.elapsedRealtime() - st.changedElapsed).append("\n");
            }
        }
        return b.toString();
    }

    // ----------------------------------------------------------- workers

    /** Called with ownerLock held. */
    private void startWorkers() {
        if (workers != null) return;
        Worker[] w = {new Worker(0), new Worker(1)};
        workers = w;
        for (Worker x : w) x.start();
    }

    private void stopWorkers() {
        Worker[] w;
        synchronized (lock) {
            w = workers;
            workers = null;
            for (int i = 0; i < streams.length; i++) streams[i] = new Stream(i);
        }
        if (w != null) for (Worker x : w) x.stop();
        requestNotify();
    }

    private final class Worker implements Runnable {
        final int index;
        HandlerThread thread;
        Handler handler;
        ExecutorService callbackExecutor;
        volatile boolean alive;
        TelephonyManager subTm;
        volatile int subId = CellReader.SUBS_UNKNOWN;
        volatile int generation;
        Object callback31;
        Object cellCallback31;
        PhoneStateListener legacyListener;
        PhoneStateListener legacyCellListener;
        long signalRetryAt, cellRetryAt;
        int signalFailures, cellFailures;

        Worker(int index) { this.index = index; }

        void start() {
            alive = true;
            thread = new HandlerThread("sig-poll-" + index);
            thread.start();
            handler = new Handler(thread.getLooper());
            callbackExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "sig-callback-" + index);
                t.setDaemon(true);
                return t;
            });
            handler.post(this);
        }

        @Override public void run() {
            if (!alive) return;
            try {
                int target = CellReader.currentSubId(app, index, true);
                if (target != CellReader.SUBS_UNKNOWN) {
                    ensureCallback(target);
                    final int gen = generation;
                    if (target == CellReader.SLOT_UNAVAILABLE) {
                        // A physically absent slot (single-SIM phone's slot 2, removed SIM,
                        // no active subscription) must be distinguishable from "no snapshot
                        // yet": publish present=false so the UI can show 无 SIM 卡. Only do
                        // so when CellReader is certain; transient subscription refreshes
                        // and not-yet-learned slot mappings publish nothing.
                        if (CellReader.slotAbsent(app, index)) publishAbsentSlot(this, gen, target);
                    } else if (current(gen, target)) {
                        CellReader.Slot s = CellReader.readSlot(app, index, target,
                                new Prefs(app).perSubQuery(), previous(gen, target));
                        if (confirmTarget(gen, target)) onPollResult(this, gen, target, s);
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "slot=" + index + " 轮询异常 " + t.getClass().getSimpleName());
            }
            if (alive) handler.postDelayed(this, POLL_MS);
        }

        boolean current(int gen, int target) {
            Worker[] active = workers;
            return alive && active != null && active[index] == this
                    && generation == gen && subId == target;
        }

        private CellReader.Slot previous(int gen, int target) {
            synchronized (lock) {
                return current(gen, target) ? streams[index].slot : null;
            }
        }

        // Check the external subscription state after potentially slow reads. If it
        // changed, invalidate under the same lock used to commit, before any old
        // callback or poll can republish the previous card.
        private boolean confirmTarget(int gen, int target) {
            if (!current(gen, target)) return false;
            int actual = CellReader.currentSubId(app, index, false);
            if (actual == CellReader.SUBS_UNKNOWN) return false;
            if (actual == target) return current(gen, target);
            synchronized (lock) {
                if (current(gen, target)) {
                    generation++;
                    // Force the poll to unregister and re-resolve the physical slot.
                    subId = CellReader.SUBS_UNKNOWN;
                    streams[index] = new Stream(index);
                    requestNotify();
                }
            }
            return false;
        }

        /** Finds this SIM’s own TelephonyManager and (re)registers each callback separately. */
        synchronized void ensureCallback(int target) {
            if (!alive) return;
            final int gen;
            boolean changed;
            synchronized (lock) {
                Worker[] active = workers;
                if (active == null || active[index] != this) return;
                changed = target != subId;
                if (changed) {
                    generation++;
                    subId = target;
                    streams[index] = new Stream(index);
                    requestNotify();
                }
                gen = generation;
            }
            if (changed) {
                unregisterCallbacks();
                signalRetryAt = cellRetryAt = 0L;
                signalFailures = cellFailures = 0;
            }
            if (target == CellReader.SLOT_UNAVAILABLE) return;
            long now = SystemClock.elapsedRealtime();
            boolean needSignal = callback31 == null && legacyListener == null && now >= signalRetryAt;
            boolean needCell = cellCallback31 == null && legacyCellListener == null && now >= cellRetryAt;
            if (!needSignal && !needCell) return;
            if (subTm == null) {
                try {
                    TelephonyManager base = (TelephonyManager) app.getSystemService(Context.TELEPHONY_SERVICE);
                    subTm = base == null || target == -1 ? base : base.createForSubscriptionId(target);
                } catch (RuntimeException ignored) { }
                if (subTm == null) {
                    if (needSignal) signalRetryAt = now + registrationDelayMs(++signalFailures);
                    if (needCell) cellRetryAt = now + registrationDelayMs(++cellFailures);
                    return;
                }
            }
            final TelephonyManager cbTm = subTm;
            try {
                if (Build.VERSION.SDK_INT >= 31) {
                    if (needSignal) callback31 = SignalCallback31.registerSignal(cbTm, callbackExecutor,
                            new SignalCallback31.Sink() {
                                @Override public void onSignal(SignalStrength ss) {
                                    onCallback(Worker.this, gen, target, cbTm, ss);
                                }
                                @Override public void onCellInfo(List<CellInfo> unused) { }
                            });
                } else if (needSignal) {
                    PhoneStateListener listener = new PhoneStateListener() {
                        @Override public void onSignalStrengthsChanged(SignalStrength ss) {
                            onCallback(Worker.this, gen, target, cbTm, ss);
                        }
                    };
                    cbTm.listen(listener, PhoneStateListener.LISTEN_SIGNAL_STRENGTHS);
                    legacyListener = listener; // Only a successful registration is recorded.
                }
                if (needSignal) {
                    signalFailures = 0;
                    Log.i(TAG, "slot=" + index + " 注册系统回调 subId=" + target);
                }
            } catch (Throwable t) {
                signalRetryAt = SystemClock.elapsedRealtime() + registrationDelayMs(++signalFailures);
                Log.w(TAG, "slot=" + index + " 信号回调注册失败，退避重试 " + t.getClass().getSimpleName());
            }
            if (!current(gen, target)) return;
            try {
                if (Build.VERSION.SDK_INT >= 31) {
                    if (needCell) cellCallback31 = SignalCallback31.registerCellInfo(cbTm, callbackExecutor,
                            new SignalCallback31.Sink() {
                                @Override public void onSignal(SignalStrength unused) { }
                                @Override public void onCellInfo(List<CellInfo> cells) {
                                    onCellInfoCallback(Worker.this, gen, target, cells);
                                }
                            });
                } else if (needCell) {
                    PhoneStateListener listener = new PhoneStateListener() {
                        @Override public void onCellInfoChanged(List<CellInfo> cells) {
                            onCellInfoCallback(Worker.this, gen, target, cells);
                        }
                    };
                    cbTm.listen(listener, PhoneStateListener.LISTEN_CELL_INFO);
                    legacyCellListener = listener;
                }
                if (needCell) {
                    cellFailures = 0;
                    Log.i(TAG, "slot=" + index + " 注册小区信息回调 event=11 subId=" + target);
                }
            } catch (Throwable t) {
                cellRetryAt = SystemClock.elapsedRealtime() + registrationDelayMs(++cellFailures);
                Log.w(TAG, "slot=" + index + " 小区信息回调注册失败，退避重试 " + t.getClass().getSimpleName());
            }
        }

        synchronized void unregisterCallbacks() {
            TelephonyManager tm = subTm;
            if (tm != null) {
                if (Build.VERSION.SDK_INT >= 31) {
                    if (callback31 != null) {
                        try { SignalCallback31.unregister(tm, callback31); } catch (Throwable ignored) { }
                    }
                    if (cellCallback31 != null) {
                        try { SignalCallback31.unregister(tm, cellCallback31); } catch (Throwable ignored) { }
                    }
                } else {
                    if (legacyListener != null) {
                        try { tm.listen(legacyListener, 0); } catch (Throwable ignored) { }
                    }
                    if (legacyCellListener != null) {
                        try { tm.listen(legacyCellListener, 0); } catch (Throwable ignored) { }
                    }
                }
            }
            subTm = null;
            callback31 = null;
            cellCallback31 = null;
            legacyListener = null;
            legacyCellListener = null;
        }

        void stop() {
            alive = false;
            if (callbackExecutor != null) callbackExecutor.shutdownNow();
            if (handler != null) {
                handler.removeCallbacksAndMessages(null);
                handler.post(() -> {
                    unregisterCallbacks();
                    thread.quitSafely();
                });
            }
        }
    }

    private void onCallback(Worker worker, int gen, int target, TelephonyManager tm, SignalStrength ss) {
        if (!worker.current(gen, target)) return;
        long received = SystemClock.elapsedRealtime();
        int index = worker.index;
        ServiceState state = null;
        // getServiceState() is API 26+.  Catch Throwable because a missing API
        // produces NoSuchMethodError (an Error), not an Exception.
        if (Build.VERSION.SDK_INT >= 26) {
            try { state = tm.getServiceState(); } catch (Throwable ignored) { }
        }
        CellReader.SubSignal sig = CellReader.parseSignal(ss, state);
        if (sig == null || goodRsrp(sig.rsrp) == CellReader.NA) {
            logReject(index, SRC_CALLBACK, ss == null ? "null" : "invalid");
            return;
        }
        // Independently timestamp both candidates. Never attach the event's timestamp
        // to an older CellInfo lookup; do not make a new modem request (event-11 loop).
        CellReader.Slot cellSample = null;
        try {
            cellSample = CellReader.readSlot(app, index, target, false, worker.previous(gen, target));
        } catch (Throwable t) {
            Log.w(TAG, "slot=" + index + " 回调刷新 CellInfo 异常 " + t.getClass().getSimpleName());
        }
        if (!worker.confirmTarget(gen, target)) return;
        long now = SystemClock.elapsedRealtime();
        synchronized (lock) {
            if (!worker.current(gen, target)) return;
            Stream st = streams[index];
            if ((cellSample != null && cellSample.noService) || (st.slot != null && st.slot.noService)) return;
            long eventStamp = sig.measurementElapsedRealtimeMs;
            if (Build.VERSION.SDK_INT < 30) {
                // Legacy SignalStrength exposes no public timestamp, and the first
                // notification is a replay of the current cache. Only observed
                // changes (or a value that stayed stable for a full quiet period) can
                // serve as arrival-time proxies on these releases.
                String key = sig.rat + "|" + sig.rsrp + "|" + sig.rsrq + "|" + sig.sinr
                        + "|" + sig.rssi + "|" + sig.lteRsrp + "|" + sig.lteRsrq
                        + "|" + sig.lteSinr + "|" + sig.lteRssi + "|" + sig.nrRsrp
                        + "|" + sig.nrRsrq + "|" + sig.nrSinr;
                eventStamp = st.legacyClock.stamp(key, received, st.acceptedElapsed);
            }
            if (eventStamp > st.latestSignalEventMs) {
                st.latestSignalEventMs = eventStamp;
                observeCallbackLocked(st, eventStamp, now);
            }
            CellReader.Slot signalSample = signalCandidate(index, target, st.slot, cellSample, sig, eventStamp);
            // CellInfo wins ties: its metrics are tied to the actual serving identity.
            boolean preferCell = preferCellMeasurement(cellSample, eventStamp);
            CellReader.Slot first = preferCell ? cellSample : signalSample;
            CellReader.Slot second = preferCell ? signalSample : cellSample;
            if (!acceptLocked(index, first, SRC_CALLBACK, now)
                    && !acceptLocked(index, second, SRC_CALLBACK, now)) {
                mergeIdentityLocked(st, cellSample);
            }
        }
    }

    static boolean preferCellMeasurement(CellReader.Slot cellSample, long signalStamp) {
        return usableCellSample(cellSample) && cellSample.measurementElapsedRealtimeMs > 0L
                && cellSample.measurementElapsedRealtimeMs >= signalStamp;
    }

    private static CellReader.Slot signalCandidate(int index, int target, CellReader.Slot previous,
                                                   CellReader.Slot polled, CellReader.SubSignal sig,
                                                   long stamp) {
        boolean usePrevious = previous != null && (polled == null
                || previous.cellIdentityElapsedRealtimeMs > polled.cellIdentityElapsedRealtimeMs);
        CellReader.Slot basics = usePrevious ? previous : polled;
        CellReader.Slot in = basics == null ? new CellReader.Slot() : copySlot(basics);
        in.slotIndex = index;
        in.subId = target;
        in.present = true;
        boolean nsaLteAnchor = in.hasCell && "LTE".equals(in.tech)
                && "NSA".equals(sig.networkMode) && sig.lteRsrp != CellReader.NA;
        if (!nsaLteAnchor && !sig.rat.equals(in.tech)) clearCellIdentity(in);
        in.tech = nsaLteAnchor ? "LTE" : sig.rat;
        in.signalOnly = !in.hasCell;
        in.subSignal = true;
        in.rsrp = in.rawRsrp = nsaLteAnchor ? sig.lteRsrp : sig.rsrp;
        in.rsrq = in.rawRsrq = nsaLteAnchor ? sig.lteRsrq : sig.rsrq;
        in.sinr = in.rawSinr = nsaLteAnchor ? sig.lteSinr : sig.sinr;
        in.rssi = in.rawRssi = nsaLteAnchor ? sig.lteRssi : sig.rssi;
        in.level = nsaLteAnchor ? sig.lteLevel : sig.level;
        in.ta = nsaLteAnchor ? sig.lteTa : sig.ta;
        in.networkMode = CellReader.resolveNetworkMode(sig.networkMode, in.tech, in.netTypeInt,
                sig.lteRsrp != CellReader.NA || in.rawLteRsrp != CellReader.NA);
        in.rawLteRsrp = sig.lteRsrp;
        in.rawLteRsrq = sig.lteRsrq;
        in.rawLteSinr = sig.lteSinr;
        in.rawLteRssi = sig.lteRssi;
        in.rawNrRsrp = sig.nrRsrp;
        in.rawNrRsrq = sig.nrRsrq;
        in.rawNrSinr = sig.nrSinr;
        in.measurementElapsedRealtimeMs = stamp;
        return in;
    }

    /** True when a CellInfo-derived sample has a serving cell and a plausible RSRP. */
    static boolean usableCellSample(CellReader.Slot s) {
        if (s == null || !s.hasCell) return false;
        int sampleRsrp = s.rawRsrp != CellReader.NA ? s.rawRsrp : s.rsrp;
        return goodRsrp(sampleRsrp) != CellReader.NA;
    }

    /**
     * CellInfoListener (event 11).  The list belongs to this subscription; consume it
     * directly instead of issuing another per-subscription cell request from a callback.
     * Freshness, fallback state and filtering are the same as for the event-9 path.
     */
    private void onCellInfoCallback(Worker worker, int gen, int target, List<CellInfo> cellInfo) {
        if (!worker.current(gen, target)) return;
        int index = worker.index;
        if (cellInfo == null || cellInfo.isEmpty()) {
            Log.d(TAG, "slot=" + index + " 小区信息回调为空，忽略");
            return;
        }
        CellReader.Slot sample;
        try {
            sample = CellReader.readSlotFromCells(app, index, target, cellInfo, worker.previous(gen, target));
        } catch (Throwable t) {
            Log.w(TAG, "slot=" + index + " 小区信息回调解析异常 "
                    + t.getClass().getSimpleName());
            return;
        }
        if (!worker.confirmTarget(gen, target) || sample == null || !sample.present || !sample.hasCell) return;
        long now = SystemClock.elapsedRealtime();
        synchronized (lock) {
            if (!worker.current(gen, target) || sample.subId != target) return;
            Stream st = streams[index];
            if (st.slot != null && st.slot.noService) return;
            if (usableCellSample(sample)) {
                // A missing CellInfo RSRP can be supplied by a cached SignalStrength;
                // that does not make this cell callback's measurement fresh.
                observeCallbackLocked(st, Math.min(sample.cellIdentityElapsedRealtimeMs,
                        sample.measurementElapsedRealtimeMs), now);
            }
            if (!acceptLocked(index, sample, SRC_CALLBACK, now)) mergeIdentityLocked(st, sample);
        }
    }

    private void observeCallbackLocked(Stream st, long stamp, long now) {
        if (stamp <= st.lastValidCallbackElapsed || measurementAgeMs(stamp, now) > CALLBACK_GAP_MS) return;
        if (st.fallback) Log.i(TAG, "slot=" + st.index + " 收到有效系统回调 → 退出轮询兜底");
        st.lastValidCallbackElapsed = stamp;
        st.callbackMisses = 0;
        st.fallback = false;
        st.coldStart = false;
    }

    private void onPollResult(Worker worker, int gen, int target, CellReader.Slot incoming) {
        long now = SystemClock.elapsedRealtime();
        synchronized (lock) {
            if (!worker.current(gen, target) || (incoming != null && incoming.subId != target)) return;
            int index = worker.index;
            Stream st = streams[index];
            if (incoming != null && incoming.noService) {
                // A confirmed loss supersedes cached cell and callback values, even when
                // the SIM remains installed. Keep a watermark through re-registration.
                if (st.slot == null || !st.slot.noService) {
                    streams[index] = st = new Stream(index);
                    publishWithoutSignal(st, incoming);
                }
                st.acceptedElapsed = now;
                return;
            }
            if (incoming != null && !incoming.present) {
                // The default single-SIM path read a present=false Slot: the SIM really is
                // absent/not ready. Publish that state instead of silently dropping it
                // (the old filter only forwarded incoming.present == true), otherwise the
                // UI could never show 无 SIM 卡 after the card was removed.
                if (st.slot == null || st.slot.present || st.slot.noService) {
                    streams[index] = st = new Stream(index);
                    st.slot = absentSlot(index, -1);
                    requestNotify();
                }
                return;
            }
            if (st.slot != null && st.slot.noService && incoming != null && incoming.present) {
                st.slot = null;
            }
            boolean fresh = measurementAgeMs(st.lastValidCallbackElapsed, now) <= CALLBACK_GAP_MS;
            if (fresh) {
                st.callbackMisses = 0;
            } else if (st.lastValidCallbackElapsed > 0) {
                st.callbackMisses++;
                if (st.callbackMisses >= 2 && !st.fallback) {
                    st.fallback = true;
                    Log.i(TAG, "slot=" + index + " 连续2次回调超过1.2s超时 → 启用" + SRC_POLL);
                }
            } else if (!st.coldStart) {
                st.coldStart = true;
                st.fallback = true;
                Log.i(TAG, "slot=" + index + " 尚无有效系统回调 → 冷启动使用" + SRC_POLL);
            }
            if (incoming != null && incoming.present) {
                // Even with a healthy callback, the poll may hold a genuinely newer
                // CellInfo measurement. Order by sample time, not by delivery path.
                if (!acceptLocked(index, incoming, SRC_POLL, now)) mergeIdentityLocked(st, incoming);
            }
        }
    }

    /** Placeholder Slot for a confirmed-absent physical slot / subscription. */
    private static CellReader.Slot absentSlot(int index, int subId) {
        CellReader.Slot s = new CellReader.Slot();
        s.slotIndex = index;
        s.subId = subId;
        s.present = false;
        s.hasCell = false;
        s.signalOnly = false;
        s.noService = false;
        s.tech = "";
        s.measurementElapsedRealtimeMs = -1L;
        s.cellIdentityElapsedRealtimeMs = -1L;
        s.stale = true;
        s.dataAgeMs = Long.MAX_VALUE;
        return s;
    }

    /**
     * Publishes one present=false Slot for a slot that CellReader confirmed is empty.
     * Applies only while (gen, target) are still current; a later target change creates a
     * new Stream and replaces it with the real reading.
     */
    private void publishAbsentSlot(Worker worker, int gen, int target) {
        int index = worker.index;
        synchronized (lock) {
            if (!worker.current(gen, target)) return;
            Stream st = streams[index];
            if (st.slot != null && !st.slot.present && !st.slot.noService) return; // already shown
            st.slot = absentSlot(index, -1);
            st.acceptedElapsed = -1L;
            st.latestSignalEventMs = -1L;
            st.lastValidCallbackElapsed = -1L;
            requestNotify();
        }
    }

    private static String identityKey(CellReader.Slot s) {
        return (s.tech == null ? "" : s.tech) + "|" + s.pci + "|" + s.arfcn + "|" + s.cellId;
    }

    /** Drops all cell-identity fields of a slot when the serving RAT has changed. */
    private static void clearCellIdentity(CellReader.Slot s) {
        s.reportedLteSinr = CellReader.NA;
        s.reportedLteSinrMs = -1L;
        s.hasCell = false;
        s.cellIdentityElapsedRealtimeMs = -1L;
        s.arfcn = CellReader.NA;
        s.band = "";
        s.dlFreq = 0;
        s.pci = CellReader.NA;
        s.cellId = -1L;
        s.tac = CellReader.NA;
        s.bandwidthKhz = CellReader.NA;
        s.tdd = false;
        s.duplexKnown = true;
        s.plmnMismatch = false;
        s.sharedCell = false;
        s.inferred = false;
        s.subSignal = false;
        s.perSubCells = false;
        s.signalOnly = true;
        s.cellType = "";
        s.neighbors.clear();
    }

    /** Same-cell metadata can advance independently without replaying the signal filter. */
    private void mergeIdentityLocked(Stream st, CellReader.Slot incoming) {
        if (incoming == null || !incoming.present) return;
        CellReader.Slot old = st.slot;
        if (old == null) {
            publishWithoutSignal(st, incoming);
            return;
        }
        if (!incoming.hasCell || incoming.cellIdentityElapsedRealtimeMs < 0L
                || incoming.cellIdentityElapsedRealtimeMs < old.cellIdentityElapsedRealtimeMs) return;
        if (old.hasCell && !identityKey(old).equals(identityKey(incoming))) {
            // A confirmed new serving identity without valid signal must not inherit the
            // previous cell’s measurements. Ignore cached identities predating the signal.
            if (incoming.cellIdentityElapsedRealtimeMs > st.acceptedElapsed
                    && incoming.cellIdentityElapsedRealtimeMs > old.cellIdentityElapsedRealtimeMs) {
                publishWithoutSignal(st, incoming);
            }
            return;
        }
        if (!old.hasCell && (!old.tech.equals(incoming.tech)
                || incoming.cellIdentityElapsedRealtimeMs < st.acceptedElapsed)) return;
        CellReader.Slot merged = copySlot(incoming);
        merged.rsrp = old.rsrp; merged.rsrq = old.rsrq; merged.sinr = old.sinr; merged.rssi = old.rssi;
        merged.level = old.level; merged.ta = old.ta;
        merged.rawRsrp = old.rawRsrp; merged.rawRsrq = old.rawRsrq;
        merged.rawSinr = old.rawSinr; merged.rawRssi = old.rawRssi;
        merged.rawLteRsrp = old.rawLteRsrp; merged.rawLteRsrq = old.rawLteRsrq;
        merged.rawLteSinr = old.rawLteSinr; merged.rawLteRssi = old.rawLteRssi;
        merged.rawNrRsrp = old.rawNrRsrp; merged.rawNrRsrq = old.rawNrRsrq;
        merged.rawNrSinr = old.rawNrSinr;
        merged.networkMode = old.networkMode; merged.signalSource = old.signalSource;
        merged.signalTime = old.signalTime; merged.stale = old.stale; merged.dataAgeMs = old.dataAgeMs;
        merged.measurementElapsedRealtimeMs = old.measurementElapsedRealtimeMs;
        // Preserve the actual RF sample; the separate UI reference may have changed.
        st.slot = merged;
        if (!old.hasCell || old.defaultData != incoming.defaultData
                || incoming.cellIdentityElapsedRealtimeMs > old.cellIdentityElapsedRealtimeMs) requestNotify();
    }

    private void publishWithoutSignal(Stream st, CellReader.Slot incoming) {
        CellReader.Slot out = copySlot(incoming);
        out.rsrp = out.rsrq = out.sinr = out.rssi = out.level = out.ta = CellReader.NA;
        out.rawRsrp = out.rawRsrq = out.rawSinr = out.rawRssi = CellReader.NA;
        out.rawLteRsrp = out.rawLteRsrq = out.rawLteSinr = out.rawLteRssi = CellReader.NA;
        out.rawNrRsrp = out.rawNrRsrq = out.rawNrSinr = CellReader.NA;
        out.signalOnly = false;
        out.measurementElapsedRealtimeMs = -1L;
        out.signalTime = 0L;
        out.signalSource = "";
        out.stale = true;
        out.dataAgeMs = Long.MAX_VALUE;
        st.initRsrp = st.initRsrq = st.initSinr = st.initRssi = false;
        st.slot = out;
        requestNotify();
    }

    /** Applies validity checks + first-order low-pass. Raw values are never smoothed. */
    private boolean acceptLocked(int index, CellReader.Slot in, String source, long now) {
        Stream st = streams[index];
        if (in == null || !in.present) return false;
        int rawR = goodRsrp(in.rawRsrp != CellReader.NA ? in.rawRsrp : in.rsrp);
        if (rawR == CellReader.NA) {
            logReject(index, source, "rawRsrp=" + (in.rawRsrp != CellReader.NA ? in.rawRsrp : in.rsrp));
            return false;
        }
        long stamp = checkedMeasurementTime(in.measurementElapsedRealtimeMs, now);
        if (!newMeasurement(stamp, st.acceptedElapsed)) return false;
        if (st.slot != null && st.slot.measurementElapsedRealtimeMs < 0L
                && stamp < st.slot.cellIdentityElapsedRealtimeMs) return false;
        // Do not change the serving identity to an older cached cell in a fused sample.
        if (st.slot != null && in.hasCell && st.slot.hasCell
                && !identityKey(st.slot).equals(identityKey(in))
                && in.cellIdentityElapsedRealtimeMs <= st.slot.cellIdentityElapsedRealtimeMs) return false;
        if (st.slot != null && !in.hasCell && st.slot.hasCell
                && in.tech.equals(st.slot.tech)) {
            // Temporary empty CellInfo with a newer SignalStrength is not loss of the
            // serving identity. Reuse the matching identity, not its measurement fields.
            CellReader.Slot signal = in;
            in = copySlot(st.slot);
            in.measurementElapsedRealtimeMs = stamp;
            in.rawRsrp = signal.rawRsrp; in.rawRsrq = signal.rawRsrq;
            in.rawSinr = signal.rawSinr; in.rawRssi = signal.rawRssi;
            in.rawLteRsrp = signal.rawLteRsrp; in.rawLteRsrq = signal.rawLteRsrq;
            in.rawLteSinr = signal.rawLteSinr; in.rawLteRssi = signal.rawLteRssi;
            in.rawNrRsrp = signal.rawNrRsrp; in.rawNrRsrq = signal.rawNrRsrq;
            in.rawNrSinr = signal.rawNrSinr;
            in.level = signal.level; in.ta = signal.ta;
            in.networkMode = CellReader.resolveNetworkMode(signal.networkMode, in.tech,
                    in.netTypeInt, signal.rawLteRsrp != CellReader.NA
                            || in.rawLteRsrp != CellReader.NA);
            in.subSignal = true;
        }
        int rawRq = goodRsrq(in.rawRsrq);
        int rawSinr = goodSinr(in.rawSinr);
        int rawRssi = in.rawRssi;
        if (rawRssi > 0) rawRssi = CellReader.NA;
        boolean invalidSinr = in.rawSinr != CellReader.NA && rawSinr == CellReader.NA;
        if (invalidSinr) {
            Log.w(TAG, "slot=" + index + " source=" + source + " 过滤越界 SINR raw=" + in.rawSinr);
        }
        String id = identityKey(in);
        boolean newCell = st.slot == null || !id.equals(identityKey(st.slot));
        boolean longGap = st.acceptedElapsed > 0 && stamp - st.acceptedElapsed >= UI_STALE_MS;
        boolean reset = newCell || longGap;
        if (newCell && st.slot != null) {
            Log.i(TAG, "slot=" + index + " 小区身份变化 " + identityKey(st.slot) + " → " + id
                    + "；丢弃旧小区残留并重置一阶低通");
        }
        if (reset) {
            st.initRsrp = st.initRsrq = st.initSinr = st.initRssi = false;
        }
        if (rawR != CellReader.NA) {
            if (!st.initRsrp) { st.sRsrp = rawR; st.initRsrp = true; }
            else st.sRsrp = Math.round(ALPHA * rawR + (1f - ALPHA) * st.sRsrp);
        } else { st.sRsrp = CellReader.NA; st.initRsrp = false; }
        if (rawRq != CellReader.NA) {
            if (!st.initRsrq) { st.sRsrq = rawRq; st.initRsrq = true; }
            else st.sRsrq = Math.round(ALPHA * rawRq + (1f - ALPHA) * st.sRsrq);
        } else { st.sRsrq = CellReader.NA; st.initRsrq = false; }
        if (rawSinr != CellReader.NA) {
            if (!st.initSinr) { st.sSinr = rawSinr; st.initSinr = true; }
            else st.sSinr = Math.round(ALPHA * rawSinr + (1f - ALPHA) * st.sSinr);
        } else { st.sSinr = CellReader.NA; st.initSinr = false; }
        if (rawRssi != CellReader.NA) {
            if (!st.initRssi) { st.sRssi = rawRssi; st.initRssi = true; }
            else st.sRssi = Math.round(ALPHA * rawRssi + (1f - ALPHA) * st.sRssi);
        } else { st.sRssi = CellReader.NA; st.initRssi = false; }

        CellReader.Slot out = copySlot(in);
        out.rawRsrp = rawR; out.rawRsrq = rawRq; out.rawSinr = rawSinr; out.rawRssi = rawRssi;
        out.rawLteRsrp = goodRsrp(out.rawLteRsrp);
        out.rawLteRsrq = goodRsrq(out.rawLteRsrq);
        out.rawLteSinr = goodSinr(out.rawLteSinr);
        out.rawNrRsrp = goodRsrp(out.rawNrRsrp);
        out.rawNrRsrq = goodRsrq(out.rawNrRsrq);
        out.rawNrSinr = goodSinr(out.rawNrSinr);
        out.rsrp = st.sRsrp; out.rsrq = st.sRsrq; out.sinr = st.sSinr; out.rssi = st.sRssi;
        out.signalSource = source;
        out.measurementElapsedRealtimeMs = stamp;
        out.dataAgeMs = measurementAgeMs(stamp, now);
        out.signalTime = System.currentTimeMillis() - out.dataAgeMs;
        out.stale = out.dataAgeMs >= UI_STALE_MS;
        String rawKey = id + "|" + rawR + "|" + rawRq + "|" + rawSinr + "|" + rawRssi
                + "|" + out.rawLteRsrp + "|" + out.rawLteRsrq + "|" + out.rawLteSinr
                + "|" + out.rawNrRsrp + "|" + out.rawNrRsrq + "|" + out.rawNrSinr
                + "|" + out.networkMode + "|" + out.level + "|" + out.ta;
        boolean changed = reset || !rawKey.equals(st.lastRawKey);
        if (changed) {
            st.lastRawKey = rawKey;
            st.changedElapsed = stamp;
        }
        st.acceptedElapsed = stamp;
        // A later time is a new sample even when all dB values are unchanged.
        st.staleLogged = false;
        st.slot = out;
        Log.i(TAG, "slot=" + index + " source=" + source + " tech=" + out.tech
                + " mode=" + out.networkMode + " pci=" + out.pci + " cell=" + out.cellId
                + " raw[RSRP=" + nv(rawR) + " RSRQ=" + nv(rawRq) + " SINR=" + nv(rawSinr)
                + " RSSI=" + nv(rawRssi) + "] rawLTE[RSRP=" + nv(out.rawLteRsrp)
                + " SINR=" + nv(out.rawLteSinr) + "] rawNR[SS-RSRP=" + nv(out.rawNrRsrp)
                + " SS-SINR=" + nv(out.rawNrSinr) + "] smooth[RSRP=" + nv(out.rsrp)
                + " RSRQ=" + nv(out.rsrq) + " SINR=" + nv(out.sinr) + " RSSI=" + nv(out.rssi)
                + "] changed=" + changed);
        requestNotify();
        return true;
    }

    private void logReject(int index, String source, String detail) {
        long now = SystemClock.elapsedRealtime();
        synchronized (lock) {
            Stream st = streams[index];
            if (now - st.lastRejectLog < 2000L) return;
            st.lastRejectLog = now;
        }
        Log.w(TAG, "slot=" + index + " source=" + source + " 过滤非法样本 " + detail
                + "（丢弃，不更新平滑值）");
    }

    private static String nv(int v) { return v == CellReader.NA ? "—" : String.valueOf(v); }

    static long checkedMeasurementTime(long stampMs, long nowMs) {
        return stampMs > 0L && stampMs <= nowMs ? stampMs : -1L;
    }

    static long measurementAgeMs(long stampMs, long nowMs) {
        return checkedMeasurementTime(stampMs, nowMs) < 0L ? Long.MAX_VALUE : nowMs - stampMs;
    }

    static boolean newMeasurement(long candidate, long accepted) {
        return candidate > 0L && candidate > accepted;
    }

    static long registrationDelayMs(int failures) {
        return Math.min(MAX_REGISTER_RETRY_MS, REGISTER_RETRY_MS << Math.min(5, Math.max(0, failures - 1)));
    }

    private static int goodRsrp(int v) {
        return v != CellReader.NA && v < 0 && v >= -200 ? v : CellReader.NA;
    }

    private static int goodRsrq(int v) {
        return v != CellReader.NA && v <= 20 && v >= -50 ? v : CellReader.NA;
    }

    private static int goodSinr(int v) {
        return v != CellReader.NA && v >= -30 && v <= 60 ? v : CellReader.NA;
    }

    /** Deep copy, including the neighbor list; every published value is therefore immutable. */
    static CellReader.Slot copySlot(CellReader.Slot s) {
        CellReader.Slot c = new CellReader.Slot();
        c.slotIndex = s.slotIndex; c.subId = s.subId; c.defaultData = s.defaultData;
        c.cellsFromDefaultTm = s.cellsFromDefaultTm; c.present = s.present; c.noService = s.noService;
        c.simOperator = s.simOperator; c.operator = s.operator; c.mcc = s.mcc; c.mnc = s.mnc;
        c.simMcc = s.simMcc; c.simMnc = s.simMnc; c.netType = s.netType; c.netTypeInt = s.netTypeInt;
        c.roaming = s.roaming; c.simState = s.simState; c.hasCell = s.hasCell; c.tech = s.tech;
        c.arfcn = s.arfcn; c.band = s.band; c.dlFreq = s.dlFreq; c.pci = s.pci; c.cellId = s.cellId;
        c.tac = s.tac; c.bandwidthKhz = s.bandwidthKhz; c.rsrp = s.rsrp; c.rsrq = s.rsrq;
        c.sinr = s.sinr; c.rssi = s.rssi; c.level = s.level; c.ta = s.ta; c.tdd = s.tdd;
        c.duplexKnown = s.duplexKnown;
        c.plmnMismatch = s.plmnMismatch; c.signalOnly = s.signalOnly; c.sharedCell = s.sharedCell;
        c.inferred = s.inferred; c.subSignal = s.subSignal; c.perSubCells = s.perSubCells;
        c.cellType = s.cellType; c.networkMode = s.networkMode;
        c.rawRsrp = s.rawRsrp; c.rawRsrq = s.rawRsrq; c.rawSinr = s.rawSinr; c.rawRssi = s.rawRssi;
        c.reportedLteSinr = s.reportedLteSinr;
        c.reportedLteSinrMs = s.reportedLteSinrMs;
        c.rawLteRsrp = s.rawLteRsrp; c.rawLteRsrq = s.rawLteRsrq; c.rawLteSinr = s.rawLteSinr;
        c.rawLteRssi = s.rawLteRssi; c.rawNrRsrp = s.rawNrRsrp; c.rawNrRsrq = s.rawNrRsrq;
        c.rawNrSinr = s.rawNrSinr; c.signalSource = s.signalSource; c.signalTime = s.signalTime;
        c.measurementElapsedRealtimeMs = s.measurementElapsedRealtimeMs;
        c.cellIdentityElapsedRealtimeMs = s.cellIdentityElapsedRealtimeMs;
        c.stale = s.stale; c.dataAgeMs = s.dataAgeMs;
        for (CellReader.Neighbor n : s.neighbors) {
            CellReader.Neighbor x = new CellReader.Neighbor();
            x.tech = n.tech; x.band = n.band; x.arfcn = n.arfcn; x.pci = n.pci;
            x.rsrp = n.rsrp; x.rsrq = n.rsrq; x.sinr = n.sinr; x.cellId = n.cellId;
            c.neighbors.add(x);
        }
        return c;
    }
}
