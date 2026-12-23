package com.xinhaoshaobin.app.publicedition;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/**
 * Fixed white indoor canvas. The real samples live in IndoorActivity; this view only
 * keeps a copy for drawing. Dots interpolated between consecutive real samples are
 * generated into a separate, view-private list and are never counted or exported.
 * Their colours come from the RSRP interpolated between the two real endpoints
 * (same colour bands as the legend) instead of one fixed light-blue colour.
 */
final class IndoorView extends View {

    /** 16dp spacing (in the initial canvas pixel space) between interpolated display dots. */
    private static final float INTERP_SPACING_DP = 16f;
    private static final int MAX_INTERP_PER_SEGMENT = 800;
    /** Upper bound for display-only interpolation dots so a long test cannot exhaust memory. */
    private static final int MAX_INTERP_DOTS = 60000;

    private final List<IndoorPoint> samples = new ArrayList<>();
    /**
     * Display-only dots {x, y, interpolated-rsrp}; not IndoorPoint and not exposed to
     * statistics or export.  Index 2 is Float.NaN when neither endpoint has a value.
     */
    private final List<float[]> interpDots = new ArrayList<>();

    private int worldWidth;
    private int worldHeight;
    private float cursorX;
    private float cursorY;
    private boolean hasCursor;

    private final Paint pathPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint interpPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cursorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    IndoorView(Context c) {
        super(c);
        setBackgroundColor(Color.WHITE);
        pathPaint.setStyle(Paint.Style.STROKE);
        pathPaint.setStrokeWidth(Ui.dp(c, 1.5f));
        pathPaint.setStrokeCap(Paint.Cap.ROUND);
        pathPaint.setColor(0x665B8DDB);
        interpPaint.setColor(0xCC4A90E2);
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(Ui.dp(c, 1.2f));
        ringPaint.setColor(0xCC243447);
        labelPaint.setTextSize(Ui.dp(c, 9));
        labelPaint.setColor(0xFF1F2937);
        cursorPaint.setStyle(Paint.Style.STROKE);
        cursorPaint.setStrokeWidth(Ui.dp(c, 1.5f));
        cursorPaint.setColor(0xFFE07A1F);
    }

    /** Copies the real sample list; interpolation is rebuilt for rendering only. */
    void setPoints(List<IndoorPoint> pts) {
        samples.clear();
        if (pts != null) {
            samples.addAll(pts);
        }
        rebuildInterpolation();
        invalidate();
    }

    /**
     * Incremental append used by the 1 Hz sampler: only the new segment is
     * interpolated instead of copying the whole list and rebuilding every segment.
     */
    void addPoint(IndoorPoint p) {
        if (p == null) {
            return;
        }
        if (samples.isEmpty()) {
            samples.add(p);
            invalidate();
            return;
        }
        appendSegment(samples.get(samples.size() - 1), p);
        samples.add(p);
        invalidate();
    }

    private void rebuildInterpolation() {
        interpDots.clear();
        float spacing = Ui.dp(getContext(), INTERP_SPACING_DP);
        if (spacing <= 0) {
            return;
        }
        for (int i = 1; i < samples.size(); i++) {
            appendSegment(samples.get(i - 1), samples.get(i));
            if (interpDots.size() >= MAX_INTERP_DOTS) {
                break;
            }
        }
    }

    private void appendSegment(IndoorPoint a, IndoorPoint b) {
        float spacing = Ui.dp(getContext(), INTERP_SPACING_DP);
        if (spacing <= 0 || interpDots.size() >= MAX_INTERP_DOTS) {
            return;
        }
        float dx = b.x - a.x;
        float dy = b.y - a.y;
        double len = Math.hypot(dx, dy);
        if (len < 0.5) {
            return;
        }
        int parts = Math.max(2, (int) Math.ceil(len / spacing));
        parts = Math.min(parts, MAX_INTERP_PER_SEGMENT);
        for (int j = 1; j < parts && interpDots.size() < MAX_INTERP_DOTS; j++) {
            float t = j / (float) parts;
            interpDots.add(new float[]{a.x + dx * t, a.y + dy * t,
                    interpolatedRsrp(a.rsrp, b.rsrp, t)});
        }
    }

    /** Linear RSRP between two adjacent real samples; NA on both sides stays unknown. */
    static float interpolatedRsrp(int a, int b, float t) {
        boolean va = IndoorPoint.validRsrp(a);
        boolean vb = IndoorPoint.validRsrp(b);
        if (va && vb) {
            return a + (b - a) * t;
        }
        if (va) {
            return a;
        }
        if (vb) {
            return b;
        }
        return Float.NaN;
    }

    int worldWidth() {
        return worldWidth;
    }

    int worldHeight() {
        return worldHeight;
    }

    float getCursorX() {
        return cursorX;
    }

    float getCursorY() {
        return cursorY;
    }

    boolean hasCursor() {
        return hasCursor;
    }

    int interpolatedCount() {
        return interpDots.size();
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        if (w <= 0 || h <= 0) {
            return;
        }
        if (worldWidth == 0 || worldHeight == 0) {
            worldWidth = w;
            worldHeight = h;
            cursorX = w / 2f;
            cursorY = h / 2f;
            hasCursor = true;
        }
    }

    @Override
    protected void onDraw(Canvas c) {
        c.drawColor(Color.WHITE);
        if (worldWidth == 0 || worldHeight == 0) {
            return;
        }
        float kx = getWidth() / (float) worldWidth;
        float ky = getHeight() / (float) worldHeight;

        for (int i = 1; i < samples.size(); i++) {
            IndoorPoint a = samples.get(i - 1);
            IndoorPoint b = samples.get(i);
            c.drawLine(a.x * kx, a.y * ky, b.x * kx, b.y * ky, pathPaint);
        }

        float ir = Ui.dp(getContext(), 2.6f);
        for (float[] d : interpDots) {
            float v = d.length > 2 ? d[2] : Float.NaN;
            interpPaint.setColor(Float.isNaN(v)
                    ? IndoorPoint.colorForRsrp(CellReader.NA)
                    : IndoorPoint.colorForRsrp(Math.round(v)));
            c.drawCircle(d[0] * kx, d[1] * ky, ir, interpPaint);
        }

        for (IndoorPoint p : samples) {
            float sx = p.x * kx;
            float sy = p.y * ky;
            float r = Ui.dp(getContext(), 5);
            dotPaint.setColor(IndoorPoint.colorForRsrp(p.rsrp));
            c.drawCircle(sx, sy, r, dotPaint);
            c.drawCircle(sx, sy, r, ringPaint);
            if (p.rsrp != CellReader.NA) {
                c.drawText(String.valueOf(p.rsrp), sx + r + Ui.dp(getContext(), 2),
                        sy + Ui.dp(getContext(), 3), labelPaint);
            }
        }

        if (hasCursor) {
            float sx = cursorX * kx;
            float sy = cursorY * ky;
            float r = Ui.dp(getContext(), 9);
            c.drawCircle(sx, sy, r, cursorPaint);
            float arm = Ui.dp(getContext(), 3);
            c.drawLine(sx - r - arm, sy, sx - r + arm, sy, cursorPaint);
            c.drawLine(sx + r - arm, sy, sx + r + arm, sy, cursorPaint);
            c.drawLine(sx, sy - r - arm, sx, sy - r + arm, cursorPaint);
            c.drawLine(sx, sy + r - arm, sx, sy + r + arm, cursorPaint);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (worldWidth == 0 || worldHeight == 0) {
            return true;
        }
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_MOVE:
            case MotionEvent.ACTION_UP:
                cursorX = Math.max(0f, Math.min(worldWidth, e.getX() * worldWidth / getWidth()));
                cursorY = Math.max(0f, Math.min(worldHeight, e.getY() * worldHeight / getHeight()));
                hasCursor = true;
                invalidate();
                return true;
            case MotionEvent.ACTION_CANCEL:
                return true;
            default:
                return super.onTouchEvent(e);
        }
    }
}
