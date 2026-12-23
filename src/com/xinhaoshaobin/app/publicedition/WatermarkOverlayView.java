package com.xinhaoshaobin.app.publicedition;

import android.content.Context;
import android.graphics.Canvas;
import android.view.View;

/**
 * Transparent preview layer that paints exactly the same watermark card as the saved JPEG.
 * It sits on top of the camera TextureView, is not clickable and never consumes touches
 * (the default {@link View#onTouchEvent} returns false), so focus taps and pinch zoom keep
 * reaching the camera preview beneath it. No background is set.
 *
 * <p>The Activity feeds it the live {@link WatermarkData} snapshot and the
 * {@link WatermarkPrefs} switches. {@link #setBottomInsetPx(int)} lifts the card above the
 * bottom control deck; the saved image uses an inset of 0.
 */
final class WatermarkOverlayView extends View {

    private WatermarkData data;
    private WatermarkPrefs prefs;
    private int bottomInsetPx;

    WatermarkOverlayView(Context context) {
        super(context);
    }

    void setData(WatermarkData data) {
        this.data = data;
        invalidate();
    }

    void setPrefs(WatermarkPrefs prefs) {
        this.prefs = prefs;
        invalidate();
    }

    /** Pixels reserved at the bottom of the view for the camera controls. */
    void setBottomInsetPx(int px) {
        int v = Math.max(0, px);
        if (v != bottomInsetPx) {
            bottomInsetPx = v;
            invalidate();
        }
    }

    int getBottomInsetPx() {
        return bottomInsetPx;
    }

    WatermarkData getData() {
        return data;
    }

    WatermarkPrefs getPrefs() {
        return prefs;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        WatermarkData d = data == null ? new WatermarkData() : data;
        WatermarkUtils.draw(canvas, getWidth(), getHeight(), d, prefs, bottomInsetPx);
    }
}
