package com.xinhaoshaobin.app.publicedition;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Device / storage / battery / network facts.
 *
 * <p>P2-10: the old page re-ran the full {@code DeviceInfo.collect()} on the UI
 * thread every second while the dialog was open. Static facts are now collected
 * once; dynamic facts are refreshed on a background thread at most every
 * {@link #MIN_REFRESH_MS} and rendered back on the main thread.
 */
final class DevicePage {

    private static final long MIN_REFRESH_MS = 3000L;

    private final Context ctx;
    private final ScrollView root;
    private final LinearLayout box;
    private final List<KvView> views = new ArrayList<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "device-info-io");
        t.setDaemon(true);
        return t;
    });
    private final DeviceInfo.Section staticSection;
    private boolean collecting;
    private boolean disposed;
    private long lastCollectAt;

    DevicePage(Context c) {
        this.ctx = c;
        // Hardware/OS/display facts do not change while the dialog is open.
        staticSection = DeviceInfo.deviceSection(c);
        box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(c, 10);
        box.setPadding(p, p, p, Ui.dp(c, 4));

        LinearLayout actions = Ui.horizontal(c);
        actions.setPadding(Ui.dp(c, 2), 0, Ui.dp(c, 2), Ui.dp(c, 8));
        actions.addView(Ui.chip(c, "\u5bfc\u51fa\u8bbe\u5907\u4fe1\u606f", v -> export()));
        box.addView(actions);

        root = new ScrollView(c);
        root.setFillViewport(true);
        root.addView(box);
        // Paint what is available immediately; dynamic rows follow asynchronously.
        List<DeviceInfo.Section> initial = new ArrayList<>();
        initial.add(staticSection);
        render(initial);
        rebuild(true);
    }

    View view() {
        return root;
    }

    /** Called from MainActivity's 1 Hz refresh; internally throttled and off the UI thread. */
    void rebuild() {
        rebuild(false);
    }

    void rebuild(boolean force) {
        if (disposed) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (!force && collecting) {
            return;
        }
        if (!force && lastCollectAt != 0L && now - lastCollectAt < MIN_REFRESH_MS) {
            return;
        }
        collecting = true;
        lastCollectAt = now;
        io.execute(() -> {
            final List<DeviceInfo.Section> dynamic;
            try {
                dynamic = DeviceInfo.dynamicSections(ctx);
            } catch (Throwable t) {
                main.post(() -> collecting = false);
                return;
            }
            main.post(() -> {
                collecting = false;
                if (disposed) {
                    return;
                }
                List<DeviceInfo.Section> all = new ArrayList<>(dynamic.size() + 1);
                all.add(staticSection);
                all.addAll(dynamic);
                render(all);
            });
        });
    }

    /** Must run on the main thread. */
    private void render(List<DeviceInfo.Section> sections) {
        // Reuse the existing KvView row objects: destroying them every second used
        // to drop text selection while the user was copying a value.
        for (int i = 0; i < sections.size(); i++) {
            DeviceInfo.Section section = sections.get(i);
            KvView kv;
            if (i < views.size()) {
                kv = views.get(i);
                kv.setVisibility(View.VISIBLE);
            } else {
                kv = new KvView(ctx);
                kv.header(section.title);
                views.add(kv);
                box.addView(kv);
            }
            for (DeviceInfo.Pair p : section.pairs) {
                kv.put(p.k, p.v);
            }
        }
        for (int i = sections.size(); i < views.size(); i++) {
            views.get(i).setVisibility(View.GONE);
        }
    }

    private void export() {
        if (disposed) {
            return;
        }
        io.execute(() -> {
            String error = null;
            File file = null;
            try {
                List<DeviceInfo.Section> all = new ArrayList<>();
                all.add(staticSection);
                all.addAll(DeviceInfo.dynamicSections(ctx));
                StringBuilder sb = new StringBuilder();
                sb.append(Csv.line("\u9879\u76ee", "\u503c"));
                for (DeviceInfo.Section s : all) {
                    for (DeviceInfo.Pair p : s.pairs) {
                        sb.append(Csv.line(s.title + " / " + p.k, p.v));
                    }
                }
                file = Csv.write(ctx, "device", sb.toString());
            } catch (Throwable e) {
                error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            }
            final File out = file;
            final String err = error;
            main.post(() -> {
                if (disposed) {
                    return;
                }
                if (err == null && out != null) {
                    toast("\u5df2\u5bfc\u51fa\uff1a" + out.getAbsolutePath());
                } else {
                    toast("\u5bfc\u51fa\u5931\u8d25\uff1a" + err);
                }
            });
        });
    }

    /** Dialog dismissed / activity destroyed: stop background work and pending UI updates. */
    void dispose() {
        disposed = true;
        io.shutdownNow();
        main.removeCallbacksAndMessages(null);
    }

    private void toast(String s) {
        android.widget.Toast.makeText(ctx, s, android.widget.Toast.LENGTH_LONG).show();
    }
}
