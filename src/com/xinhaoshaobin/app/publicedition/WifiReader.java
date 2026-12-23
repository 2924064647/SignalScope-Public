package com.xinhaoshaobin.app.publicedition;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.SystemClock;
import android.provider.Settings;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Wi-Fi scan + channel helpers. */
final class WifiReader {

    static final int NA = Integer.MIN_VALUE;

    enum ScanAccess { READY, WIFI_OFF, NEED_PERMISSION, LOCATION_OFF, UNAVAILABLE }
    enum ScanRequest { ACCEPTED, NOT_ACCEPTED, UNAVAILABLE }

    private WifiReader() {
    }

    static final class Ap {
        String ssid = "";
        String bssid = "";
        String cap = "";
        int rssi = NA;
        int freq;
        int channel;
        int widthMhz;
        int standard = -1;
        boolean connected;
    }

    static final class Snap {
        boolean enabled;
        /** True when WifiInfo reports an active network (getNetworkId() != -1). */
        boolean connected;
        ScanAccess scanAccess = ScanAccess.UNAVAILABLE;
        String ssid = "";
        String bssid = "";
        String ip = "";
        int rssi = NA;
        int freq;
        int channel;
        int linkSpeed;
        String gateway = "";
        String dns1 = "";
        String dns2 = "";
        String mac = "";
        long newestScanUs;
        final List<Ap> aps = new ArrayList<>();
    }

    static Snap read(Context ctx) {
        Snap s = new Snap();
        WifiManager wm = (WifiManager) ctx.getApplicationContext()
                .getSystemService(Context.WIFI_SERVICE);
        if (wm == null) {
            return s;
        }
        try {
            s.enabled = wm.isWifiEnabled();
        } catch (RuntimeException e) {
            return s;
        }
        if (!s.enabled) {
            s.scanAccess = ScanAccess.WIFI_OFF;
            return s;
        }
        s.scanAccess = scanAccess(ctx);
        try {
            WifiInfo wi = wm.getConnectionInfo();
            if (wi != null) {
                boolean connected = true;
                try {
                    // A disconnected WifiInfo can still carry the last SSID/BSSID; do not
                    // present it as the current link (or as a "hidden SSID" connection).
                    connected = wi.getNetworkId() != -1;
                } catch (RuntimeException ignored) {
                }
                s.connected = connected;
                if (connected) {
                    s.ssid = clean(wi.getSSID());
                    // Android 6+ redacts getBSSID()/getMacAddress() to 02:00:00:00:00:00
                    // for ordinary apps; show it as unavailable rather than as a fake address.
                    s.bssid = cleanMac(wi.getBSSID());
                    s.rssi = wi.getRssi();
                    s.freq = wi.getFrequency();
                    s.channel = channelOf(s.freq);
                    s.linkSpeed = wi.getLinkSpeed();
                    s.ip = ip(wm);
                    s.mac = cleanMac(wi.getMacAddress());
                    android.net.DhcpInfo dh = wm.getDhcpInfo();
                    if (dh != null) {
                        s.gateway = ipv4(dh.gateway);
                        s.dns1 = ipv4(dh.dns1);
                        s.dns2 = ipv4(dh.dns2);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        List<ScanResult> results = null;
        if (s.scanAccess == ScanAccess.READY) {
            try {
                results = wm.getScanResults();
            } catch (Exception ignored) {
                s.scanAccess = ScanAccess.UNAVAILABLE;
            }
        }
        if (results == null) {
            results = Collections.emptyList();
        }
        long nowUs = SystemClock.elapsedRealtimeNanos() / 1000;
        for (ScanResult r : results) {
            if (r == null) {
                continue;
            }
            if (r.timestamp > s.newestScanUs && r.timestamp <= nowUs) {
                s.newestScanUs = r.timestamp;
            }
            Ap a = new Ap();
            a.ssid = r.SSID == null ? "" : r.SSID;
            a.bssid = cleanMac(r.BSSID);
            a.cap = r.capabilities == null ? "" : r.capabilities;
            a.rssi = r.level;
            a.freq = r.frequency;
            a.channel = channelOf(a.freq);
            try {
                a.widthMhz = channelWidthMhz(r.channelWidth);
            } catch (Throwable ignored) {
            }
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                try {
                    a.standard = r.getWifiStandard();
                } catch (Throwable ignored) {
                }
            }
            a.connected = a.bssid.length() > 0 && a.bssid.equalsIgnoreCase(s.bssid);
            s.aps.add(a);
        }
        Collections.sort(s.aps, WifiReader::compareAps);
        return s;
    }

    /**
     * Total order for the scan list: connected first, then 5 GHz (channel >= 100) before
     * 2.4 GHz, then stronger RSSI first. The previous comparator only had the
     * "x is 5G, y is 2.4G" branch and fell through to RSSI for the reverse pair, so
     * compare(x, y) and compare(y, x) could both be negative; TimSort throws
     * "Comparison method violates its general contract" once the list has 32+ entries.
     * Every tier is symmetric and ties are broken deterministically by channel, BSSID
     * and SSID, so repeated scans sort identically.
     */
    static int compareAps(Ap x, Ap y) {
        if (x == y) {
            return 0;
        }
        if (x.connected != y.connected) {
            return x.connected ? -1 : 1;
        }
        boolean xHigh = x.channel >= 100;
        boolean yHigh = y.channel >= 100;
        if (xHigh != yHigh) {
            return xHigh ? -1 : 1;
        }
        int c = Integer.compare(y.rssi, x.rssi);
        if (c != 0) {
            return c;
        }
        c = Integer.compare(x.channel, y.channel);
        if (c != 0) {
            return c;
        }
        c = String.valueOf(x.bssid).compareToIgnoreCase(String.valueOf(y.bssid));
        if (c != 0) {
            return c;
        }
        return String.valueOf(x.ssid).compareTo(String.valueOf(y.ssid));
    }

    /**
     * True when a MAC/BSSID is missing or one of the privacy placeholders Android hands
     * to ordinary apps: empty, "unknown", all zeroes (also with 1-digit groups), or the
     * fixed 02:00:00:00:00:00 redaction value.
     */
    static boolean isRedactedMac(String mac) {
        if (mac == null) {
            return true;
        }
        String m = mac.trim().toLowerCase(Locale.US);
        if (m.length() == 0 || m.contains("unknown")) {
            return true;
        }
        StringBuilder hex = new StringBuilder(m.length());
        for (int i = 0; i < m.length(); i++) {
            char c = m.charAt(i);
            if (c == ':' || c == '-' || c == '.' || c == ' ') {
                continue;
            }
            hex.append(c);
        }
        if (hex.length() == 0) {
            return true;
        }
        boolean allZero = true;
        for (int i = 0; i < hex.length(); i++) {
            if (hex.charAt(i) != '0') {
                allZero = false;
                break;
            }
        }
        if (allZero) {
            return true;
        }
        String h = hex.toString();
        return "020000000000".equals(h) || "ffffffffffff".equals(h);
    }

    /** Returns a usable MAC/BSSID or "" when the system only exposes a redacted value. */
    static String cleanMac(String mac) {
        return isRedactedMac(mac) ? "" : mac.trim();
    }

    static String clean(String ssid) {
        if (ssid == null) {
            return "";
        }
        if (ssid.length() >= 2 && ssid.startsWith("\"") && ssid.endsWith("\"")) {
            ssid = ssid.substring(1, ssid.length() - 1);
        }
        String lower = ssid.toLowerCase(Locale.US);
        if (lower.contains("unknown ssid") || lower.equals("<unknown ssid>")) {
            return "";
        }
        return ssid;
    }

    static int channelOf(int freq) {
        if (freq == 2484) {
            return 14;
        }
        if (freq >= 2400 && freq < 2500) {
            return (freq - 2407) / 5;
        }
        if (freq >= 4900 && freq < 5925) {
            return (freq - 5000) / 5;
        }
        if (freq >= 5925 && freq < 7200) {
            return (freq - 5950) / 5;
        }
        return 0;
    }

    static String bandOf(int freq) {
        if (freq >= 2400 && freq < 2500) {
            return "2.4G";
        }
        if (freq >= 4900 && freq < 5925) {
            return "5G";
        }
        if (freq >= 5925 && freq < 7200) {
            return "6G";
        }
        return "?";
    }

    /** Channel width: real value when the ROM reports it, else a rough estimate. */
    static int channelWidthMhz(int enumValue) {
        // ScanResult.channelWidth / getChannelWidth() is the
        // WifiAnnotations.ChannelWidth enum, NOT MHz.
        switch (enumValue) {
            case 0: return 20;   // CHANNEL_WIDTH_20MHZ
            case 1: return 40;   // CHANNEL_WIDTH_40MHZ
            case 2: return 80;   // CHANNEL_WIDTH_80MHZ
            case 3: return 160;  // CHANNEL_WIDTH_160MHZ
            case 4: return 160;  // CHANNEL_WIDTH_80P80MHZ (two 80 MHz channels)
            case 5: return 320;  // CHANNEL_WIDTH_320MHZ
            default: return -1;
        }
    }

    /** Channel width: real value when the ROM reports it, else a rough estimate. */
    static String widthOf(Ap a) {
        if (a == null) {
            return "\u2014";
        }
        if (a.widthMhz > 0) {
            return a.widthMhz + "M";
        }
        switch (a.standard) {
            case 6:
                return "~20/40/80/160M";
            case 5:
                return "~20/40/80M";
            case 4:
                return "~20/40M";
            case 3:
            case 2:
            case 1:
                return "~20M";
            default:
                return a.freq >= 4900 ? "~20/40/80M" : "~20M";
        }
    }

    static String standardName(int std) {
        switch (std) {
            case 1:
                return "11a/b/g"; // WifiAnnotations.WIFI_STANDARD_LEGACY
            case 4:
                return "11n";
            case 5:
                return "11ac";
            case 6:
                return "11ax";
            case 7:
                return "11ad";
            case 8:
                return "11be";
            default:
                return "";
        }
    }

    static String security(String cap) {
        if (cap == null) {
            return "\u5f00\u653e";
        }
        // ScanResult.capabilities is a concatenation of "[WPA2-PSK-CCMP][RSN-PSK-CCMP]"
        // style tokens. Match whole tokens (so e.g. "WPA2" is not found inside a longer
        // vendor word) and check OWE before RSN/WPA2: an "[RSN-OWE-CCMP]" AP is OWE, not
        // WPA2, and "[RSN-SAE-CCMP]" / "[WPA3-SAE-CCMP]" is WPA3.
        boolean sae = false, wpa3 = false, eap = false, owe = false;
        boolean rsn = false, wpa2 = false, wpa = false, wep = false;
        for (String tok : cap.toUpperCase(Locale.US).split("[^A-Z0-9]+")) {
            switch (tok) {
                case "SAE":
                    sae = true;
                    break;
                case "WPA3":
                    wpa3 = true;
                    break;
                case "EAP":
                    eap = true;
                    break;
                case "OWE":
                    owe = true;
                    break;
                case "RSN":
                    rsn = true;
                    break;
                case "WPA2":
                    wpa2 = true;
                    break;
                case "WPA":
                    wpa = true;
                    break;
                case "WEP":
                    wep = true;
                    break;
                default:
                    break;
            }
        }
        if (sae || wpa3) {
            return "WPA3";
        }
        if (eap) {
            return "802.1X";
        }
        if (owe) {
            return "OWE";
        }
        if (rsn || wpa2) {
            return "WPA2";
        }
        if (wpa) {
            return "WPA";
        }
        if (wep) {
            return "WEP";
        }
        return "\u5f00\u653e";
    }

    @SuppressWarnings("deprecation")
    private static ScanAccess scanAccess(Context ctx) {
        if (ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            return ScanAccess.NEED_PERMISSION;
        }
        try {
            LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                return lm != null && lm.isLocationEnabled() ? ScanAccess.READY : ScanAccess.LOCATION_OFF;
            }
            return Settings.Secure.getInt(ctx.getContentResolver(), Settings.Secure.LOCATION_MODE, 0) != 0
                    ? ScanAccess.READY : ScanAccess.LOCATION_OFF;
        } catch (RuntimeException e) {
            return ScanAccess.UNAVAILABLE;
        }
    }

    static ScanRequest triggerScan(Context ctx) {
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm == null || !wm.isWifiEnabled() || scanAccess(ctx) != ScanAccess.READY) {
                return ScanRequest.UNAVAILABLE;
            }
            return wm.startScan() ? ScanRequest.ACCEPTED : ScanRequest.NOT_ACCEPTED;
        } catch (RuntimeException e) {
            return ScanRequest.UNAVAILABLE;
        }
    }

    static String ipv4(int ip) {
        if (ip == 0) {
            return "";
        }
        return String.format(Locale.US, "%d.%d.%d.%d",
                ip & 0xff, (ip >> 8) & 0xff, (ip >> 16) & 0xff, (ip >> 24) & 0xff);
    }

    static String ip(WifiManager wm) {
        try {
            int ip = wm.getConnectionInfo().getIpAddress();
            if (ip == 0) {
                return "";
            }
            return String.format(Locale.US, "%d.%d.%d.%d",
                    ip & 0xff, (ip >> 8) & 0xff, (ip >> 16) & 0xff, (ip >> 24) & 0xff);
        } catch (Exception e) {
            return "";
        }
    }
}
