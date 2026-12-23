package com.xinhaoshaobin.app.publicedition;

import android.content.Context;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Wi-Fi page: link details (IP/gateway/DNS/MAC), channel occupancy and the scan list
 * with sorting, band filtering and CSV export.
 */
final class WifiPage {

    private static final int SORT_RSSI = 0;
    private static final int SORT_CHANNEL = 1;
    private static final int SORT_NAME = 2;
    private static final int FILTER_ALL = 0;
    private static final int FILTER_24 = 1;
    private static final int FILTER_5 = 2;
    private static final int FILTER_6 = 3;
    private static final int MAX_ROWS = 80;

    private final Context ctx;
    private final ScrollView root;
    private final KvView kvLink;
    private final KvView kvList;
    private final WifiChannelView channels;
    private final Runnable onRefresh;
    private final TextView summary;
    private final TextView notice;
    private final TextView scanStatus;
    private final TextView sortChip;
    private final TextView filterChip;

    private WifiReader.Snap last;
    private int sort = SORT_RSSI;
    private int filter = FILTER_ALL;
    private String listSig = null;

    WifiPage(Context c, Runnable onRefresh) {
        this.ctx = c;
        this.onRefresh = onRefresh;
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(c, 8);
        box.setPadding(p, p, p, 0);

        // ---- header card: status + tools
        LinearLayout head = Ui.card(c);
        summary = Ui.text(c, "", 11.5f, c.getColor(R.color.text_dim));
        head.addView(summary);
        LinearLayout tools = Ui.horizontal(c);
        tools.setPadding(0, Ui.dp(c, 6), 0, 0);
        tools.addView(Ui.chip(c, "\u5237\u65b0", v -> {
            if (onRefresh != null) onRefresh.run();
        }));
        sortChip = Ui.chipGhost(c, "\u6392\u5e8f\uff1a\u4fe1\u53f7", v -> {
            sort = (sort + 1) % 3;
            updateSortChip();
            listSig = null;
            if (last != null) {
                update(last);
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = Ui.dp(c, 6);
        tools.addView(sortChip, lp);
        filterChip = Ui.chipGhost(c, "\u5168\u90e8", v -> {
            filter = (filter + 1) % 4;
            updateFilterChip();
            listSig = null;
            if (last != null) {
                update(last);
            }
        });
        tools.addView(filterChip, lp);
        tools.addView(Ui.chipGhost(c, "\u5bfc\u51fa", v -> export()), lp);
        head.addView(tools);
        scanStatus = Ui.text(c, "", 11f, c.getColor(R.color.text_dim));
        scanStatus.setVisibility(View.GONE);
        head.addView(scanStatus);
        box.addView(head);

        // ---- connected link
        kvLink = new KvView(c);
        kvLink.header("\u5df2\u8fde\u63a5\u70ed\u70b9");
        kvLink.put("ssid", "SSID", "\u2014", Ui.DEF);
        kvLink.put("bssid", "BSSID", "\u2014", Ui.DEF);
        kvLink.put("rssi", "\u4fe1\u53f7", "\u2014", Ui.DEF);
        kvLink.put("ch", "\u4fe1\u9053", "\u2014", Ui.DEF);
        kvLink.put("freq", "\u9891\u7387", "\u2014", Ui.DEF);
        kvLink.put("band", "\u9891\u6bb5", "\u2014", Ui.DEF);
        kvLink.put("width", "\u9891\u5bbd", "\u2014", Ui.DEF);
        kvLink.put("std", "\u6807\u51c6", "\u2014", Ui.DEF);
        kvLink.put("sec", "\u52a0\u5bc6", "\u2014", Ui.DEF);
        kvLink.put("speed", "\u534f\u5546\u901f\u7387", "\u2014", Ui.DEF);
        kvLink.put("ip", "IP", "\u2014", Ui.DEF);
        kvLink.put("gw", "\u7f51\u5173", "\u2014", Ui.DEF);
        kvLink.put("dns", "DNS", "\u2014", Ui.DEF);
        kvLink.put("mac", "MAC", "\u2014", Ui.DEF);
        box.addView(kvLink);

        // ---- channel chart
        LinearLayout chartCard = Ui.card(c);
        chartCard.addView(Ui.section(c, "\u4fe1\u9053\u5360\u7528"));
        channels = new WifiChannelView(c);
        chartCard.addView(channels, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(c, 130)));
        box.addView(chartCard);

        notice = Ui.text(c, "", 11f, c.getColor(R.color.text_faint));
        notice.setPadding(Ui.dp(c, 2), 0, Ui.dp(c, 2), Ui.dp(c, 4));
        box.addView(notice);

        kvList = new KvView(c);
        kvList.header("\u70ed\u70b9\u5217\u8868");
        kvList.put("empty", "\u70ed\u70b9", "\u2014", Ui.DEF);
        box.addView(kvList);

        root = new ScrollView(c);
        root.setFillViewport(true);
        root.addView(box);
        updateSortChip();
        updateFilterChip();
    }

    View view() {
        return root;
    }

    private void updateSortChip() {
        String[] names = {"\u6392\u5e8f\uff1a\u4fe1\u53f7", "\u6392\u5e8f\uff1a\u4fe1\u9053",
                "\u6392\u5e8f\uff1a\u540d\u79f0"};
        sortChip.setText(names[sort]);
    }

    private void updateFilterChip() {
        String[] names = {"\u5168\u90e8", "2.4G", "5G", "6G"};
        filterChip.setText(names[filter]);
    }

    void setScanStatus(String status) {
        scanStatus.setText(status);
        scanStatus.setVisibility(status == null || status.isEmpty() ? View.GONE : View.VISIBLE);
    }

    void update(WifiReader.Snap s) {
        if (s == null) {
            return;
        }
        // Avoid rebuilding a disabled page on every tick (also interrupts accessibility focus).
        if (!s.enabled && last != null && !last.enabled && s.scanAccess == last.scanAccess) {
            last = s;
            return;
        }
        last = s;
        if (!s.enabled) {
            summary.setText("WiFi \u672a\u5f00\u542f");
            notice.setVisibility(View.VISIBLE);
            notice.setText(s.scanAccess == WifiReader.ScanAccess.UNAVAILABLE
                    ? "无法读取 Wi-Fi 状态" : "请在系统设置中打开 Wi-Fi 后点刷新");
            channels.setAps(Collections.emptyList());
            int dim = ctx.getColor(R.color.text_faint);
            String[][] rows = {
                    {"ssid", "SSID"}, {"bssid", "BSSID"}, {"rssi", "\u4fe1\u53f7"},
                    {"ch", "\u4fe1\u9053"}, {"freq", "\u9891\u7387"}, {"band", "\u9891\u6bb5"},
                    {"width", "\u9891\u5bbd"}, {"std", "\u6807\u51c6"}, {"sec", "\u52a0\u5bc6"},
                    {"speed", "\u534f\u5546\u901f\u7387"}, {"ip", "IP"},
                    {"gw", "\u7f51\u5173"}, {"dns", "DNS"}, {"mac", "MAC"}};
            for (String[] r : rows) {
                kvLink.put(r[0], r[1], "\u2014", dim);
            }
            kvList.reset();
            kvList.header("\u70ed\u70b9\u5217\u8868");
            kvList.put("empty", "\u70ed\u70b9", "\u65e0", dim);
            listSig = null;
            return;
        }
        long ageMs = Math.max(0, SystemClock.elapsedRealtime() - s.newestScanUs / 1000);
        summary.setText(String.format(Locale.US,
                "Wi-Fi 已开启 · %d 个热点 · %s", s.aps.size(), s.newestScanUs == 0
                        ? "无有效扫描时间" : "最新观测 " + ageMs / 1000 + "s 前"));

        String ssid = s.ssid;
        if (ssid.length() == 0) {
            // A redacted BSSID must not be treated as proof of a hidden-SSID connection;
            // Snap.connected comes from WifiInfo.getNetworkId() instead.
            ssid = s.connected ? "<\u9690\u85cf SSID>" : "\u672a\u8fde\u63a5";
        }
        int dim = ctx.getColor(R.color.text_dim);
        kvLink.put("ssid", "SSID", ssid, s.ssid.length() == 0
                ? ctx.getColor(R.color.text_dim) : Ui.DEF);
        // Android 6+ returns 02:00:00:00:00:00 for ordinary apps; tell the user why
        // the row is empty instead of showing that placeholder as a real address.
        kvLink.put("bssid", "BSSID", s.bssid.length() == 0
                ? "\u7cfb\u7edf\u9650\u5236\u4e0d\u53ef\u7528" : s.bssid,
                s.bssid.length() == 0 ? dim : Ui.DEF);
        kvLink.put("rssi", "\u4fe1\u53f7", s.rssi == WifiReader.NA ? "\u2014"
                : s.rssi + " dBm", Ui.dbmColor(ctx, s.rssi));
        kvLink.put("ch", "\u4fe1\u9053", s.channel <= 0 ? "\u2014"
                : String.valueOf(s.channel));
        kvLink.put("freq", "\u9891\u7387", s.freq <= 0 ? "\u2014"
                : String.format(Locale.US, "%d MHz", s.freq));
        kvLink.put("band", "\u9891\u6bb5", s.freq <= 0 ? "\u2014" : WifiReader.bandOf(s.freq));
        kvLink.put("width", "\u9891\u5bbd", widthText(s));
        kvLink.put("std", "\u6807\u51c6", standardText(s));
        kvLink.put("sec", "\u52a0\u5bc6", securityOf(s));
        kvLink.put("speed", "\u534f\u5546\u901f\u7387", s.linkSpeed <= 0 ? "\u2014"
                : s.linkSpeed + " Mbps");
        kvLink.put("ip", "IP", Ui.nz(s.ip));
        kvLink.put("gw", "\u7f51\u5173", Ui.nz(s.gateway));
        String dns = s.dns1;
        if (s.dns2.length() > 0 && !s.dns2.equals(s.dns1)) {
            dns = dns + " / " + s.dns2;
        }
        kvLink.put("dns", "DNS", Ui.nz(dns));
        kvLink.put("mac", "MAC", s.mac.length() == 0
                ? "\u7cfb\u7edf\u9650\u5236\u4e0d\u53ef\u7528" : s.mac,
                s.mac.length() == 0 ? dim : Ui.DEF);

        List<WifiReader.Ap> shown = filtered(s.aps);
        channels.setAps(shown);
        notice.setVisibility(View.VISIBLE);
        if (s.scanAccess == WifiReader.ScanAccess.NEED_PERMISSION) {
            notice.setText("请授予应用精确定位权限以读取热点");
        } else if (s.scanAccess == WifiReader.ScanAccess.LOCATION_OFF) {
            notice.setText("请打开系统定位以读取热点");
        } else if (s.scanAccess == WifiReader.ScanAccess.UNAVAILABLE) {
            notice.setText("系统暂未提供热点列表");
        } else if (s.aps.isEmpty()) {
            notice.setText("暂无热点结果，可点刷新请求扫描");
        } else if (shown.isEmpty()) {
            notice.setText("当前筛选频段未发现热点，其他频段有结果");
        } else {
            notice.setText("显示 " + Math.min(shown.size(), MAX_ROWS) + " / " + s.aps.size() + " 个热点");
        }
        renderList(shown);
    }

    private List<WifiReader.Ap> filtered(List<WifiReader.Ap> in) {
        List<WifiReader.Ap> out = new ArrayList<>();
        for (WifiReader.Ap a : in) {
            String band = WifiReader.bandOf(a.freq);
            if (filter == FILTER_24 && !"2.4G".equals(band)) {
                continue;
            }
            if (filter == FILTER_5 && !"5G".equals(band)) {
                continue;
            }
            if (filter == FILTER_6 && !"6G".equals(band)) {
                continue;
            }
            out.add(a);
        }
        if (sort == SORT_CHANNEL) {
            out.sort((x, y) -> {
                if (x.channel != y.channel) {
                    return Integer.compare(x.channel, y.channel);
                }
                return y.rssi - x.rssi;
            });
        } else if (sort == SORT_NAME) {
            out.sort((x, y) -> x.ssid.compareToIgnoreCase(y.ssid));
        } else {
            out.sort((x, y) -> {
                if (x.connected != y.connected) {
                    return x.connected ? -1 : 1;
                }
                return y.rssi - x.rssi;
            });
        }
        return out;
    }

    private void renderList(List<WifiReader.Ap> aps) {
        StringBuilder sig = new StringBuilder();
        sig.append(sort).append(filter).append('|');
        int n = Math.min(aps.size(), MAX_ROWS);
        for (int i = 0; i < n; i++) {
            WifiReader.Ap a = aps.get(i);
            // Include every field rendered below, otherwise a SSID/connection/security/
            // width change with the same BSSID/rssi/channel leaves stale row text.
            sig.append(a.bssid).append(a.ssid).append(a.rssi).append(a.channel)
                    .append(a.freq).append(a.widthMhz).append(a.standard)
                    .append(a.cap).append(a.connected).append(';');
        }
        if (sig.toString().equals(listSig)) {
            return;
        }
        listSig = sig.toString();
        kvList.reset();
        kvList.header("\u70ed\u70b9\u5217\u8868");
        if (n == 0) {
            kvList.put("empty", "\u70ed\u70b9", "\u65e0", ctx.getColor(R.color.text_dim));
            return;
        }
        for (int i = 0; i < n; i++) {
            WifiReader.Ap a = aps.get(i);
            String name = (a.connected ? "\u25cf " : "") + (a.ssid.length() == 0
                    ? "<\u9690\u85cf>" : a.ssid);
            StringBuilder detail = new StringBuilder();
            detail.append(WifiReader.bandOf(a.freq)).append(" ch").append(a.channel);
            detail.append(' ').append(WifiReader.widthOf(a));
            String std = WifiReader.standardName(a.standard);
            if (std.length() > 0) {
                detail.append(' ').append(std);
            }
            detail.append(' ').append(WifiReader.security(a.cap));
            detail.append("  ").append(a.rssi).append(" dBm");
            kvList.put("ap" + i, name, detail.toString(), Ui.dbmColor(ctx, a.rssi));
        }
        if (aps.size() > n) {
            kvList.put("more", "\u2026", "\u5171 " + aps.size() + " \u4e2a\u70ed\u70b9",
                    ctx.getColor(R.color.text_faint));
        }
    }

    private String widthText(WifiReader.Snap s) {
        for (WifiReader.Ap a : s.aps) {
            if (a.connected) {
                return WifiReader.widthOf(a);
            }
        }
        return "\u2014";
    }

    private String standardText(WifiReader.Snap s) {
        for (WifiReader.Ap a : s.aps) {
            if (a.connected) {
                String v = WifiReader.standardName(a.standard);
                if (v.length() > 0) {
                    return v;
                }
            }
        }
        return "\u2014";
    }

    private String securityOf(WifiReader.Snap s) {
        for (WifiReader.Ap a : s.aps) {
            if (a.connected) {
                return WifiReader.security(a.cap);
            }
        }
        return "\u2014";
    }

    void export() {
        if (last == null || last.aps.isEmpty()) {
            toast("\u6682\u65e0\u70ed\u70b9\u6570\u636e");
            return;
        }
        try {
            List<WifiReader.Ap> list = filtered(last.aps);
            if (list.isEmpty()) {
                toast("当前筛选没有可导出的热点");
                return;
            }
            StringBuilder sb = new StringBuilder();
            sb.append(Csv.line("ssid", "bssid", "rssi_dbm", "freq_mhz", "band", "channel",
                    "width_mhz", "standard", "security", "connected"));
            for (WifiReader.Ap a : list) {
                sb.append(Csv.line(a.ssid, a.bssid, String.valueOf(a.rssi),
                        String.valueOf(a.freq), WifiReader.bandOf(a.freq),
                        String.valueOf(a.channel), String.valueOf(a.widthMhz),
                        WifiReader.standardName(a.standard), WifiReader.security(a.cap),
                        a.connected ? "1" : "0"));
            }
            File f = Csv.write(ctx, "wifi", sb.toString());
            toast("\u5df2\u5bfc\u51fa " + list.size() + " \u6761\uff1a" + f.getAbsolutePath());
        } catch (Exception e) {
            toast("\u5bfc\u51fa\u5931\u8d25\uff1a" + e.getMessage());
        }
    }

    private void toast(String s) {
        Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show();
    }
}
