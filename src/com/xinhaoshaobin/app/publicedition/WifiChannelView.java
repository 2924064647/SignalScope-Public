package com.xinhaoshaobin.app.publicedition;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/** Channel occupancy chart: one slot per Wi-Fi channel, bar height = AP count. */
final class WifiChannelView extends View {

    private static final int[] CH24 = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13};
    private static final int[] CH5 = {36, 40, 44, 48, 52, 56, 60, 64, 100, 104, 108, 112,
            116, 120, 124, 128, 132, 136, 140, 144, 149, 153, 157, 161, 165};

    private final List<WifiReader.Ap> aps = new ArrayList<>();
    private final Paint bar = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint title = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();

    WifiChannelView(Context c) {
        super(c);
        txt.setColor(c.getColor(R.color.text_faint));
        txt.setTextSize(Ui.dp(c, 8));
        title.setColor(c.getColor(R.color.text_dim));
        title.setTextSize(Ui.dp(c, 9));
    }

    void setAps(List<WifiReader.Ap> list) {
        aps.clear();
        if (list != null) {
            aps.addAll(list);
        }
        invalidate();
    }

    private int countFor(int ch) {
        int n = 0;
        for (WifiReader.Ap a : aps) {
            if (a.channel == ch) {
                n++;
            }
        }
        return n;
    }

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        float pad = Ui.dp(getContext(), 4);
        float labelH = Ui.dp(getContext(), 10);
        float half = (h - pad * 2) / 2f;
        drawRow(c, CH24, pad, pad, w - pad * 2, half - labelH, "2.4 GHz");
        drawRow(c, CH5, pad, pad + half, w - pad * 2, half - labelH, "5 GHz");
    }

    private void drawRow(Canvas c, int[] channels, float left, float top, float width,
                         float height, String name) {
        float rowTop = top + Ui.dp(getContext(), 2);
        c.drawText(name, left, rowTop + Ui.dp(getContext(), 8), title);
        float chartTop = rowTop + Ui.dp(getContext(), 11);
        float chartH = height - Ui.dp(getContext(), 12);
        if (chartH < Ui.dp(getContext(), 10)) {
            chartH = Ui.dp(getContext(), 10);
        }
        int max = 1;
        for (int ch : channels) {
            max = Math.max(max, countFor(ch));
        }
        float slot = width / channels.length;
        for (int i = 0; i < channels.length; i++) {
            int ch = channels[i];
            int n = countFor(ch);
            float x = left + slot * i;
            // channel baseline
            bar.setColor(getContext().getColor(R.color.divider));
            r.set(x + 1, chartTop + chartH - Ui.dp(getContext(), 1), x + slot - 1,
                    chartTop + chartH);
            c.drawRect(r, bar);
            if (n > 0) {
                float bh = Math.max(Ui.dp(getContext(), 3), chartH * n / (float) max);
                bar.setColor(colorFor(ch, n));
                r.set(x + Ui.dp(getContext(), 1), chartTop + chartH - bh,
                        x + slot - Ui.dp(getContext(), 1), chartTop + chartH);
                c.drawRect(r, bar);
            }
            if (channels.length <= 13 || i % 2 == 0) {
                String s = String.valueOf(ch);
                float tw = txt.measureText(s);
                c.drawText(s, x + (slot - tw) / 2f, chartTop + chartH + Ui.dp(getContext(), 8),
                        txt);
            }
        }
    }

    private int colorFor(int ch, int count) {
        int base = ch >= 100 ? getContext().getColor(R.color.accent)
                : getContext().getColor(R.color.good);
        if (count >= 4) {
            return getContext().getColor(R.color.bad);
        }
        if (count >= 2) {
            return getContext().getColor(R.color.warn);
        }
        return base;
    }
}