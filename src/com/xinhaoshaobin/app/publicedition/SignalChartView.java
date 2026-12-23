package com.xinhaoshaobin.app.publicedition;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.view.View;

import java.util.Locale;

/** Rolling real-time curve of the selected signal metric. */
final class SignalChartView extends View {

    private final float[] buf = new float[240];
    private int count;
    private int head;
    private String label = "RSRP";
    private float lo = -125f;
    private float hi = -40f;

    private final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final Path area = new Path();

    SignalChartView(Context c) {
        super(c);
        grid.setColor(c.getColor(R.color.divider));
        grid.setStrokeWidth(1f);
        grid.setStyle(Paint.Style.STROKE);
        line.setColor(c.getColor(R.color.accent));
        line.setStrokeWidth(Ui.dp(c, 1.8f));
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeCap(Paint.Cap.ROUND);
        line.setStrokeJoin(Paint.Join.ROUND);
        glow.setColor((c.getColor(R.color.accent) & 0x00FFFFFF) | 0x55000000);
        glow.setStrokeWidth(Ui.dp(c, 5.5f));
        glow.setStyle(Paint.Style.STROKE);
        glow.setStrokeCap(Paint.Cap.ROUND);
        glow.setStrokeJoin(Paint.Join.ROUND);
        fill.setStyle(Paint.Style.FILL);
        text.setColor(c.getColor(R.color.text_dim));
        text.setTextSize(Ui.dp(c, 9));
    }

    void setRange(float lo, float hi) {
        this.lo = lo;
        this.hi = hi;
    }

    void setLabel(String l) {
        this.label = l;
        invalidate();
    }

    void add(float v) {
        if (v == CellReader.NA || Float.isNaN(v)) {
            return;
        }
        append(v);
    }

    void gap() {
        if (count != 0 && !Float.isNaN(buf[(head - 1 + buf.length) % buf.length])) {
            append(Float.NaN);
        }
    }

    private void append(float v) {
        buf[head] = v;
        head = (head + 1) % buf.length;
        if (count < buf.length) {
            count++;
        }
        invalidate();
    }

    void reset() {
        count = 0;
        head = 0;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        float padL = Ui.dp(getContext(), 2);
        float padR = Ui.dp(getContext(), 2);
        float padT = Ui.dp(getContext(), 14);
        float padB = Ui.dp(getContext(), 12);
        float plotW = w - padL - padR;
        float plotH = h - padT - padB;
        if (plotH <= 0) {
            return;
        }
        // horizontal guides
        for (int i = 0; i <= 4; i++) {
            float y = padT + plotH * i / 4f;
            c.drawLine(padL, y, w - padR, y, grid);
        }
        if (count == 0) {
            text.setColor(getContext().getColor(R.color.text_faint));
            c.drawText("\u7b49\u5f85\u6570\u636e\u2026", padL + Ui.dp(getContext(), 4),
                    padT + plotH / 2f, text);
            return;
        }
        path.reset();
        area.reset();
        float span = hi - lo;
        if (span <= 0) {
            span = 1;
        }
        float stepX = plotW / Math.max(1, count - 1);
        float baseline = padT + plotH;
        float lastX = padL;
        boolean segment = false;
        for (int i = 0; i < count; i++) {
            int idx = (head - count + i + buf.length * 2) % buf.length;
            if (Float.isNaN(buf[idx])) {
                if (segment) {
                    area.lineTo(lastX, baseline);
                    area.close();
                    segment = false;
                }
                continue;
            }
            float v = Math.max(lo, Math.min(hi, buf[idx]));
            float x = padL + stepX * i;
            float y = padT + plotH * (1f - (v - lo) / span);
            if (!segment) {
                path.moveTo(x, y);
                path.lineTo(x, y);
                area.moveTo(x, baseline);
                segment = true;
            } else {
                path.lineTo(x, y);
            }
            area.lineTo(x, y);
            lastX = x;
        }
        if (segment) {
            area.lineTo(lastX, baseline);
            area.close();
        }
        fill.setShader(new LinearGradient(0, padT, 0, padT + plotH,
                (getContext().getColor(R.color.accent) & 0x00FFFFFF) | 0x55000000,
                0x00000000, Shader.TileMode.CLAMP));
        c.drawPath(area, fill);
        c.drawPath(path, glow);
        c.drawPath(path, line);

        // labels
        text.setColor(getContext().getColor(R.color.text_dim));
        c.drawText(label, padL, padT - Ui.dp(getContext(), 4), text);
        text.setColor(getContext().getColor(R.color.text));
        float latest = buf[(head - 1 + buf.length) % buf.length];
        String now = Float.isNaN(latest) ? "\u2014" : String.format(Locale.US, "%.0f", latest);
        c.drawText(now, w - padR - text.measureText(now), padT - Ui.dp(getContext(), 4), text);
        text.setColor(getContext().getColor(R.color.text_faint));
        String top = String.format(Locale.US, "%.0f", hi);
        String bottom = String.format(Locale.US, "%.0f", lo);
        c.drawText(top, padL, padT + text.getTextSize(), text);
        c.drawText(bottom, padL, h - Ui.dp(getContext(), 2), text);
    }
}
