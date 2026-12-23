package com.xinhaoshaobin.app.publicedition;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/** Host tests for the Wi-Fi scan ordering, standard/security mapping and MAC redaction. */
public final class WifiReaderTest {
    private static int checks;

    private static void check(String label, boolean ok) {
        checks++;
        if (!ok) throw new AssertionError(label);
    }

    private static void eq(String label, Object got, Object want) {
        checks++;
        if (got == null ? want != null : !got.equals(want)) {
            throw new AssertionError(label + ": got=" + got + " want=" + want);
        }
    }

    private static WifiReader.Ap ap(String bssid, String ssid, int channel, int rssi,
                                    boolean connected) {
        WifiReader.Ap a = new WifiReader.Ap();
        a.bssid = bssid;
        a.ssid = ssid;
        a.channel = channel;
        a.rssi = rssi;
        a.connected = connected;
        return a;
    }

    public static void main(String[] args) {
        comparatorContract();
        standardMapping();
        securityMapping();
        macRedaction();
        System.out.println("WIFI READER TESTS PASSED (" + checks + " checks)");
    }

    private static void comparatorContract() {
        // The exact failing pair from the review: x = 5 GHz ch149 rssi -85,
        // y = 2.4 GHz ch6 rssi -45. The old comparator returned negative for both
        // compare(x,y) and compare(y,x).
        WifiReader.Ap five = ap("AA:BB:CC:00:00:01", "five", 149, -85, false);
        WifiReader.Ap two = ap("AA:BB:CC:00:00:02", "two", 6, -45, false);
        check("5G sorts before 2.4G", WifiReader.compareAps(five, two) < 0);
        check("2.4G sorts after 5G (symmetric)", WifiReader.compareAps(two, five) > 0);
        check("the old pair is no longer negative both ways",
                !(WifiReader.compareAps(five, two) < 0 && WifiReader.compareAps(two, five) < 0));
        check("reflexive", WifiReader.compareAps(five, five) == 0);

        // Connected first, then high band, then RSSI descending.
        WifiReader.Ap weakConnected = ap("AA:BB:CC:00:00:03", "conn", 6, -90, true);
        WifiReader.Ap strongTwo = ap("AA:BB:CC:00:00:04", "two-strong", 11, -30, false);
        check("connected beats stronger/disconnected", WifiReader.compareAps(weakConnected, strongTwo) < 0);
        check("connected is symmetric", WifiReader.compareAps(strongTwo, weakConnected) > 0);
        WifiReader.Ap strongFive = ap("AA:BB:CC:00:00:05", "five-strong", 153, -40, false);
        check("high band beats stronger 2.4G", WifiReader.compareAps(five, strongTwo) < 0);
        check("high band symmetric", WifiReader.compareAps(strongTwo, five) > 0);
        WifiReader.Ap strongFive2 = ap("AA:BB:CC:00:00:06", "five2", 157, -45, false);
        check("5G sorted by RSSI descending", WifiReader.compareAps(strongFive, five) < 0);
        check("5G RSSI symmetric", WifiReader.compareAps(five, strongFive) > 0);
        WifiReader.Ap ch100 = ap("AA:BB:CC:00:00:07", "ch100", 100, -95, false);
        WifiReader.Ap ch99 = ap("AA:BB:CC:00:00:08", "ch99", 99, -20, false);
        check("channel 100 boundary is high band", WifiReader.compareAps(ch100, ch99) < 0);
        check("channel 99 boundary is low band", WifiReader.compareAps(ch99, ch100) > 0);

        // Ties must be deterministic and antisymmetric.
        WifiReader.Ap tieA = ap("AA:BB:CC:00:00:0A", "a", 36, -60, false);
        WifiReader.Ap tieB = ap("AA:BB:CC:00:00:0B", "b", 36, -60, false);
        check("tie broken by BSSID", WifiReader.compareAps(tieA, tieB) < 0);
        check("tie symmetric", WifiReader.compareAps(tieB, tieA) > 0);

        // 40 mixed hotspots: >= 32 entries is where TimSort checks the contract and
        // threw IllegalArgumentException with the old comparator.
        Random rnd = new Random(20261221L);
        int[] channels = {1, 6, 11, 36, 40, 44, 48, 52, 100, 149, 153, 157, 161, 165};
        List<WifiReader.Ap> aps = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            boolean connected = i == 17;
            int ch = channels[rnd.nextInt(channels.length)];
            int rssi = -30 - rnd.nextInt(66);
            aps.add(ap(String.format("AA:BB:CC:%02X:%02X:%02X", i / 16, i % 16, i),
                    "ssid-" + i, ch, rssi, connected));
        }
        for (int i = 0; i < aps.size(); i++) {
            for (int j = i + 1; j < aps.size(); j++) {
                int ij = Integer.signum(WifiReader.compareAps(aps.get(i), aps.get(j)));
                int ji = Integer.signum(WifiReader.compareAps(aps.get(j), aps.get(i)));
                if (ij != -ji) {
                    throw new AssertionError("antisymmetry violated at " + i + "," + j);
                }
                checks++;
            }
        }
        List<WifiReader.Ap> sorted = new ArrayList<>(aps);
        Collections.sort(sorted, WifiReader::compareAps);
        check("40 mixed hotspots sort without contract violation", sorted.size() == aps.size());
        check("sorted order is stable under repeat", sorted.equals(sortedCopy(sorted)));
        check("first entry is the connected one", sorted.get(0).connected);
        boolean seenLow = false;
        int prevRssi = 0;
        boolean prevHigh = false;
        boolean havePrev = false;
        for (WifiReader.Ap a : sorted) {
            boolean high = a.channel >= 100;
            if (a.connected) {
                continue; // connected is pinned to the top regardless of its RSSI/band
            }
            if (!high) seenLow = true;
            check("no high band after low band", !(seenLow && high));
            if (havePrev && high == prevHigh) {
                check("RSSI descending within band", a.rssi <= prevRssi);
            }
            prevHigh = high;
            prevRssi = a.rssi;
            havePrev = true;
        }
    }

    private static List<WifiReader.Ap> sortedCopy(List<WifiReader.Ap> in) {
        List<WifiReader.Ap> copy = new ArrayList<>(in);
        Collections.sort(copy, WifiReader::compareAps);
        return copy;
    }

    private static void standardMapping() {
        // WifiAnnotations.WifiStandard: LEGACY=1, 11N=4, 11AC=5, 11AX=6, 11AD=7, 11BE=8.
        eq("legacy", WifiReader.standardName(1), "11a/b/g");
        eq("11n", WifiReader.standardName(4), "11n");
        eq("11ac", WifiReader.standardName(5), "11ac");
        eq("11ax", WifiReader.standardName(6), "11ax");
        eq("11ad", WifiReader.standardName(7), "11ad");
        eq("11be", WifiReader.standardName(8), "11be");
        eq("unknown 0", WifiReader.standardName(0), "");
        eq("non-standard 2", WifiReader.standardName(2), "");
        eq("non-standard 3", WifiReader.standardName(3), "");
        eq("bogus", WifiReader.standardName(99), "");
    }

    private static void securityMapping() {
        eq("null is open", WifiReader.security(null), "\u5f00\u653e");
        eq("open", WifiReader.security("[ESS]"), "\u5f00\u653e");
        eq("RSN only is WPA2", WifiReader.security("[RSN-PSK-CCMP][ESS]"), "WPA2");
        eq("WPA2", WifiReader.security("[WPA2-PSK-CCMP][RSN-PSK-CCMP][ESS]"), "WPA2");
        eq("WPA mixed with WPA2 prefers WPA2", WifiReader.security("[WPA-PSK-TKIP][WPA2-PSK-CCMP]"), "WPA2");
        eq("WPA only", WifiReader.security("[WPA-PSK-TKIP]"), "WPA");
        eq("WEP", WifiReader.security("[WEP]"), "WEP");
        eq("SAE is WPA3", WifiReader.security("[RSN-SAE-CCMP][ESS]"), "WPA3");
        eq("WPA3 token", WifiReader.security("[WPA3-SAE-CCMP][ESS]"), "WPA3");
        eq("Enterprise is 802.1X", WifiReader.security("[WPA2-EAP-CCMP][RSN-EAP-CCMP][ESS]"), "802.1X");
        // RSN-OWE contains RSN, but it is OWE, not WPA2.
        eq("RSN-OWE is OWE", WifiReader.security("[RSN-OWE-CCMP][ESS]"), "OWE");
        eq("OWE wins over WPA2 in mixed mode", WifiReader.security("[RSN-OWE-CCMP][WPA2-PSK-CCMP]"), "OWE");
        eq("SAE still outranks OWE", WifiReader.security("[RSN-OWE-CCMP][RSN-SAE-CCMP]"), "WPA3");
        eq("token match does not accept WPA2X", WifiReader.security("[VENDOR-WPA2X-CCMP]"), "\u5f00\u653e");
        eq("token match does not accept OWEX", WifiReader.security("[RSN-OWEX-CCMP]"), "WPA2");
    }

    private static void macRedaction() {
        check("null redacted", WifiReader.isRedactedMac(null));
        check("empty redacted", WifiReader.isRedactedMac(""));
        check("blank redacted", WifiReader.isRedactedMac("   "));
        check("unknown redacted", WifiReader.isRedactedMac("<unknown>"));
        check("android redaction value", WifiReader.isRedactedMac("02:00:00:00:00:00"));
        check("all zero", WifiReader.isRedactedMac("00:00:00:00:00:00"));
        check("short zero groups", WifiReader.isRedactedMac("0:0:0:0:0:0"));
        check("dash zero", WifiReader.isRedactedMac("00-00-00-00-00-00"));
        check("broadcast", WifiReader.isRedactedMac("ff:ff:ff:ff:ff:ff"));
        check("real mac accepted", !WifiReader.isRedactedMac("AA:BB:CC:DD:EE:FF"));
        check("lower real mac accepted", !WifiReader.isRedactedMac("aa:bb:cc:dd:ee:ff"));
        check("near-redaction value accepted", !WifiReader.isRedactedMac("02:00:00:00:00:01"));
        eq("clean redacted -> empty", WifiReader.cleanMac("02:00:00:00:00:00"), "");
        eq("clean null -> empty", WifiReader.cleanMac(null), "");
        eq("clean real -> trimmed", WifiReader.cleanMac("  AA:BB:CC:DD:EE:FF  "), "AA:BB:CC:DD:EE:FF");
    }
}
