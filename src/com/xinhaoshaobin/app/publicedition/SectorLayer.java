package com.xinhaoshaobin.app.publicedition;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;

/**
 * 工参小区扇形层。
 *
 * <p><b>坐标系</b>：本层所有点都是 <b>GCJ-02（高德）</b>。工参库里的经纬度是 WGS-84，
 * 在 {@link SiteGeo#fromSites(java.util.List)} 建索引时已经一次性转换过；GPS 轨迹与"我的位置"是 WGS-84，
 * 由 {@link TileMapView} 转换后再进来绘制。两条路径在同一张高德瓦片上对齐。
 *
 * <p>每个小区画成 65° 定向扇形（方位角取自工参，0=正北，顺时针）。5G 绿、4G 蓝；
 * 当前占用的小区用金色扇形 + 白边高亮，并从"我的位置"拉一条连线、线上标出距离。
 */
final class SectorLayer {

    /** 把 GCJ-02 坐标投影到屏幕像素，写进 out[0]/out[1]。 */
    interface Projector {
        void projectGcj(double lat, double lon, float[] out);
    }

    /** 上限：视野里小区太多时只画离中心最近的这些，避免拖影。 */
    private static final int MAX_CELLS = 400;
    /** 比这更小的层级只显示底图和轨迹（扇形会挤成一片点）。 */
    private static final float MIN_ZOOM = 12.5f;
    /** 名称要压在很多扇形上，只有放大到街道级才显示。 */
    private static final float MIN_NAME_ZOOM = 17f;
    /** 最多同时画多少个名称（再多的会互相压字，按距离优先）。 */
    private static final int MAX_LABELS = 64;

    private static final int NR_FILL = 0xCC008000;
    private static final int NR_EDGE = 0xFF004E00;
    private static final int LTE_FILL = 0xCC0050C7;
    private static final int LTE_EDGE = 0xFF003A8C;
    private static final int SERVING_FILL = 0xE6FFC44D;
    private static final int SERVING_EDGE = 0xFFFFFFFF;
    private static final int SELECTED_FILL = 0xE6FF2B2B;
    private static final int SELECTED_EDGE = 0xFFFFFFFF;

    private final Context ctx;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint nameFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint nameStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint linkHalo = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint link = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF oval = new RectF();
    private final float[] a = new float[2];
    private final float[] b = new float[2];
    private final int[] idx = new int[MAX_CELLS];
    /** Placed label rectangles (l, t, r, b) so names do not pile up on each other. */
    private final float[] labelRects = new float[MAX_LABELS * 4];
    private int labelCount;

    private SiteGeo geo;
    private boolean showNames;
    private int serving = -1;
    private int selected = -1;
    private String servingName;
    private int count;

    SectorLayer(Context c) {
        ctx = c;
        edge.setStyle(Paint.Style.STROKE);
        nameFill.setTextSize(Ui.dp(c, 9.5f));
        nameFill.setColor(0xFF111111);
        nameFill.setTypeface(android.graphics.Typeface.create("sans-serif",
                android.graphics.Typeface.BOLD));
        nameStroke.setTextSize(Ui.dp(c, 9.5f));
        nameStroke.setStyle(Paint.Style.STROKE);
        nameStroke.setStrokeWidth(Ui.dp(c, 2.2f));
        nameStroke.setStrokeJoin(Paint.Join.ROUND);
        nameStroke.setColor(0xFFFFFFFF);
        linkHalo.setStyle(Paint.Style.STROKE);
        linkHalo.setStrokeWidth(Ui.dp(c, 4.4f));
        linkHalo.setColor(0x99000000);
        link.setStyle(Paint.Style.STROKE);
        link.setStrokeWidth(Ui.dp(c, 2.4f));
        link.setColor(0xFFFFC44D);
    }

    void setGeo(SiteGeo g) {
        geo = g;
        count = 0;
        serving = -1;
        selected = -1;
        servingName = null;
    }

    void setShowNames(boolean on) {
        showNames = on;
    }

    /** @param index index into the geo arrays, or -1 when the serving cell is not in the 工参 */
    void setServing(int index, String name) {
        serving = index;
        servingName = name;
    }

    int servingIndex() {
        return serving;
    }

    /** Index into geo arrays for the red-highlighted cell, or -1 when nothing is selected. */
    void setSelected(int index) {
        selected = index;
    }

    int selectedIndex() {
        return selected;
    }

    /** Number of cells the last {@link #draw} actually considered. */
    int count() {
        return count;
    }

    /**
     * @param bounds {minLat, maxLat, minLon, maxLon} in GCJ-02
     * @param meLat / @param meLon my position in GCJ-02 (only used when {@code hasMe})
     */
    void draw(Canvas c, Projector p, float zoom, int w, int h, double[] bounds,
              boolean hasMe, double meLat, double meLon) {
        count = 0;
        if (geo == null || geo.n == 0 || zoom < MIN_ZOOM) {
            return;
        }
        double cLat = (bounds[0] + bounds[1]) / 2;
        double cLon = (bounds[2] + bounds[3]) / 2;
        count = geo.collect(bounds[0], bounds[1], bounds[2], bounds[3], cLat, cLon,
                MAX_CELLS, idx);
        float r = Ui.dp(ctx, 20);

        // 连线在扇形下面，金色扇形最后画（压在最上层）
        if (hasMe && serving >= 0) {
            drawLink(c, p, w, h, meLat, meLon);
        }
        // 先画 4G 再画 5G：同一站点的扇区会互相重叠，让绿色（5G）压在上面更好辨认
        for (int k = 0; k < count; k++) {
            int i = idx[k];
            if (i == serving || i == selected || geo.isNr(i)) {
                continue;
            }
            drawSector(c, p, i, r, false, false);
        }
        for (int k = 0; k < count; k++) {
            int i = idx[k];
            if (i == serving || i == selected || !geo.isNr(i)) {
                continue;
            }
            drawSector(c, p, i, r, false, false);
        }
        if (serving >= 0 && serving != selected) {
            drawSector(c, p, serving, r, true, false);
        }
        if (selected >= 0) {
            // 红色选中扇区最后画，压在金色服务小区与其它扇区之上。
            drawSector(c, p, selected, r, false, true);
        }
        labelCount = 0;
        if (selected >= 0) {
            drawName(c, p, selected, r, true, w, h);
        }
        if (serving >= 0 && serving != selected) {
            drawName(c, p, serving, r, true, w, h);
        }
        if (showNames && zoom >= MIN_NAME_ZOOM) {
            for (int k = 0; k < count && labelCount < MAX_LABELS; k++) {
                int i = idx[k];
                if (i != serving && i != selected) {
                    drawName(c, p, i, r, false, w, h);
                }
            }
        }
    }

    private void drawSector(Canvas c, Projector p, int i, float r, boolean isServing,
                            boolean isSelected) {
        p.projectGcj(geo.lat[i], geo.lon[i], a);
        float x = a[0];
        float y = a[1];
        float rr = SectorHit.outerRadius(r, isServing, isSelected);
        int az = geo.az[i];
        boolean nr = geo.isNr(i);

        if (az < 0) {
            // 工参没给方位角：画一个小圆点，避免假装有方向
            fill.setColor(isSelected ? SELECTED_FILL
                    : isServing ? SERVING_FILL : nr ? NR_FILL : LTE_FILL);
            c.drawCircle(x, y, rr * 0.42f, fill);
            edge.setStrokeWidth(isSelected ? Math.max(2, Ui.dp(ctx, 2f))
                    : Math.max(1, Ui.dp(ctx, 0.8f)));
            edge.setColor(isSelected ? SELECTED_EDGE
                    : isServing ? SERVING_EDGE : nr ? NR_EDGE : LTE_EDGE);
            c.drawCircle(x, y, rr * 0.42f, edge);
            return;
        }
        if (az > 359) {
            az = 0;
        }
        oval.set(x - rr, y - rr, x + rr, y + rr);
        float start = az - 90f - SectorHit.HALF_ANGLE;   // 屏幕上 0°=东，方位角 0°=北
        float sweep = SectorHit.HALF_ANGLE * 2;
        fill.setColor(isSelected ? SELECTED_FILL
                : isServing ? SERVING_FILL : nr ? NR_FILL : LTE_FILL);
        c.drawArc(oval, start, sweep, true, fill);
        edge.setStrokeWidth(isSelected ? Math.max(2, Ui.dp(ctx, 2f))
                : isServing ? Math.max(2, Ui.dp(ctx, 1.6f))
                : Math.max(1, Ui.dp(ctx, 0.8f)));
        edge.setColor(isSelected ? SELECTED_EDGE
                : isServing ? SERVING_EDGE : nr ? NR_EDGE : LTE_EDGE);
        c.drawArc(oval, start, sweep, true, edge);
        if (isServing || isSelected) {
            // 站点位置点一下，方便看清连线落点
            fill.setColor(0xFFFFFFFF);
            c.drawCircle(x, y, Ui.dp(ctx, 2f), fill);
        }
    }

    private void drawName(Canvas c, Projector p, int i, float r, boolean isServing,
                          int w, int h) {
        String name = geo.nameOf(i);
        if (name == null && isServing) {
            name = servingName;
        }
        if (name == null) {
            return;
        }
        p.projectGcj(geo.lat[i], geo.lon[i], a);
        if (a[0] < -r * 2 || a[0] > w + r * 2 || a[1] < -r * 2 || a[1] > h + r * 2) {
            return;
        }
        int az = geo.az[i];
        float dx;
        float dy;
        if (az < 0) {
            dx = 0;
            dy = -r - Ui.dp(ctx, 3);
        } else {
            double rad = Math.toRadians(az);
            dx = (float) (Math.sin(rad) * (r + Ui.dp(ctx, 4)));
            dy = (float) (-Math.cos(rad) * (r + Ui.dp(ctx, 4)));
        }
        float size = isServing ? Ui.dp(ctx, 9.5f) : Ui.dp(ctx, 9f);
        nameFill.setTextSize(size);
        nameStroke.setTextSize(size);
        float lw = nameFill.measureText(name);
        float tx = a[0] + dx;
        float ty = a[1] + dy;
        // 以扇区中心为锚点：右侧的标签左对齐，左侧的右对齐，减少叠字
        if (dx > 0) {
            tx += Ui.dp(ctx, 2);
        } else if (dx < 0) {
            tx -= lw + Ui.dp(ctx, 2);
        } else {
            tx -= lw / 2f;
        }
        ty += Ui.dp(ctx, 3);
        // 贴边的标签夹回可视区，否则只剩半截
        float pad = Ui.dp(ctx, 3);
        tx = Math.max(pad, Math.min(w - lw - pad, tx));
        ty = Math.max(size + pad, Math.min(h - pad, ty));
        // 已经画过的标签会挡住的就跳过：宁可少画，也不要糊成一片
        if (!reserve(tx, ty - size, tx + lw, ty + Ui.dp(ctx, 2))) {
            return;
        }
        c.drawText(name, tx, ty, nameStroke);
        c.drawText(name, tx, ty, nameFill);
    }

    /** Reserves a label rectangle; false when it collides with an already placed one. */
    private boolean reserve(float l, float t, float r, float b) {
        if (labelCount >= MAX_LABELS) {
            return false;
        }
        float m = Ui.dp(ctx, 1.5f);
        for (int i = 0; i < labelCount; i++) {
            int o = i * 4;
            if (l < labelRects[o + 2] + m && r > labelRects[o] - m
                    && t < labelRects[o + 3] + m && b > labelRects[o + 1] - m) {
                return false;
            }
        }
        int o = labelCount * 4;
        labelRects[o] = l;
        labelRects[o + 1] = t;
        labelRects[o + 2] = r;
        labelRects[o + 3] = b;
        labelCount++;
        return true;
    }

    private void drawLink(Canvas c, Projector p, int w, int h,
                          double meLat, double meLon) {
        p.projectGcj(meLat, meLon, a);
        p.projectGcj(geo.lat[serving], geo.lon[serving], b);
        c.drawLine(a[0], a[1], b[0], b[1], linkHalo);
        c.drawLine(a[0], a[1], b[0], b[1], link);

        double dist = Site.distanceMeters(meLat, meLon, geo.lat[serving], geo.lon[serving]);
        String label = Site.distanceText(dist);
        nameFill.setTextSize(Ui.dp(ctx, 10.5f));
        nameStroke.setTextSize(Ui.dp(ctx, 10.5f));
        float lw = nameFill.measureText(label);

        // 服务小区可能远在屏幕外：把连线裁到可视范围，标签放在"看得见的那一段"中点上，
        // 否则标签会落在屏幕外的数学中点、被夹到边缘后与线脱节。
        float pad = Ui.dp(ctx, 6);
        float x1 = b[0];
        float y1 = b[1];
        float t = 1f;
        if (x1 < pad && x1 != a[0]) {
            t = Math.min(t, (pad - a[0]) / (x1 - a[0]));
        }
        if (x1 > w - pad && x1 != a[0]) {
            t = Math.min(t, (w - pad - a[0]) / (x1 - a[0]));
        }
        if (y1 < pad && y1 != a[1]) {
            t = Math.min(t, (pad - a[1]) / (y1 - a[1]));
        }
        if (y1 > h - pad && y1 != a[1]) {
            t = Math.min(t, (h - pad - a[1]) / (y1 - a[1]));
        }
        t = Math.max(0f, Math.min(1f, t));
        float ex = a[0] + (x1 - a[0]) * t;
        float ey = a[1] + (y1 - a[1]) * t;
        float mx = (a[0] + ex) / 2f;
        float my = (a[1] + ey) / 2f;
        float vx = ex - a[0];
        float vy = ey - a[1];
        float len = (float) Math.hypot(vx, vy);
        float off = Ui.dp(ctx, 13);
        float ox = 0;
        float oy = -off;
        if (len > 1) {
            ox = -vy / len * off;
            oy = vx / len * off;
        }
        float tx = Math.max(pad, Math.min(w - lw - pad, mx + ox - lw / 2f));
        float ty = Math.max(Ui.dp(ctx, 14) + pad, Math.min(h - pad, my + oy));
        c.drawText(label, tx, ty, nameStroke);
        c.drawText(label, tx, ty, nameFill);
    }

    /**
     * Topmost drawn cell whose sector shape contains the screen point, or -1.
     *
     * <p>First pass uses the exact 65° wedge / dot shape.  Only when nothing matches it
     * retries with a small finger slop, so an exact hit on one wedge can never be stolen by
     * another sector's enlarged hit area.  Among valid candidates the last-drawn cell wins,
     * which matches the colour the user actually sees at that pixel.</p>
     */
    int hitTest(float x, float y, Projector p) {
        if (geo == null || count == 0) {
            return -1;
        }
        float baseRadius = Ui.dp(ctx, 20);
        float inner = Ui.dp(ctx, 5);
        float slopRadius = Ui.dp(ctx, 7);
        float slopAngle = 6f;
        int best = -1;
        for (int pass = 0; pass < 2 && best < 0; pass++) {
            float sr = pass == 0 ? 0f : slopRadius;
            float sa = pass == 0 ? 0f : slopAngle;
            int bestRank = -1;
            float bestDist = Float.MAX_VALUE;
            for (int k = 0; k < count; k++) {
                int i = idx[k];
                p.projectGcj(geo.lat[i], geo.lon[i], a);
                float dx = x - a[0];
                float dy = y - a[1];
                float rr = SectorHit.outerRadius(baseRadius, i == serving, i == selected);
                if (!SectorHit.contains(dx, dy, rr, geo.az[i], inner, sr, sa)) {
                    continue;
                }
                int rank = SectorHit.drawOrder(geo.isNr(i), i == serving, i == selected);
                float d = dx * dx + dy * dy;
                if (rank > bestRank || (rank == bestRank && d < bestDist)) {
                    bestRank = rank;
                    bestDist = d;
                    best = i;
                }
            }
        }
        return best;
    }
}
