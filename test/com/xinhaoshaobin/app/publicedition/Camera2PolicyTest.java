package com.xinhaoshaobin.app.publicedition;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Host-side checks for the pure Camera2 geometry / size policy. */
public final class Camera2PolicyTest {
    private static int checks;

    private static void check(String what, boolean ok) {
        checks++;
        if (!ok) throw new AssertionError(what);
    }

    private static void sameInt(String what, int got, int want) {
        checks++;
        if (got != want) throw new AssertionError(what + " got=" + got + " want=" + want);
    }

    private static void sameLong(String what, long got, long want) {
        checks++;
        if (got != want) throw new AssertionError(what + " got=" + got + " want=" + want);
    }

    private static void sameFloat(String what, float got, float want, float eps) {
        checks++;
        if (Float.isNaN(got) || Math.abs(got - want) > eps) {
            throw new AssertionError(what + " got=" + got + " want=" + want);
        }
    }

    private static void sameInts(String what, int[] got, int[] want) {
        checks++;
        if (!Arrays.equals(got, want)) {
            throw new AssertionError(what + " got=" + Arrays.toString(got) + " want=" + Arrays.toString(want));
        }
    }

    private static List<int[]> sizes(int... wh) {
        List<int[]> list = new ArrayList<int[]>();
        for (int i = 0; i + 1 < wh.length; i += 2) list.add(new int[]{wh[i], wh[i + 1]});
        return list;
    }

    private static void testPreviewSelection() {
        check("preview null", Camera2Policy.choosePreviewSize(null) == null);
        check("preview empty", Camera2Policy.choosePreviewSize(new ArrayList<int[]>()) == null);
        check("preview all invalid", Camera2Policy.choosePreviewSize(sizes(0, 0, -5, 100, 100, -5, 1, 0)) == null);

        // Typical back-camera list: prefer the largest 4:3 not larger than 1920.
        sameInts("preview typical", Camera2Policy.choosePreviewSize(sizes(
                1920, 1080, 1600, 1200, 1280, 720, 1280, 960, 640, 480, 1920, 1440)),
                new int[]{1920, 1440});
        sameInts("preview 4:3 largest under cap", Camera2Policy.choosePreviewSize(sizes(
                4032, 3024, 1920, 1440, 1600, 1200, 1280, 768)),
                new int[]{1920, 1440});
        // No 4:3 fits -> 16:9 with long edge <= 1920 wins even over a larger 3:2.
        sameInts("preview fallback 16:9", Camera2Policy.choosePreviewSize(sizes(
                4032, 3024, 1920, 1080, 1920, 1280, 1280, 720)),
                new int[]{1920, 1080});
        // No 4:3 or 16:9 fits -> largest area under 1920 regardless of ratio.
        sameInts("preview fallback any", Camera2Policy.choosePreviewSize(sizes(
                1920, 1280, 1600, 1066, 1280, 800)),
                new int[]{1920, 1280});
        // Everything is larger than 1920 -> smallest area (and no int overflow for huge sizes).
        sameInts("preview all too large", Camera2Policy.choosePreviewSize(sizes(
                50000, 50000, 2560, 1920, 3840, 2160, 2048, 1536)),
                new int[]{2048, 1536});

        // Aspect tolerance is 0.06 around 4:3 / 16:9 using the long/short ratio.
        sameInts("preview 4:3 within tolerance", Camera2Policy.choosePreviewSize(sizes(
                1920, 1430, 1600, 1200)), new int[]{1920, 1430});
        sameInts("preview just outside 4:3", Camera2Policy.choosePreviewSize(sizes(
                1920, 1370, 1600, 1200)), new int[]{1600, 1200});
        sameInts("preview 16:9 within tolerance", Camera2Policy.choosePreviewSize(sizes(
                1920, 1050, 1920, 1024)), new int[]{1920, 1050});
        sameInts("preview 16:9 outside tolerance", Camera2Policy.choosePreviewSize(sizes(
                1920, 1024, 1920, 960)), new int[]{1920, 1024});

        // Invalid entries are ignored, the valid ones still compete normally.
        sameInts("preview ignores invalid", Camera2Policy.choosePreviewSize(sizes(
                0, 0, -1, 100, 1600, 1200, 800, 600)), new int[]{1600, 1200});
        // Input orientation is preserved (a portrait pair stays portrait).
        sameInts("preview preserves orientation", Camera2Policy.choosePreviewSize(sizes(
                1080, 1920, 720, 1280)), new int[]{1080, 1920});
    }

    private static void testJpegSelection() {
        check("jpeg null", Camera2Policy.chooseJpegSize(null) == null);
        check("jpeg empty", Camera2Policy.chooseJpegSize(new ArrayList<int[]>()) == null);
        check("jpeg all invalid", Camera2Policy.chooseJpegSize(sizes(0, 0, -1, -1)) == null);
        sameFloat("jpeg cap constant", (float) Camera2Policy.MAX_JPEG_PIXELS, 12600000f, 0f);
        sameInt("preview edge constant", Camera2Policy.MAX_PREVIEW_LONG_EDGE, 1920);
        sameFloat("zoom cap constant", Camera2Policy.MAX_ZOOM_CAP, 8f, 0f);

        // 4:3 under 12.6 MP, largest area: 4096x3072 = 12,582,912; 4160x3120 exceeds the cap.
        sameInts("jpeg typical 4:3", Camera2Policy.chooseJpegSize(sizes(
                4000, 3000, 4080, 3072, 4096, 3072, 4160, 3120, 3840, 2160, 1920, 1080)),
                new int[]{4096, 3072});
        // The largest 4:3 wins over a larger non-4:3 that is still under the cap.
        sameInts("jpeg prefers 4:3", Camera2Policy.chooseJpegSize(sizes(
                5000, 2500, 4096, 3072, 3840, 2400, 3840, 2160)),
                new int[]{4096, 3072});
        // No 4:3 under the cap -> largest area under the cap of any ratio.
        sameInts("jpeg fallback any ratio", Camera2Policy.chooseJpegSize(sizes(
                4160, 3120, 3840, 2400, 3840, 2160)),
                new int[]{3840, 2400});
        // Every candidate exceeds the cap -> smallest area.
        sameInts("jpeg all over cap", Camera2Policy.chooseJpegSize(sizes(
                8000, 6000, 4160, 3120, 4608, 3456)),
                new int[]{4160, 3120});
        // Exactly 12.6 MP is allowed (12,600,000 pixels) even for a non-4:3 ratio.
        sameInts("jpeg exact cap", Camera2Policy.chooseJpegSize(sizes(
                4200, 3150, 4500, 2800, 3840, 2160)),
                new int[]{4500, 2800});
        // 4096x3072 is under the cap; 4200x3150 is a 4:3 over the cap and must be skipped.
        sameInts("jpeg over-cap 4:3 skipped", Camera2Policy.chooseJpegSize(sizes(
                4200, 3150, 4096, 3072, 4160, 3120)),
                new int[]{4096, 3072});
        // Tolerance applies here too.
        sameInts("jpeg 4:3 tolerance", Camera2Policy.chooseJpegSize(sizes(
                1920, 1430, 3840, 2160)), new int[]{1920, 1430});
        sameInts("jpeg outside 4:3 tolerance", Camera2Policy.chooseJpegSize(sizes(
                1920, 1370, 1920, 1080)), new int[]{1920, 1370});
        // Invalid entries are ignored.
        sameInts("jpeg ignores invalid", Camera2Policy.chooseJpegSize(sizes(
                0, 0, -5, 1000, 4000, 3000, 1600, 1200)), new int[]{4000, 3000});
    }

    private static void testRotation() {
        sameInt("rot 0", Camera2Policy.previewRotationDegrees(0), 0);
        sameInt("rot 90", Camera2Policy.previewRotationDegrees(90), 90);
        sameInt("rot 180", Camera2Policy.previewRotationDegrees(180), 180);
        sameInt("rot 270", Camera2Policy.previewRotationDegrees(270), 270);
        sameInt("rot -90", Camera2Policy.previewRotationDegrees(-90), 270);
        sameInt("rot -270", Camera2Policy.previewRotationDegrees(-270), 90);
        sameInt("rot 450", Camera2Policy.previewRotationDegrees(450), 90);
        sameInt("rot 360", Camera2Policy.previewRotationDegrees(360), 0);
        sameInt("rot 720", Camera2Policy.previewRotationDegrees(720), 0);
        sameInt("rot 89", Camera2Policy.previewRotationDegrees(89), 90);
        sameInt("rot 91", Camera2Policy.previewRotationDegrees(91), 90);
        sameInt("rot 269", Camera2Policy.previewRotationDegrees(269), 270);

        int[] inputs = {0, 90, 180, 270, -90, 360, 450, 720, -270, 270 + 360};
        for (int in : inputs) {
            sameInt("jpeg == preview for " + in,
                    Camera2Policy.jpegOrientationDegrees(in),
                    Camera2Policy.previewRotationDegrees(in));
        }
        sameInt("jpeg 90", Camera2Policy.jpegOrientationDegrees(90), 90);
        sameInt("jpeg 270", Camera2Policy.jpegOrientationDegrees(270), 270);
        sameInt("jpeg 0", Camera2Policy.jpegOrientationDegrees(0), 0);
        sameInt("jpeg 180", Camera2Policy.jpegOrientationDegrees(180), 180);
        sameInt("jpeg -90", Camera2Policy.jpegOrientationDegrees(-90), 270);
    }

    private static void testFocusMapping() {
        // ---- Rotation 90 on the real 1264x2780 portrait viewport, 4:3 1920x1440 buffer.
        // Upright content is 1440x1920; cover scale = 2780/1920, so the visible part is
        // u in [283.51, 1156.49], v in [0, 1920] of the rotated buffer.
        int[] c = Camera2Policy.focusSensorPoint(632f, 1390f, 1264, 2780, 1920, 1440,
                4000, 3000, 90);
        sameInts("focus90 center", c, new int[]{2000, 1500});
        // View corners -> reasonable sensor points: full sensor width is visible, the
        // middle 60.6% of the sensor height is visible after the portrait crop.
        sameInts("focus90 top-left", Camera2Policy.focusSensorPoint(0f, 0f, 1264, 2780,
                1920, 1440, 4000, 3000, 90), new int[]{0, 2409});
        sameInts("focus90 bottom-left", Camera2Policy.focusSensorPoint(0f, 2780f, 1264, 2780,
                1920, 1440, 4000, 3000, 90), new int[]{3999, 2409});
        sameInts("focus90 top-right", Camera2Policy.focusSensorPoint(1264f, 0f, 1264, 2780,
                1920, 1440, 4000, 3000, 90), new int[]{0, 591});
        sameInts("focus90 bottom-right", Camera2Policy.focusSensorPoint(1264f, 2780f, 1264, 2780,
                1920, 1440, 4000, 3000, 90), new int[]{3999, 591});
        int[] c90 = Camera2Policy.focusSensorPoint(632f, 1390f, 1264, 2780, 1920, 1440,
                4000, 3000, 90);
        check("focus90 center within active", c90[0] >= 0 && c90[0] < 4000
                && c90[1] >= 0 && c90[1] < 3000);
        for (float vx : new float[]{0f, 300f, 632f, 1000f, 1264f}) {
            for (float vy : new float[]{0f, 600f, 1390f, 2200f, 2780f}) {
                int[] p = Camera2Policy.focusSensorPoint(vx, vy, 1264, 2780, 1920, 1440,
                        4000, 3000, 90);
                check("focus90 bounded " + vx + "," + vy, p != null
                        && p[0] >= 0 && p[0] <= 3999 && p[1] >= 0 && p[1] <= 2999);
            }
        }
        // Moving the tap right in the view moves the sensor point down the buffer's
        // vertical axis (by = 1440 - u), i.e. lower active y; moving the tap down moves
        // along +x in the sensor frame.
        int[] right = Camera2Policy.focusSensorPoint(1000f, 1390f, 1264, 2780, 1920, 1440,
                4000, 3000, 90);
        int[] down = Camera2Policy.focusSensorPoint(632f, 2200f, 1264, 2780, 1920, 1440,
                4000, 3000, 90);
        sameInt("focus90 right keeps active x", right[0], 2000);
        check("focus90 right lowers active y", right[1] < 1500);
        check("focus90 down raises active x", down[0] > 2000);
        sameInt("focus90 down keeps y", down[1], 1500);

        // ---- Rotation 0: upright content is the landscape buffer (1920x1440).
        sameInts("focus0 center", Camera2Policy.focusSensorPoint(540f, 720f, 1080, 1440,
                1920, 1440, 4000, 3000, 0), new int[]{2000, 1500});
        sameInts("focus0 top-left", Camera2Policy.focusSensorPoint(0f, 0f, 1080, 1440,
                1920, 1440, 4000, 3000, 0), new int[]{875, 0});
        sameInts("focus0 top-right", Camera2Policy.focusSensorPoint(1080f, 0f, 1080, 1440,
                1920, 1440, 4000, 3000, 0), new int[]{3125, 0});
        sameInts("focus0 bottom-left", Camera2Policy.focusSensorPoint(0f, 1440f, 1080, 1440,
                1920, 1440, 4000, 3000, 0), new int[]{875, 2999});
        sameInts("focus0 bottom-right", Camera2Policy.focusSensorPoint(1080f, 1440f, 1080, 1440,
                1920, 1440, 4000, 3000, 0), new int[]{3125, 2999});
        // Same rotation 0 on the tall 1264x2780 viewport: horizontal center-crop only.
        sameInts("focus0 tall center", Camera2Policy.focusSensorPoint(632f, 1390f, 1264, 2780,
                1920, 1440, 4000, 3000, 0), new int[]{2000, 1500});
        sameInts("focus0 tall top-left", Camera2Policy.focusSensorPoint(0f, 0f, 1264, 2780,
                1920, 1440, 4000, 3000, 0), new int[]{1318, 0});
        sameInts("focus0 tall bottom-right", Camera2Policy.focusSensorPoint(1264f, 2780f, 1264, 2780,
                1920, 1440, 4000, 3000, 0), new int[]{2682, 2999});

        // ---- Rotation 270: the buffer is rotated the other way, so x is mirrored.
        sameInts("focus270 center", Camera2Policy.focusSensorPoint(632f, 1390f, 1264, 2780,
                1920, 1440, 4000, 3000, 270), new int[]{2000, 1500});
        sameInts("focus270 top-left", Camera2Policy.focusSensorPoint(0f, 0f, 1264, 2780,
                1920, 1440, 4000, 3000, 270), new int[]{3999, 591});
        sameInts("focus270 top-right", Camera2Policy.focusSensorPoint(1264f, 0f, 1264, 2780,
                1920, 1440, 4000, 3000, 270), new int[]{3999, 2409});
        sameInts("focus270 bottom-left", Camera2Policy.focusSensorPoint(0f, 2780f, 1264, 2780,
                1920, 1440, 4000, 3000, 270), new int[]{0, 591});
        sameInts("focus270 bottom-right", Camera2Policy.focusSensorPoint(1264f, 2780f, 1264, 2780,
                1920, 1440, 4000, 3000, 270), new int[]{0, 2409});
        // 90 and 270 are point reflections of each other for the same tap.
        int[] p90 = Camera2Policy.focusSensorPoint(200f, 900f, 1264, 2780, 1920, 1440,
                4000, 3000, 90);
        int[] p270 = Camera2Policy.focusSensorPoint(200f, 900f, 1264, 2780, 1920, 1440,
                4000, 3000, 270);
        check("90/270 point reflection x", Math.abs(p90[0] + p270[0] - 4000) <= 1);
        check("90/270 point reflection y", Math.abs(p90[1] + p270[1] - 3000) <= 1);

        // ---- Rotation 180: equivalent to a point reflection.
        sameInts("focus180 center", Camera2Policy.focusSensorPoint(540f, 720f, 1080, 1440,
                1920, 1440, 4000, 3000, 180), new int[]{2000, 1500});
        sameInts("focus180 top-left", Camera2Policy.focusSensorPoint(0f, 0f, 1080, 1440,
                1920, 1440, 4000, 3000, 180), new int[]{3125, 2999});
        sameInts("focus180 bottom-right", Camera2Policy.focusSensorPoint(1080f, 1440f, 1080, 1440,
                1920, 1440, 4000, 3000, 180), new int[]{875, 0});
        // Negative angles normalize like their positive equivalents.
        sameInts("focus -90 == 270", Camera2Policy.focusSensorPoint(0f, 0f, 1264, 2780,
                1920, 1440, 4000, 3000, -90), new int[]{3999, 591});

        // ---- Clamping outside the view and non-uniform active arrays.
        sameInts("focus clamp far top-left", Camera2Policy.focusSensorPoint(-500f, -500f, 1080, 1440,
                1920, 1440, 4000, 3000, 0), new int[]{0, 0});
        sameInts("focus clamp far bottom-right", Camera2Policy.focusSensorPoint(99999f, 99999f,
                1080, 1440, 1920, 1440, 4000, 3000, 0), new int[]{3999, 2999});
        sameInts("focus odd active", Camera2Policy.focusSensorPoint(632f, 1390f, 1264, 2780,
                1920, 1440, 4031, 3015, 90), new int[]{2016, 1508});
        check("focus invalid view width", Camera2Policy.focusSensorPoint(10f, 10f, 0, 100,
                1920, 1440, 4000, 3000, 90) == null);
        check("focus invalid preview height", Camera2Policy.focusSensorPoint(10f, 10f, 100, 100,
                1920, 0, 4000, 3000, 90) == null);
        check("focus invalid active", Camera2Policy.focusSensorPoint(10f, 10f, 100, 100,
                1920, 1440, 0, 3000, 90) == null);

        // ---- Zoom-aware overload: the buffer depicts the crop region, so a tap maps
        // into the crop and then into active-array pixels.
        int[] crop = new int[]{500, 300, 2500, 1800}; // 2x center crop of 4000x3000
        sameInts("focus 2x center", Camera2Policy.focusSensorPoint(632f, 1390f, 1264, 2780,
                1920, 1440, 4000, 3000, 90, crop), new int[]{1500, 1050});
        sameInts("focus 2x top-left", Camera2Policy.focusSensorPoint(0f, 0f, 1264, 2780,
                1920, 1440, 4000, 3000, 90, crop), new int[]{500, 1505});
        sameInts("focus 2x bottom-right", Camera2Policy.focusSensorPoint(1264f, 2780f, 1264, 2780,
                1920, 1440, 4000, 3000, 90, crop), new int[]{2500, 595});
        // A null / malformed crop rect behaves like the full active array.
        sameInts("focus null crop", Camera2Policy.focusSensorPoint(632f, 1390f, 1264, 2780,
                1920, 1440, 4000, 3000, 90, null), new int[]{2000, 1500});
        sameInts("focus bad crop", Camera2Policy.focusSensorPoint(632f, 1390f, 1264, 2780,
                1920, 1440, 4000, 3000, 90, new int[]{100, 100, 100, 200}), new int[]{2000, 1500});
        // A crop that reaches the active edge never produces out-of-range pixels.
        int[] edgeCrop = new int[]{3000, 2250, 4000, 3000};
        int[] pe = Camera2Policy.focusSensorPoint(1264f, 2780f, 1264, 2780, 1920, 1440,
                4000, 3000, 90, edgeCrop);
        check("focus crop edge bounded", pe[0] >= 3000 && pe[0] <= 3999
                && pe[1] >= 2250 && pe[1] <= 2999);

        // ---- clampMeteringPoint helper.
        sameInts("metering clamp high", Camera2Policy.clampMeteringPoint(5000f, 4000f, 4000, 3000),
                new int[]{3999, 2999});
        sameInts("metering clamp low", Camera2Policy.clampMeteringPoint(-5f, -5f, 4000, 3000),
                new int[]{0, 0});
        sameInts("metering round", Camera2Policy.clampMeteringPoint(1234.6f, 777.4f, 4000, 3000),
                new int[]{1235, 777});
        sameInts("metering invalid active", Camera2Policy.clampMeteringPoint(10f, 10f, 0, 0),
                new int[]{0, 0});
    }

    private static void testZoom() {
        sameInts("zoom 1x", Camera2Policy.zoomCropRect(1f, 4000, 3000), new int[]{0, 0, 4000, 3000});
        sameInts("zoom 2x", Camera2Policy.zoomCropRect(2f, 4000, 3000), new int[]{1000, 750, 3000, 2250});
        sameInts("zoom 4x", Camera2Policy.zoomCropRect(4f, 4000, 3000), new int[]{1500, 1125, 2500, 1875});
        sameInts("zoom 8x", Camera2Policy.zoomCropRect(8f, 4000, 3000), new int[]{1750, 1312, 2250, 1687});
        sameInts("zoom 2x 1920x1440", Camera2Policy.zoomCropRect(2f, 1920, 1440),
                new int[]{480, 360, 1440, 1080});
        sameInts("zoom 1.5x", Camera2Policy.zoomCropRect(1.5f, 1920, 1440),
                new int[]{320, 240, 1600, 1200});
        // Out-of-range zoom requests are clamped into [1, 8].
        sameInts("zoom below 1", Camera2Policy.zoomCropRect(0.5f, 4000, 3000),
                new int[]{0, 0, 4000, 3000});
        sameInts("zoom negative", Camera2Policy.zoomCropRect(-3f, 4000, 3000),
                new int[]{0, 0, 4000, 3000});
        sameInts("zoom NaN", Camera2Policy.zoomCropRect(Float.NaN, 4000, 3000),
                new int[]{0, 0, 4000, 3000});
        sameInts("zoom beyond cap", Camera2Policy.zoomCropRect(100f, 4000, 3000),
                new int[]{1750, 1312, 2250, 1687});

        // Odd active dimensions: the crop stays inside the active array, centered
        // within 1 px, and its size matches active/zoom within 1 px.
        int[][] oddCases = {{4001, 3001, 2}, {4001, 3001, 3}, {4031, 3015, 7}, {3333, 2501, 8}};
        for (int[] oc : oddCases) {
            int aw = oc[0], ah = oc[1];
            float z = oc[2];
            int[] r = Camera2Policy.zoomCropRect(z, aw, ah);
            check("odd crop bounds " + z, r[0] >= 0 && r[1] >= 0 && r[2] <= aw && r[3] <= ah
                    && r[2] > r[0] && r[3] > r[1]);
            int cw = r[2] - r[0], ch = r[3] - r[1];
            check("odd crop width " + z, Math.abs(cw - (int) Math.round(aw / z)) <= 0);
            check("odd crop height " + z, Math.abs(ch - (int) Math.round(ah / z)) <= 0);
            check("odd crop centered x " + z,
                    Math.abs((r[0] + r[2]) / 2.0 - aw / 2.0) <= 1.0);
            check("odd crop centered y " + z,
                    Math.abs((r[1] + r[3]) / 2.0 - ah / 2.0) <= 1.0);
            check("odd crop aspect " + z,
                    Math.abs((double) cw / ch - (double) aw / ah) < 0.002);
        }
        sameInts("zoom invalid active w", Camera2Policy.zoomCropRect(2f, 0, 3000), new int[]{0, 0, 0, 0});
        sameInts("zoom invalid active h", Camera2Policy.zoomCropRect(2f, 4000, -1), new int[]{0, 0, 0, 0});
        // Tiny active arrays keep at least 1x1 crops.
        int[] tiny = Camera2Policy.zoomCropRect(8f, 3, 2);
        check("tiny crop at least 1", tiny[2] > tiny[0] && tiny[3] > tiny[1]
                && tiny[0] >= 0 && tiny[1] >= 0 && tiny[2] <= 3 && tiny[3] <= 2);

        sameFloat("clamp inside", Camera2Policy.clampZoom(2f, 5f), 2f, 0f);
        sameFloat("clamp above maxZoom", Camera2Policy.clampZoom(10f, 5f), 5f, 0f);
        sameFloat("clamp above cap", Camera2Policy.clampZoom(10f, 100f), 8f, 0f);
        sameFloat("clamp exactly cap", Camera2Policy.clampZoom(8.5f, 8.5f), 8f, 0f);
        sameFloat("clamp maxZoom zero", Camera2Policy.clampZoom(2f, 0f), 1f, 0f);
        sameFloat("clamp maxZoom negative", Camera2Policy.clampZoom(2f, -3f), 1f, 0f);
        sameFloat("clamp maxZoom below 1", Camera2Policy.clampZoom(2f, 0.5f), 1f, 0f);
        sameFloat("clamp below 1", Camera2Policy.clampZoom(0.5f, 5f), 1f, 0f);
        sameFloat("clamp negative zoom", Camera2Policy.clampZoom(-4f, 5f), 1f, 0f);
        sameFloat("clamp NaN zoom", Camera2Policy.clampZoom(Float.NaN, 5f), 1f, 0f);
        sameFloat("clamp NaN maxZoom", Camera2Policy.clampZoom(2f, Float.NaN), 1f, 0f);
        sameFloat("clamp infinity zoom", Camera2Policy.clampZoom(Float.POSITIVE_INFINITY, 5f), 5f, 0f);
        sameFloat("clamp infinity maxZoom", Camera2Policy.clampZoom(20f, Float.POSITIVE_INFINITY), 8f, 0f);
        sameFloat("clamp default 1x", Camera2Policy.clampZoom(1f, 1f), 1f, 0f);
        sameFloat("clamp 3x", Camera2Policy.clampZoom(3f, 3f), 3f, 0f);
        // clampZoom and zoomCropRect agree on the effective zoom.
        sameInts("clamp+crop consistent", Camera2Policy.zoomCropRect(
                Camera2Policy.clampZoom(12f, 5f), 4000, 3000), new int[]{1600, 1200, 2400, 1800});
    }

    private static void testSourceIsPureJava() throws Exception {
        Path p = Paths.get("src/com/xinhaoshaobin/app/publicedition/Camera2Policy.java");
        check("Camera2Policy source exists", Files.exists(p));
        String src = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
        check("Camera2Policy has no android import", !src.contains("import android."));
        String code = src.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "");
        check("Camera2Policy has no android reference in code", !code.contains("android."));
    }

    public static void main(String[] args) throws Exception {
        testPreviewSelection();
        testJpegSelection();
        testRotation();
        testFocusMapping();
        testZoom();
        testSourceIsPureJava();
        check("enough checks ran", checks > 100);
        System.out.println("CAMERA2 POLICY TESTS PASSED (" + checks + " checks)");
    }
}
