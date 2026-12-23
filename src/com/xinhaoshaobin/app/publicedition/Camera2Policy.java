package com.xinhaoshaobin.app.publicedition;

import java.util.List;

/**
 * Pure-Java policy for the native Camera2 viewfinder: stream size selection,
 * preview/JPEG orientation, tap-to-focus geometry, center-crop zoom and zoom
 * clamping.  No android.* imports, so every rule here is host-testable.
 *
 * <p>Coordinate conventions used by {@link #focusSensorPoint}:
 * <ul>
 *   <li>the preview buffer is {@code previewW x previewH} in sensor orientation
 *       (normally landscape, e.g. 1920x1440);</li>
 *   <li>the camera service applies the sensor-orientation buffer transform, so a
 *       buffer rotated clockwise by {@code rotationDeg} (normally 90) appears
 *       upright on the portrait-locked Activity's display;</li>
 *   <li>TextureView stretches that upright content across the whole view and
 *       {@link Camera2Engine} then applies a uniform center-crop scale, so the
 *       visible viewport is the centered crop of the rotated buffer;</li>
 *   <li>result coordinates are in the un-rotated sensor active-array frame,
 *       relative to the active array origin, clamped to
 *       {@code [0, activeW-1] x [0, activeH-1]}.</li>
 * </ul>
 */
final class Camera2Policy {
    /** Largest JPEG the app will ask for (4:3 12.6 MP, e.g. 4096x3072 is allowed). */
    static final double MAX_JPEG_PIXELS = 12_600_000.0;
    /** Long edge cap for the preview stream; keeps three streams within old camera bandwidth. */
    static final int MAX_PREVIEW_LONG_EDGE = 1920;
    /** Upper bound for digital zoom implemented through SCALER_CROP_REGION. */
    static final float MAX_ZOOM_CAP = 8f;

    private static final double ASPECT_43 = 4.0 / 3.0;
    private static final double ASPECT_169 = 16.0 / 9.0;
    private static final double ASPECT_TOLERANCE = 0.06;

    private Camera2Policy() { }

    // ------------------------------------------------------------------ sizes

    /**
     * Picks the preview size: 4:3 with long edge &lt;= 1920 (largest area), else
     * 16:9 with long edge &lt;= 1920 (largest area), else any size with long edge
     * &lt;= 1920 (largest area), else the smallest available size.  Input pairs
     * are returned unchanged (orientation preserved); invalid entries are ignored.
     */
    static int[] choosePreviewSize(List<int[]> sizes) {
        if (sizes == null || sizes.isEmpty()) return null;
        int[] best43 = null;
        long best43Area = -1L;
        int[] best169 = null;
        long best169Area = -1L;
        int[] bestAny = null;
        long bestAnyArea = -1L;
        int[] smallest = null;
        long smallestArea = Long.MAX_VALUE;
        for (int[] s : sizes) {
            if (!validSize(s)) continue;
            int w = s[0], h = s[1];
            long area = (long) w * (long) h;
            boolean fits = Math.max(w, h) <= MAX_PREVIEW_LONG_EDGE;
            if (area < smallestArea) {
                smallestArea = area;
                smallest = s;
            }
            if (!fits) continue;
            double ratio = aspect(w, h);
            if (Math.abs(ratio - ASPECT_43) <= ASPECT_TOLERANCE) {
                if (area > best43Area) {
                    best43Area = area;
                    best43 = s;
                }
            } else if (Math.abs(ratio - ASPECT_169) <= ASPECT_TOLERANCE) {
                if (area > best169Area) {
                    best169Area = area;
                    best169 = s;
                }
            }
            if (area > bestAnyArea) {
                bestAnyArea = area;
                bestAny = s;
            }
        }
        int[] chosen = best43 != null ? best43
                : best169 != null ? best169
                : bestAny != null ? bestAny
                : smallest;
        return chosen == null ? null : new int[]{chosen[0], chosen[1]};
    }

    /**
     * Picks the JPEG size: 4:3 with w*h &lt;= {@link #MAX_JPEG_PIXELS} (largest
     * area), else any ratio under the cap (largest area), else the smallest
     * available size when every candidate exceeds the cap.
     */
    static int[] chooseJpegSize(List<int[]> sizes) {
        if (sizes == null || sizes.isEmpty()) return null;
        int[] best43 = null;
        long best43Area = -1L;
        int[] bestAny = null;
        long bestAnyArea = -1L;
        int[] smallest = null;
        long smallestArea = Long.MAX_VALUE;
        for (int[] s : sizes) {
            if (!validSize(s)) continue;
            int w = s[0], h = s[1];
            long area = (long) w * (long) h;
            if (area < smallestArea) {
                smallestArea = area;
                smallest = s;
            }
            if ((double) area > MAX_JPEG_PIXELS) continue;
            double ratio = aspect(w, h);
            if (Math.abs(ratio - ASPECT_43) <= ASPECT_TOLERANCE) {
                if (area > best43Area) {
                    best43Area = area;
                    best43 = s;
                }
            }
            if (area > bestAnyArea) {
                bestAnyArea = area;
                bestAny = s;
            }
        }
        int[] chosen = best43 != null ? best43
                : bestAny != null ? bestAny
                : smallest;
        return chosen == null ? null : new int[]{chosen[0], chosen[1]};
    }

    // ------------------------------------------------------------- orientation

    /**
     * Clockwise angle by which the preview buffer must be rotated to appear
     * upright on the portrait-locked Activity, normalized to 0/90/180/270.
     * For a normal back camera ({@code SENSOR_ORIENTATION == 90}) this is 90.
     */
    static int previewRotationDegrees(int sensorOrientation) {
        return normalizeQuarterTurn(sensorOrientation);
    }

    /** JPEG EXIF orientation for a portrait-locked Activity: the sensor orientation. */
    static int jpegOrientationDegrees(int sensorOrientation) {
        return normalizeQuarterTurn(sensorOrientation);
    }

    private static int normalizeQuarterTurn(int degrees) {
        int n = ((degrees % 360) + 360) % 360;
        int quarter = ((n + 45) / 90) % 4;
        return quarter * 90;
    }

    // --------------------------------------------------------------- tap focus

    /**
     * Maps a tap in {@code previewView} pixels to sensor active-array pixels for
     * the zoomed-in (1x) view: the preview buffer is assumed to cover the whole
     * active array.  See the class comment for the coordinate model.
     *
     * @return {@code {x, y}} clamped to the active array, or {@code null} when a
     *         dimension is non-positive
     */
    static int[] focusSensorPoint(float viewX, float viewY, int viewW, int viewH,
                                  int previewW, int previewH, int activeW, int activeH,
                                  int rotationDeg) {
        return focusSensorPoint(viewX, viewY, viewW, viewH, previewW, previewH,
                activeW, activeH, rotationDeg, null);
    }

    /**
     * Zoom-aware variant of {@link #focusSensorPoint}.  {@code cropRootRect} is
     * the current SCALER_CROP_REGION in active-array coordinates relative to the
     * active array origin ({@code {left, top, right, bottom}}); {@code null}
     * means the whole active array.  The rotated preview buffer depicts the crop
     * region, so the normalized buffer point is mapped into that rectangle.
     */
    static int[] focusSensorPoint(float viewX, float viewY, int viewW, int viewH,
                                  int previewW, int previewH, int activeW, int activeH,
                                  int rotationDeg, int[] cropRootRect) {
        if (viewW <= 0 || viewH <= 0 || previewW <= 0 || previewH <= 0
                || activeW <= 0 || activeH <= 0) {
            return null;
        }
        int rot = normalizeQuarterTurn(rotationDeg);
        boolean swapped = rot == 90 || rot == 270;
        // Size of the upright preview content (after the sensor buffer transform).
        double contentW = swapped ? previewH : previewW;
        double contentH = swapped ? previewW : previewH;

        // Uniform center-crop ("cover") scale used by configureTransform.
        double scale = Math.max((double) viewW / contentW, (double) viewH / contentH);
        double shownW = contentW * scale;
        double shownH = contentH * scale;
        double offX = (viewW - shownW) / 2.0;
        double offY = (viewH - shownH) / 2.0;

        // View pixel -> upright content pixel (clamped to the content edges).
        double u = clamp((viewX - offX) / scale, 0.0, contentW);
        double v = clamp((viewY - offY) / scale, 0.0, contentH);

        // Undo the clockwise rotation: upright (u,v) -> original buffer (bx,by).
        double bx;
        double by;
        switch (rot) {
            case 90:
                // u = previewH - by, v = bx
                bx = v;
                by = previewH - u;
                break;
            case 180:
                bx = previewW - u;
                by = previewH - v;
                break;
            case 270:
                // u = by, v = previewW - bx
                bx = previewW - v;
                by = u;
                break;
            default:
                bx = u;
                by = v;
                break;
        }
        double fx = clamp(bx / previewW, 0.0, 1.0);
        double fy = clamp(by / previewH, 0.0, 1.0);

        // Buffer space -> active-array space (through the current zoom crop).
        int left = 0, top = 0, right = activeW, bottom = activeH;
        if (cropRootRect != null && cropRootRect.length == 4
                && cropRootRect[2] > cropRootRect[0]
                && cropRootRect[3] > cropRootRect[1]) {
            left = Math.max(0, Math.min(activeW - 1, cropRootRect[0]));
            top = Math.max(0, Math.min(activeH - 1, cropRootRect[1]));
            right = Math.max(left + 1, Math.min(activeW, cropRootRect[2]));
            bottom = Math.max(top + 1, Math.min(activeH, cropRootRect[3]));
        }
        int x = (int) Math.round(left + fx * (right - left));
        int y = (int) Math.round(top + fy * (bottom - top));
        x = Math.max(0, Math.min(activeW - 1, x));
        y = Math.max(0, Math.min(activeH - 1, y));
        return new int[]{x, y};
    }

    /** Clamps a metering point to the active array, returning integer pixels. */
    static int[] clampMeteringPoint(float x, float y, int activeW, int activeH) {
        if (activeW <= 0 || activeH <= 0) return new int[]{0, 0};
        int px = (int) Math.round(x);
        int py = (int) Math.round(y);
        px = Math.max(0, Math.min(activeW - 1, px));
        py = Math.max(0, Math.min(activeH - 1, py));
        return new int[]{px, py};
    }

    // -------------------------------------------------------------------- zoom

    /**
     * Center-crop rectangle ({@code {left, top, right, bottom}} in active-array
     * coordinates) implementing digital zoom through SCALER_CROP_REGION.
     * 1x is the whole active array; 2x is a centered half-size rectangle.
     */
    static int[] zoomCropRect(float zoom, int activeW, int activeH) {
        if (activeW <= 0 || activeH <= 0) return new int[]{0, 0, 0, 0};
        float z = clampZoom(zoom, MAX_ZOOM_CAP);
        int w = (int) Math.round(activeW / (double) z);
        int h = (int) Math.round(activeH / (double) z);
        w = Math.max(1, Math.min(activeW, w));
        h = Math.max(1, Math.min(activeH, h));
        int left = (activeW - w) / 2;
        int top = (activeH - h) / 2;
        return new int[]{left, top, left + w, top + h};
    }

    /**
     * Clamps a requested zoom into {@code [1, min(maxZoom, MAX_ZOOM_CAP)]}.
     * A non-positive/NaN maxZoom is treated as 1 (zoom effectively disabled).
     */
    static float clampZoom(float zoom, float maxZoom) {
        float upper = maxZoom;
        if (Float.isNaN(upper) || upper <= 0f) upper = 1f;
        if (upper > MAX_ZOOM_CAP) upper = MAX_ZOOM_CAP;
        if (upper < 1f) upper = 1f;
        float z = zoom;
        if (Float.isNaN(z) || z < 1f) z = 1f;
        if (z > upper) z = upper;
        return z;
    }

    // ----------------------------------------------------------------- helpers

    private static boolean validSize(int[] s) {
        return s != null && s.length >= 2 && s[0] > 0 && s[1] > 0;
    }

    private static double aspect(int w, int h) {
        int longEdge = Math.max(w, h);
        int shortEdge = Math.min(w, h);
        return (double) longEdge / (double) shortEdge;
    }

    private static double clamp(double value, double min, double max) {
        if (value < min) return min;
        if (value > max) return max;
        return value;
    }
}
