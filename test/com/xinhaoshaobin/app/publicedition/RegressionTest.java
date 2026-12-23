package com.xinhaoshaobin.app.publicedition;

import java.util.ArrayList;
import java.util.List;

/** Regression checks for the 2026-12-18 full-code audit fixes. */
public final class RegressionTest {
    private static int checks;

    private static void check(String what, boolean ok) {
        checks++;
        if (!ok) throw new AssertionError(what);
    }

    private static void eq(String what, Object got, Object want) {
        checks++;
        if (got == null ? want != null : !got.equals(want)) {
            throw new AssertionError(what + ": got=" + got + " want=" + want);
        }
    }

    public static void main(String[] args) {
        csvAndImport();
        siteGeoWideFallback();
        wifiWidthMapping();
        gpsFreshness();
        System.out.println("REGRESSION TESTS PASSED (" + checks + " checks)");
    }

    private static void csvAndImport() {
        SiteCsv.Table t = SiteCsv.parse(
                "name,pci,lat,lon\n\"A, B\nline\",482,26.5,109.1\n");
        eq("quoted newline keeps one record", t.rows.size(), 1);
        eq("quoted comma/newline intact", t.rows.get(0)[0], "A, B\nline");
        eq("field after quoted newline", t.rows.get(0)[1], "482");
        SiteCsv.Table q = SiteCsv.parse("name,note\nA,\"say \"\"hi\"\"\"\n");
        eq("doubled quote unescaped", q.rows.get(0)[1], "say \"hi\"");

        StringBuilder sb = new StringBuilder("a,b\n");
        for (int i = 0; i < 200001; i++) sb.append(i).append(",x\n");
        SiteCsv.Table big = SiteCsv.parse(sb.toString());
        eq("row cap enforced", big.rows.size(), 200000);
        eq("hitting cap sets truncated", big.truncated, true);
    }

    private static void siteGeoWideFallback() {
        List<Site> list = new ArrayList<>();
        Site a = new Site();
        a.name = "a"; a.lat = -85; a.lon = -180; a.cellid = 11; a.pci = 1;
        Site b = new Site();
        b.name = "b"; b.lat = 85; b.lon = 180; b.cellid = 12; b.pci = 2;
        list.add(a); list.add(b);
        SiteGeo geo = SiteGeo.fromSites(list);
        eq("wide geo still built", geo.n, 2);
        int[] out = new int[2];
        int got = geo.collect(-90, 90, -180, 180, 0, 0, 2, out);
        eq("wide geo collect falls back safely", got, 2);
    }

    private static void wifiWidthMapping() {
        eq("20MHz enum0", WifiReader.channelWidthMhz(0), 20);
        eq("40MHz enum1", WifiReader.channelWidthMhz(1), 40);
        eq("80MHz enum2", WifiReader.channelWidthMhz(2), 80);
        eq("160MHz enum3", WifiReader.channelWidthMhz(3), 160);
        eq("80+80 enum4", WifiReader.channelWidthMhz(4), 160);
        eq("320MHz enum5", WifiReader.channelWidthMhz(5), 320);
        eq("unknown enum", WifiReader.channelWidthMhz(99), -1);
    }

    private static void gpsFreshness() {
        long nowE = 100_000_000_000L;
        long nowW = 1_800_000_000_000L;
        check("fresh elapsed", SignalCollectionService.fixFresh(
                nowE - 2_000_000_000L, 0, nowE, nowW));
        check("stale elapsed rejected", !SignalCollectionService.fixFresh(
                nowE - 8_000_000_000L, 0, nowE, nowW));
        check("fresh wall fallback", SignalCollectionService.fixFresh(
                0, nowW - 1000, nowE, nowW));
        check("stale wall rejected", !SignalCollectionService.fixFresh(
                0, nowW - 6000, nowE, nowW));
        check("newer elapsed wins", SignalCollectionService.fixNewer(
                nowE, nowW, nowE - 1_000_000_000L, nowW));
        check("older network fix rejected", !SignalCollectionService.fixNewer(
                nowE - 2_000_000_000L, nowW - 1000, nowE, nowW));
    }
}
