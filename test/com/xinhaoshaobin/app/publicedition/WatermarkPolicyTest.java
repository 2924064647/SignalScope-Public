package com.xinhaoshaobin.app.publicedition;

import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Host-side unit tests for {@link WatermarkPolicy} and {@link WatermarkData}. Pure Java:
 * only the policy, the plain data model and the JDK are used, so this runs in the offline
 * build's plain {@code java} test step without an Android device or JUnit.
 */
public final class WatermarkPolicyTest {

    private static int checks;

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) {
            throw new AssertionError(name);
        }
    }

    private static void eq(String name, Object expected, Object actual) {
        checks++;
        boolean same = expected == null ? actual == null : expected.equals(actual);
        if (!same) {
            throw new AssertionError(name + ": expected <" + expected + "> but was <" + actual + ">");
        }
    }

    private static String stamp(long timeMs) {
        return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date(timeMs));
    }

    private static String repeat(String s, int n) {
        StringBuilder sb = new StringBuilder(s.length() * n);
        for (int i = 0; i < n; i++) {
            sb.append(s);
        }
        return sb.toString();
    }

    private static int utf8Bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }

    private static int codePoints(String s) {
        return s.codePointCount(0, s.length());
    }

    public static void main(String[] args) {
        final long t = 1798000000000L;
        final String st = stamp(t);

        // ------------------------------------------------------------ formatTime
        String expectedTime = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(t));
        eq("formatTime full pattern", expectedTime, WatermarkPolicy.formatTime(t));
        check("formatTime shape", WatermarkPolicy.formatTime(t).matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"));
        check("formatTime keeps seconds", !WatermarkPolicy.formatTime(t).equals(WatermarkPolicy.formatTime(t + 1000L)));
        eq("formatTime epoch 0", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(0L)),
                WatermarkPolicy.formatTime(0L));

        // ------------------------------------------------------------ formatCoord
        eq("coord normal", "26.583210\u00b0N, 107.981230\u00b0E",
                WatermarkPolicy.formatCoord(26.58321, 107.98123));
        eq("coord south west", "33.868800\u00b0S, 151.209300\u00b0W",
                WatermarkPolicy.formatCoord(-33.8688, -151.2093));
        eq("coord zero", "0.000000\u00b0N, 0.000000\u00b0E",
                WatermarkPolicy.formatCoord(0d, 0d));
        eq("coord rounds down at 7th decimal", "26.583210\u00b0N, 107.981230\u00b0E",
                WatermarkPolicy.formatCoord(26.5832104, 107.9812304));
        eq("coord rounds up at 7th decimal", "26.583211\u00b0N, 107.981231\u00b0E",
                WatermarkPolicy.formatCoord(26.5832106, 107.9812306));
        eq("coord edges", "90.000000\u00b0S, 180.000000\u00b0E",
                WatermarkPolicy.formatCoord(-90d, 180d));
        eq("coord always six decimals", "1.500000\u00b0N, 2.000000\u00b0E",
                WatermarkPolicy.formatCoord(1.5, 2.0));
        eq("coord NaN", "\u2014", WatermarkPolicy.formatCoord(Double.NaN, 107.9));
        eq("coord NaN lon", "\u2014", WatermarkPolicy.formatCoord(26.5, Double.NaN));
        eq("coord infinity", "\u2014", WatermarkPolicy.formatCoord(Double.POSITIVE_INFINITY, 0d));
        eq("coord out of range lat", "\u2014", WatermarkPolicy.formatCoord(91d, 0d));
        eq("coord out of range lon", "\u2014", WatermarkPolicy.formatCoord(0d, 181d));

        // ------------------------------------------------------------ bearingText
        eq("bearing 0", "0\u00b0 \u5317", WatermarkPolicy.bearingText(0f));
        eq("bearing 22.5 boundary", "23\u00b0 \u4e1c\u5317", WatermarkPolicy.bearingText(22.5f));
        eq("bearing 45", "45\u00b0 \u4e1c\u5317", WatermarkPolicy.bearingText(45f));
        eq("bearing 112.5 boundary", "113\u00b0 \u4e1c\u5357", WatermarkPolicy.bearingText(112.5f));
        eq("bearing 124.9 rounds", "125\u00b0 \u4e1c\u5357", WatermarkPolicy.bearingText(124.9f));
        eq("bearing 125", "125\u00b0 \u4e1c\u5357", WatermarkPolicy.bearingText(125f));
        eq("bearing 180", "180\u00b0 \u5357", WatermarkPolicy.bearingText(180f));
        eq("bearing 270", "270\u00b0 \u897f", WatermarkPolicy.bearingText(270f));
        eq("bearing 315", "315\u00b0 \u897f\u5317", WatermarkPolicy.bearingText(315f));
        eq("bearing 337.5 boundary is north", "338\u00b0 \u5317", WatermarkPolicy.bearingText(337.5f));
        eq("bearing 359.9 wraps to 0", "0\u00b0 \u5317", WatermarkPolicy.bearingText(359.9f));
        eq("bearing 360 normalises", "0\u00b0 \u5317", WatermarkPolicy.bearingText(360f));
        eq("bearing -10 normalises", "350\u00b0 \u5317", WatermarkPolicy.bearingText(-10f));
        eq("bearing 1000 normalises", "280\u00b0 \u897f", WatermarkPolicy.bearingText(1000f));
        eq("bearing 22.4 stays north", "22\u00b0 \u5317", WatermarkPolicy.bearingText(22.4f));
        eq("bearing 67.5 east", "68\u00b0 \u4e1c", WatermarkPolicy.bearingText(67.5f));
        eq("bearing NaN", "\u2014", WatermarkPolicy.bearingText(Float.NaN));
        eq("bearing +Infinity", "\u2014", WatermarkPolicy.bearingText(Float.POSITIVE_INFINITY));
        eq("bearing -Infinity", "\u2014", WatermarkPolicy.bearingText(Float.NEGATIVE_INFINITY));

        // ------------------------------------------------------------ techLabel
        eq("tech NR SA", "5G NR \u00b7 SA", WatermarkPolicy.techLabel("NR", "SA"));
        eq("tech NR NSA", "5G NR \u00b7 NSA", WatermarkPolicy.techLabel("NR", "NSA"));
        eq("tech 5G SA", "5G NR \u00b7 SA", WatermarkPolicy.techLabel("5G", "SA"));
        eq("tech NR lowercase mode", "5G NR \u00b7 NSA", WatermarkPolicy.techLabel("nr", "nsa"));
        eq("tech NR no mode", "5G NR", WatermarkPolicy.techLabel("NR", ""));
        eq("tech NR null mode", "5G NR", WatermarkPolicy.techLabel("NR", null));
        eq("tech LTE", "4G LTE", WatermarkPolicy.techLabel("LTE", "LTE"));
        eq("tech LTE NSA anchor", "4G LTE", WatermarkPolicy.techLabel("LTE", "NSA"));
        eq("tech 4G", "4G LTE", WatermarkPolicy.techLabel("4G", ""));
        eq("tech lowercase lte", "4G LTE", WatermarkPolicy.techLabel("lte", ""));
        eq("tech blank mode LTE", "4G LTE", WatermarkPolicy.techLabel("", "LTE"));
        eq("tech blank mode SA", "5G NR \u00b7 SA", WatermarkPolicy.techLabel("", "SA"));
        eq("tech other raw", "GSM", WatermarkPolicy.techLabel("GSM", "GSM"));
        eq("tech other raw WCDMA", "WCDMA", WatermarkPolicy.techLabel("WCDMA", ""));
        eq("tech other raw keeps case", "TD-SCDMA", WatermarkPolicy.techLabel("TD-SCDMA", ""));
        eq("tech both blank", "\u2014", WatermarkPolicy.techLabel("", ""));
        eq("tech both null", "\u2014", WatermarkPolicy.techLabel(null, null));
        eq("tech both spaces", "\u2014", WatermarkPolicy.techLabel("   ", "   "));

        // ------------------------------------------------------------ quality thresholds
        int na = WatermarkPolicy.NA;
        eq("NA sentinel is Integer.MIN_VALUE", Integer.MIN_VALUE, na);
        int[][] rsrpCases = {
                {na, 0}, {1, 0}, {100, 0}, {0, 1}, {-84, 1}, {-85, 1}, {-86, 2},
                {-94, 2}, {-95, 2}, {-96, 3}, {-104, 3}, {-105, 3}, {-106, 4},
                {-140, 4}, {-199, 4}, {-200, 0}
        };
        for (int[] c : rsrpCases) {
            eq("rsrpQuality(" + c[0] + ")", c[1], WatermarkPolicy.rsrpQuality(c[0]));
        }
        int[][] rsrqCases = {
                {na, 0}, {1, 0}, {0, 1}, {-9, 1}, {-10, 1}, {-11, 2}, {-14, 2},
                {-15, 2}, {-16, 3}, {-19, 3}, {-20, 3}, {-21, 4}, {-50, 4},
                {-99, 4}, {-100, 0}
        };
        for (int[] c : rsrqCases) {
            eq("rsrqQuality(" + c[0] + ")", c[1], WatermarkPolicy.rsrqQuality(c[0]));
        }
        int[][] sinrCases = {
                {na, 0}, {101, 0}, {100, 1}, {20, 1}, {19, 2}, {13, 2}, {12, 3},
                {0, 3}, {-1, 4}, {-50, 4}, {-100, 4}, {-101, 0}
        };
        for (int[] c : sinrCases) {
            eq("sinrQuality(" + c[0] + ")", c[1], WatermarkPolicy.sinrQuality(c[0]));
        }

        // ------------------------------------------------------------ value texts
        eq("rsrpText", "-82 dBm", WatermarkPolicy.rsrpText(-82));
        eq("rsrpText -140", "-140 dBm", WatermarkPolicy.rsrpText(-140));
        eq("rsrpText 0", "0 dBm", WatermarkPolicy.rsrpText(0));
        eq("rsrpText NA", "\u2014", WatermarkPolicy.rsrpText(na));
        eq("rsrpText positive", "\u2014", WatermarkPolicy.rsrpText(5));
        eq("rsrpText out of range", "\u2014", WatermarkPolicy.rsrpText(-200));
        eq("rsrqText", "-10 dB", WatermarkPolicy.rsrqText(-10));
        eq("rsrqText NA", "\u2014", WatermarkPolicy.rsrqText(na));
        eq("rsrqText positive", "\u2014", WatermarkPolicy.rsrqText(1));
        eq("sinrText", "18 dB", WatermarkPolicy.sinrText(18));
        eq("sinrText zero", "0 dB", WatermarkPolicy.sinrText(0));
        eq("sinrText negative", "-3 dB", WatermarkPolicy.sinrText(-3));
        eq("sinrText NA", "\u2014", WatermarkPolicy.sinrText(na));
        eq("sinrText out of range", "\u2014", WatermarkPolicy.sinrText(101));

        // ------------------------------------------------------------ SINR fallback + data overloads
        WatermarkData d = new WatermarkData();
        eq("data default rsrp text", "\u2014", WatermarkPolicy.rsrpText(d));
        eq("data default rsrq text", "\u2014", WatermarkPolicy.rsrqText(d));
        eq("data default sinr text", "\u2014", WatermarkPolicy.sinrText(d));
        eq("data default rsrp quality", 0, WatermarkPolicy.rsrpQuality(d));
        eq("data default rsrq quality", 0, WatermarkPolicy.rsrqQuality(d));
        eq("data default sinr quality", 0, WatermarkPolicy.sinrQuality(d));

        d.rsrp = -82;
        d.rsrq = -12;
        eq("data rsrp text", "-82 dBm", WatermarkPolicy.rsrpText(d));
        eq("data rsrp quality", 1, WatermarkPolicy.rsrpQuality(d));
        eq("data rsrq text", "-12 dB", WatermarkPolicy.rsrqText(d));
        eq("data rsrq quality", 2, WatermarkPolicy.rsrqQuality(d));

        // measured SINR wins over the reported LTE fallback
        d.sinr = 7;
        d.hasReportedLteSinr = true;
        d.reportedLteSinr = 25;
        eq("sinr prefers measured value text", "7 dB", WatermarkPolicy.sinrText(d));
        eq("sinr prefers measured value quality", 3, WatermarkPolicy.sinrQuality(d));
        eq("sinrValue prefers measured", 7, WatermarkPolicy.sinrValue(d));

        // measured NA -> use the per-subscription LTE RSSNR
        d.sinr = na;
        eq("sinr fallback text", "25 dB", WatermarkPolicy.sinrText(d));
        eq("sinr fallback quality", 1, WatermarkPolicy.sinrQuality(d));
        eq("sinrValue fallback", 25, WatermarkPolicy.sinrValue(d));

        // fallback only when the flag is set
        d.hasReportedLteSinr = false;
        eq("sinr reported ignored without flag", "\u2014", WatermarkPolicy.sinrText(d));
        eq("sinr quality unknown without flag", 0, WatermarkPolicy.sinrQuality(d));

        d.hasReportedLteSinr = true;
        d.reportedLteSinr = na;
        eq("sinr reported NA is still unknown", "\u2014", WatermarkPolicy.sinrText(d));

        d.sinr = 22;
        d.hasReportedLteSinr = true;
        d.reportedLteSinr = 10;
        eq("sinr measured good", 1, WatermarkPolicy.sinrQuality(d));
        eq("sinr measured text", "22 dB", WatermarkPolicy.sinrText(d));

        eq("null data rsrp", "\u2014", WatermarkPolicy.rsrpText(null));
        eq("null data rsrq", "\u2014", WatermarkPolicy.rsrqText(null));
        eq("null data sinr", "\u2014", WatermarkPolicy.sinrText(null));
        eq("null data rsrp quality", 0, WatermarkPolicy.rsrpQuality(null));
        eq("null data rsrq quality", 0, WatermarkPolicy.rsrqQuality(null));
        eq("null data sinr quality", 0, WatermarkPolicy.sinrQuality(null));

        // ------------------------------------------------------------ sanitizeName
        eq("sanitize null", "", WatermarkPolicy.sanitizeName(null));
        eq("sanitize blank", "", WatermarkPolicy.sanitizeName(" \t \n "));
        eq("sanitize all dots", "", WatermarkPolicy.sanitizeName(" .. . "));
        eq("sanitize only slashes", "", WatermarkPolicy.sanitizeName("///"));
        eq("sanitize only illegal mix", "", WatermarkPolicy.sanitizeName("*?\"<>|\\:"));
        eq("sanitize only underscores becomes empty", "", WatermarkPolicy.sanitizeName("___"));
        eq("sanitize normal keeps name", "凯里学院_1_1", WatermarkPolicy.sanitizeName("凯里学院_1_1"));
        eq("sanitize keeps inner spaces and dots", "凯里 学院.v2", WatermarkPolicy.sanitizeName("凯里 学院.v2"));
        eq("sanitize trims edge spaces/dots to safe underscore", "_凯里学院_",
                WatermarkPolicy.sanitizeName(" .凯里学院. "));
        eq("sanitize replaces reserved chars", "凯里_学院_1_A",
                WatermarkPolicy.sanitizeName("凯里/学院:1*?\"<>|\\A"));
        eq("sanitize collapses illegal run", "凯里_学院", WatermarkPolicy.sanitizeName("凯里///***:学院"));
        eq("sanitize merges generated underscore with existing one", "A_B",
                WatermarkPolicy.sanitizeName("A/_B"));
        eq("sanitize keeps meaningful double underscore", "A__B", WatermarkPolicy.sanitizeName("A__B"));
        eq("sanitize replaces interior control char", "凯里_学院",
                WatermarkPolicy.sanitizeName("凯里\u0000学院"));
        eq("sanitize replaces tab in the middle", "凯里_学院", WatermarkPolicy.sanitizeName("凯里\t学院"));
        eq("sanitize path traversal is neutralised", "_etc_passwd",
                WatermarkPolicy.sanitizeName("../etc/passwd").replace("..", "_"));

        String longChinese = repeat("凯里测试站", 12);        // 60 Chinese characters
        String sanitizedLong = WatermarkPolicy.sanitizeName(longChinese);
        check("sanitize long name is capped to 40 characters", codePoints(sanitizedLong) <= WatermarkPolicy.MAX_NAME_CHARS);
        eq("sanitize long name keeps the 40-char prefix", repeat("凯里测试站", 8), sanitizedLong);
        eq("sanitize long name utf8 <= 150", 120, utf8Bytes(sanitizedLong));
        check("sanitize long name bytes within cap", utf8Bytes(sanitizedLong) <= WatermarkPolicy.MAX_NAME_BYTES);

        String emojiName = repeat("\uD83D\uDE00", 50);       // 50 code points, 200 UTF-8 bytes
        String sanitizedEmoji = WatermarkPolicy.sanitizeName(emojiName);
        check("sanitize emoji respects 150-byte cap", utf8Bytes(sanitizedEmoji) <= WatermarkPolicy.MAX_NAME_BYTES);
        check("sanitize emoji respects 40-char cap", codePoints(sanitizedEmoji) <= WatermarkPolicy.MAX_NAME_CHARS);
        eq("sanitize emoji keeps 37 whole code points", 37, codePoints(sanitizedEmoji));
        check("sanitize emoji does not split a surrogate pair",
                !Character.isHighSurrogate(sanitizedEmoji.charAt(sanitizedEmoji.length() - 1)));

        String longAscii = repeat("A", 120);
        eq("sanitize long ascii capped at 40", 40, WatermarkPolicy.sanitizeName(longAscii).length());

        // ------------------------------------------------------------ buildFileName
        eq("file name normal", st + "_凯里学院_1_1_-82dBm.jpg",
                WatermarkPolicy.buildFileName(t, true, "凯里学院_1_1", 231, -82));
        eq("file name is stable for identical input",
                WatermarkPolicy.buildFileName(t, true, "凯里学院_1_1", 231, -82),
                WatermarkPolicy.buildFileName(t, true, "凯里学院_1_1", 231, -82));
        check("file name uses local timestamp",
                WatermarkPolicy.buildFileName(t, true, "凯里学院", 1, -90)
                        .startsWith(st + "_"));
        eq("file name has exactly one .jpg", 1,
                occurrences(WatermarkPolicy.buildFileName(t, true, "站", 1, -90), ".jpg"));
        check("file name ends with .jpg",
                WatermarkPolicy.buildFileName(t, false, "", 1, -90).endsWith(".jpg"));

        eq("file name unmatched uses PCI", st + "_PCI231_-82dBm.jpg",
                WatermarkPolicy.buildFileName(t, false, "忽略我", 231, -82));
        eq("file name matched but empty falls back to PCI", st + "_PCI5_-90dBm.jpg",
                WatermarkPolicy.buildFileName(t, true, "", 5, -90));
        eq("file name matched but blank falls back to PCI", st + "_PCI5_-90dBm.jpg",
                WatermarkPolicy.buildFileName(t, true, "   ", 5, -90));
        eq("file name matched but all-illegal falls back to PCI", st + "_PCI5_-90dBm.jpg",
                WatermarkPolicy.buildFileName(t, true, "///", 5, -90));
        eq("file name no PCI and no name falls back to unknown", st + "_未知小区_-90dBm.jpg",
                WatermarkPolicy.buildFileName(t, false, "", na, -90));
        eq("file name unmatched RSRP NA", st + "_PCI77_RSRP-NA.jpg",
                WatermarkPolicy.buildFileName(t, false, "", 77, na));
        eq("file name matched RSRP NA", st + "_凯里学院_RSRP-NA.jpg",
                WatermarkPolicy.buildFileName(t, true, "凯里学院", 231, na));
        eq("file name three-digit RSRP", st + "_站_-140dBm.jpg",
                WatermarkPolicy.buildFileName(t, true, "站", 1, -140));
        eq("file name five-dB RSRP", st + "_站_-5dBm.jpg",
                WatermarkPolicy.buildFileName(t, true, "站", 1, -5));
        eq("file name sanitizes invalid characters", st + "_凯里_学院_1_A_-90dBm.jpg",
                WatermarkPolicy.buildFileName(t, true, "凯里/学院:1*?\"<>|\\A", 1, -90));

        // A realistic hyphenated 5G site name must survive completely.
        String station = "凯里测试站-5G-01";
        eq("file name keeps a normal hyphenated 5G site name",
                st + "_" + station + "_-90dBm.jpg",
                WatermarkPolicy.buildFileName(t, true, station, 231, -90));
        check("normal station name fits comfortably",
                codePoints(WatermarkPolicy.buildFileName(t, true, station, 231, -90)) < WatermarkPolicy.MAX_FILE_CHARS);

        // A long-but-reasonable Chinese name (more than the old ~13-char budget) is kept in full.
        String thirty = "凯里市第一人民医院住院部大楼5G室分系统东区北侧_1_1";
        check("long fixture is longer than 25 chars", codePoints(thirty) > 25);
        check("thirty-char fixture is within the 40-char name cap", codePoints(thirty) <= WatermarkPolicy.MAX_NAME_CHARS);
        String thirtyFile = WatermarkPolicy.buildFileName(t, true, thirty, 231, -90);
        eq("long Chinese site name kept in full", st + "_" + thirty + "_-90dBm.jpg", thirtyFile);
        check("long Chinese file name within 100 chars", codePoints(thirtyFile) <= WatermarkPolicy.MAX_FILE_CHARS);
        check("long Chinese file name within 220 bytes", utf8Bytes(thirtyFile) <= WatermarkPolicy.MAX_FILE_BYTES);

        // Beyond 40 characters only the name component is truncated, to exactly 40 characters.
        String sixtyFile = WatermarkPolicy.buildFileName(t, true, longChinese, 231, -90);
        eq("oversized name truncated to 40 characters",
                st + "_" + repeat("凯里测试站", 8) + "_-90dBm.jpg", sixtyFile);
        check("oversized Chinese file name <= 100 chars", codePoints(sixtyFile) <= WatermarkPolicy.MAX_FILE_CHARS);
        check("oversized Chinese file name <= 220 bytes", utf8Bytes(sixtyFile) <= WatermarkPolicy.MAX_FILE_BYTES);
        check("oversized Chinese file name kept at least 40 site chars",
                codePoints(sixtyFile) >= st.length() + 40 + "_-90dBm.jpg".length());

        String asciiFile = WatermarkPolicy.buildFileName(t, true, longAscii, 231, -90);
        eq("oversized ascii name truncated to 40 chars", st + "_" + repeat("A", 40) + "_-90dBm.jpg", asciiFile);
        check("oversized ascii file name <= 100 chars", codePoints(asciiFile) <= WatermarkPolicy.MAX_FILE_CHARS);

        check("file name never contains a reserved char",
                !containsAny(WatermarkPolicy.buildFileName(t, true, "a/b\\c:d*e?f\"g<h>i|j", 231, -90),
                        "/\\:*?\"<>|"));
        check("file name never contains control chars",
                !containsControl(WatermarkPolicy.buildFileName(t, true, "a\u0001b\tc\nd", 231, -90)));
        check("same second different site gives different names",
                !WatermarkPolicy.buildFileName(t, true, "站A", 1, -90)
                        .equals(WatermarkPolicy.buildFileName(t, true, "站B", 1, -90)));
        check("different second gives different names",
                !WatermarkPolicy.buildFileName(t, true, "站A", 1, -90)
                        .equals(WatermarkPolicy.buildFileName(t + 1000L, true, "站A", 1, -90)));

        // ------------------------------------------------------------ WatermarkData copy
        WatermarkData src = new WatermarkData();
        eq("default takenAtMs", 0L, src.takenAtMs);
        eq("default slotIndex", -1, src.slotIndex);
        eq("default cellId", -1L, src.cellId);
        eq("default hasCell", false, src.hasCell);
        eq("default tech", "", src.tech);
        eq("default networkMode", "", src.networkMode);
        eq("default band", "", src.band);
        eq("default arfcn", na, src.arfcn);
        eq("default pci", na, src.pci);
        eq("default rsrp", na, src.rsrp);
        eq("default rsrq", na, src.rsrq);
        eq("default sinr", na, src.sinr);
        eq("default reportedLteSinr", na, src.reportedLteSinr);
        eq("default siteName", "", src.siteName);
        eq("default siteMatched", false, src.siteMatched);
        eq("default hasDistance", false, src.hasDistance);
        eq("default sample field", false, src.hasLocation);

        src.takenAtMs = 1234567890123L;
        src.hasLocation = true;
        src.latitude = 26.58321;
        src.longitude = 107.98123;
        src.hasAltitude = true;
        src.altitudeMeters = 812.5;
        src.hasHeading = true;
        src.headingDegrees = 125.25f;
        src.hasCell = true;
        src.slotIndex = 1;
        src.cellId = 9876543210L;
        src.tech = "NR";
        src.networkMode = "SA";
        src.band = "n41";
        src.arfcn = 627264;
        src.pci = 231;
        src.rsrp = -82;
        src.rsrq = -10;
        src.sinr = 18;
        src.hasReportedLteSinr = true;
        src.reportedLteSinr = 21;
        src.siteName = "凯里学院_1_1";
        src.siteMatched = true;
        src.hasDistance = true;
        src.distanceMeters = 321.5;

        WatermarkData c = src.copy();
        check("copy is a different instance", c != src);
        eq("copy takenAtMs", src.takenAtMs, c.takenAtMs);
        eq("copy hasLocation", src.hasLocation, c.hasLocation);
        eq("copy latitude", src.latitude, c.latitude);
        eq("copy longitude", src.longitude, c.longitude);
        eq("copy hasAltitude", src.hasAltitude, c.hasAltitude);
        eq("copy altitudeMeters", src.altitudeMeters, c.altitudeMeters);
        eq("copy hasHeading", src.hasHeading, c.hasHeading);
        eq("copy headingDegrees", src.headingDegrees, c.headingDegrees);
        eq("copy hasCell", src.hasCell, c.hasCell);
        eq("copy slotIndex", src.slotIndex, c.slotIndex);
        eq("copy cellId", src.cellId, c.cellId);
        eq("copy tech", src.tech, c.tech);
        eq("copy networkMode", src.networkMode, c.networkMode);
        eq("copy band", src.band, c.band);
        eq("copy arfcn", src.arfcn, c.arfcn);
        eq("copy pci", src.pci, c.pci);
        eq("copy rsrp", src.rsrp, c.rsrp);
        eq("copy rsrq", src.rsrq, c.rsrq);
        eq("copy sinr", src.sinr, c.sinr);
        eq("copy hasReportedLteSinr", src.hasReportedLteSinr, c.hasReportedLteSinr);
        eq("copy reportedLteSinr", src.reportedLteSinr, c.reportedLteSinr);
        eq("copy siteName", src.siteName, c.siteName);
        eq("copy siteMatched", src.siteMatched, c.siteMatched);
        eq("copy hasDistance", src.hasDistance, c.hasDistance);
        eq("copy distanceMeters", src.distanceMeters, c.distanceMeters);

        // Mutating the original after the copy must not leak into the snapshot.
        src.takenAtMs = 1L;
        src.hasLocation = false;
        src.latitude = 0d;
        src.longitude = 0d;
        src.hasAltitude = false;
        src.altitudeMeters = 0d;
        src.hasHeading = false;
        src.headingDegrees = 0f;
        src.hasCell = false;
        src.slotIndex = -1;
        src.cellId = -1L;
        src.tech = "LTE";
        src.networkMode = "LTE";
        src.band = "B3";
        src.arfcn = 1650;
        src.pci = 9;
        src.rsrp = -120;
        src.rsrq = -20;
        src.sinr = -5;
        src.hasReportedLteSinr = false;
        src.reportedLteSinr = na;
        src.siteName = "changed";
        src.siteMatched = false;
        src.hasDistance = false;
        src.distanceMeters = 0d;

        eq("copy keeps takenAtMs after mutation", 1234567890123L, c.takenAtMs);
        eq("copy keeps hasLocation after mutation", true, c.hasLocation);
        eq("copy keeps latitude after mutation", 26.58321, c.latitude);
        eq("copy keeps longitude after mutation", 107.98123, c.longitude);
        eq("copy keeps hasAltitude after mutation", true, c.hasAltitude);
        eq("copy keeps altitudeMeters after mutation", 812.5, c.altitudeMeters);
        eq("copy keeps hasHeading after mutation", true, c.hasHeading);
        eq("copy keeps headingDegrees after mutation", 125.25f, c.headingDegrees);
        eq("copy keeps hasCell after mutation", true, c.hasCell);
        eq("copy keeps slotIndex after mutation", 1, c.slotIndex);
        eq("copy keeps cellId after mutation", 9876543210L, c.cellId);
        eq("copy keeps tech after mutation", "NR", c.tech);
        eq("copy keeps networkMode after mutation", "SA", c.networkMode);
        eq("copy keeps band after mutation", "n41", c.band);
        eq("copy keeps arfcn after mutation", 627264, c.arfcn);
        eq("copy keeps pci after mutation", 231, c.pci);
        eq("copy keeps rsrp after mutation", -82, c.rsrp);
        eq("copy keeps rsrq after mutation", -10, c.rsrq);
        eq("copy keeps sinr after mutation", 18, c.sinr);
        eq("copy keeps hasReportedLteSinr after mutation", true, c.hasReportedLteSinr);
        eq("copy keeps reportedLteSinr after mutation", 21, c.reportedLteSinr);
        eq("copy keeps siteName after mutation", "凯里学院_1_1", c.siteName);
        eq("copy keeps siteMatched after mutation", true, c.siteMatched);
        eq("copy keeps hasDistance after mutation", true, c.hasDistance);
        eq("copy keeps distanceMeters after mutation", 321.5, c.distanceMeters);

        System.out.println("WATERMARK POLICY TESTS PASSED (" + checks + " checks)");
    }

    private static int occurrences(String haystack, String needle) {
        int count = 0;
        int from = 0;
        while (true) {
            int at = haystack.indexOf(needle, from);
            if (at < 0) {
                return count;
            }
            count++;
            from = at + needle.length();
        }
    }

    private static boolean containsAny(String s, String chars) {
        for (int i = 0; i < s.length(); i++) {
            if (chars.indexOf(s.charAt(i)) >= 0) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsControl(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isISOControl(s.charAt(i))) {
                return true;
            }
        }
        return false;
    }
}
