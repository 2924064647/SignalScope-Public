package com.xinhaoshaobin.app.publicedition;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.LruCache;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Online raster tile loader for the AutoNavi (高德) tile service, with an
 * in-memory LRU cache and a persistent disk cache so a track can be reviewed
 * again without re-downloading.
 *
 * <p>Reliability (P2-18/P2-19):
 * <ul>
 *   <li>All dedupe/queue/backoff state is owned by the main thread; a key is only
 *       removed from the pending map <em>after</em> its bitmap is in the LruCache.</li>
 *   <li>The queue is bounded ({@link #MAX_PENDING}) and ordered by distance to the
 *       viewport centre; when a drag fills the queue, the farthest <em>queued</em>
 *       tile is dropped for a closer one.</li>
 *   <li>Failed tiles back off exponentially (2 s .. 60 s per key); only due keys are
 *       requested from {@code onDraw}.  A boolean network-error flag drives the UI
 *       hint instead of the old fragile {@code failures()%12==0} test.</li>
 *   <li>{@link #shutdown()} bumps a generation so in-flight results are dropped; a
 *       later {@link #get} or {@link #restart()} transparently rebuilds the workers
 *       instead of throwing RejectedExecutionException.</li>
 * </ul>
 *
 * No SDK, no API key: it uses the public web tile end-points that the AMap
 * web pages themselves use. Attribution is drawn by the map view.
 */
final class TileLoader {

    interface Listener {
        /** Called on the main thread when a tile became available (or failed). */
        void onTileReady();
    }

    static final int STYLE_STANDARD = 0;
    static final int STYLE_SATELLITE = 1;

    private static final int WORKERS = 4;
    /** Bound on queued + running tile jobs. */
    static final int MAX_PENDING = 48;

    private static final int ERROR_NONE = 0;
    private static final int ERROR_NOT_FOUND = 1;
    private static final int ERROR_NETWORK = 2;

    private final Context app;
    private final LruCache<String, Bitmap> mem;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final File diskDir;
    private final Listener listener;
    private final AtomicInteger failures = new AtomicInteger();

    /**
     * Guards {@link #tasks}, {@link #closed}, {@link #generation}, {@link #workers}
     * and the focus coordinates. Workers only take work under this lock; the main
     * thread does every map/cache/backoff mutation.
     */
    private final Object qLock = new Object();
    private final Map<String, TileTask> tasks = new LinkedHashMap<>();
    private final List<Thread> workers = new ArrayList<>();
    private boolean closed;
    private int generation;
    private int focusTx;
    private int focusTy;
    private int seq;

    // Main-thread-only state (never touched by a worker).
    private final Map<String, Integer> failCounts = new HashMap<>();
    private final Map<String, Long> retryAt = new HashMap<>();
    private boolean hasNetworkError;
    private ConnectivityManager.NetworkCallback networkCallback;

    TileLoader(Context c, Listener l) {
        this.listener = l;
        this.app = c.getApplicationContext() != null ? c.getApplicationContext() : c;
        int maxKb = (int) (Runtime.getRuntime().maxMemory() / 1024 / 8);
        mem = new LruCache<String, Bitmap>(Math.min(maxKb, 48 * 1024)) {
            @Override
            protected int sizeOf(String key, Bitmap value) {
                return value.getByteCount() / 1024;
            }
        };
        File base = c.getCacheDir();
        diskDir = new File(base, "amtiles");
        //noinspection ResultOfMethodCallIgnored
        diskDir.mkdirs();
        registerNetwork();
    }

    int failures() {
        return failures.get();
    }

    /** True while at least one tile failed for a network reason and no tile has succeeded since. */
    boolean hasNetworkError() {
        return hasNetworkError;
    }

    void resetFailures() {
        failures.set(0);
        failCounts.clear();
        retryAt.clear();
        hasNetworkError = false;
    }

    /** Tile coordinates the user is looking at; closer tiles are queued first. */
    void setFocusTile(int tx, int ty) {
        focusTx = tx;
        focusTy = ty;
    }

    static String url(int style, int z, int x, int y) {
        int n = (Math.abs((x + y) % 4)) + 1;
        if (style == STYLE_SATELLITE) {
            return "https://webst0" + n + ".is.autonavi.com/appmaptile?style=6&x="
                    + x + "&y=" + y + "&z=" + z;
        }
        return "https://webrd0" + n + ".is.autonavi.com/appmaptile?lang=zh_cn&size=1"
                + "&scale=1&style=8&x=" + x + "&y=" + y + "&z=" + z;
    }

    private static String key(int style, int z, int x, int y) {
        return style + "/" + z + "/" + x + "/" + y;
    }

    /**
     * Returns a cached bitmap, or null while it is being fetched / cooling down.
     * Must be called on the main thread.
     */
    Bitmap get(int style, int z, int x, int y) {
        final String k = key(style, z, x, y);
        Bitmap b = mem.get(k);
        if (b != null) {
            return b;
        }
        long now = SystemClock.elapsedRealtime();
        synchronized (qLock) {
            if (closed) {
                // Re-attached view (or first get after shutdown): rebuild workers.
                closed = false;
                generation++;
                failCounts.clear();
                retryAt.clear();
                hasNetworkError = false;
                ensureWorkersLocked();
                registerNetwork();
            } else {
                ensureWorkersLocked();
            }
            if (tasks.containsKey(k)) {
                return null; // queued or running
            }
            Long due = retryAt.get(k);
            if (due != null && now < due) {
                return null; // negative cache: do not hammer a failing tile
            }
            double priority = priority(x, y);
            if (tasks.size() >= MAX_PENDING) {
                TileTask victim = farthestQueuedLocked();
                // Keep the closer tile; if the queue only holds running jobs or the
                // new tile is farther than everything queued, try again next frame.
                if (victim == null || victim.priority <= priority) {
                    return null;
                }
                tasks.remove(victim.key);
            }
            TileTask task = new TileTask(k, style, z, x, y, generation, priority, seq++);
            tasks.put(k, task);
            qLock.notifyAll();
        }
        return null;
    }

    // ------------------------------------------------------------ scheduling

    private double priority(int tx, int ty) {
        double dx = (double) tx - focusTx;
        double dy = (double) ty - focusTy;
        return dx * dx + dy * dy;
    }

    /** Caller holds qLock and has already verified the worker generation. */
    private TileTask pickBestLocked() {
        TileTask best = null;
        for (TileTask t : tasks.values()) {
            if (t.running) continue;
            if (best == null || t.priority < best.priority
                    || (t.priority == best.priority && t.seq < best.seq)) {
                best = t;
            }
        }
        return best;
    }

    /** Caller holds qLock. */
    private TileTask farthestQueuedLocked() {
        TileTask worst = null;
        for (TileTask t : tasks.values()) {
            if (t.running) continue;
            if (worst == null || t.priority > worst.priority
                    || (t.priority == worst.priority && t.seq > worst.seq)) {
                worst = t;
            }
        }
        return worst;
    }

    /** Caller holds qLock. */
    private void ensureWorkersLocked() {
        for (int i = workers.size() - 1; i >= 0; i--) {
            if (!workers.get(i).isAlive()) {
                workers.remove(i);
            }
        }
        while (workers.size() < WORKERS) {
            final int gen = generation;
            Thread t = new Thread(() -> workerLoop(gen), "tile-worker-" + workers.size());
            t.setDaemon(true);
            workers.add(t);
            t.start();
        }
    }

    private void workerLoop(int myGen) {
        while (true) {
            TileTask task;
            synchronized (qLock) {
                task = null;
                while (!closed && generation == myGen && task == null) {
                    task = pickBestLocked();
                    if (task == null) {
                        try {
                            qLock.wait(500L);
                        } catch (InterruptedException ignored) {
                            // Re-check closed/generation below.
                        }
                    }
                }
                if (closed || generation != myGen || task == null) {
                    return;
                }
                task.running = true;
            }
            final TileTask job = task;
            TileDownload result;
            try {
                result = loadTile(job);
            } catch (Throwable t) {
                result = new TileDownload(null, ERROR_NETWORK);
            }
            final TileDownload done = result;
            // Drop results from a previous generation (shutdown/restart happened
            // while the HTTP request was in flight) instead of posting them back
            // into an evicted cache.
            if (closed || generation != myGen) {
                return;
            }
            main.post(() -> deliver(job, done));
        }
    }

    /** Runs on the main thread. */
    private void deliver(TileTask t, TileDownload d) {
        if (closed || t.gen != generation) {
            return;
        }
        if (d.bitmap != null) {
            // Publish to the cache BEFORE releasing the pending key so onDraw can
            // never observe "not pending, not cached" and start a duplicate load.
            mem.put(t.key, d.bitmap);
            synchronized (qLock) {
                if (tasks.get(t.key) == t) {
                    tasks.remove(t.key);
                }
            }
            failCounts.remove(t.key);
            retryAt.remove(t.key);
            hasNetworkError = false;
            if (listener != null) {
                listener.onTileReady();
            }
            return;
        }
        synchronized (qLock) {
            if (tasks.get(t.key) == t) {
                tasks.remove(t.key);
            }
        }
        failures.incrementAndGet();
        int count = (failCounts.containsKey(t.key) ? failCounts.get(t.key) : 0) + 1;
        failCounts.put(t.key, count);
        retryAt.put(t.key, SystemClock.elapsedRealtime() + FailurePolicy.delayMs(count));
        if (d.error != ERROR_NOT_FOUND) {
            hasNetworkError = true;
        }
        if (listener != null) {
            // Repaint so the "needs network" hint can appear (or disappear).
            listener.onTileReady();
        }
    }

    // --------------------------------------------------------------- loading

    private TileDownload loadTile(TileTask t) {
        File f = diskFile(t.style, t.z, t.x, t.y);
        Bitmap loaded = null;
        if (f.isFile()) {
            try {
                loaded = BitmapFactory.decodeFile(f.getAbsolutePath());
            } catch (Throwable ignored) {
            }
            if (loaded == null) {
                // Truncated/corrupt cache file: drop it and re-download.
                try {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                } catch (Throwable ignored) {
                }
            }
        }
        if (loaded != null) {
            return new TileDownload(loaded, ERROR_NONE);
        }
        return download(t.style, t.z, t.x, t.y, f);
    }

    private File diskFile(int style, int z, int x, int y) {
        File dir = new File(diskDir, (style == STYLE_SATELLITE ? "sat" : "std") + "/" + z
                + "/" + x);
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return new File(dir, y + ".png");
    }

    private TileDownload download(int style, int z, int x, int y, File target) {
        HttpURLConnection conn = null;
        try {
            URL u = new URL(url(style, z, x, y));
            conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko)"
                            + " Chrome/120.0 Mobile Safari/537.36");
            conn.setRequestProperty("Referer", "https://www.amap.com/");
            int code = conn.getResponseCode();
            if (code == 404 || code == 410) {
                return new TileDownload(null, ERROR_NOT_FOUND);
            }
            if (code != 200) {
                return new TileDownload(null, ERROR_NETWORK);
            }
            byte[] data;
            try (InputStream in = conn.getInputStream()) {
                data = readAll(in);
            }
            if (data == null || data.length < 100) {
                return new TileDownload(null, ERROR_NETWORK);
            }
            Bitmap b = BitmapFactory.decodeByteArray(data, 0, data.length);
            if (b == null) {
                return new TileDownload(null, ERROR_NOT_FOUND);
            }
            try (FileOutputStream fos = new FileOutputStream(target)) {
                fos.write(data);
            } catch (Exception ignored) {
            }
            return new TileDownload(b, ERROR_NONE);
        } catch (Throwable t) {
            return new TileDownload(null, ERROR_NETWORK);
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        int total = 0;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > 2 * 1024 * 1024) {
                break;
            }
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    // ------------------------------------------------------------ lifecycle

    /** Rebuilds workers and the network watcher after a detach/attach cycle. */
    void restart() {
        synchronized (qLock) {
            if (!closed && !workers.isEmpty()) {
                return;
            }
            closed = false;
            generation++;
            failCounts.clear();
            retryAt.clear();
            hasNetworkError = false;
            ensureWorkersLocked();
        }
        registerNetwork();
    }

    void shutdown() {
        unregisterNetwork();
        List<Thread> old;
        synchronized (qLock) {
            closed = true;
            generation++;
            tasks.clear();
            old = new ArrayList<>(workers);
            workers.clear();
            qLock.notifyAll();
        }
        for (Thread t : old) {
            t.interrupt();
        }
        mem.evictAll();
    }

    private void registerNetwork() {
        if (networkCallback != null) {
            return;
        }
        try {
            ConnectivityManager cm = (ConnectivityManager) app
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return;
            }
            ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    // Network came back: forget per-key cooldowns and repaint.
                    main.post(() -> {
                        if (closed) {
                            return;
                        }
                        failCounts.clear();
                        retryAt.clear();
                        hasNetworkError = false;
                        failures.set(0);
                        if (listener != null) {
                            listener.onTileReady();
                        }
                    });
                }
            };
            cm.registerDefaultNetworkCallback(cb);
            networkCallback = cb;
        } catch (Throwable ignored) {
            // ACCESS_NETWORK_STATE missing / ROM quirk: backoff still recovers on its own.
        }
    }

    private void unregisterNetwork() {
        if (networkCallback == null) {
            return;
        }
        try {
            ConnectivityManager cm = (ConnectivityManager) app
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                cm.unregisterNetworkCallback(networkCallback);
            }
        } catch (Throwable ignored) {
        }
        networkCallback = null;
    }

    // -------------------------------------------------------- pure helpers

    /** Per-key exponential backoff used for failed tiles; pure Java, host-tested. */
    static final class FailurePolicy {
        static final long BASE_MS = 2000L;
        static final long MAX_MS = 60000L;

        private FailurePolicy() {
        }

        /** @param failures number of consecutive failures for one tile (>= 1) */
        static long delayMs(int failures) {
            if (failures <= 1) {
                return BASE_MS;
            }
            int shift = Math.min(failures - 1, 20);
            return Math.min(MAX_MS, BASE_MS << shift);
        }
    }

    private static final class TileTask {
        final String key;
        final int style, z, x, y;
        final int gen;
        final double priority;
        final long seq;
        boolean running;

        TileTask(String key, int style, int z, int x, int y, int gen, double priority, long seq) {
            this.key = key;
            this.style = style;
            this.z = z;
            this.x = x;
            this.y = y;
            this.gen = gen;
            this.priority = priority;
            this.seq = seq;
        }
    }

    private static final class TileDownload {
        final Bitmap bitmap;
        final int error;

        TileDownload(Bitmap bitmap, int error) {
            this.bitmap = bitmap;
            this.error = error;
        }
    }
}
