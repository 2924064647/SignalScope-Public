package com.xinhaoshaobin.app.publicedition;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import java.io.File;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Static device / storage / battery facts.
 *
 * <p>P2-10: "device" is mostly static, so {@link #deviceSection(Context)} is built
 * once per dialog and cached by {@link DevicePage}; only {@link #dynamicSections}
 * (memory, storage, battery, network) is refreshed, on a background thread and at
 * a reduced rate. The Wi-Fi MAC is no longer read (Android 6+ always reports the
 * redacted 02:00:00:00:00:00 value) and the IP comes from the active network's
 * {@code LinkProperties} (IPv4 preferred, IPv6 fallback) instead of enumerating
 * every interface.
 */
final class DeviceInfo {

    private DeviceInfo() {
    }

    static final class Pair {
        final String k;
        final String v;

        Pair(String k, String v) {
            this.k = k;
            this.v = v;
        }
    }

    static final class Section {
        final String title;
        final List<Pair> pairs = new ArrayList<>();

        Section(String title) {
            this.title = title;
        }
    }

    /** Full snapshot; safe to call off the UI thread. */
    static List<Section> collect(Context c) {
        List<Section> out = new ArrayList<>();
        out.add(deviceSection(c));
        out.addAll(dynamicSections(c));
        return out;
    }

    /** Static hardware/OS/display facts; call once and cache. */
    static Section deviceSection(Context c) {
        Section dev = new Section("\u8bbe\u5907\u4fe1\u606f");
        dev.pairs.add(new Pair("\u578b\u53f7", nz(Build.MODEL)));
        dev.pairs.add(new Pair("\u54c1\u724c", nz(Build.BRAND) + " / " + nz(Build.MANUFACTURER)));
        dev.pairs.add(new Pair("Android \u7248\u672c", nz(Build.VERSION.RELEASE)));
        dev.pairs.add(new Pair("SDK", String.valueOf(Build.VERSION.SDK_INT)));
        String abi = Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0
                ? Build.SUPPORTED_ABIS[0] : "\u2014";
        dev.pairs.add(new Pair("ABI", abi));
        dev.pairs.add(new Pair("CPU", nz(Build.HARDWARE) + " \u00b7 "
                + Runtime.getRuntime().availableProcessors() + " \u6838"));
        DisplayMetrics dm = metrics(c);
        dev.pairs.add(new Pair("\u5206\u8fa8\u7387", dm.widthPixels + " \u00d7 " + dm.heightPixels));
        dev.pairs.add(new Pair("\u50cf\u7d20\u5bc6\u5ea6", dm.densityDpi + " dpi"));
        dev.pairs.add(new Pair("\u5f00\u673a\u65f6\u957f", uptime()));
        return dev;
    }

    /** Memory / storage / battery / network: the only parts worth refreshing. */
    static List<Section> dynamicSections(Context c) {
        List<Section> out = new ArrayList<>();

        Section mem = new Section("\u5b58\u50a8\u4e0e\u5185\u5b58");
        try {
            ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            if (am != null) {
                am.getMemoryInfo(mi);
                mem.pairs.add(new Pair("\u5185\u5b58",
                        gb(mi.totalMem - mi.availMem) + " / " + gb(mi.totalMem)));
            }
        } catch (Exception ignored) {
        }
        try {
            File path = Environment.getDataDirectory();
            StatFs fs = new StatFs(path.getPath());
            long total = fs.getTotalBytes();
            long free = fs.getAvailableBytes();
            mem.pairs.add(new Pair("\u5b58\u50a8", gb(total - free) + " / " + gb(total)));
        } catch (Exception ignored) {
        }
        out.add(mem);

        Section bat = new Section("\u7535\u6c60");
        try {
            Intent intent = c.registerReceiver(null, new IntentFilter(
                    Intent.ACTION_BATTERY_CHANGED));
            if (intent != null) {
                int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                int temp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
                int volt = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
                int pct = scale > 0 ? level * 100 / scale : -1;
                bat.pairs.add(new Pair("\u7535\u91cf",
                        level >= 0 && scale > 0 ? pct + " %" : "\u2014"));
                bat.pairs.add(new Pair("\u72b6\u6001", batteryStatus(status)));
                bat.pairs.add(new Pair("\u6e29\u5ea6", temp > 0
                        ? String.format(Locale.US, "%.1f \u00b0C", temp / 10f) : "\u2014"));
                bat.pairs.add(new Pair("\u7535\u538b", volt > 0
                        ? String.format(Locale.US, "%.3f V", volt / 1000f) : "\u2014"));
            }
        } catch (Exception ignored) {
        }
        out.add(bat);

        Section net = new Section("\u7f51\u7edc");
        net.pairs.add(new Pair("IP", nz(ipAddress(c))));
        // Android 6+ redacts getMacAddress() to 02:00:00:00:00:00 for normal apps.
        net.pairs.add(new Pair("WiFi MAC",
                "\u4e0d\u53ef\u8bfb\uff08Android 6+ \u7cfb\u7edf\u9650\u5236\uff09"));
        out.add(net);
        return out;
    }

    private static DisplayMetrics metrics(Context c) {
        DisplayMetrics dm = new DisplayMetrics();
        try {
            WindowManager wm = (WindowManager) c.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                wm.getDefaultDisplay().getRealMetrics(dm);
            }
        } catch (Exception ignored) {
        }
        return dm;
    }

    private static String batteryStatus(int s) {
        switch (s) {
            case BatteryManager.BATTERY_STATUS_CHARGING:
                return "\u5145\u7535\u4e2d";
            case BatteryManager.BATTERY_STATUS_DISCHARGING:
                return "\u653e\u7535\u4e2d";
            case BatteryManager.BATTERY_STATUS_FULL:
                return "\u5df2\u5145\u6ee1";
            case BatteryManager.BATTERY_STATUS_NOT_CHARGING:
                return "\u672a\u5145\u7535";
            default:
                return "\u672a\u77e5";
        }
    }

    private static String gb(long bytes) {
        return String.format(Locale.US, "%.1f GB", bytes / 1073741824.0);
    }

    private static String uptime() {
        long s = SystemClock.elapsedRealtime() / 1000;
        long h = s / 3600;
        long m = (s % 3600) / 60;
        return h + " h " + m + " min";
    }

    /**
     * Address of the currently active network: IPv4 preferred, IPv6 fallback.
     * Returns "" when there is no active network or the lookup is not permitted.
     */
    static String ipAddress(Context c) {
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getApplicationContext()
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return "";
            }
            Network n = cm.getActiveNetwork();
            LinkProperties lp = n == null ? null : cm.getLinkProperties(n);
            if (lp == null) {
                return "";
            }
            String v6 = "";
            for (LinkAddress la : lp.getLinkAddresses()) {
                InetAddress a = la == null ? null : la.getAddress();
                if (a == null || a.isLoopbackAddress() || a.isLinkLocalAddress()
                        || a.isAnyLocalAddress()) {
                    continue;
                }
                if (a instanceof Inet4Address) {
                    return a.getHostAddress();
                }
                if (v6.length() == 0 && a instanceof Inet6Address) {
                    v6 = a.getHostAddress();
                }
            }
            return v6;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String nz(String s) {
        return s == null || s.length() == 0 ? "\u2014" : s;
    }
}
