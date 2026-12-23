package com.xinhaoshaobin.app.publicedition;

import java.util.List;
import java.util.Locale;

/** Plain-JVM self test for the band/frequency math (no JUnit needed).
 *  Run:  java -cp build/classes;build/test com.xinhaoshaobin.app.ArfcnTest
 */
public final class ArfcnTest {

    private static int failed;

    public static void main(String[] args) {
        // ---- LTE: 3GPP TS 36.101 reference points
        checkLte(1650, "B3", 1850.0, 1755.0, 95.0);
        checkLte(100, "B1", 2120.0, 1930.0, 190.0);
        checkLte(6300, "B20", 806.0, 847.0, -41.0);   // uplink is above downlink
        checkLte(39650, "B41", 2496.0, 2496.0, 0.0);  // TDD
        checkLte(5790, "B17", 740.0, 710.0, 30.0);
        for (String[] row : Arfcn.bandTable("LTE")) {
            String bname = row[0].split(" ")[0];
            String[] p = row[2].split(" - ");
            expect("LTE bandtable " + bname + " low belongs",
                    Arfcn.lte(Integer.parseInt(p[0])).band, bname);
            expect("LTE bandtable " + bname + " high belongs",
                    Arfcn.lte(Integer.parseInt(p[1])).band, bname);
        }
        // B66 has a supplemental-downlink section without a paired uplink.
        Arfcn.Info b66edge = Arfcn.lte(67136);
        expect("B66 67136 band", b66edge.band, "B66");
        expectD("B66 67136 dl", b66edge.dl, 2180.0);
        expectD("B66 67136 ul", b66edge.ul, 1780.0);
        expect("B66 67136 ul known", b66edge.uplinkKnown, true);
        Arfcn.Info b66sd = Arfcn.lte(67137);
        expect("B66 67137 band", b66sd.band, "B66");
        expectD("B66 67137 dl", b66sd.dl, 2180.1);
        expect("B66 67137 ul known", b66sd.uplinkKnown, false);
        expect("B66 67137 ul NaN", Double.isNaN(b66sd.ul), true);
        Arfcn.Info b66top = Arfcn.lte(67335);
        expectD("B66 67335 dl", b66top.dl, 2199.9);
        expect("B66 67335 ul known", b66top.uplinkKnown, false);
        // Unknown band must not claim a duplex mode.
        Arfcn.Info b37 = Arfcn.lte(37550);
        expect("unlisted LTE band ok", b37.ok, false);
        expect("unlisted LTE band duplexKnown", b37.duplexKnown, false);

        // ---- NR: TS 38.104 global raster
        checkNr(428000, 2140.0, "n1/n66");
        checkNr(632628, 3489.42, "n77/n78");
        checkNr(2016667, 24250.08, "n258");
        checkNr(636666, 3549.99, "n77/n78");
        Arfcn.Info amb = Arfcn.nr(428000);
        expect("428000 uplink ambiguous", amb.uplinkKnown, false);
        expect("428000 is FDD in both bands", amb.duplexKnown, true);
        expect("428000 ul not fabricated", Double.isNaN(amb.ul), true);
        expect("nrArfcn(2620)", Arfcn.nrArfcn(2620.0), 524000);
        Arfcn.Info mixed = Arfcn.nr(524000);
        expect("2620 mixed bands", mixed.band, "n7/n38/n41");
        expect("2620 duplex ambiguous", mixed.duplexKnown, false);
        expect("2620 duplex/ul unknown", mixed.uplinkKnown, false);
        expect("NR -1 invalid", Arfcn.nr(-1).dl, 0.0);
        expect("NR max+1 invalid", Arfcn.nr(3279166).dl, 0.0);
        expect("nrArfcn(-1)", Arfcn.nrArfcn(-1.0), -1);
        expect("nrArfcn(NaN)", Arfcn.nrArfcn(Double.NaN), -1);
        expect("nrArfcn(Inf)", Arfcn.nrArfcn(Double.POSITIVE_INFINITY), -1);
        expect("nrArfcn(24250)", Arfcn.nrArfcn(24250.0), 2016666);
        expect("nrArfcn(100000)", Arfcn.nrArfcn(100000.0), 3279165);
        expectD("nrFreq(3279165)", Arfcn.nrFreq(3279165), 99999.96);
        // n66: DL 2180-2200 has no paired uplink (UL 1710-1780).
        Arfcn.Info n66edge = Arfcn.nr(436000);
        expect("n66 436000 band", n66edge.band, "n66");
        expect("n66 436000 ul known", n66edge.uplinkKnown, true);
        expectD("n66 436000 ul", n66edge.ul, 1780.0);
        Arfcn.Info n66sd = Arfcn.nr(436001);
        expect("n66 436001 band", n66sd.band, "n66");
        expect("n66 436001 duplexKnown", n66sd.duplexKnown, true);
        expect("n66 436001 ul known", n66sd.uplinkKnown, false);
        expect("n66 436001 ul NaN", Double.isNaN(n66sd.ul), true);
        expect("n66 440000 ul known", Arfcn.nr(440000).uplinkKnown, false);
        // n30 (FDD 2350-2360) overlaps n40 (TDD 2300-2400): no unique duplex/UL.
        Arfcn.Info n30 = Arfcn.nr(471000);
        expect("n30/n40 bands", n30.band, "n30/n40");
        expect("n30/n40 duplex unknown", n30.duplexKnown, false);
        expect("n30/n40 ul unknown", n30.uplinkKnown, false);
        expect("describeLte(0)", Arfcn.describeLte(0), "B1");
        expect("lte(0).ok", Arfcn.lte(0).ok, true);
        for (String[] row : Arfcn.bandTable("NR")) {
            String bname = row[0].split(" ")[0];
            String[] p = row[2].split(" - ");
            int lo = Integer.parseInt(p[0]);
            int hi = Integer.parseInt(p[1]);
            expect("bandtable " + bname + " low belongs", Arfcn.nr(lo).band.contains(bname), true);
            expect("bandtable " + bname + " high belongs", Arfcn.nr(hi).band.contains(bname), true);
        }

        // ---- GSM
        checkGsm(1, 890.2, 935.2);
        checkGsm(600, 1727.8, 1822.8);
        List<Arfcn.Info> g600 = Arfcn.gsm(600);
        expect("gsm(600) has two candidates", g600.size(), 2);
        expect("gsm(600)[0] DCS1800", g600.get(0).band, "DCS1800");
        expectD("gsm(600)[0].dl", g600.get(0).dl, 1822.8);
        expect("gsm(600)[1] PCS1900", g600.get(1).band, "PCS1900");
        expectD("gsm(600)[1].ul", g600.get(1).ul, 1867.8);
        expectD("gsm(600)[1].dl", g600.get(1).dl, 1947.8);
        boolean egsm = false;
        for (String[] row : Arfcn.bandTable("GSM")) {
            if ("E-GSM900".equals(row[0])) {
                egsm = true;
                expect("E-GSM900 band range", row[1], "925.2 - 934.8 MHz");
            }
        }
        expect("E-GSM900 row present", egsm, true);

        // ---- inverse
        expect("lteEarfcnFor(1850)", Arfcn.lteEarfcnFor(1850.0), 1650);
        expect("lteEarfcnFor(NaN)", Arfcn.lteEarfcnFor(Double.NaN), -1);
        expect("lteEarfcnFor(Inf)", Arfcn.lteEarfcnFor(Double.POSITIVE_INFINITY), -1);
        expect("nrArfcn(2140)", Arfcn.nrArfcn(2140.0), 428000);

        // ---- WGS-84 <-> GCJ-02 (map overlay must be shifted, CSV must not)
        checkCoord(26.6785, 109.1877);   // Guizhou
        checkCoord(39.9087, 116.3975);   // Beijing
        checkCoord(22.5431, 114.0579);   // Shenzhen
        double[] tokyo = Coord.wgs2gcj(35.6812, 139.7671);
        if (Math.abs(tokyo[0] - 35.6812) > 1e-9 || Math.abs(tokyo[1] - 139.7671) > 1e-9) {
            fail("out-of-China point must stay unchanged");
        }

        // ---- slot mapping must survive getSimSlotIndex() returning -1
        java.util.Map<Integer, Integer> slots = new java.util.HashMap<>();
        int[] streak = {0};
        // both SIMs present: learn normally
        expect("slot(101)", SlotMap.decide(101, 0, 2, 2, slots, streak), 0);
        expect("slot(102)", SlotMap.decide(102, 1, 2, 2, slots, streak), 1);
        // index glitch afterwards must not move anything
        expect("slot(101) after -1", SlotMap.decide(101, -1, 2, 2, slots, streak), 0);
        expect("slot(102) after -1", SlotMap.decide(102, -1, 2, 2, slots, streak), 1);
        expect("slot(102) duplicate index", SlotMap.decide(102, 0, 2, 2, slots, streak), 1);
        // only one SIM visible: do not learn from it immediately
        java.util.Map<Integer, Integer> empty = new java.util.HashMap<>();
        int[] s2 = {0};
        expect("partial read skipped", SlotMap.decide(201, 0, 1, 2, empty, s2), -1);
        expect("partial read skipped 2", SlotMap.decide(201, 0, 1, 2, empty, s2), -1);
        expect("partial accepted after grace", SlotMap.decide(201, 0, 1, 2, empty, s2), 0);
        // Replacing a SIM gives the same physical slot a new subscription id. The
        // persisted old id must not block the new one (Huawei LIO-AN00, sub51 -> sub52).
        java.util.Map<Integer, Integer> replaced = new java.util.HashMap<>();
        replaced.put(51, 0);
        int[] s3 = {0};
        expect("old sub blocks replaced slot", SlotMap.decide(52, 0, 1, 2, replaced, s3), -1);
        expect("retainActive drops old sub",
                SlotMap.retainActive(replaced, java.util.Collections.singletonList(52)), true);
        expect("new sub after cleanup 1", SlotMap.decide(52, 0, 1, 2, replaced, s3), -1);
        expect("new sub after cleanup 2", SlotMap.decide(52, 0, 1, 2, replaced, s3), -1);
        expect("new sub accepted after grace", SlotMap.decide(52, 0, 1, 2, replaced, s3), 0);
        expect("new sub mapped", replaced.get(52), 0);
        expect("old sub removed", replaced.containsKey(51), false);

        System.out.println(failed == 0 ? "ALL TESTS PASSED" : failed + " TEST(S) FAILED");
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static void checkLte(int earfcn, String band, double dl, double ul, double spacing) {
        Arfcn.Info i = Arfcn.lte(earfcn);
        if (!i.ok) {
            fail("lte(" + earfcn + ") not resolved");
            return;
        }
        expect("lte(" + earfcn + ").band", i.band, band);
        expectD("lte(" + earfcn + ").dl", i.dl, dl);
        expectD("lte(" + earfcn + ").ul", i.ul, ul);
        expectD("lte(" + earfcn + ").spacing", i.spacing, spacing);
    }

    private static void checkNr(int arfcn, double freq, String band) {
        Arfcn.Info i = Arfcn.nr(arfcn);
        expectD("nr(" + arfcn + ").freq", i.dl, freq);
        if (band != null) {
            expect("nr(" + arfcn + ").band", i.band, band);
        }
    }

    private static void checkGsm(int arfcn, double ul, double dl) {
        List<Arfcn.Info> list = Arfcn.gsm(arfcn);
        if (list.isEmpty()) {
            fail("gsm(" + arfcn + ") no band");
            return;
        }
        boolean ok = false;
        for (Arfcn.Info i : list) {
            if (Math.abs(i.ul - ul) < 0.001 && Math.abs(i.dl - dl) < 0.001) {
                ok = true;
            }
        }
        if (!ok) {
            fail("gsm(" + arfcn + ") expected ul=" + ul + " dl=" + dl);
        }
    }

    private static void checkCoord(double lat, double lon) {
        double[] g = Coord.wgs2gcj(lat, lon);
        double off = Site.distanceMeters(lat, lon, g[0], g[1]);
        if (off < 80 || off > 1200) {
            fail("gcj offset(" + lat + "," + lon + ") = " + (int) off + " m, expected 80..1200");
        }
        double[] back = Coord.gcj2wgs(g[0], g[1]);
        if (Math.abs(back[0] - lat) > 1e-6 || Math.abs(back[1] - lon) > 1e-6) {
            fail("gcj roundtrip(" + lat + "," + lon + ") drifted: "
                    + back[0] + "," + back[1]);
        }
        System.out.println(String.format(Locale.US,
                "coord %.4f,%.4f -> gcj %.6f,%.6f (offset %.0f m)",
                lat, lon, g[0], g[1], off));
    }

    private static void expect(String what, Object actual, Object expected) {
        if (!expected.equals(actual)) {
            fail(what + ": expected " + expected + " got " + actual);
        }
    }

    private static void expectD(String what, double actual, double expected) {
        if (Math.abs(actual - expected) > 1e-6) {
            fail(what + ": expected " + expected + " got " + actual);
        }
    }

    private static void fail(String msg) {
        failed++;
        System.out.println("FAIL " + msg);
    }
}
