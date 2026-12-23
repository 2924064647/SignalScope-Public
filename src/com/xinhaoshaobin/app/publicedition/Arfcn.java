package com.xinhaoshaobin.app.publicedition;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Channel-number / frequency / band conversions for LTE, NR and GSM.
 *
 * Formulas (3GPP TS 36.101 / 38.104):
 *   LTE DL: F = F_DL_low + 0.1 * (N_EARFCN - N_Offs_DL)      [MHz]
 *   NR :   F = N * 0.005            (0 .. 3000 MHz)
 *          F = 3000 + (N-600000)*0.015   (3000 .. 24250 MHz)
 *          F = 24250.08 + (N-2016667)*0.06 (24250 .. 100000 MHz)
 *   GSM:   F = F_base + 0.2 * channel
 */
final class Arfcn {

    private Arfcn() {
    }

    /** 3GPP TS 38.104 global NR-ARFCN range. */
    static final int NR_ARFCN_MAX = 3279165;

    /**
     * band, dlLow(tenth MHz), nOffDl, ulLow(tenth MHz), nOffUl, lastChannel, tdd,
     * ulHigh(tenth MHz, FDD only; 0 for TDD).
     *
     * B66/B71 have a supplemental-downlink region (or an uplink above the downlink)
     * whose paired uplink is outside the band's UL range.  A fixed duplex spacing
     * must not be used there; see {@link #lte(int)}.
     */
    private static final int[][] LTE = {
            {1, 21100, 0, 19200, 18000, 599, 0, 19800},
            {2, 19300, 600, 18500, 18600, 1199, 0, 19100},
            {3, 18050, 1200, 17100, 19200, 1949, 0, 17850},
            {4, 21100, 1950, 17100, 19950, 2399, 0, 17550},
            {5, 8690, 2400, 8240, 20400, 2649, 0, 8490},
            {7, 26200, 2750, 25000, 20750, 3449, 0, 25700},
            {8, 9250, 3450, 8800, 21450, 3799, 0, 9150},
            {12, 7290, 5010, 6990, 23010, 5179, 0, 7160},
            {13, 7460, 5180, 7770, 23180, 5279, 0, 7870},
            {17, 7340, 5730, 7040, 23730, 5849, 0, 7160},
            {20, 7910, 6150, 8320, 24150, 6449, 0, 8620},
            {25, 19300, 8040, 18500, 26040, 8689, 0, 19150},
            {26, 8590, 8690, 8140, 26690, 9039, 0, 8490},
            {28, 7580, 9210, 7030, 27210, 9659, 0, 7480},
            {30, 23500, 9770, 23050, 27610, 9869, 0, 23150},
            {34, 20100, 36200, 20100, 36200, 36349, 1, 0},
            {38, 25700, 37750, 25700, 37750, 38249, 1, 0},
            {39, 18800, 38250, 18800, 38250, 38649, 1, 0},
            {40, 23000, 38650, 23000, 38650, 39649, 1, 0},
            {41, 24960, 39650, 24960, 39650, 41589, 1, 0},
            {42, 34000, 41590, 34000, 41590, 43589, 1, 0},
            {43, 36000, 43590, 36000, 43590, 45589, 1, 0},
            {46, 51500, 46790, 51500, 46790, 54539, 1, 0},
            {48, 35500, 55240, 35500, 55240, 56739, 1, 0},
            {66, 21100, 66436, 17100, 66436, 67335, 0, 17800},
            {71, 6170, 68586, 6630, 68586, 68985, 0, 6980},
    };

    /** band, dlLow, dlHigh, ulLow, ulHigh, tdd   (MHz) */
    private static final double[][] NR = {
            {1, 2110, 2170, 1920, 1980, 0},
            {2, 1930, 1990, 1850, 1910, 0},
            {3, 1805, 1880, 1710, 1785, 0},
            {5, 869, 894, 824, 849, 0},
            {7, 2620, 2690, 2500, 2570, 0},
            {8, 925, 960, 880, 915, 0},
            {12, 729, 746, 699, 716, 0},
            {13, 746, 756, 777, 787, 0},
            {20, 791, 821, 832, 862, 0},
            {25, 1930, 1995, 1850, 1915, 0},
            {28, 758, 803, 703, 748, 0},
            {30, 2350, 2360, 2305, 2315, 0},
            {34, 2010, 2025, 2010, 2025, 1},
            {38, 2570, 2620, 2570, 2620, 1},
            {39, 1880, 1920, 1880, 1920, 1},
            {40, 2300, 2400, 2300, 2400, 1},
            {41, 2496, 2690, 2496, 2690, 1},
            {48, 3550, 3700, 3550, 3700, 1},
            {66, 2110, 2200, 1710, 1780, 0},
            {71, 617, 652, 663, 698, 0},
            {77, 3300, 4200, 3300, 4200, 1},
            {78, 3300, 3800, 3300, 3800, 1},
            {79, 4400, 5000, 4400, 5000, 1},
            {257, 26500, 29500, 26500, 29500, 1},
            {258, 24250, 27500, 24250, 27500, 1},
            {260, 37000, 40000, 37000, 40000, 1},
            {261, 27500, 28350, 27500, 28350, 1},
    };

    /** name, chMin, chMax, ulBase, ulRefChannel, dlBase, dlRefChannel, tdd */
    private static final Object[][] GSM = {
            {"GSM900", 0, 124, 890.0, 0, 935.0, 0, false},
            {"E-GSM900", 975, 1023, 890.0, 1024, 935.0, 1024, false},
            {"DCS1800", 512, 885, 1710.2, 512, 1805.2, 512, false},
            {"PCS1900", 512, 810, 1850.2, 512, 1930.2, 512, false},
    };

    static final class Info {
        boolean ok = true;
        String tech = "";
        String band = "";
        String channelRange = "";
        double dl;
        double ul;
        double spacing;
        boolean tdd;
        boolean hasUl = true;
        boolean duplexKnown = true;
        boolean uplinkKnown = true;
        int channel;
        /** Longitude/latitude stay untouched; only display strings below. */
        String note = "";
    }

    private static String mhz(double v) {
        return String.format(Locale.US, "%.3f MHz", v);
    }

    static boolean hasDlFrequency(double f) {
        return f > 0;
    }

    // ---------------------------------------------------------------- LTE

    static Info lte(int n) {
        Info i = new Info();
        i.tech = "LTE";
        i.channel = n;
        int[] b = null;
        for (int[] row : LTE) {
            if (n >= row[2] && n <= row[5]) {
                b = row;
                break;
            }
        }
        if (b == null) {
            i.ok = false;
            i.duplexKnown = false;
            i.uplinkKnown = false;
            i.hasUl = false;
            i.ul = Double.NaN;
            i.spacing = Double.NaN;
            return i;
        }
        i.band = "B" + b[0];
        i.tdd = b[6] == 1;
        i.dl = b[1] / 10.0 + 0.1 * (n - b[2]);
        if (i.tdd) {
            i.ul = i.dl;
            i.spacing = 0;
        } else {
            // For FDD the duplex spacing is constant, so the uplink frequency is
            // derived from the downlink one (the UL EARFCN offset only shifts the
            // channel numbering, not the frequency step).  A few bands have a
            // supplemental-downlink section without a paired uplink (B66 above
            // 2180 MHz); never report an uplink outside the band's UL range.
            i.spacing = (b[1] - b[3]) / 10.0;
            double ul = i.dl - i.spacing;
            double ulLow = b[3] / 10.0;
            double ulHigh = b[7] / 10.0;
            if (ul < ulLow - 1e-9 || ul > ulHigh + 1e-9) {
                i.uplinkKnown = false;
                i.hasUl = false;
                i.ul = Double.NaN;
                i.spacing = Double.NaN;
            } else {
                i.ul = ul;
            }
        }
        i.channelRange = b[2] + " .. " + b[5];
        return i;
    }

    /** EARFCN for an LTE downlink frequency, -1 when no band matches. */
    static int lteEarfcnFor(double dlMhz) {
        if (!Double.isFinite(dlMhz)) {
            return -1;
        }
        for (int[] b : LTE) {
            double f = b[1] / 10.0;
            int n = (int) Math.round((dlMhz - f) * 10) + b[2];
            if (n >= b[2] && n <= b[5]) {
                return n;
            }
        }
        return -1;
    }

    static String lteBandOfEarfcn(int n) {
        Info i = lte(n);
        return i.ok ? i.band : null;
    }

    static String lteBandwidthOfEarfcn(int earfcn) {
        if (earfcn <= 0) {
            return null;
        }
        // Bandwidth cannot be derived from EARFCN alone; handled by caller from CellIdentity.
        return null;
    }

    // ---------------------------------------------------------------- NR

    static double nrFreq(int n) {
        if (n <= 599999) {
            return n * 0.005;
        }
        if (n <= 2016666) {
            return 3000.0 + (n - 600000) * 0.015;
        }
        return 24250.08 + (n - 2016667) * 0.06;
    }

    static int nrArfcn(double mhz) {
        if (!Double.isFinite(mhz) || mhz < 0 || mhz > 100000) {
            return -1;
        }
        // Each raster segment is valid only inside its own N_REF interval.  The
        // old code rounded inside the branch selected by MHz, which at the
        // 24.25 GHz boundary returned a worse neighbour and at 100 GHz returned
        // 3279166 (one past the global maximum).  Enumerate nearby legal N_REFs
        // in every segment and choose the closest frequency.
        double[] raw = {
                mhz / 0.005,
                600000.0 + (mhz - 3000.0) / 0.015,
                2016667.0 + (mhz - 24250.08) / 0.06
        };
        int[] lows = {0, 600000, 2016667};
        int[] highs = {599999, 2016666, NR_ARFCN_MAX};
        int best = -1;
        double bestErr = Double.MAX_VALUE;
        for (int k = 0; k < raw.length; k++) {
            if (!Double.isFinite(raw[k])) continue;
            long base = (long) Math.floor(raw[k]);
            for (long c = base - 1; c <= base + 2; c++) {
                if (c < lows[k] || c > highs[k]) continue;
                int n = (int) c;
                double err = Math.abs(nrFreq(n) - mhz);
                if (err < bestErr - 1e-12
                        || (Math.abs(err - bestErr) <= 1e-12 && (best < 0 || n < best))) {
                    bestErr = err;
                    best = n;
                }
            }
        }
        return best;
    }

    static Info nr(int n) {
        Info i = new Info();
        i.tech = "NR";
        i.channel = n;
        if (n < 0 || n > NR_ARFCN_MAX) {
            i.ok = false;
            i.band = "";
            i.dl = 0;
            i.ul = 0;
            i.spacing = 0;
            i.channelRange = "0 .. " + NR_ARFCN_MAX;
            i.duplexKnown = false;
            i.uplinkKnown = false;
            return i;
        }
        double f = nrFreq(n);
        i.dl = f;
        StringBuilder bands = new StringBuilder();
        StringBuilder ranges = new StringBuilder();
        int matches = 0;
        boolean allTdd = true;
        boolean allFdd = true;
        boolean sameUl = true;
        boolean anyUl = false;
        double commonUl = Double.NaN;
        for (double[] b : NR) {
            if (f >= b[1] && f <= b[2]) {
                if (bands.length() > 0) {
                    bands.append('/');
                    ranges.append(" / ");
                }
                bands.append('n').append((int) b[0]);
                ranges.append('n').append((int) b[0]).append(' ')
                        .append(String.format(Locale.US, "%.0f-%.0f", b[1], b[2]));
                matches++;
                boolean tdd = b[5] == 1;
                if (tdd) allFdd = false;
                else {
                    allTdd = false;
                    double ul = b[3] + (f - b[1]);
                    // A band may cover the downlink frequency without offering a
                    // paired uplink there (e.g. n66 downloads at 2180-2200 MHz).
                    if (ul >= b[3] - 1e-9 && ul <= b[4] + 1e-9) {
                        anyUl = true;
                        if (Double.isNaN(commonUl)) commonUl = ul;
                        else if (Math.abs(commonUl - ul) > 1e-9) sameUl = false;
                    }
                }
            }
        }
        if (matches == 0) {
            i.ok = false;
            i.ul = f;
            i.spacing = 0;
            i.duplexKnown = false;
            i.uplinkKnown = false;
            return i;
        }
        // Some frequencies (e.g. 3.5 GHz) are valid in more than one band; report all.
        i.band = bands.toString();
        i.channelRange = ranges + " MHz";
        i.duplexKnown = allTdd || allFdd;
        if (!i.duplexKnown) {
            // Overlapping FDD and TDD candidates (e.g. 2620 MHz = n7/n38/n41):
            // there is no single duplex answer; do not fabricate FDD from first.
            i.tdd = false;
            i.ul = Double.NaN;
            i.spacing = Double.NaN;
            i.uplinkKnown = false;
        } else if (allTdd) {
            i.tdd = true;
            i.ul = f;
            i.spacing = 0;
        } else {
            i.tdd = false;
            i.uplinkKnown = anyUl && sameUl;
            if (i.uplinkKnown) {
                i.ul = commonUl;
                i.spacing = f - i.ul;
            } else {
                i.ul = Double.NaN;
                i.spacing = Double.NaN;
            }
        }
        return i;
    }

    static String nrBandOfFreq(double mhz) {
        StringBuilder bands = new StringBuilder();
        for (double[] b : NR) {
            if (mhz >= b[1] && mhz <= b[2]) {
                if (bands.length() > 0) {
                    bands.append('/');
                }
                bands.append('n').append((int) b[0]);
            }
        }
        return bands.length() == 0 ? null : bands.toString();
    }

    /** NR band label for an NR-ARFCN, or null. */
    static String nrBandOfArfcn(int n) {
        Info i = nr(n);
        return i.ok ? i.band : null;
    }

    // ---------------------------------------------------------------- GSM

    static List<Info> gsm(int n) {
        List<Info> out = new ArrayList<>();
        for (Object[] b : GSM) {
            int min = (Integer) b[1];
            int max = (Integer) b[2];
            if (n < min || n > max) {
                continue;
            }
            Info i = new Info();
            i.tech = "GSM";
            i.band = (String) b[0];
            i.channel = n;
            i.ul = (Double) b[3] + 0.2 * (n - (Integer) b[4]);
            i.dl = (Double) b[5] + 0.2 * (n - (Integer) b[6]);
            i.spacing = i.dl - i.ul;
            i.channelRange = min + " .. " + max;
            out.add(i);
        }
        return out;
    }

    private static String name(Object[] b) {
        return (String) b[0];
    }

    // ---------------------------------------------------------------- shared

    /** "B3 / 1805.0-1880.0" style label used in the monitor table. */
    static String describeLte(int earfcn) {
        if (earfcn < 0) {
            return null;
        }
        Info i = lte(earfcn);
        return i.ok ? i.band : null;
    }

    static String freqText(double mhz) {
        return mhz <= 0 ? "\u2014" : mhz(mhz);
    }

    /** First legal N_REF whose actual raster frequency is at least mhz. */
    private static int nrArfcnLow(double mhz) {
        int n = nrArfcn(mhz);
        if (n < 0) n = 0;
        for (int guard = 0; guard < 16 && n < NR_ARFCN_MAX && nrFreq(n) < mhz; guard++) {
            n++;
        }
        return n;
    }

    /** Last legal N_REF whose actual raster frequency is at most mhz. */
    private static int nrArfcnHigh(double mhz) {
        int n = nrArfcn(mhz);
        if (n < 0) n = NR_ARFCN_MAX;
        for (int guard = 0; guard < 16 && n > 0 && nrFreq(n) > mhz; guard++) {
            n--;
        }
        return n;
    }

    /** Rows for the band reference table: {name, frequency range, channel range}. */
    static List<String[]> bandTable(String tech) {
        List<String[]> rows = new ArrayList<>();
        if ("LTE".equals(tech)) {
            for (int[] b : LTE) {
                double lo = b[1] / 10.0;
                double hi = lo + 0.1 * (b[5] - b[2]);
                rows.add(new String[]{
                        "B" + b[0] + (b[6] == 1 ? " (TDD)" : ""),
                        String.format(Locale.US, "%.1f - %.1f MHz", lo, hi),
                        b[2] + " - " + b[5]});
            }
        } else if ("NR".equals(tech)) {
            for (double[] b : NR) {
                rows.add(new String[]{
                        "n" + (int) b[0] + (b[5] == 1 ? " (TDD)" : ""),
                        String.format(Locale.US, "%.0f - %.0f MHz", b[1], b[2]),
                        nrArfcnLow(b[1]) + " - " + nrArfcnHigh(b[2])});
            }
        } else {
            for (Object[] b : GSM) {
                int chMin = (Integer) b[1];
                int chMax = (Integer) b[2];
                int ref = (Integer) b[6];
                double dlBase = (Double) b[5];
                rows.add(new String[]{
                        (String) b[0],
                        String.format(Locale.US, "%.1f - %.1f MHz",
                                dlBase + 0.2 * (chMin - ref),
                                dlBase + 0.2 * (chMax - ref)),
                        chMin + " - " + chMax});
            }
        }
        return rows;
    }
}
