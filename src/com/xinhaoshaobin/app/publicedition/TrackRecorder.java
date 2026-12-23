package com.xinhaoshaobin.app.publicedition;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Keeps the samples that are drawn as a signal track and exported to CSV. */
final class TrackRecorder {

    private static final String TAG = "SignalScope.Track";
    private static final String PREFS = "signalscope";
    private static final String KEY_RECORDING_RUN = "track_recording_run";
    private static final String FILE_NAME = "track_active.log";

    /**
     * The in-memory limit that the original build already had.  Reaching it now
     * stops adding and raises {@link #limitReached()} instead of silently dropping
     * the oldest point.  The old points stay on disk/in memory until the user
     * exports and clears them.
     */
    static final int MAX_POINTS = 20000;

    /** UI callbacks, always delivered on the main thread. */
    interface Listener {
        /** Initial disk restore finished (also called immediately if already loaded). */
        void onTrackLoaded(int count, boolean warning);

        /** A disk write failed; shown once per failure episode. */
        void onPersistError(String message);
    }

    static final class Point {
        long time;
        double lat;
        double lon;
        int rsrp = CellReader.NA;
        int rsrq = CellReader.NA;
        int sinr = CellReader.NA;
        String tech = "";
        String band = "";
        int arfcn = CellReader.NA;
        int pci = CellReader.NA;
        long cellId = -1;
        String netType = "";
        double speed;
        int rawRsrp = CellReader.NA, rawRsrq = CellReader.NA, rawSinr = CellReader.NA,
                rawRssi = CellReader.NA;
        int rawLteRsrp = CellReader.NA, rawLteRsrq = CellReader.NA,
                rawLteSinr = CellReader.NA, rawLteRssi = CellReader.NA;
        int rawNrRsrp = CellReader.NA, rawNrRsrq = CellReader.NA, rawNrSinr = CellReader.NA;
        String networkMode = "";
        String source = "";
        /** Position is valid, but there was no current radio measurement. */
        boolean stale;
        long run = -1L, fixElapsedNs, fixWallMs;
        /** Elapsed-realtime (ms) of the fix and of the RF sample used for this row, -1 if unknown. */
        long fixElapsedMs = -1L, rfElapsedMs = -1L;
    }

    private static TrackRecorder shared;

    /**
     * Process-wide instance so the service and the track screen share samples.
     * It is restored from an append-only app-private log after process death.
     */
    static synchronized TrackRecorder shared(Context c) {
        if (shared == null) {
            shared = new TrackRecorder(c.getApplicationContext());
        }
        return shared;
    }

    private final Context app;
    private final File file;
    private final SharedPreferences sp;
    private final List<Point> points = new ArrayList<>();
    private boolean recording;
    private boolean limitReached;
    private long lastAddElapsedMs = -1L;
    private final FixDeduplicator fixes = new FixDeduplicator();
    private long recordingRun;

    /** All disk access (load/append/rewrite) is serialised on this one daemon thread. */
    private final ExecutorService io;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    private boolean loaded;
    private boolean loadWarning;
    private boolean persistenceError;
    private int badLines;
    private boolean loadError;
    /** Bumped by clear() so an in-flight load cannot resurrect cleared history. */
    private long mutationSeq;

    private TrackRecorder(Context c) {
        app = c;
        file = new File(app.getFilesDir(), FILE_NAME);
        sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        // SharedPreferences is tiny: read the run counter synchronously so start()
        // works before the (asynchronous) log restore has finished.
        recordingRun = sp.getLong(KEY_RECORDING_RUN, 0L);
        io = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "track-record-io");
            t.setDaemon(true);
            return t;
        });
        io.execute(this::load);
    }

    synchronized boolean recording() {
        return recording;
    }

    synchronized boolean limitReached() {
        return limitReached;
    }

    synchronized long recordingRun() {
        return recording ? recordingRun : -1L;
    }

    synchronized boolean loaded() {
        return loaded;
    }

    synchronized boolean hasPersistError() {
        return persistenceError;
    }

    void addListener(Listener l) {
        if (l == null) {
            return;
        }
        listeners.addIfAbsent(l);
        final boolean alreadyLoaded;
        final int count;
        final boolean warning;
        synchronized (this) {
            alreadyLoaded = loaded;
            count = points.size();
            warning = loadWarning;
        }
        if (alreadyLoaded) {
            main.post(() -> {
                try {
                    l.onTrackLoaded(count, warning);
                } catch (Throwable t) {
                    Log.w(TAG, "track listener failed", t);
                }
            });
        }
    }

    void removeListener(Listener l) {
        if (l != null) {
            listeners.remove(l);
        }
    }

    /** Starts one recording run.  Returns false while the 20k cap is still uncleared. */
    synchronized boolean start() {
        if (limitReached) {
            return false;
        }
        if (recording) return true;
        recording = true;
        recordingRun++;
        lastAddElapsedMs = -1L;
        fixes.reset();
        sp.edit().putLong(KEY_RECORDING_RUN, recordingRun).apply();
        return true;
    }

    synchronized void stop() {
        recording = false;
    }

    synchronized void clear() {
        points.clear();
        limitReached = false;
        // Clearing points does not start a new run: do not replay the last GPS fix.
        // Any restore still in flight must not put the cleared history back.
        mutationSeq++;
        io.execute(() -> rewriteNow(new ArrayList<>()));
    }

    synchronized int size() {
        return points.size();
    }

    /** Snapshot copy: callers never iterate the live list while the sampler appends. */
    synchronized List<Point> points() {
        return new ArrayList<>(points);
    }

    /** Adds a point at most once per second. */
    synchronized boolean offer(Point p, long run, long fixElapsedNs, long fixWallMs) {
        if (!recording || run != recordingRun || p == null) {
            return false;
        }
        if (points.size() >= MAX_POINTS) {
            limitReached = true;
            return false;
        }
        long now = SystemClock.elapsedRealtime();
        if (lastAddElapsedMs >= 0L && now - lastAddElapsedMs < 900L) {
            return false;
        }
        if (!fixes.accept(fixElapsedNs, fixWallMs)) return false;
        lastAddElapsedMs = now;
        p.run = run;
        p.fixElapsedNs = fixElapsedNs;
        p.fixWallMs = fixWallMs;
        points.add(p);
        final String line;
        try {
            line = encode(p);
        } catch (Throwable t) {
            Log.w(TAG, "track encode failed", t);
            reportWriteResult(false, "轨迹记录编码失败，新记录仅保存在内存，请尽快导出");
            return true;
        }
        io.execute(() -> {
            boolean ok = false;
            try {
                ok = LogFile.append(file, line);
            } catch (Throwable t) {
                Log.w(TAG, "track append threw", t);
            }
            reportWriteResult(ok, "轨迹日志写入失败，新记录仅保存在内存，请尽快导出");
        });
        if (points.size() >= MAX_POINTS) {
            limitReached = true;
            Log.w(TAG, "track point limit reached: " + MAX_POINTS
                    + " (no oldest points were removed)");
        }
        return true;
    }

    /** Monotonic fix identity, retained independently of the service’s current-location cache. */
    static final class FixDeduplicator {
        private long elapsedNs;
        private long wallMs;

        boolean accept(long nextElapsedNs, long nextWallMs) {
            if (nextElapsedNs <= 0L && nextWallMs <= 0L) return false;
            if ((elapsedNs > 0L || wallMs > 0L)
                    && !SignalCollectionService.fixNewer(nextElapsedNs, nextWallMs, elapsedNs, wallMs)) return false;
            if (nextElapsedNs > 0L) elapsedNs = nextElapsedNs;
            wallMs = nextWallMs;
            return true;
        }

        void reset() {
            elapsedNs = wallMs = 0L;
        }
    }

    /**
     * Formats the current points as CSV.  Only the snapshot copy is taken under the
     * lock; formatting 20k rows does not block the sampler or the UI.
     */
    String toCsv() {
        List<Point> snapshot;
        synchronized (this) {
            snapshot = new ArrayList<>(points);
        }
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
        StringBuilder sb = new StringBuilder();
        sb.append(Csv.line("time", "latitude", "longitude", "net_type", "tech", "band",
                "arfcn", "pci", "cell_id", "rsrp_dbm", "rsrq_db", "sinr_db", "speed_kmh",
                "value_mode", "network_mode", "signal_source",
                "data_stale",
                "Raw_RSRP", "Raw_SS_RSRP", "Raw_SINR", "Raw_SS_SINR",
                "Raw_RSRQ", "Raw_SS_RSRQ", "Raw_RSSI", "Raw_SS_RSSI",
                "fix_elapsed_ms", "rf_elapsed_ms"));
        for (Point p : snapshot) {
            sb.append(Csv.line(
                    f.format(new Date(p.time)),
                    String.format(Locale.US, "%.6f", p.lat),
                    String.format(Locale.US, "%.6f", p.lon),
                    p.netType,
                    p.tech,
                    p.band,
                    num(p.arfcn),
                    num(p.pci),
                    p.cellId < 0 ? "" : String.valueOf(p.cellId),
                    num(p.rsrp),
                    num(p.rsrq),
                    num(p.sinr),
                    String.format(Locale.US, "%.1f", p.speed * 3.6),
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
                    num(p.rawRssi),
                    p.fixElapsedMs < 0 ? "" : String.valueOf(p.fixElapsedMs),
                    p.rfElapsedMs < 0 ? "" : String.valueOf(p.rfElapsedMs)));
        }
        return sb.toString();
    }

    private static String num(int v) {
        return v == CellReader.NA ? "" : String.valueOf(v);
    }

    // --------------------------------------------------------- persistence

    private static final LogFile.Codec<Point> POINT_CODEC = new LogFile.Codec<Point>() {
        @Override
        public String encode(Point value) {
            return TrackRecorder.encode(value);
        }

        @Override
        public Point decode(String line) throws Exception {
            return TrackRecorder.decode(line);
        }
    };

    /** Runs on the io thread, queued before any append/rewrite. */
    private void load() {
        final long seqAtStart;
        synchronized (this) {
            seqAtStart = mutationSeq;
        }
        LogFile.LoadResult<Point> res;
        try {
            res = LogFile.readWithBackup(file, POINT_CODEC);
        } catch (Throwable t) {
            Log.w(TAG, "track log read failed", t);
            res = new LogFile.LoadResult<>(new ArrayList<>(), 0, true, false);
        }
        List<Point> restored = new ArrayList<>(res.items);
        boolean truncated = false;
        if (restored.size() > MAX_POINTS) {
            restored = new ArrayList<>(restored.subList(0, MAX_POINTS));
            truncated = true;
        }
        final boolean discard;
        final int count;
        final boolean warning;
        synchronized (this) {
            discard = mutationSeq != seqAtStart;
            if (!discard) {
                // Points accepted while we were loading were queued for append AFTER
                // this load task, so the copy just read from disk does not contain
                // them yet: restored history goes in front.
                List<Point> merged = new ArrayList<>(restored.size() + points.size());
                merged.addAll(restored);
                merged.addAll(points);
                if (merged.size() > MAX_POINTS) {
                    merged = new ArrayList<>(merged.subList(0, MAX_POINTS));
                    truncated = true;
                }
                points.clear();
                points.addAll(merged);
            }
            limitReached = points.size() >= MAX_POINTS;
            loaded = true;
            badLines = res.badLines;
            loadError = res.readError;
            loadWarning = res.badLines > 0 || res.readError || res.usedBackup || truncated;
            warning = loadWarning;
            count = points.size();
        }
        if (!discard) {
            // A transient read failure must not overwrite the file; bad lines, a
            // truncated tail or a backup restore are safe to compact.
            if (truncated || res.badLines > 0 || res.usedBackup) {
                List<Point> snapshot;
                synchronized (this) {
                    snapshot = new ArrayList<>(points);
                }
                rewriteNow(snapshot);
            }
        }
        Log.i(TAG, "track restored points=" + count + " recording=" + recording
                + " limit=" + limitReached + " badLines=" + badLines + " readError=" + loadError);
        notifyLoaded(count, warning);
    }

    private void notifyLoaded(final int count, final boolean warning) {
        main.post(() -> {
            for (Listener l : listeners) {
                try {
                    l.onTrackLoaded(count, warning);
                } catch (Throwable t) {
                    Log.w(TAG, "track listener failed", t);
                }
            }
        });
    }

    private void notifyPersistError(final String message) {
        main.post(() -> {
            for (Listener l : listeners) {
                try {
                    l.onPersistError(message);
                } catch (Throwable t) {
                    Log.w(TAG, "track listener failed", t);
                }
            }
        });
    }

    /** Only the first failure of an episode is surfaced; recovery clears the flag. */
    private void reportWriteResult(boolean ok, String message) {
        boolean notify = false;
        synchronized (this) {
            if (ok) {
                persistenceError = false;
            } else if (!persistenceError) {
                persistenceError = true;
                notify = true;
            }
        }
        if (!ok) {
            Log.w(TAG, message);
        }
        if (notify) {
            notifyPersistError(message);
        }
    }

    /** Runs on the io thread. */
    private void rewriteNow(List<Point> snapshot) {
        boolean ok = false;
        try {
            ok = LogFile.rewrite(file, snapshot, POINT_CODEC) == null;
        } catch (Throwable t) {
            Log.w(TAG, "track rewrite failed", t);
        }
        reportWriteResult(ok, "轨迹日志重写失败，数据可能未保存");
    }

    /** Adds the two RF/fix timestamp columns (P2-16); older readers ignore extra tail bytes. */
    static String encode(Point p) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(352);
            DataOutputStream d = new DataOutputStream(bos);
            d.writeLong(p.time);
            d.writeDouble(p.lat);
            d.writeDouble(p.lon);
            d.writeInt(p.rsrp);
            d.writeInt(p.rsrq);
            d.writeInt(p.sinr);
            d.writeUTF(nz(p.tech));
            d.writeUTF(nz(p.band));
            d.writeInt(p.arfcn);
            d.writeInt(p.pci);
            d.writeLong(p.cellId);
            d.writeUTF(nz(p.netType));
            d.writeDouble(p.speed);
            d.writeInt(p.rawRsrp);
            d.writeInt(p.rawRsrq);
            d.writeInt(p.rawSinr);
            d.writeInt(p.rawRssi);
            d.writeInt(p.rawLteRsrp);
            d.writeInt(p.rawLteRsrq);
            d.writeInt(p.rawLteSinr);
            d.writeInt(p.rawLteRssi);
            d.writeInt(p.rawNrRsrp);
            d.writeInt(p.rawNrRsrq);
            d.writeInt(p.rawNrSinr);
            d.writeUTF(nz(p.networkMode));
            d.writeUTF(nz(p.source));
            d.writeBoolean(p.stale);
            d.writeLong(p.run);
            d.writeLong(p.fixElapsedNs);
            d.writeLong(p.fixWallMs);
            d.writeLong(p.fixElapsedMs);
            d.writeLong(p.rfElapsedMs);
            d.flush();
            return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static Point decode(String line) throws Exception {
        byte[] bytes = Base64.decode(line, Base64.DEFAULT);
        DataInputStream d = new DataInputStream(new ByteArrayInputStream(bytes));
        Point p = new Point();
        p.time = d.readLong();
        p.lat = d.readDouble();
        p.lon = d.readDouble();
        p.rsrp = d.readInt();
        p.rsrq = d.readInt();
        p.sinr = d.readInt();
        p.tech = d.readUTF();
        p.band = d.readUTF();
        p.arfcn = d.readInt();
        p.pci = d.readInt();
        p.cellId = d.readLong();
        p.netType = d.readUTF();
        p.speed = d.readDouble();
        p.rawRsrp = d.readInt();
        p.rawRsrq = d.readInt();
        p.rawSinr = d.readInt();
        p.rawRssi = d.readInt();
        p.rawLteRsrp = d.readInt();
        p.rawLteRsrq = d.readInt();
        p.rawLteSinr = d.readInt();
        p.rawLteRssi = d.readInt();
        p.rawNrRsrp = d.readInt();
        p.rawNrRsrq = d.readInt();
        p.rawNrSinr = d.readInt();
        p.networkMode = d.readUTF();
        p.source = d.readUTF();
        p.stale = d.readBoolean();
        // Existing deployments wrote records without any tail (very old), or with
        // only the 3-long run/fix tail (1.24.2). New records carry two more longs.
        int tail = d.available();
        if (tail == 3 * Long.BYTES || tail == 5 * Long.BYTES) {
            p.run = d.readLong();
            p.fixElapsedNs = d.readLong();
            p.fixWallMs = d.readLong();
            if (tail == 5 * Long.BYTES) {
                p.fixElapsedMs = d.readLong();
                p.rfElapsedMs = d.readLong();
            }
        }
        if (d.read() != -1) {
            throw new IllegalStateException("trailing bytes");
        }
        return p;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    // --------------------------------------------------- crash-safe line log

    /**
     * Pure-Java helper for an append-only line log with crash-safe compaction.
     *
     * <ul>
     *   <li>{@link #read} skips corrupt lines and keeps reading the valid ones
     *       (the old code stopped at the first bad line and then rewrote the file
     *       from only the prefix, permanently losing the rest).</li>
     *   <li>{@link #rewrite} writes a sibling temp file, fsyncs it and swaps it in
     *       with atomic same-directory renames, preserving the previous file as
     *       {@code .bak}. A crash leaves either the old file, the new file or the
     *       backup - never a half-written main file.</li>
     *   <li>{@link #append} fsyncs each line; callers surface failures to the UI.</li>
     * </ul>
     *
     * It only uses {@code java.io}, so host tests cover it without Robolectric.
     */
    static final class LogFile {
        interface Codec<T> {
            String encode(T value) throws Exception;

            T decode(String line) throws Exception;
        }

        static final class LoadResult<T> {
            final List<T> items;
            final int badLines;
            final boolean readError;
            final boolean usedBackup;

            LoadResult(List<T> items, int badLines, boolean readError, boolean usedBackup) {
                this.items = items;
                this.badLines = badLines;
                this.readError = readError;
                this.usedBackup = usedBackup;
            }
        }

        private LogFile() {
        }

        static File sibling(File file, String suffix) {
            File abs = file.getAbsoluteFile();
            return new File(abs.getParentFile(), abs.getName() + suffix);
        }

        static <T> LoadResult<T> read(File file, Codec<T> codec) {
            List<T> items = new ArrayList<>();
            int bad = 0;
            boolean readError = false;
            if (file != null && file.isFile()) {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(
                        new FileInputStream(file), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (line.length() == 0) continue;
                        try {
                            items.add(codec.decode(line));
                        } catch (Exception badLine) {
                            // Skip and keep reading: one corrupt row (or a version
                            // change in the middle of the log) must not hide later rows.
                            bad++;
                        }
                    }
                } catch (Exception e) {
                    readError = true;
                }
            }
            return new LoadResult<>(items, bad, readError, false);
        }

        /**
         * Reads the main file, skipping bad lines. Falls back to the {@code .bak}
         * copy when the main file is missing/unreadable or contains no usable row,
         * and flags {@code usedBackup} so the caller can repair the main file.
         */
        static <T> LoadResult<T> readWithBackup(File file, Codec<T> codec) {
            if (file == null) {
                return new LoadResult<>(new ArrayList<>(), 0, true, false);
            }
            File bak = sibling(file, ".bak");
            if (!file.isFile()) {
                if (bak.isFile()) {
                    LoadResult<T> b = read(bak, codec);
                    if (b.readError) {
                        // Keep the unreadable backup intact; do not rewrite anything.
                        return new LoadResult<>(new ArrayList<>(), b.badLines, true, false);
                    }
                    if (!b.items.isEmpty() || b.badLines == 0) {
                        return new LoadResult<>(b.items, b.badLines, false, true);
                    }
                    return new LoadResult<>(new ArrayList<>(), b.badLines, false, false);
                }
                return new LoadResult<>(new ArrayList<>(), 0, false, false);
            }
            LoadResult<T> main = read(file, codec);
            boolean mainUnusable = main.readError
                    || (main.items.isEmpty() && main.badLines > 0);
            if (!mainUnusable) {
                return main;
            }
            if (bak.isFile()) {
                LoadResult<T> b = read(bak, codec);
                if (!b.items.isEmpty()) {
                    return new LoadResult<>(b.items, main.badLines + b.badLines, false, true);
                }
            }
            return main;
        }

        /** @return null on success, otherwise a short error description */
        static <T> String rewrite(File file, List<T> items, Codec<T> codec) {
            if (file == null) {
                return "no file";
            }
            File abs = file.getAbsoluteFile();
            File parent = abs.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()
                    && !parent.isDirectory()) {
                return "cannot create directory";
            }
            File tmp = sibling(abs, ".tmp");
            File bak = sibling(abs, ".bak");
            try {
                try (FileOutputStream fos = new FileOutputStream(tmp, false)) {
                    BufferedWriter w = new BufferedWriter(new OutputStreamWriter(
                            fos, StandardCharsets.UTF_8));
                    if (items != null) {
                        for (T item : items) {
                            w.write(codec.encode(item));
                            w.newLine();
                        }
                    }
                    w.flush();
                    fos.getFD().sync();
                }
            } catch (Exception e) {
                deleteQuietly(tmp);
                return "write failed: " + e.getMessage();
            }
            boolean hadTarget = abs.isFile();
            if (hadTarget) {
                deleteQuietly(bak);
                if (!abs.renameTo(bak)) {
                    deleteQuietly(tmp);
                    return "backup rename failed";
                }
            }
            if (!tmp.renameTo(abs)) {
                if (hadTarget) {
                    deleteQuietly(abs);
                    //noinspection ResultOfMethodCallIgnored
                    bak.renameTo(abs);
                }
                deleteQuietly(tmp);
                return "replace rename failed";
            }
            return null;
        }

        static boolean append(File file, String line) {
            if (file == null || line == null) {
                return false;
            }
            try (FileOutputStream fos = new FileOutputStream(file, true)) {
                fos.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                fos.flush();
                fos.getFD().sync();
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        static void deleteQuietly(File f) {
            if (f == null) {
                return;
            }
            try {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            } catch (Throwable ignored) {
            }
        }
    }
}
