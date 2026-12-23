package com.xinhaoshaobin.app.publicedition;

import android.Manifest;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.media.ExifInterface;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Locale;

/**
 * Canvas watermark renderer and gallery saver for the integrated network-optimisation
 * watermark camera. Framework APIs only: no R resources, no AndroidX, no Context needed
 * for {@link #draw(Canvas, int, int, WatermarkData, WatermarkPrefs, int)}.
 *
 * <p>Preview and the final JPEG share the very same {@code draw()} call. The preview view
 * passes its control-deck height as {@code bottomInsetPx} so the card floats above the
 * buttons; the saved image passes 0 and the card sits in the bottom-left of the frame.
 * Every size is derived from the canvas width ({@code s = width / 1080f}); when the frame
 * is too short for the whole card (landscape photos, very small previews) the card is
 * scaled down just enough to stay completely inside the frame.
 *
 * <p>v1.25.1: the default card is 74 % wide and 65 % translucent; labels are light
 * {@code #B0C4DE}, values pure-white bold. {@code WatermarkPrefs.outlineStyle} switches to
 * a no-background style (white/metric-coloured text with a black outline). Quality colours
 * are saturated: good {@code #18F58A}, fair {@code #FFD43B}, poor {@code #FF9A1F}, bad
 * {@code #FF3B4E}; RSRP/SINR values are 31s (body values 24.5s). The thresholds live in
 * {@link WatermarkPolicy}.
 */
final class WatermarkUtils {

    static final String ALBUM_NAME = "信号哨兵";
    static final String RELATIVE_DIR = "DCIM/信号哨兵";
    static final int JPEG_QUALITY = 95;

    /** Photos above this many pixels are subsampled while decoding (12.6 MP captures stay 1:1). */
    private static final long MAX_DECODE_PIXELS = 16_000_000L;
    /** Long edge of the returned gallery thumbnail (px). */
    private static final int THUMB_LONG_EDGE = 192;
    /** Only a pathological site name is ever longer than this; keeps the card bounded. */
    private static final int MAX_SITE_NAME_CHARS = 48;

    private static final String BRAND_TITLE = "信号哨兵 · 网优水印";
    private static final String BRAND_TAG = "SignalScope";
    private static final String DASH = "\u2014";
    private static final String MIME_JPEG = "image/jpeg";
    private static final String FAMILY_MEDIUM = "sans-serif-medium";
    private static final String FAMILY_REGULAR = "sans-serif";

    // Card palette, taken from the app's deep-blue / cyan SignalScope theme.
    // The v1.25.1 card is deliberately translucent (65 % alpha) so a bright sky or a
    // weak-coverage scene shows through; labels are light enough for outdoor/report use.
    private static final int COLOR_CARD = 0xA60A1526;      // #0A1526 @ 65 %
    private static final int COLOR_BORDER = 0x8029E3FF;    // cyan thin border
    private static final int COLOR_DIVIDER = 0x4029E3FF;
    private static final int COLOR_ACCENT = 0xFF29E3FF;
    private static final int COLOR_TEXT = 0xFFFFFFFF;      // core values: pure white
    private static final int COLOR_LABEL = 0xFFB0C4DE;     // requested light label grey
    private static final int COLOR_OUTLINE_LABEL = 0xFFE9F2FC;
    private static final int COLOR_OUTLINE = 0xE6000000;   // black stroke for outline style
    // Stronger, more saturated quality palette (v1.25.1): green / yellow / orange / red
    // must be distinguishable in a thumbnail, not just a subtle tint.
    private static final int COLOR_GOOD = 0xFF18F58A;
    private static final int COLOR_FAIR = 0xFFFFD43B;
    private static final int COLOR_WARN = 0xFFFF9A1F;
    private static final int COLOR_BAD = 0xFFFF3B4E;

    private WatermarkUtils() {
    }

    /** Result of a successful save. {@link #thumbnail} is a fresh bitmap owned by the caller. */
    static final class SavedPhoto {
        Uri uri;
        String displayName;
        String absolutePath;
        int width;
        int height;
        long bytes;
        Bitmap thumbnail;

        SavedPhoto() {
        }
    }

    // ====================================================================== Canvas draw

    /**
     * Draws the watermark card into {@code canvas} using {@code width × height} as the
     * coordinate frame (the preview view size or the final bitmap size).
     *
     * @param bottomInsetPx pixels reserved at the bottom of the preview for the controls;
     *                      the card is lifted above them. Pass 0 for the saved JPEG.
     */
    static void draw(Canvas canvas, int width, int height, WatermarkData data,
                     WatermarkPrefs prefs, int bottomInsetPx) {
        if (canvas == null || width <= 0 || height <= 0) {
            return;
        }
        WatermarkData d = data == null ? new WatermarkData() : data;
        WatermarkPrefs p = prefs == null ? new WatermarkPrefs() : prefs;

        float s = width / 1080f;
        // Reserve the requested bottom inset for the preview's control deck. If an absurd
        // inset would leave less than a minimal card above the bottom margin, clamp it so
        // the card can never be pushed off screen (the Activity's real inset is far less).
        int inset = Math.max(0, bottomInsetPx);
        float maxInset = height - 120f * s - 140f * s;   // 2 margins + a minimal brand card
        if (maxInset < 0f) {
            maxInset = 0f;
        }
        if (inset > maxInset) {
            inset = (int) maxInset;
        }

        Plan plan = null;
        float left = 0f;
        float bottom = 0f;
        for (int attempt = 0; attempt < 16; attempt++) {
            float sideMargin = 48f * s;
            float bottomMargin = 54f * s;
            float topLimit = 32f * s;
            float anchorBottom = height - inset - bottomMargin;
            float avail = anchorBottom - topLimit;
            plan = buildPlan(d, p, s);
            left = sideMargin;
            bottom = anchorBottom;
            if (plan.height <= avail) {
                break;
            }
            float factor = avail > 0f ? (avail / plan.height) * 0.98f : 0.5f;
            if (factor > 0.97f) {
                factor = 0.97f;
            }
            if (factor < 0.5f) {
                factor = 0.5f;
            }
            s *= factor;
            if (s < 0.01f) {
                break;
            }
        }

        float top = bottom - plan.height;
        if (top < 0f) {
            top = 0f;
        }
        if (top + plan.height > height) {
            // Only reachable for absurdly short frames after the scale floor; clamp to the
            // frame so nothing is painted outside it.
            top = Math.max(0f, height - plan.height);
        }

        float radius = 20f * plan.s;
        RectF card = new RectF(left, top, left + plan.cardWidth, top + plan.height);

        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        boolean outline = p.outlineStyle;
        if (!outline) {
            paint.setColor(COLOR_CARD);
            canvas.drawRoundRect(card, radius, radius, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(1f, 1.25f * plan.s));
            paint.setColor(COLOR_BORDER);
            canvas.drawRoundRect(card, radius, radius, paint);
            paint.setStyle(Paint.Style.FILL);

            // Cyan rail along the left edge of the text block; it shrinks with the card.
            float railLeft = left + plan.barX;
            float railTop = top + plan.padTop + 3f * plan.s;
            float railBottom = top + plan.height - plan.padBottom - 3f * plan.s;
            if (railBottom > railTop) {
                paint.setColor(COLOR_ACCENT);
                float rr = plan.barW / 2f;
                canvas.drawRoundRect(new RectF(railLeft, railTop, railLeft + plan.barW, railBottom),
                        rr, rr, paint);
            }
        }

        float textLeft = left + plan.textLeft;
        float right = left + plan.cardWidth - plan.padRight;
        if (outline) {
            drawOutlinedText(canvas, BRAND_TITLE, textLeft, top + plan.brandBaseline,
                    plan.brandPaint);
            drawOutlinedText(canvas, BRAND_TAG, right, top + plan.brandBaseline,
                    plan.smallPaint);
        } else {
            canvas.drawText(BRAND_TITLE, textLeft, top + plan.brandBaseline, plan.brandPaint);
            canvas.drawText(BRAND_TAG, right, top + plan.brandBaseline, plan.smallPaint);
        }

        if (plan.body != null) {
            if (!outline) {
                float dividerY = top + plan.dividerY;
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(Math.max(1f, plan.s));
                paint.setColor(COLOR_DIVIDER);
                canvas.drawLine(textLeft, dividerY, right, dividerY, paint);
                paint.setStrokeWidth(Math.max(1f, 2f * plan.s));
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setColor(COLOR_ACCENT);
                canvas.drawLine(textLeft, dividerY, textLeft + 26f * plan.s, dividerY, paint);
                paint.setStrokeCap(Paint.Cap.BUTT);
                paint.setStyle(Paint.Style.FILL);
            }

            canvas.save();
            canvas.translate(textLeft, top + plan.bodyTop);
            // "无底色 · 白字描边": draw a black outline layout first, then the coloured
            // fill layout. Line breaks are identical because both use the same spans/sizes.
            if (outline && plan.bodyStroke != null) {
                plan.bodyStroke.draw(canvas);
            }
            plan.body.draw(canvas);
            canvas.restore();
        }
    }

    /** Draws text twice (black stroke, then fill) for the no-background outline style. */
    private static void drawOutlinedText(Canvas canvas, String text, float x, float baseline,
                                         TextPaint fillPaint) {
        if (text == null || text.length() == 0 || fillPaint == null) {
            return;
        }
        TextPaint stroke = new TextPaint(fillPaint);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(Math.max(1.2f, fillPaint.getTextSize() * 0.14f));
        stroke.setStrokeJoin(Paint.Join.ROUND);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setColor(COLOR_OUTLINE);
        stroke.setShadowLayer(0f, 0f, 0f, 0);
        canvas.drawText(text, x, baseline, stroke);
        canvas.drawText(text, x, baseline, fillPaint);
    }

    /** Everything needed to paint one card at one scale; built before the card background. */
    private static final class Plan {
        float s;
        float cardWidth;
        float padTop;
        float padBottom;
        float barX;
        float barW;
        float textLeft;
        float padRight;
        TextPaint brandPaint;
        TextPaint smallPaint;
        float headerHeight;
        float brandBaseline;
        float dividerY;
        float bodyTop;
        StaticLayout body;
        StaticLayout bodyStroke;
        float height;
    }

    private static Plan buildPlan(WatermarkData d, WatermarkPrefs p, float s) {
        Plan plan = new Plan();
        plan.s = s;
        // v1.25.1: a much narrower card (74 % of the width, down from 89 %) so the
        // bottom of a photo is no longer covered by a full-width block.
        plan.cardWidth = 800f * s;
        plan.padTop = 23f * s;
        plan.padBottom = 23f * s;
        plan.barX = 22f * s;
        plan.barW = 5f * s;
        plan.textLeft = 46f * s;
        plan.padRight = 26f * s;
        float contentWidth = Math.max(1f, plan.cardWidth - plan.textLeft - plan.padRight);

        plan.brandPaint = textPaint(28f * s, COLOR_TEXT, FAMILY_MEDIUM, Typeface.BOLD);
        plan.brandPaint.setLetterSpacing(0.02f);
        plan.smallPaint = textPaint(14f * s, COLOR_ACCENT, FAMILY_MEDIUM, Typeface.NORMAL);
        plan.smallPaint.setLetterSpacing(0.10f);
        plan.smallPaint.setTextAlign(Paint.Align.RIGHT);

        Paint.FontMetrics fm = plan.brandPaint.getFontMetrics();
        plan.headerHeight = fm.descent - fm.ascent;
        plan.brandBaseline = plan.padTop - fm.ascent;

        SpannableStringBuilder body = buildBody(d, p, s, false);
        if (body.length() > 0) {
            TextPaint bodyPaint = textPaint(23.5f * s, COLOR_TEXT, FAMILY_REGULAR, Typeface.NORMAL);
            StaticLayout layout = buildLayout(body, bodyPaint, contentWidth, s);
            plan.body = layout;
            plan.dividerY = plan.padTop + plan.headerHeight + 11f * s;
            if (p.outlineStyle) {
                // No card rectangle/divider: the outlined text itself is the watermark.
                plan.bodyTop = plan.padTop + plan.headerHeight + 9f * s;
                SpannableStringBuilder strokeBody = buildBody(d, p, s, true);
                TextPaint strokePaint = textPaint(23.5f * s, COLOR_OUTLINE, FAMILY_REGULAR,
                        Typeface.NORMAL);
                strokePaint.setStyle(Paint.Style.STROKE);
                strokePaint.setStrokeWidth(Math.max(1f, 2.5f * s));
                strokePaint.setStrokeJoin(Paint.Join.ROUND);
                strokePaint.setStrokeCap(Paint.Cap.ROUND);
                plan.bodyStroke = buildLayout(strokeBody, strokePaint, contentWidth, s);
            } else {
                plan.bodyTop = plan.dividerY + 11f * s;
            }
            plan.height = plan.bodyTop + layout.getHeight() + plan.padBottom;
        } else {
            // Every content switch is off: the brand card is still drawn.
            plan.body = null;
            plan.dividerY = plan.padTop + plan.headerHeight + 11f * s;
            plan.bodyTop = plan.dividerY + 11f * s;
            plan.height = plan.padTop + plan.headerHeight + plan.padBottom;
        }
        return plan;
    }

    private static StaticLayout buildLayout(CharSequence text, TextPaint paint, float width,
                                            float s) {
        return StaticLayout.Builder
                .obtain(text, 0, text.length(), paint, Math.max(1, (int) Math.floor(width)))
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setIncludePad(false)
                .setLineSpacing(6.5f * s, 1f)
                .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                .build();
    }

    private static TextPaint textPaint(float size, int color, String family, int style) {
        TextPaint p = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        p.setTextSize(Math.max(0.1f, size));
        p.setColor(color);
        p.setTypeface(Typeface.create(family, style));
        return p;
    }

    /**
     * Builds the compact v1.25.1 rows, honouring every content switch:
     * <ol>
     *   <li>时间 + 制式 (one row instead of two);</li>
     *   <li>位置 + 海拔 (only when a real altitude exists) + 方位;</li>
     *   <li>频点 / Band + PCI;</li>
     *   <li>RSRP / RSRQ / SINR — RSRP and SINR are larger and saturated;</li>
     *   <li>工参 + 距基站.</li>
     * </ol>
     * In outline mode every run is black (used for the stroke pass); the fill pass uses
     * the normal palette. Text structure and line breaks are identical in both passes.
     */
    private static SpannableStringBuilder buildBody(WatermarkData d, WatermarkPrefs p, float s,
                                                    boolean stroke) {
        SpannableStringBuilder sb = new SpannableStringBuilder();
        int labelColor = stroke ? COLOR_OUTLINE
                : (p.outlineStyle ? COLOR_OUTLINE_LABEL : COLOR_LABEL);
        int valueColor = stroke ? COLOR_OUTLINE : COLOR_TEXT;
        int sepColor = stroke ? COLOR_OUTLINE : COLOR_ACCENT;
        final float labelSize = 20.5f;
        final float valueSize = 24.5f;

        // 1) Time + RAT on one row: both describe "when / on what network".
        boolean rowStarted = false;
        if (p.showTime) {
            newRow(sb);
            String time = d.takenAtMs > 0L ? WatermarkPolicy.formatTime(d.takenAtMs) : DASH;
            appendField(sb, s, "时间", time, valueColor, labelColor, valueSize, true);
            rowStarted = true;
        }
        if (p.showNetwork) {
            if (rowStarted) {
                appendSeparator(sb, s, sepColor);
            } else {
                newRow(sb);
            }
            appendField(sb, s, "制式", WatermarkPolicy.techLabel(d.tech, d.networkMode),
                    valueColor, labelColor, valueSize, true);
        }

        // 2) Position + altitude + heading. Altitude with no real value is omitted
        //    entirely (so "海拔 —" no longer wastes a row or implies a measurement).
        rowStarted = false;
        if (p.showLocation) {
            newRow(sb);
            String coord = d.hasLocation
                    ? WatermarkPolicy.formatCoord(d.latitude, d.longitude) : DASH;
            appendField(sb, s, "位置", coord, valueColor, labelColor, valueSize, true);
            rowStarted = true;
        }
        boolean hasAltitude = p.showAltitude && d.hasAltitude
                && !Double.isNaN(d.altitudeMeters) && !Double.isInfinite(d.altitudeMeters);
        if (hasAltitude) {
            if (rowStarted) {
                appendSeparator(sb, s, sepColor);
            } else {
                newRow(sb);
            }
            appendField(sb, s, "海拔", Math.round(d.altitudeMeters) + " m",
                    valueColor, labelColor, valueSize, true);
            rowStarted = true;
        }
        if (p.showHeading) {
            if (rowStarted) {
                appendSeparator(sb, s, sepColor);
            } else {
                newRow(sb);
            }
            String bearing = d.hasHeading
                    ? WatermarkPolicy.bearingText(d.headingDegrees) : DASH;
            appendField(sb, s, "方位", bearing, valueColor, labelColor, valueSize, true);
        }

        // 3) Serving-cell identity: 频点 / Band + PCI together.
        if (p.showBand || p.showPci) {
            newRow(sb);
            boolean first = true;
            if (p.showBand) {
                String arfcn = d.arfcn == WatermarkPolicy.NA ? DASH : String.valueOf(d.arfcn);
                String band = d.band == null ? "" : d.band.trim();
                appendField(sb, s, "频点", arfcn, valueColor, labelColor, valueSize, true);
                appendSeparator(sb, s, sepColor);
                appendField(sb, s, "Band", band.length() == 0 ? DASH : band,
                        valueColor, labelColor, valueSize, true);
                first = false;
            }
            if (p.showPci) {
                if (!first) {
                    appendSeparator(sb, s, sepColor);
                }
                String pci = (d.pci >= 0 && d.pci != Integer.MAX_VALUE)
                        ? String.valueOf(d.pci) : DASH;
                appendField(sb, s, "PCI", pci, valueColor, labelColor, valueSize, true);
            }
        }

        // 4) Core radio measurements. RSRP and SINR get a larger bold value (31s) and
        //    saturated green/yellow/orange/red so the point's quality reads at a glance.
        if (p.showRsrp || p.showRsrq || p.showSinr) {
            newRow(sb);
            boolean first = true;
            if (p.showRsrp) {
                // NR (incl. a bare "5G" tech) uses SS-RSRP / SS-RSRQ / SS-SINR; legacy
                // RATs use the labels the home page already uses (RSSI / RXQUAL / ECIO).
                appendField(sb, s, signalLabel(d.tech, 0), WatermarkPolicy.rsrpText(d),
                        qualityColor(WatermarkPolicy.rsrpQuality(d), stroke),
                        labelColor, 31f, true);
                first = false;
            }
            if (p.showRsrq) {
                if (!first) {
                    appendSeparator(sb, s, sepColor);
                }
                appendField(sb, s, signalLabel(d.tech, 1), WatermarkPolicy.rsrqText(d),
                        qualityColor(WatermarkPolicy.rsrqQuality(d), stroke),
                        labelColor, 25f, true);
                first = false;
            }
            if (p.showSinr) {
                if (!first) {
                    appendSeparator(sb, s, sepColor);
                }
                appendField(sb, s, signalLabel(d.tech, 2), WatermarkPolicy.sinrText(d),
                        qualityColor(WatermarkPolicy.sinrQuality(d), stroke),
                        labelColor, 31f, true);
            }
        }

        // 5) Engineering parameters + distance.
        if (p.showSiteName || p.showDistance) {
            newRow(sb);
            if (!d.siteMatched) {
                appendField(sb, s, "工参", "未匹配", valueColor, labelColor,
                        valueSize, true);
            } else {
                boolean wrote = false;
                if (p.showSiteName) {
                    String name = d.siteName == null ? "" : d.siteName.trim();
                    name = cap(name, MAX_SITE_NAME_CHARS);
                    appendField(sb, s, "工参", name.length() == 0 ? DASH : name,
                            valueColor, labelColor, valueSize, true);
                    wrote = true;
                }
                if (p.showDistance) {
                    if (wrote) {
                        appendSeparator(sb, s, sepColor);
                    }
                    String dist = DASH;
                    if (d.hasDistance && !Double.isNaN(d.distanceMeters)
                            && !Double.isInfinite(d.distanceMeters)) {
                        dist = Site.distanceText(d.distanceMeters);   // "320 m" / "1.25 km"
                    }
                    appendField(sb, s, "距基站", dist, valueColor, labelColor,
                            valueSize, true);
                }
            }
        }
        return sb;
    }

    private static void newRow(SpannableStringBuilder sb) {
        if (sb.length() > 0) {
            sb.append('\n');
        }
    }

    /**
     * Appends "label  value": a light-grey label plus a pure-white, bold value. RSRP/SINR
     * pass a larger value size so the coloured numbers dominate the row.
     */
    private static void appendField(SpannableStringBuilder sb, float s, String label,
                                    String value, int valueColor, int labelColor,
                                    float valueSizeSp, boolean bold) {
        String safeLabel = label == null ? "" : label;
        String safeValue = value == null || value.length() == 0 ? DASH : value;
        int labelStart = sb.length();
        sb.append(safeLabel);
        int labelEnd = sb.length();
        if (labelEnd > labelStart) {
            sb.setSpan(new ForegroundColorSpan(labelColor), labelStart, labelEnd,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new AbsoluteSizeSpan(Math.max(1, Math.round(20.5f * s)), false),
                    labelStart, labelEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new TypefaceSpan(FAMILY_REGULAR), labelStart, labelEnd,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        sb.append("  ");
        int valueStart = sb.length();
        sb.append(safeValue);
        int valueEnd = sb.length();
        sb.setSpan(new ForegroundColorSpan(valueColor), valueStart, valueEnd,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new AbsoluteSizeSpan(Math.max(1, Math.round(valueSizeSp * s)), false),
                valueStart, valueEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new TypefaceSpan(FAMILY_REGULAR), valueStart, valueEnd,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (bold) {
            sb.setSpan(new StyleSpan(Typeface.BOLD), valueStart, valueEnd,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
    }

    private static void appendSeparator(SpannableStringBuilder sb, float s, int color) {
        int start = sb.length();
        sb.append("  \u00b7  ");
        int end = sb.length();
        sb.setSpan(new ForegroundColorSpan(color), start, end,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new AbsoluteSizeSpan(Math.max(1, Math.round(20.5f * s)), false),
                start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private static int qualityColor(int quality, boolean stroke) {
        if (stroke) {
            return COLOR_OUTLINE;
        }
        switch (quality) {
            case 1:
                return COLOR_GOOD;
            case 2:
                return COLOR_FAIR;
            case 3:
                return COLOR_WARN;
            case 4:
                return COLOR_BAD;
            default:
                return COLOR_TEXT;
        }
    }

    private static String cap(String s, int maxChars) {
        if (s == null) {
            return "";
        }
        int count = s.codePointCount(0, s.length());
        if (count <= maxChars) {
            return s;
        }
        return s.substring(0, s.offsetByCodePoints(0, maxChars)) + "\u2026";
    }

    /**
     * Metric name: SS-RSRP / SS-RSRQ / SS-SINR for NR (a "5G" tech tag counts as NR),
     * otherwise the existing CellReader names (RSRP / RSSI, RSRQ / RXQUAL, SINR / ECIO).
     */
    private static String signalLabel(String tech, int metric) {
        String t = tech == null ? "" : tech.trim().toUpperCase(Locale.US);
        if (t.contains("NR") || t.contains("5G")) {
            if (metric == 0) {
                return "SS-RSRP";
            }
            return metric == 1 ? "SS-RSRQ" : "SS-SINR";
        }
        if (metric == 0) {
            return CellReader.labelRsrp(tech);
        }
        return metric == 1 ? CellReader.labelRsrq(tech) : CellReader.labelSinr(tech);
    }

    // ====================================================================== save pipeline

    /**
     * Decodes the captured JPEG, applies its EXIF orientation, paints the watermark at the
     * photo's full pixel size, stores it in {@code DCIM/信号哨兵} and returns a thumbnail.
     * Must be called on a worker thread.
     *
     * <p>The raw camera file is always deleted (success or failure); the caller may call
     * {@link #deleteQuietly(File)} again safely. The returned thumbnail is a new bitmap;
     * all intermediate bitmaps are recycled here. {@code data.takenAtMs} is set to the
     * effective timestamp used for the watermark and the file name.
     */
    static SavedPhoto processAndSave(Context ctx, File rawJpeg, WatermarkData data,
                                     WatermarkPrefs prefs, long takenAtMs) throws Exception {
        if (ctx == null) {
            throw new IllegalArgumentException("缺少 Context，无法保存照片");
        }
        Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        Bitmap decoded = null;
        Bitmap work = null;
        Bitmap thumb = null;
        boolean ok = false;
        try {
            if (rawJpeg == null || !rawJpeg.isFile()) {
                throw new IOException("照片文件不存在，无法保存");
            }
            if (rawJpeg.length() <= 0L) {
                throw new IOException("照片文件为空或已损坏，无法保存");
            }
            long stamp = takenAtMs > 0L ? takenAtMs : System.currentTimeMillis();

            // 1) EXIF orientation: a missing/garbled tag falls back to "normal".
            int orientation = ExifInterface.ORIENTATION_NORMAL;
            try {
                ExifInterface exif = new ExifInterface(rawJpeg.getPath());
                orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL);
            } catch (Throwable ignored) {
                orientation = ExifInterface.ORIENTATION_NORMAL;
            }

            // 2) Bounds first, then a power-of-two inSampleSize capped at 16 MP. Captures
            //    up to 12.6 MP decode at full resolution (sample == 1).
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(rawJpeg.getPath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                throw new IOException("无法读取照片尺寸，文件可能已损坏");
            }
            int sample = 1;
            while (sample < (1 << 20)
                    && (long) (bounds.outWidth / sample) * (long) (bounds.outHeight / sample)
                    > MAX_DECODE_PIXELS) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            opts.inMutable = true;
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            try {
                decoded = BitmapFactory.decodeFile(rawJpeg.getPath(), opts);
            } catch (OutOfMemoryError oom) {
                throw new IOException("内存不足，无法解码照片");
            }
            if (decoded == null) {
                throw new IOException("无法解码照片，文件可能已损坏");
            }

            // 3) Rotate / mirror into the upright orientation (90/270 and 5/7 swap w/h).
            Bitmap upright = orient(decoded, orientation);
            if (upright != decoded) {
                recycleQuietly(decoded);
            }
            decoded = null;
            work = upright;
            if (!work.isMutable()) {
                Bitmap copy;
                try {
                    copy = work.copy(Bitmap.Config.ARGB_8888, true);
                } catch (OutOfMemoryError oom) {
                    throw new IOException("内存不足，无法创建可写图片");
                }
                if (copy == null || !copy.isMutable()) {
                    recycleQuietly(copy);
                    throw new IOException("无法创建可写图片");
                }
                recycleQuietly(work);
                work = copy;
            }

            // 4) Paint the card at full pixel size with the same draw() the preview uses.
            WatermarkData d = data != null ? data : new WatermarkData();
            d.takenAtMs = stamp;
            WatermarkData snapshot = d.copy();
            snapshot.takenAtMs = stamp;
            WatermarkPrefs p = prefs != null ? prefs : new WatermarkPrefs();
            try {
                Canvas canvas = new Canvas(work);
                draw(canvas, work.getWidth(), work.getHeight(), snapshot, p, 0);
            } catch (Throwable t) {
                throw new IOException("水印绘制失败：" + message(t), t);
            }

            // 5) Thumbnail for the gallery chip, generated here on the worker thread from
            //    the final watermarked pixels. It is a fresh bitmap, never recycled below.
            thumb = makeThumbnail(work);

            // 6) Unique name + gallery write.
            String base = WatermarkPolicy.buildFileName(stamp, snapshot.siteMatched,
                    snapshot.siteName, snapshot.pci, snapshot.rsrp);
            SavedPhoto out = saveToGallery(app, work, base, stamp);
            out.thumbnail = thumb;
            thumb = null;
            ok = true;
            return out;
        } finally {
            recycleQuietly(decoded);
            recycleQuietly(work);
            if (!ok) {
                recycleQuietly(thumb);
            }
            deleteQuietly(rawJpeg);
        }
    }

    /**
     * Applies EXIF orientations 1..8 with a Matrix. The 90°-family values swap the output
     * width/height; 5 (transpose) and 7 (transverse) are mirror+rotate combinations.
     * Orientation 1/0/unknown returns the source bitmap unchanged.
     */
    private static Bitmap orient(Bitmap src, int orientation) throws IOException {
        Matrix m = new Matrix();
        switch (orientation) {
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: // 2
                m.setScale(-1f, 1f);
                break;
            case ExifInterface.ORIENTATION_ROTATE_180: // 3
                m.setRotate(180f);
                break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL: // 4
                m.setRotate(180f);
                m.postScale(-1f, 1f);
                break;
            case ExifInterface.ORIENTATION_TRANSPOSE: // 5: mirror horizontal + rotate 270 CW
                m.setRotate(90f);
                m.postScale(-1f, 1f);
                break;
            case ExifInterface.ORIENTATION_ROTATE_90: // 6
                m.setRotate(90f);
                break;
            case ExifInterface.ORIENTATION_TRANSVERSE: // 7: mirror horizontal + rotate 90 CW
                m.setRotate(-90f);
                m.postScale(-1f, 1f);
                break;
            case ExifInterface.ORIENTATION_ROTATE_270: // 8
                m.setRotate(-90f);
                break;
            case ExifInterface.ORIENTATION_NORMAL: // 1
            case ExifInterface.ORIENTATION_UNDEFINED: // 0
            default:
                return src;
        }
        Bitmap out;
        try {
            out = Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);
        } catch (OutOfMemoryError oom) {
            throw new IOException("内存不足，无法旋转照片");
        }
        if (out == null) {
            throw new IOException("无法按 EXIF 方向校正照片");
        }
        return out;
    }

    /** New ARGB_8888 bitmap with a long edge of at most 192 px (aspect preserved, no upscale). */
    private static Bitmap makeThumbnail(Bitmap source) {
        if (source == null || source.getWidth() <= 0 || source.getHeight() <= 0) {
            return null;
        }
        try {
            int w = source.getWidth();
            int h = source.getHeight();
            int longEdge = Math.max(w, h);
            float scale = longEdge > THUMB_LONG_EDGE ? (THUMB_LONG_EDGE / (float) longEdge) : 1f;
            int tw = Math.max(1, Math.round(w * scale));
            int th = Math.max(1, Math.round(h * scale));
            Bitmap out = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            c.drawBitmap(source, new Rect(0, 0, w, h), new RectF(0f, 0f, tw, th), p);
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * True on API 24..28, where saving into the public DCIM directory needs the runtime
     * WRITE_EXTERNAL_STORAGE permission. Android 10+ uses scoped MediaStore inserts.
     */
    static boolean needsLegacyStoragePermission() {
        return Build.VERSION.SDK_INT <= 28;
    }

    /** Best-effort delete of a temporary capture file; never throws. */
    static void deleteQuietly(File file) {
        if (file == null) {
            return;
        }
        try {
            if (file.isFile() && file.exists()) {
                file.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------------- gallery write

    private static SavedPhoto saveToGallery(Context ctx, Bitmap bmp, String baseName, long takenAtMs)
            throws IOException {
        if (Build.VERSION.SDK_INT >= 29) {
            return saveScoped(ctx, bmp, baseName, takenAtMs);
        }
        return saveLegacy(ctx, bmp, baseName, takenAtMs);
    }

    /**
     * Android 10+: insert a pending MediaStore row in {@code DCIM/信号哨兵}, stream the JPEG
     * into it, then clear IS_PENDING so other apps can see it. No storage permission is
     * needed. A failed attempt deletes the pending row again.
     */
    private static SavedPhoto saveScoped(Context ctx, Bitmap bmp, String baseName, long takenAtMs)
            throws IOException {
        ContentResolver resolver = ctx.getContentResolver();
        String name = pickScopedName(resolver, baseName);
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
        values.put(MediaStore.Images.Media.MIME_TYPE, MIME_JPEG);
        values.put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_DIR);
        values.put(MediaStore.Images.Media.DATE_TAKEN, takenAtMs);
        long nowSec = System.currentTimeMillis() / 1000L;
        values.put(MediaStore.Images.Media.DATE_ADDED, nowSec);
        values.put(MediaStore.Images.Media.DATE_MODIFIED, nowSec);
        values.put(MediaStore.Images.Media.IS_PENDING, 1);
        values.put(MediaStore.Images.Media.WIDTH, bmp.getWidth());
        values.put(MediaStore.Images.Media.HEIGHT, bmp.getHeight());

        Uri uri;
        try {
            uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        } catch (Throwable t) {
            throw new IOException("无法在相册中创建照片条目：" + message(t), t);
        }
        if (uri == null) {
            throw new IOException("无法在相册中创建照片条目");
        }
        boolean done = false;
        try {
            long bytes = writeJpeg(resolver.openOutputStream(uri), bmp, "无法打开相册写入通道");
            if (bytes <= 0L) {
                throw new IOException("JPEG 压缩失败，未写入任何数据");
            }
            ContentValues publish = new ContentValues();
            publish.put(MediaStore.Images.Media.IS_PENDING, 0);
            int updated;
            try {
                updated = resolver.update(uri, publish, null, null);
            } catch (Throwable t) {
                throw new IOException("相册条目提交失败：" + message(t), t);
            }
            if (updated <= 0) {
                throw new IOException("相册条目提交失败");
            }
            String actualName = actualDisplayName(resolver, uri, name);
            SavedPhoto out = new SavedPhoto();
            out.uri = uri;
            out.displayName = actualName;
            out.absolutePath = absolutePathFor(actualName);
            out.width = bmp.getWidth();
            out.height = bmp.getHeight();
            out.bytes = bytes;
            done = true;
            return out;
        } finally {
            if (!done) {
                try {
                    resolver.delete(uri, null, null);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * API 24..28: write the JPEG into {@code DCIM/信号哨兵} and insert a MediaStore row with
     * DATA so the gallery indexes it. Needs WRITE_EXTERNAL_STORAGE (checked here as well
     * as in the Activity). The file is removed again if the MediaStore insert fails.
     */
    private static SavedPhoto saveLegacy(Context ctx, Bitmap bmp, String baseName, long takenAtMs)
            throws IOException {
        if (ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            throw new IOException("未授予存储权限，无法保存到相册");
        }
        if (!Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState())) {
            throw new IOException("外部存储不可用，无法保存照片");
        }
        File dcim = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM);
        if (dcim == null) {
            throw new IOException("无法访问系统照片目录");
        }
        File dir = new File(dcim, ALBUM_NAME);
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("无法创建相册目录：" + dir.getAbsolutePath());
        }
        ContentResolver resolver = ctx.getContentResolver();

        // Claim a free name atomically (createNewFile) so two saves cannot overwrite each
        // other; stale MediaStore rows for the same DATA path also count as a conflict.
        File target = null;
        for (int n = 1; n < 1000; n++) {
            String candidate = n == 1 ? baseName : withSuffix(baseName, n);
            File f = new File(dir, candidate);
            if (f.exists() || legacyRowExists(resolver, f.getAbsolutePath())) {
                continue;
            }
            boolean created;
            try {
                created = f.createNewFile();
            } catch (Throwable t) {
                throw new IOException("无法创建照片文件：" + message(t), t);
            }
            if (created) {
                target = f;
                break;
            }
        }
        if (target == null) {
            throw new IOException("同名照片过多，无法生成唯一文件名");
        }
        String name = target.getName();
        boolean fileWritten = false;
        boolean rowCreated = false;
        Uri uri = null;
        try {
            long bytes;
            FileOutputStream fos;
            try {
                fos = new FileOutputStream(target);
            } catch (Throwable t) {
                throw new IOException("无法写入照片文件：" + message(t), t);
            }
            bytes = writeJpeg(fos, bmp, "无法写入相册目录");
            if (bytes <= 0L) {
                throw new IOException("JPEG 压缩失败，未写入任何数据");
            }
            fileWritten = true;

            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
            values.put(MediaStore.Images.Media.MIME_TYPE, MIME_JPEG);
            values.put(MediaStore.Images.Media.DATA, target.getAbsolutePath());
            values.put(MediaStore.Images.Media.DATE_TAKEN, takenAtMs);
            long nowSec = System.currentTimeMillis() / 1000L;
            values.put(MediaStore.Images.Media.DATE_ADDED, nowSec);
            values.put(MediaStore.Images.Media.DATE_MODIFIED, nowSec);
            values.put(MediaStore.Images.Media.WIDTH, bmp.getWidth());
            values.put(MediaStore.Images.Media.HEIGHT, bmp.getHeight());
            try {
                uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            } catch (Throwable t) {
                throw new IOException("写入系统相册失败：" + message(t), t);
            }
            if (uri == null) {
                throw new IOException("写入系统相册失败，无法创建媒体条目");
            }
            rowCreated = true;
            // Nudge OEM galleries to pick the new file up. The scanner matches the row we
            // just inserted by DATA, so it updates instead of duplicating it.
            try {
                MediaScannerConnection.scanFile(ctx,
                        new String[]{target.getAbsolutePath()}, new String[]{MIME_JPEG}, null);
            } catch (Throwable ignored) {
            }

            SavedPhoto out = new SavedPhoto();
            out.uri = uri;
            out.displayName = name;
            out.absolutePath = target.getAbsolutePath();
            out.width = bmp.getWidth();
            out.height = bmp.getHeight();
            out.bytes = bytes;
            return out;
        } finally {
            if (!rowCreated) {
                if (uri != null) {
                    try {
                        resolver.delete(uri, null, null);
                    } catch (Throwable ignored) {
                    }
                }
                if (fileWritten || target.exists()) {
                    try {
                        target.delete();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    /** Streams the bitmap as JPEG at {@link #JPEG_QUALITY} and returns the byte count. */
    private static long writeJpeg(OutputStream out, Bitmap bmp, String unavailableMessage)
            throws IOException {
        if (out == null) {
            throw new IOException(unavailableMessage);
        }
        CountingOutputStream counter = new CountingOutputStream(out);
        try {
            if (!bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, counter)) {
                throw new IOException("JPEG 压缩失败");
            }
            counter.flush();
            return counter.count;
        } catch (IOException e) {
            throw e;
        } catch (Throwable t) {
            throw new IOException("JPEG 编码失败：" + message(t), t);
        } finally {
            try {
                counter.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static final class CountingOutputStream extends FilterOutputStream {
        long count;

        CountingOutputStream(OutputStream out) {
            super(out);
        }

        @Override
        public void write(int b) throws IOException {
            out.write(b);
            count++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
            count += len;
        }

        @Override
        public void flush() throws IOException {
            out.flush();
        }

        @Override
        public void close() throws IOException {
            out.close();
        }
    }

    // ---------------------------------------------------------------------- name helpers

    /** Picks {@code base}, {@code base_2}, {@code base_3}… not already present in the album. */
    private static String pickScopedName(ContentResolver resolver, String base) {
        for (int n = 1; n < 1000; n++) {
            String candidate = n == 1 ? base : withSuffix(base, n);
            if (!scopedNameExists(resolver, candidate)) {
                return candidate;
            }
        }
        // Pathological: 999 photos with the same second/name. Keep the name unique.
        return withSuffix(base, 1000 + (int) (System.currentTimeMillis() % 100000L));
    }

    /** Inserts {@code _N} before the extension: {@code a.jpg} → {@code a_2.jpg}. */
    private static String withSuffix(String base, int n) {
        int dot = base.lastIndexOf('.');
        if (dot <= 0) {
            return base + "_" + n;
        }
        return base.substring(0, dot) + "_" + n + base.substring(dot);
    }

    /**
     * True when the album (same RELATIVE_PATH) already has a row with this display name.
     * If the query fails we return false and let MediaStore rename on insert; the actual
     * DISPLAY_NAME is read back afterwards.
     */
    private static boolean scopedNameExists(ContentResolver resolver, String displayName) {
        Cursor c = null;
        try {
            c = resolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.Images.Media.DISPLAY_NAME,
                            MediaStore.Images.Media.RELATIVE_PATH},
                    MediaStore.Images.Media.DISPLAY_NAME + " = ?",
                    new String[]{displayName}, null);
            if (c != null) {
                while (c.moveToNext()) {
                    String rel = c.isNull(1) ? null : c.getString(1);
                    if (rel != null && normalizeDir(rel).equals(RELATIVE_DIR)) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(c);
        }
        return false;
    }

    /** Legacy duplicate check: a MediaStore row pointing at the same DATA path. */
    private static boolean legacyRowExists(ContentResolver resolver, String path) {
        Cursor c = null;
        try {
            c = resolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.Images.Media._ID},
                    MediaStore.Images.Media.DATA + " = ?", new String[]{path}, null);
            return c != null && c.moveToFirst();
        } catch (Throwable ignored) {
            return false;
        } finally {
            closeQuietly(c);
        }
    }

    /** Reads back the DISPLAY_NAME the provider actually assigned (auto-rename safety). */
    private static String actualDisplayName(ContentResolver resolver, Uri uri, String fallback) {
        Cursor c = null;
        try {
            c = resolver.query(uri, new String[]{MediaStore.Images.Media.DISPLAY_NAME}, null, null, null);
            if (c != null && c.moveToFirst()) {
                String n = c.isNull(0) ? null : c.getString(0);
                if (n != null && n.length() > 0) {
                    return n;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(c);
        }
        return fallback;
    }

    private static String normalizeDir(String dir) {
        String d = dir == null ? "" : dir.trim();
        while (d.endsWith("/")) {
            d = d.substring(0, d.length() - 1);
        }
        return d;
    }

    /**
     * Canonical public location DCIM/信号哨兵/&lt;name&gt;. On Android 10+ this is the
     * primary-storage path MediaStore places the row in (apps may not open it directly);
     * on API 24..28 it is exactly the file we wrote.
     */
    private static String absolutePathFor(String displayName) {
        File dcim = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM);
        File dir = dcim != null ? new File(dcim, ALBUM_NAME)
                : new File("/storage/emulated/0/" + RELATIVE_DIR);
        return new File(dir, displayName).getAbsolutePath();
    }

    private static void closeQuietly(Cursor c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void recycleQuietly(Bitmap b) {
        if (b == null || b.isRecycled()) {
            return;
        }
        try {
            b.recycle();
        } catch (Throwable ignored) {
        }
    }

    private static String message(Throwable t) {
        if (t == null) {
            return "未知错误";
        }
        String m = t.getMessage();
        return m == null || m.length() == 0 ? t.getClass().getSimpleName() : m;
    }
}
