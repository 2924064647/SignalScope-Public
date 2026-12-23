package com.xinhaoshaobin.app.publicedition;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Pure-Java formatting / grading rules for the watermark camera.
 *
 * <p>No Android imports and no Context: every method here is deterministic (apart from the
 * device time zone used by the two date formatters) and can be exercised by the host test
 * {@code WatermarkPolicyTest}. {@link #NA} mirrors {@code CellReader.NA}; it is repeated
 * here so the class does not need any Android-bearing type at run time.
 */
final class WatermarkPolicy {

    /** Same sentinel as CellReader.NA: the framework gave no measurement. */
    static final int NA = Integer.MIN_VALUE;

    static final String DASH = "\u2014";

    /** Longest sanitized site-name component (characters / UTF-8 bytes). */
    static final int MAX_NAME_CHARS = 40;
    static final int MAX_NAME_BYTES = 150;
    /**
     * Longest complete file name returned by {@link #buildFileName} (characters / UTF-8
     * bytes). This is a safety ceiling only: the site-name component is capped separately
     * at {@link #MAX_NAME_CHARS}/{@link #MAX_NAME_BYTES}, so an ordinary name keeps its
     * full length (e.g. 凯里测试站-5G-01) and only genuinely long names are truncated.
     */
    static final int MAX_FILE_CHARS = 100;
    static final int MAX_FILE_BYTES = 220;

    // RSRP colour grades follow Ui.dbmColor()/R.color thresholds: good / fair / warn / bad.
    static final int RSRP_GOOD_MIN = -85;
    static final int RSRP_FAIR_MIN = -95;
    static final int RSRP_WARN_MIN = -105;
    // RSRQ / SINR use the conventional LTE grading boundaries.
    static final int RSRQ_GOOD_MIN = -10;
    static final int RSRQ_FAIR_MIN = -15;
    static final int RSRQ_WARN_MIN = -20;
    static final int SINR_GOOD_MIN = 20;
    static final int SINR_FAIR_MIN = 13;
    static final int SINR_WARN_MIN = 0;

    private static final String[] BEARINGS = {
            "\u5317",     // 0  N
            "\u4e1c\u5317", // 1  NE
            "\u4e1c",     // 2  E
            "\u4e1c\u5357", // 3  SE
            "\u5357",     // 4  S
            "\u897f\u5357", // 5  SW
            "\u897f",     // 6  W
            "\u897f\u5317"  // 7  NW
    };

    private WatermarkPolicy() {
    }

    // ------------------------------------------------------------------ file name

    /**
     * {@code yyyyMMdd_HHmmss_<site>_<RSRP>.jpg}, e.g.
     * {@code 20261223_140533_凯里学院_1_1_-82dBm.jpg}. Unmatched cells use {@code PCI231};
     * an unavailable RSRP becomes {@code RSRP-NA}; a matched-but-empty name falls back to
     * the PCI name, then to {@code 未知小区}. The site-name component is capped at
     * {@link #MAX_NAME_CHARS} characters / {@link #MAX_NAME_BYTES} UTF-8 bytes; the
     * complete result additionally respects {@link #MAX_FILE_CHARS} and
     * {@link #MAX_FILE_BYTES}.
     */
    static String buildFileName(long timeMs, boolean siteMatched, String siteName, int pci, int rsrp) {
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date(timeMs));
        String rsrpPart = (rsrp == NA) ? "RSRP-NA" : (rsrp + "dBm");
        String prefix = stamp + "_";
        String suffix = "_" + rsrpPart + ".jpg";

        String name = siteMatched ? sanitizeName(siteName) : "";
        if (name.length() == 0) {
            name = fallbackName(pci);
        }
        int budgetChars = MAX_FILE_CHARS - prefix.length() - suffix.length();
        int budgetBytes = MAX_FILE_BYTES - utf8Bytes(prefix) - utf8Bytes(suffix);
        if (budgetChars < 1) {
            budgetChars = 1;
        }
        if (budgetBytes < 1) {
            budgetBytes = 1;
        }
        name = truncateUtf8(name, budgetChars, budgetBytes);
        if (name.length() == 0) {
            // Only reachable with an adjustable budget that cannot fit the first fallback.
            name = truncateUtf8("\u672a\u77e5\u5c0f\u533a", budgetChars, budgetBytes);
        }
        return prefix + name + suffix;
    }

    /**
     * Makes a site name safe to use as one file-name component.
     *
     * <p>Reserved characters {@code / \ : * ? " < > |} and ISO control characters are
     * replaced by a single underscore; a run of illegal characters collapses to one
     * underscore and never doubles an existing underscore. Leading/trailing spaces and
     * dots (invalid on Windows and dangerous for {@code ..}) become one underscore. An
     * all-blank / all-dot / all-illegal name returns the empty string so callers can apply
     * their own fallback. The result is truncated to 40 characters and 150 UTF-8 bytes.
     */
    static String sanitizeName(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        if (s.length() == 0) {
            return "";
        }
        int start = 0;
        int end = s.length();
        while (start < end && isEdgeTrim(s.charAt(start))) {
            start++;
        }
        while (end > start && isEdgeTrim(s.charAt(end - 1))) {
            end--;
        }
        if (start >= end) {
            return "";
        }
        StringBuilder sb = new StringBuilder(end - start + 2);
        // True while the last appended character is an underscore produced by us; a
        // following illegal run or original underscore merges into it instead of doubling.
        boolean generatedUnderscore = false;
        if (start > 0) {
            sb.append('_');
            generatedUnderscore = true;
        }
        for (int i = start; i < end; i++) {
            char c = s.charAt(i);
            if (isIllegal(c)) {
                if (sb.length() == 0 || sb.charAt(sb.length() - 1) != '_') {
                    sb.append('_');
                    generatedUnderscore = true;
                }
            } else if (c == '_') {
                if (!generatedUnderscore) {
                    sb.append('_');
                }
                generatedUnderscore = false;
            } else {
                sb.append(c);
                generatedUnderscore = false;
            }
        }
        if (end < s.length()) {
            if (sb.length() == 0 || sb.charAt(sb.length() - 1) != '_') {
                sb.append('_');
            }
        }
        String cleaned = sb.toString();
        // A name made only of illegal runs/dots ("///", "..", "_") carries no useful
        // identity: treat it as empty so buildFileName() falls back to PCI / 未知小区.
        if (!hasNameContent(cleaned)) {
            return "";
        }
        String out = truncateUtf8(cleaned, MAX_NAME_CHARS, MAX_NAME_BYTES);
        return hasNameContent(out) ? out : "";
    }

    private static boolean hasNameContent(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) != '_') {
                return true;
            }
        }
        return false;
    }

    private static String fallbackName(int pci) {
        if (pci >= 0 && pci != Integer.MAX_VALUE) {
            return "PCI" + pci;
        }
        return "\u672a\u77e5\u5c0f\u533a";
    }

    private static boolean isEdgeTrim(char c) {
        return c == '.' || Character.isWhitespace(c);
    }

    private static boolean isIllegal(char c) {
        if (Character.isISOControl(c)) {
            return true;
        }
        switch (c) {
            case '/':
            case '\\':
            case ':':
            case '*':
            case '?':
            case '"':
            case '<':
            case '>':
            case '|':
                return true;
            default:
                return false;
        }
    }

    // ------------------------------------------------------------------ display strings

    /**
     * Bearing as an integer degree plus one of the eight compass names, e.g.
     * {@code 125° 东南}. Invalid / NaN / infinite input returns the em dash. Degrees are
     * normalised into [0, 360) first, so {@code 360} is north and {@code -10} is 350°.
     * The degree shown is the angle rounded to the nearest integer (359.9 → 0° 北).
     */
    static String bearingText(float degrees) {
        if (Float.isNaN(degrees) || Float.isInfinite(degrees)) {
            return DASH;
        }
        float norm = degrees % 360f;
        if (norm < 0f) {
            norm += 360f;
        }
        if (norm >= 360f) {
            norm = 0f;
        }
        int sector = ((int) Math.floor((norm + 22.5f) / 45f)) & 7;
        int shown = (int) Math.round(norm);
        if (shown >= 360) {
            shown -= 360;
        }
        return shown + "\u00b0 " + BEARINGS[sector];
    }

    /** {@code yyyy-MM-dd HH:mm:ss} in the device time zone (24-hour clock, ASCII digits). */
    static String formatTime(long timeMs) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(timeMs));
    }

    /**
     * {@code 26.583210°N, 107.981230°E}: six decimals, absolute value plus hemisphere.
     * Non-finite or out-of-range coordinates return the em dash.
     */
    static String formatCoord(double lat, double lon) {
        if (!isFinite(lat) || !isFinite(lon) || lat < -90d || lat > 90d || lon < -180d || lon > 180d) {
            return DASH;
        }
        String ns = lat < 0d ? "S" : "N";
        String ew = lon < 0d ? "W" : "E";
        return String.format(Locale.US, "%.6f\u00b0%s, %.6f\u00b0%s", Math.abs(lat), ns, Math.abs(lon), ew);
    }

    /**
     * Human label for the serving RAT: {@code 5G NR · SA}, {@code 5G NR · NSA},
     * {@code 4G LTE}, any other raw RAT text unchanged, or the em dash when both inputs
     * are blank.
     */
    static String techLabel(String tech, String networkMode) {
        String t = tech == null ? "" : tech.trim();
        String m = networkMode == null ? "" : networkMode.trim();
        String tu = t.toUpperCase(Locale.US);
        String mu = m.toUpperCase(Locale.US);
        if (tu.length() == 0 && mu.length() == 0) {
            return DASH;
        }
        boolean nr = tu.contains("NR") || tu.contains("5G")
                || mu.contains("NR") || mu.contains("5G")
                || (tu.length() == 0 && ("SA".equals(mu) || "NSA".equals(mu)));
        if (nr) {
            if (mu.contains("NSA")) {
                return "5G NR \u00b7 NSA";
            }
            if (mu.contains("SA")) {
                return "5G NR \u00b7 SA";
            }
            return "5G NR";
        }
        if (tu.contains("LTE") || tu.contains("4G") || "LTE".equals(mu)) {
            return "4G LTE";
        }
        return t.length() > 0 ? t : m;
    }

    // ------------------------------------------------------------------ signal quality

    /** 0 unknown, 1 good (≥ -85), 2 fair (≥ -95), 3 poor (≥ -105), 4 bad (< -105). */
    static int rsrpQuality(int rsrp) {
        if (!validRsrp(rsrp)) {
            return 0;
        }
        if (rsrp >= RSRP_GOOD_MIN) {
            return 1;
        }
        if (rsrp >= RSRP_FAIR_MIN) {
            return 2;
        }
        if (rsrp >= RSRP_WARN_MIN) {
            return 3;
        }
        return 4;
    }

    /** 0 unknown, 1 good (≥ -10), 2 fair (≥ -15), 3 poor (≥ -20), 4 bad (< -20). */
    static int rsrqQuality(int rsrq) {
        if (!validRsrq(rsrq)) {
            return 0;
        }
        if (rsrq >= RSRQ_GOOD_MIN) {
            return 1;
        }
        if (rsrq >= RSRQ_FAIR_MIN) {
            return 2;
        }
        if (rsrq >= RSRQ_WARN_MIN) {
            return 3;
        }
        return 4;
    }

    /** 0 unknown, 1 good (≥ 20), 2 fair (≥ 13), 3 poor (≥ 0), 4 bad (< 0). */
    static int sinrQuality(int sinr) {
        if (!validSinr(sinr)) {
            return 0;
        }
        if (sinr >= SINR_GOOD_MIN) {
            return 1;
        }
        if (sinr >= SINR_FAIR_MIN) {
            return 2;
        }
        if (sinr >= SINR_WARN_MIN) {
            return 3;
        }
        return 4;
    }

    /** {@code -82 dBm}, or the em dash when the value is missing / out of range. */
    static String rsrpText(int rsrp) {
        return validRsrp(rsrp) ? (rsrp + " dBm") : DASH;
    }

    /** {@code -10 dB}, or the em dash when the value is missing / out of range. */
    static String rsrqText(int rsrq) {
        return validRsrq(rsrq) ? (rsrq + " dB") : DASH;
    }

    /** {@code 18 dB}, or the em dash when the value is missing / out of range. */
    static String sinrText(int sinr) {
        return validSinr(sinr) ? (sinr + " dB") : DASH;
    }

    static String rsrpText(WatermarkData data) {
        return data == null ? DASH : rsrpText(data.rsrp);
    }

    static String rsrqText(WatermarkData data) {
        return data == null ? DASH : rsrqText(data.rsrq);
    }

    /**
     * SINR text: the measured {@code data.sinr} wins; only when it is NA and
     * {@code hasReportedLteSinr} is set does the per-subscription LTE RSSNR fallback
     * apply. Anything else renders as the em dash.
     */
    static String sinrText(WatermarkData data) {
        return data == null ? DASH : sinrText(sinrValue(data));
    }

    /** The effective SINR used for both text and grading (measured value, else reported LTE). */
    static int sinrValue(WatermarkData data) {
        if (data == null) {
            return NA;
        }
        if (data.sinr != NA) {
            return data.sinr;
        }
        if (data.hasReportedLteSinr && data.reportedLteSinr != NA) {
            return data.reportedLteSinr;
        }
        return NA;
    }

    static int rsrpQuality(WatermarkData data) {
        return data == null ? 0 : rsrpQuality(data.rsrp);
    }

    static int rsrqQuality(WatermarkData data) {
        return data == null ? 0 : rsrqQuality(data.rsrq);
    }

    /** Grades the same effective value that {@link #sinrText(WatermarkData)} displays. */
    static int sinrQuality(WatermarkData data) {
        return data == null ? 0 : sinrQuality(sinrValue(data));
    }

    // ------------------------------------------------------------------ validity / UTF-8

    private static boolean isFinite(double v) {
        return !Double.isNaN(v) && !Double.isInfinite(v);
    }

    private static boolean validRsrp(int v) {
        return v != NA && v > -200 && v <= 0;
    }

    private static boolean validRsrq(int v) {
        return v != NA && v > -100 && v <= 0;
    }

    private static boolean validSinr(int v) {
        return v != NA && v >= -100 && v <= 100;
    }

    private static int utf8Bytes(String s) {
        int bytes = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            bytes += utf8Length(cp);
            i += Character.charCount(cp);
        }
        return bytes;
    }

    private static int utf8Length(int cp) {
        if (cp < 0x80) {
            return 1;
        }
        if (cp < 0x800) {
            return 2;
        }
        if (cp < 0x10000) {
            return 3;
        }
        return 4;
    }

    /** Keeps whole code points only, so a surrogate pair is never split in half. */
    private static String truncateUtf8(String s, int maxChars, int maxBytes) {
        int chars = 0;
        int bytes = 0;
        int i = 0;
        int n = s.length();
        while (i < n) {
            int cp = s.codePointAt(i);
            int charCount = Character.charCount(cp);
            int byteCount = utf8Length(cp);
            if (chars + 1 > maxChars || bytes + byteCount > maxBytes) {
                break;
            }
            chars++;
            bytes += byteCount;
            i += charCount;
        }
        return i >= n ? s : s.substring(0, i);
    }
}
