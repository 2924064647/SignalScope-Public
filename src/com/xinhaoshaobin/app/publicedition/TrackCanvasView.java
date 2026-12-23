package com.xinhaoshaobin.app.publicedition;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Map-free track renderer: projects lat/lon to the canvas and colours each
 * segment by RSRP, so a recorded drive/walk can be reviewed offline.
 */
final class TrackCanvasView extends View {

    private final List<TrackRecorder.Point> pts = new ArrayList<>();
    private final Paint seg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();

    TrackCanvasView(Context c) {
        super(c);
        seg.setStrokeWidth(Ui.dp(c, 2.4f));
        seg.setStyle(Paint.Style.STROKE);
        seg.setStrokeCap(Paint.Cap.ROUND);
        seg.setStrokeJoin(Paint.Join.ROUND);
        dot.setStyle(Paint.Style.FILL);
        txt.setTextSize(Ui.dp(c, 9));
        grid.setColor(c.getColor(R.color.divider));
        grid.setStrokeWidth(1f);
    }

    void setPoints(List<TrackRecorder.Point> list) {
        pts.clear();
        if (list != null) {
            pts.addAll(list);
        }
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        for (int i = 1; i < 4; i++) {
            c.drawLine(0, h * i / 4f, w, h * i / 4f, grid);
            c.drawLine(w * i / 4f, 0, w * i / 4f, h, grid);
        }
        if (pts.size() < 2) {
            txt.setColor(getContext().getColor(R.color.text_faint));
            String s = pts.isEmpty() ? "\u6682\u65e0\u8f68\u8ff9\u70b9\uff0c\u8bf7\u5f00\u59cb\u8bb0\u5f55"
                    : "\u8bb0\u5f55\u4e2d\u2026";
            c.drawText(s, (w - txt.measureText(s)) / 2f, h / 2f, txt);
            return;
        }
        double minLat = 90, maxLat = -90, minLon = 180, maxLon = -180;
        for (TrackRecorder.Point p : pts) {
            minLat = Math.min(minLat, p.lat);
            maxLat = Math.max(maxLat, p.lat);
            minLon = Math.min(minLon, p.lon);
            maxLon = Math.max(maxLon, p.lon);
        }
        double lat0 = (minLat + maxLat) / 2;
        double kx = Math.cos(Math.toRadians(lat0));
        // metres east/west vs north/south
        double spanX = Math.max(1e-6, (maxLon - minLon) * kx);
        double spanY = Math.max(1e-6, maxLat - minLat);
        float pad = Ui.dp(getContext(), 18);
        float plotW = w - pad * 2;
        float plotH = h - pad * 2;
        double scale = Math.min(plotW / spanX, plotH / spanY);
        double cx = (maxLon + minLon) / 2;
        double cy = (maxLat + minLat) / 2;

        float[] xs = new float[pts.size()];
        float[] ys = new float[pts.size()];
        for (int i = 0; i < pts.size(); i++) {
            TrackRecorder.Point p = pts.get(i);
            xs[i] = (float) (w / 2.0 + (p.lon - cx) * kx * scale);
            ys[i] = (float) (h / 2.0 - (p.lat - cy) * scale);
        }
        for (int i = 1; i < pts.size(); i++) {
            seg.setColor(colorOf(pts.get(i).rsrp));
            c.drawLine(xs[i - 1], ys[i - 1], xs[i], ys[i], seg);
        }
        // start / end markers
        dot.setColor(getContext().getColor(R.color.good));
        c.drawCircle(xs[0], ys[0], Ui.dp(getContext(), 4), dot);
        dot.setColor(getContext().getColor(R.color.bad));
        c.drawCircle(xs[xs.length - 1], ys[ys.length - 1], Ui.dp(getContext(), 4), dot);

        drawScaleBar(c, w, h, scale, kx);
        drawNorth(c, w);
    }

    private void drawScaleBar(Canvas c, int w, int h, double pxPerDegLon, double kx) {
        // metres per pixel along east-west
        double mPerPx = 111320.0 * kx / pxPerDegLon;
        double target = mPerPx * (w * 0.25);
        double[] nice = {5, 10, 20, 50, 100, 200, 500, 1000, 2000, 5000, 10000, 20000, 50000};
        double pick = nice[nice.length - 1];
        for (double n : nice) {
            if (n >= target) {
                pick = n;
                break;
            }
        }
        float len = (float) (pick / mPerPx);
        float y = h - Ui.dp(getContext(), 10);
        float x0 = Ui.dp(getContext(), 12);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(getContext().getColor(R.color.text_dim));
        p.setStrokeWidth(Ui.dp(getContext(), 1.5f));
        c.drawLine(x0, y, x0 + len, y, p);
        c.drawLine(x0, y - Ui.dp(getContext(), 3), x0, y + Ui.dp(getContext(), 3), p);
        c.drawLine(x0 + len, y - Ui.dp(getContext(), 3), x0 + len, y + Ui.dp(getContext(), 3), p);
        String label = pick >= 1000
                ? String.format(Locale.US, "%.0f km", pick / 1000)
                : String.format(Locale.US, "%.0f m", pick);
        // 距离标尺文字：黑体 + 白描边
        txt.setTextSize(Ui.dp(getContext(), 10.5f));
        txt.setTypeface(android.graphics.Typeface.create("sans-serif",
                android.graphics.Typeface.BOLD));
        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setTextSize(txt.getTextSize());
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(Ui.dp(getContext(), 2.4f));
        stroke.setStrokeJoin(Paint.Join.ROUND);
        stroke.setColor(0xFFFFFFFF);
        float tx = x0 + len + Ui.dp(getContext(), 6);
        float ty = y + Ui.dp(getContext(), 3);
        c.drawText(label, tx, ty, stroke);
        txt.setColor(0xFF000000);
        c.drawText(label, tx, ty, txt);
    }

    private void drawNorth(Canvas c, int w) {
        float x = w - Ui.dp(getContext(), 18);
        float y = Ui.dp(getContext(), 22);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(getContext().getColor(R.color.text_dim));
        p.setStrokeWidth(Ui.dp(getContext(), 1.5f));
        c.drawLine(x, y, x, y + Ui.dp(getContext(), 14), p);
        path.reset();
        path.moveTo(x, y - Ui.dp(getContext(), 4));
        path.lineTo(x - Ui.dp(getContext(), 3.5f), y + Ui.dp(getContext(), 2));
        path.lineTo(x + Ui.dp(getContext(), 3.5f), y + Ui.dp(getContext(), 2));
        path.close();
        p.setStyle(Paint.Style.FILL);
        c.drawPath(path, p);
        txt.setColor(getContext().getColor(R.color.text_dim));
        c.drawText("N", x - txt.measureText("N") / 2f, y + Ui.dp(getContext(), 24), txt);
    }

    private int colorOf(int rsrp) {
        Context c = getContext();
        if (rsrp == CellReader.NA || rsrp > 0) {
            return c.getColor(R.color.accent);
        }
        if (rsrp >= -85) {
            return c.getColor(R.color.good);
        }
        if (rsrp >= -95) {
            return c.getColor(R.color.fair);
        }
        if (rsrp >= -105) {
            return c.getColor(R.color.warn);
        }
        return c.getColor(R.color.bad);
    }
}