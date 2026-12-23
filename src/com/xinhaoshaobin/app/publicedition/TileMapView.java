package com.xinhaoshaobin.app.publicedition;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Slippy map on AutoNavi tiles.
 *
 * <b>Coordinate systems:</b> the tiles are GCJ-02 while GPS/Android deliver WGS-84.
 * Everything inside this view is GCJ-02 (that is what is drawn), and the public API
 * accepts/returns WGS-84 so callers never have to think about it:
 * <ul>
 *   <li>{@link #setTrack}, {@link #setMarkers}, {@link #centerOn}, {@link #project}
 *       take WGS-84 and convert internally</li>
 *   <li>{@link #centerLat()}, {@link #centerLon()}, {@link #screenToLatLon} return
 *       WGS-84; {@link #centerLatGcj()} / {@link #centerLonGcj()} expose the raw value</li>
 * </ul>
 * Recorded data and CSV export therefore stay WGS-84.
 *
 * Tiles are 256 px, so they are drawn {@code densityScale} times larger; otherwise map
 * labels are unreadably small on a high-density screen.
 */
public final class TileMapView extends View {

    public interface TapListener {
        void onMapTap(double lat, double lon);
    }

    public interface MarkerListener {
        void onMarkerTap(Marker marker);
    }

    /** A 工参 sector was tapped (indices refer to {@link SiteGeo}). */
    public interface CellTapListener {
        void onCellTap(int index);
    }

    public static final class Marker {
        public final double lat;   // WGS-84
        public final double lon;   // WGS-84
        public final String label;
        public final int color;
        public final Object tag;

        public Marker(double lat, double lon, String label, int color, Object tag) {
            this.lat = lat;
            this.lon = lon;
            this.label = label;
            this.color = color;
            this.tag = tag;
        }
    }

    private static final int TILE_PX = 256;
    private static final double MIN_ZOOM = 4.0;
    private static final double MAX_ZOOM = 19.0;
    private static final double DEFAULT_ZOOM = 18.0;
    /** Hard cap for one frame's tile plan. Real viewports need far fewer; the cap
     *  only protects against absurd window sizes / density combinations. */
    static final int MAX_DRAW_TILES = 256;

    private final float densityScale;
    /** Map centre in GCJ-02 (the coordinate system of the tiles). */
    private double centerLat;
    private double centerLon;
    private double zoom = DEFAULT_ZOOM;
    private int style = TileLoader.STYLE_STANDARD;
    private boolean follow;

    private final TileLoader loader;
    private final List<TrackRecorder.Point> track = new ArrayList<>();
    /** Projected (GCJ-02) copy of {@link #track}; pure Java so it is host-testable. */
    private final TrackProjection projection = new TrackProjection();
    private final TilePlan tilePlan = new TilePlan();

    private final List<Marker> markers = new ArrayList<>();
    private double[] mLat = new double[0];
    private double[] mLon = new double[0];

    private TapListener tapListener;
    private MarkerListener markerListener;
    private CellTapListener cellTapListener;

    private final SectorLayer sectors;
    private final SectorLayer.Projector projector = this::projectGcj;
    private SiteGeo cellGeo;
    private boolean sectorsOn = true;

    /** My own position, already converted to GCJ-02 (the tiles' system). */
    private boolean meValid;
    private double meLat;
    private double meLon;
    private float meAccuracy = -1f;
    private float meBearing = -1f;
    private final Paint meHalo = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint meRing = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint meDot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path cone = new Path();
    private final int[] fitCells = new int[64];

    private final Paint scaleText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint scaleStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint scaleLine = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Paint tilePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint emptyPaint = new Paint();
    private final Paint segPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint smallPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Rect src = new Rect();
    private final RectF dst = new RectF();

    private final GestureDetector gestures;
    private final ScaleGestureDetector scaler;
    private double anchorLat;
    private double anchorLon;
    private float anchorX;
    private float anchorY;
    private boolean fitPending;

    public TileMapView(Context c) {
        super(c);
        float d = c.getResources().getDisplayMetrics().density;
        densityScale = Math.max(1f, Math.min(d, 2.6f));
        loader = new TileLoader(c, this::invalidate);

        // default view: Tiananmen, expressed in GCJ because that is what we draw
        double[] def = Coord.wgs2gcj(39.9087, 116.3975);
        centerLat = def[0];
        centerLon = def[1];

        segPaint.setStyle(Paint.Style.STROKE);
        segPaint.setStrokeWidth(Ui.dp(c, 2.6f));
        segPaint.setStrokeCap(Paint.Cap.ROUND);
        segPaint.setStrokeJoin(Paint.Join.ROUND);
        emptyPaint.setColor(0xFF23262B);
        textPaint.setTextSize(Ui.dp(c, 10));
        textPaint.setColor(0xFFFFFFFF);
        textPaint.setShadowLayer(Ui.dp(c, 2), 0, 0, 0xCC000000);
        smallPaint.setTextSize(Ui.dp(c, 9.5f));
        smallPaint.setColor(0xFFB9C0C9);
        sectors = new SectorLayer(c);

        meHalo.setColor(0x262FA8FF);
        meRing.setStyle(Paint.Style.STROKE);
        meRing.setStrokeWidth(Ui.dp(c, 2.4f));
        meRing.setColor(0xFFFFFFFF);
        meDot.setColor(0xFF2FA8FF);

        // 比例尺：黑体白描边（浅色街道图和深色卫星图都读得清）
        scaleText.setTextSize(Ui.dp(c, 11f));
        scaleText.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        scaleText.setColor(0xFF000000);
        scaleStroke.setTextSize(Ui.dp(c, 11f));
        scaleStroke.setStyle(Paint.Style.STROKE);
        scaleStroke.setStrokeWidth(Ui.dp(c, 2.6f));
        scaleStroke.setStrokeJoin(Paint.Join.ROUND);
        scaleStroke.setColor(0xFFFFFFFF);
        scaleLine.setStyle(Paint.Style.STROKE);
        scaleLine.setStrokeCap(Paint.Cap.BUTT);

        gestures = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                if (scaler.isInProgress()) {
                    return false;
                }
                panBy(dx, dy);
                return true;
            }

            @Override
            public boolean onSingleTapUp(MotionEvent e) {
                if (markerListener != null) {
                    Marker m = hitMarker(e.getX(), e.getY());
                    if (m != null) {
                        markerListener.onMarkerTap(m);
                        return true;
                    }
                }
                if (cellTapListener != null && sectorsOn && cellGeo != null) {
                    int i = sectors.hitTest(e.getX(), e.getY(), projector);
                    if (i >= 0) {
                        cellTapListener.onCellTap(i);
                        return true;
                    }
                }
                if (tapListener != null) {
                    double[] ll = screenToLatLon(e.getX(), e.getY());
                    tapListener.onMapTap(ll[0], ll[1]);
                }
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                double[] ll = screenToLatLon(e.getX(), e.getY());
                setZoomKeeping(zoom + 1.0, Coord.wgs2gcj(ll[0], ll[1])[0],
                        Coord.wgs2gcj(ll[0], ll[1])[1], e.getX(), e.getY());
                return true;
            }
        });
        scaler = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScaleBegin(ScaleGestureDetector d) {
                double[] gcj = screenToGcj(d.getFocusX(), d.getFocusY());
                anchorLat = gcj[0];
                anchorLon = gcj[1];
                anchorX = d.getFocusX();
                anchorY = d.getFocusY();
                follow = false;
                return true;
            }

            @Override
            public boolean onScale(ScaleGestureDetector d) {
                double delta = Math.log(d.getScaleFactor()) / Math.log(2);
                setZoomKeeping(zoom + delta, anchorLat, anchorLon, anchorX, anchorY);
                return true;
            }
        });
    }

    // ------------------------------------------------------------- public API

    public void setStyle(int s) {
        if (s != style) {
            style = s;
            invalidate();
        }
    }

    public int style() {
        return style;
    }

    public void setFollow(boolean f) {
        follow = f;
        if (follow) {
            if (meValid) {
                centerLat = meLat;
                centerLon = meLon;
                invalidate();
            } else if (projection.count() > 0) {
                centerLat = projection.lat(projection.count() - 1);
                centerLon = projection.lon(projection.count() - 1);
                invalidate();
            }
        }
    }

    public boolean follow() {
        return follow;
    }

    /** Track points arrive in WGS-84; they are converted to GCJ-02 only for drawing. */
    public void setTrack(List<TrackRecorder.Point> pts) {
        track.clear();
        if (pts != null) {
            track.addAll(pts);
        }
        // Append-only fast path: convert only the new suffix. Rebuild (allocate a
        // correctly sized buffer!) when the list shrank, was cleared or its tail
        // changed - the old code forgot to allocate in the rebuild branch and
        // threw ArrayIndexOutOfBoundsException on tLat[0].
        projection.update(track, Coord::wgs2gcj);
        int n = projection.count();
        if (follow && n > 0) {
            centerLat = projection.lat(n - 1);
            centerLon = projection.lon(n - 1);
        }
        invalidate();
    }

    public void setMarkers(List<Marker> list) {
        markers.clear();
        if (list != null) {
            markers.addAll(list);
        }
        int n = markers.size();
        mLat = new double[n];
        mLon = new double[n];
        for (int i = 0; i < n; i++) {
            Marker m = markers.get(i);
            double[] g = Coord.wgs2gcj(m.lat, m.lon);
            mLat[i] = g[0];
            mLon[i] = g[1];
        }
        invalidate();
    }

    public void setTapListener(TapListener l) {
        tapListener = l;
    }

    public void setMarkerListener(MarkerListener l) {
        markerListener = l;
    }

    public void setCellTapListener(CellTapListener l) {
        cellTapListener = l;
    }

    // ------------------------------------------------------- 工参 / 我的位置

    /**
     * Hands the map the in-memory 工参 index. The index has already been converted from
     * WGS-84 to GCJ-02 (高德) when it was built, so this layer shares the tiles' system.
     */
    public void setCellData(SiteGeo geo) {
        cellGeo = geo;
        sectors.setGeo(geo);
        invalidate();
    }

    public void setSectorsVisible(boolean on) {
        sectorsOn = on;
        invalidate();
    }

    public boolean sectorsVisible() {
        return sectorsOn;
    }

    public void setSectorNames(boolean on) {
        sectors.setShowNames(on);
        invalidate();
    }

    /** @param index index into the geo arrays from {@link SiteGeo#findCell}, or -1 */
    public void setServingCell(int index, String name) {
        sectors.setServing(index, name);
        invalidate();
    }

    /** @param index index into the geo arrays, or -1 to clear the red selection */
    public void setSelectedCell(int index) {
        if (cellGeo == null || index < 0 || index >= cellGeo.n) {
            index = -1;
        }
        sectors.setSelected(index);
        invalidate();
    }

    public int servingCellIndex() {
        return sectors.servingIndex();
    }

    /** Cells considered by the last frame (0 when the layer is off / zoomed too far out). */
    public int visibleCells() {
        return sectors.count();
    }

    /** @param latWgs / @param lonWgs a GPS (WGS-84) fix; converted to GCJ for drawing */
    public void setMyLocation(double latWgs, double lonWgs, float accuracy, float bearing) {
        double[] g = Coord.wgs2gcj(latWgs, lonWgs);
        meLat = g[0];
        meLon = g[1];
        meAccuracy = accuracy;
        meBearing = bearing;
        meValid = true;
        invalidate();
    }

    public void clearMyLocation() {
        meValid = false;
        invalidate();
    }

    public boolean hasMyLocation() {
        return meValid;
    }

    /** My position in GCJ-02 (the frame both layers are drawn in). */
    public double myLatGcj() {
        return meLat;
    }

    public double myLonGcj() {
        return meLon;
    }

    /** Visible viewport as {minLat, maxLat, minLon, maxLon} in GCJ-02. */
    public double[] viewportGcj() {
        double[] nw = screenToGcj(0, 0);
        double[] se = screenToGcj(getWidth(), getHeight());
        return new double[]{se[0], nw[0], nw[1], se[1]};
    }

    /** GCJ-02 -> screen px. */
    public float[] projectGcj(double lat, double lon) {
        float[] out = new float[2];
        projectGcj(lat, lon, out);
        return out;
    }

    /** GCJ-02 -> screen px without allocating (the sector layer draws a few hundred). */
    void projectGcj(double lat, double lon, float[] out) {
        double left = lonToWx(centerLon, zoom) - getWidth() / 2.0;
        double top = latToWy(centerLat, zoom) - getHeight() / 2.0;
        out[0] = (float) (lonToWx(lon, zoom) - left);
        out[1] = (float) (latToWy(lat, zoom) - top);
    }

    /** @param lat WGS-84 latitude */
    public void centerOn(double lat, double lon) {
        double[] g = Coord.wgs2gcj(lat, lon);
        centerLat = clampLat(g[0]);
        centerLon = g[1];
        invalidate();
    }

    public void setZoom(double z) {
        zoom = clampZoom(z);
        invalidate();
    }

    public double zoom() {
        return zoom;
    }

    /** Map centre in WGS-84 (i.e. comparable with GPS readings). */
    public double centerLat() {
        return Coord.gcj2wgs(centerLat, centerLon)[0];
    }

    public double centerLon() {
        return Coord.gcj2wgs(centerLat, centerLon)[1];
    }

    /** Map centre as drawn, in GCJ-02 (the tiles' own system). */
    public double centerLatGcj() {
        return centerLat;
    }

    public double centerLonGcj() {
        return centerLon;
    }

    public void zoomBy(double d) {
        setZoomKeeping(clampZoom(zoom + d), centerLat, centerLon,
                getWidth() / 2f, getHeight() / 2f);
    }

    /** Fits the recorded track (or the markers) into the viewport. */
    public void fitBounds() {
        if (getWidth() <= 0 || getHeight() <= 0) {
            // SiteMapActivity calls load()/fitBounds() right after setContentView
            // before the first layout.  Fitting to a fake 1x1 viewport gave a bogus
            // initial zoom; defer until we have real dimensions.
            if (!fitPending) {
                fitPending = true;
                post(() -> {
                    fitPending = false;
                    fitBounds();
                });
            }
            return;
        }
        double minLat = 90, maxLat = -90, minLon = 180, maxLon = -180;
        boolean any = false;
        for (int i = 0; i < projection.count(); i++) {
            minLat = Math.min(minLat, projection.lat(i));
            maxLat = Math.max(maxLat, projection.lat(i));
            minLon = Math.min(minLon, projection.lon(i));
            maxLon = Math.max(maxLon, projection.lon(i));
            any = true;
        }
        for (int i = 0; i < mLat.length; i++) {
            minLat = Math.min(minLat, mLat[i]);
            maxLat = Math.max(maxLat, mLat[i]);
            minLon = Math.min(minLon, mLon[i]);
            maxLon = Math.max(maxLon, mLon[i]);
            any = true;
        }
        // 还没有轨迹/标记时，"全景"= 我的位置 + 最近的一批工参小区（不然点了没反应）
        if (!any && meValid) {
            minLat = maxLat = meLat;
            minLon = maxLon = meLon;
            any = true;
            if (cellGeo != null) {
                double dLat = 0.015;
                double dLon = 0.015 / Math.max(0.2, Math.cos(Math.toRadians(meLat)));
                int n = cellGeo.collect(meLat - dLat, meLat + dLat, meLon - dLon, meLon + dLon,
                        meLat, meLon, fitCells.length, fitCells);
                for (int i = 0; i < n; i++) {
                    minLat = Math.min(minLat, cellGeo.lat[fitCells[i]]);
                    maxLat = Math.max(maxLat, cellGeo.lat[fitCells[i]]);
                    minLon = Math.min(minLon, cellGeo.lon[fitCells[i]]);
                    maxLon = Math.max(maxLon, cellGeo.lon[fitCells[i]]);
                }
            } else {
                minLat = meLat - 0.003;
                maxLat = meLat + 0.003;
                minLon = meLon - 0.003;
                maxLon = meLon + 0.003;
            }
        }
        if (!any) {
            return;
        }
        centerLat = clampLat((minLat + maxLat) / 2);
        centerLon = (minLon + maxLon) / 2;
        int w = Math.max(1, getWidth());
        int h = Math.max(1, getHeight());
        double z = MIN_ZOOM;
        for (double candidate = MAX_ZOOM; candidate >= MIN_ZOOM; candidate -= 0.25) {
            double wx = lonToWx(maxLon, candidate) - lonToWx(minLon, candidate);
            double wy = Math.abs(latToWy(maxLat, candidate) - latToWy(minLat, candidate));
            if (wx <= w * 0.8 && wy <= h * 0.8) {
                z = candidate;
                break;
            }
        }
        zoom = clampZoom(z + 0.2);
        invalidate();
    }

    /** Screen position (px) of a WGS-84 coordinate. */
    public float[] project(double lat, double lon) {
        double[] g = Coord.wgs2gcj(lat, lon);
        double left = lonToWx(centerLon, zoom) - getWidth() / 2.0;
        double top = latToWy(centerLat, zoom) - getHeight() / 2.0;
        return new float[]{(float) (lonToWx(g[1], zoom) - left),
                (float) (latToWy(g[0], zoom) - top)};
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        // A view that was detached and attached again (back stack / layout reuse)
        // needs its tile workers back; shutdown() in onDetachedFromWindow is not final.
        loader.restart();
        invalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        loader.shutdown();
    }

    // --------------------------------------------------------------- drawing

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        c.drawColor(0xFF1A1C20);
        int level = (int) Math.floor(zoom);
        if (level < 0) {
            level = 0;
        }
        if (level > 18) {
            level = 18;
        }
        int n = 1 << level;
        double scale = Math.pow(2, zoom - level);
        // Keep the grid in double precision. Adjacent tiles are rounded from the same
        // mathematical edge, so the right edge of one tile and the left edge of the
        // next always resolve to exactly the same integer pixel.
        double tilePx = TILE_PX * (double) densityScale * scale;
        double left = lonToWx(centerLon, zoom) - w / 2.0;
        double top = latToWy(centerLat, zoom) - h / 2.0;

        // Plan the frame: every visible tile is included first (centre-out), then
        // an optional one-tile seam ring while the budget allows. The old hard-coded
        // "49 tiles" counter silently dropped the bottom/right on large screens.
        tilePlan.compute(w, h, left, top, tilePx, n, MAX_DRAW_TILES);
        int centerTx = (int) Math.floor((lonToWx(centerLon, zoom)) / tilePx);
        int centerTy = (int) Math.floor((latToWy(centerLat, zoom)) / tilePx);
        loader.setFocusTile(centerTx, centerTy);
        for (int i = 0; i < tilePlan.count; i++) {
            int tx = tilePlan.tx[i];
            int ty = tilePlan.ty[i];
            int wx = ((tx % n) + n) % n;
            int x0 = (int) Math.floor(tx * tilePx - left + 0.5);
            int y0 = (int) Math.floor(ty * tilePx - top + 0.5);
            int x1 = (int) Math.floor((tx + 1) * tilePx - left + 0.5);
            int y1 = (int) Math.floor((ty + 1) * tilePx - top + 0.5);
            dst.set(x0, y0, x1, y1);
            Bitmap b = loader.get(style, level, wx, ty);
            if (b != null) {
                src.set(0, 0, b.getWidth(), b.getHeight());
                c.drawBitmap(b, src, dst, tilePaint);
            } else {
                c.drawRect(dst, emptyPaint);
            }
        }
        if (loader.hasNetworkError()) {
            String s = "\u5730\u56fe\u9700\u8981\u7f51\u7edc\uff08\u9ad8\u5fb7\u5728\u7ebf\u74e6\u7247\uff09";
            smallPaint.setColor(0xFFFFB020);
            c.drawText(s, (w - smallPaint.measureText(s)) / 2f, h - Ui.dp(getContext(), 16),
                    smallPaint);
            smallPaint.setColor(0xFFB9C0C9);
        }

        // 工参扇形垫在轨迹下面：轨迹是用户最关心的，扇形只当背景信息
        if (sectorsOn && cellGeo != null) {
            sectors.draw(c, projector, (float) zoom, w, h, viewportGcj(),
                    meValid, meLat, meLon);
        }
        drawTrack(c, left, top);
        drawMarkers(c, left, top);
        drawMyLocation(c, left, top);
        drawScaleBar(c, w, h);
        drawAttribution(c, w, h);
        drawZoomHint(c, w);
        if (track.isEmpty() && markers.isEmpty() && !meValid) {
            String s = "\u70b9\u51fb\u300c\u5f00\u59cb\u8bb0\u5f55\u300d\u751f\u6210\u8f68\u8ff9";
            textPaint.setColor(0xCCFFFFFF);
            c.drawText(s, (w - textPaint.measureText(s)) / 2f, h / 2f, textPaint);
        }
    }

    /** 我的位置：蓝色圆点 + 白圈 + 精度光晕，有航向时再加一个箭头。 */
    private void drawMyLocation(Canvas c, double left, double top) {
        if (!meValid) {
            return;
        }
        float[] p = toScreen(meLat, meLon, left, top);
        if (p[0] < -80 || p[0] > getWidth() + 80 || p[1] < -80 || p[1] > getHeight() + 80) {
            return;
        }
        double mpp = 156543.03392 * Math.cos(Math.toRadians(centerLat))
                / Math.pow(2, zoom) / densityScale;
        float halo = meAccuracy > 0 ? (float) (meAccuracy / mpp)
                : Ui.dp(getContext(), 16);
        halo = Math.max(Ui.dp(getContext(), 12), Math.min(Ui.dp(getContext(), 64), halo));
        c.drawCircle(p[0], p[1], halo, meHalo);
        if (meBearing >= 0) {
            c.save();
            c.translate(p[0], p[1]);
            c.rotate(meBearing);
            cone.reset();
            cone.moveTo(0, -Ui.dp(getContext(), 23));
            cone.lineTo(-Ui.dp(getContext(), 5), -Ui.dp(getContext(), 14));
            cone.lineTo(Ui.dp(getContext(), 5), -Ui.dp(getContext(), 14));
            cone.close();
            c.drawPath(cone, meDot);
            c.restore();
        }
        c.drawCircle(p[0], p[1], Ui.dp(getContext(), 8), meRing);
        c.drawCircle(p[0], p[1], Ui.dp(getContext(), 5), meDot);
    }

    private void drawTrack(Canvas c, double left, double top) {
        int converted = projection.count();
        if (converted == 0) {
            return;
        }
        // v1.21: draw every recorded sample as its own coloured dot (no connecting
        // lines).  A dot's fill is always its measured RSRP colour, the same colour
        // as the legend; start/end only add a ring, never replace that measured fill.
        float radius = Ui.dp(getContext(), 6f);
        float ringExtra = Ui.dp(getContext(), 2f);
        int w = getWidth();
        int h = getHeight();
        for (int i = 0; i < converted; i++) {
            float[] p = toScreen(projection.lat(i), projection.lon(i), left, top);
            if (p[0] < -radius || p[0] > w + radius
                    || p[1] < -radius || p[1] > h + radius) {
                continue;
            }
            dotPaint.setStyle(Paint.Style.FILL);
            dotPaint.setColor(colorOf(track.get(i).rsrp));
            c.drawCircle(p[0], p[1], radius, dotPaint);
            if (i == 0 || i == converted - 1) {
                dotPaint.setStyle(Paint.Style.STROKE);
                dotPaint.setStrokeWidth(Ui.dp(getContext(), 1.8f));
                dotPaint.setColor(i == 0 ? 0xFFFFFFFF : 0xFFFFD166);
                c.drawCircle(p[0], p[1], radius + ringExtra, dotPaint);
            }
        }
        dotPaint.setStyle(Paint.Style.FILL);
    }

    private void drawMarkers(Canvas c, double left, double top) {
        for (int i = 0; i < markers.size(); i++) {
            Marker m = markers.get(i);
            float[] p = toScreen(mLat[i], mLon[i], left, top);
            if (p[0] < -40 || p[0] > getWidth() + 40 || p[1] < -40
                    || p[1] > getHeight() + 40) {
                continue;
            }
            dotPaint.setColor(m.color);
            c.drawCircle(p[0], p[1], Ui.dp(getContext(), 5), dotPaint);
            dotPaint.setColor(0x66000000);
            dotPaint.setStyle(Paint.Style.STROKE);
            c.drawCircle(p[0], p[1], Ui.dp(getContext(), 6.5f), dotPaint);
            dotPaint.setStyle(Paint.Style.FILL);
            if (m.label != null && m.label.length() > 0) {
                c.drawText(m.label, p[0] + Ui.dp(getContext(), 7),
                        p[1] + Ui.dp(getContext(), 3), textPaint);
            }
        }
    }

    private void drawScaleBar(Canvas c, int w, int h) {
        // metres per screen pixel: tiles are densityScale times larger than 256 px
        double mpp = 156543.03392 * Math.cos(Math.toRadians(centerLat))
                / Math.pow(2, zoom) / densityScale;
        double target = mpp * (w * 0.25);
        double[] nice = {5, 10, 20, 50, 100, 200, 500, 1000, 2000, 5000, 10000, 20000, 50000,
                100000, 200000};
        double pick = nice[nice.length - 1];
        for (double v : nice) {
            if (v >= target) {
                pick = v;
                break;
            }
        }
        float len = (float) (pick / mpp);
        float y = h - Ui.dp(getContext(), 12);
        float x0 = Ui.dp(getContext(), 12);
        float tick = Ui.dp(getContext(), 3.5f);
        // 两遍描边：黑底白芯，浅色街道图和深色卫星图上都能看清
        scaleLine.setColor(0xCC000000);
        scaleLine.setStrokeWidth(Ui.dp(getContext(), 3.4f));
        c.drawLine(x0, y, x0 + len, y, scaleLine);
        c.drawLine(x0, y - tick, x0, y + tick, scaleLine);
        c.drawLine(x0 + len, y - tick, x0 + len, y + tick, scaleLine);
        scaleLine.setColor(0xFFFFFFFF);
        scaleLine.setStrokeWidth(Ui.dp(getContext(), 1.6f));
        c.drawLine(x0, y, x0 + len, y, scaleLine);
        c.drawLine(x0, y - tick, x0, y + tick, scaleLine);
        c.drawLine(x0 + len, y - tick, x0 + len, y + tick, scaleLine);
        String label = pick >= 1000
                ? String.format(Locale.US, "%.0f km", pick / 1000)
                : String.format(Locale.US, "%.0f m", pick);
        // 距离标尺文字：黑体 + 白描边
        float tx = x0 + len + Ui.dp(getContext(), 5);
        float ty = y + Ui.dp(getContext(), 4f);
        c.drawText(label, tx, ty, scaleStroke);
        c.drawText(label, tx, ty, scaleText);
    }

    private void drawAttribution(Canvas c, int w, int h) {
        String s = "\u00a9 \u9ad8\u5fb7\u5730\u56fe";
        smallPaint.setColor(0x99FFFFFF);
        c.drawText(s, w - smallPaint.measureText(s) - Ui.dp(getContext(), 6),
                h - Ui.dp(getContext(), 4), smallPaint);
        smallPaint.setColor(0xFFB9C0C9);
        String z = "z" + String.format(Locale.US, "%.1f", zoom);
        c.drawText(z, Ui.dp(getContext(), 6), Ui.dp(getContext(), 14), smallPaint);
    }

    private void drawZoomHint(Canvas c, int w) {
        float x = w - Ui.dp(getContext(), 16);
        float y = Ui.dp(getContext(), 18);
        Paint p = smallPaint;
        p.setColor(0xFFFFFFFF);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(Ui.dp(getContext(), 1.4f));
        c.drawLine(x, y + Ui.dp(getContext(), 4), x, y + Ui.dp(getContext(), 16), p);
        p.setStyle(Paint.Style.FILL);
        c.drawText("N", x - smallPaint.measureText("N") / 2f, y, p);
    }

    /** Both arguments are already GCJ-02. */
    private float[] toScreen(double lat, double lon, double left, double top) {
        return new float[]{(float) (lonToWx(lon, zoom) - left),
                (float) (latToWy(lat, zoom) - top)};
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

    private Marker hitMarker(float x, float y) {
        double left = lonToWx(centerLon, zoom) - getWidth() / 2.0;
        double top = latToWy(centerLat, zoom) - getHeight() / 2.0;
        Marker best = null;
        float bestDist = Ui.dp(getContext(), 22);
        for (int i = 0; i < markers.size(); i++) {
            float[] p = toScreen(mLat[i], mLon[i], left, top);
            float d = (float) Math.hypot(p[0] - x, p[1] - y);
            if (d < bestDist) {
                bestDist = d;
                best = markers.get(i);
            }
        }
        return best;
    }

    // -------------------------------------------------------------- gestures

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        scaler.onTouchEvent(e);
        gestures.onTouchEvent(e);
        return true;
    }

    private void panBy(float dx, float dy) {
        double left = lonToWx(centerLon, zoom) - getWidth() / 2.0 + dx;
        double top = latToWy(centerLat, zoom) - getHeight() / 2.0 + dy;
        centerLon = wxToLon(left + getWidth() / 2.0, zoom);
        centerLat = clampLat(wyToLat(top + getHeight() / 2.0, zoom));
        follow = false;
        invalidate();
    }

    /** @param lat/@param lon are GCJ-02, like everything else in here. */
    private void setZoomKeeping(double newZoom, double lat, double lon, float fx, float fy) {
        zoom = clampZoom(newZoom);
        double wx = lonToWx(lon, zoom);
        double wy = latToWy(lat, zoom);
        double left = wx - fx;
        double top = wy - fy;
        centerLon = wxToLon(left + getWidth() / 2.0, zoom);
        centerLat = clampLat(wyToLat(top + getHeight() / 2.0, zoom));
        invalidate();
    }

    // ------------------------------------------------------------------ math

    /** Returns WGS-84, so the caller can compare with GPS / write it to a file. */
    private double[] screenToLatLon(float x, float y) {
        double[] gcj = screenToGcj(x, y);
        return Coord.gcj2wgs(gcj[0], gcj[1]);
    }

    /** Returns GCJ-02 for internal use (anchors, zoom focus). */
    private double[] screenToGcj(float x, float y) {
        double left = lonToWx(centerLon, zoom) - getWidth() / 2.0;
        double top = latToWy(centerLat, zoom) - getHeight() / 2.0;
        return new double[]{wyToLat(top + y, zoom), wxToLon(left + x, zoom)};
    }

    private static double clampZoom(double z) {
        return Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, z));
    }

    private static double clampLat(double lat) {
        return Math.max(-85.0, Math.min(85.0, lat));
    }

    private double worldSize(double z) {
        return TILE_PX * densityScale * Math.pow(2, z);
    }

    private double lonToWx(double lon, double z) {
        return (lon + 180.0) / 360.0 * worldSize(z);
    }

    private double latToWy(double lat, double z) {
        double s = Math.sin(Math.toRadians(clampLat(lat)));
        s = Math.max(-0.9999, Math.min(0.9999, s));
        double y = 0.5 - Math.log((1 + s) / (1 - s)) / (4 * Math.PI);
        return y * worldSize(z);
    }

    private double wxToLon(double wx, double z) {
        return wx / worldSize(z) * 360.0 - 180.0;
    }

    private double wyToLat(double wy, double z) {
        double n = Math.PI - 2.0 * Math.PI * wy / worldSize(z);
        return Math.toDegrees(Math.atan(Math.sinh(n)));
    }

    // ------------------------------------------------------- pure-Java helpers

    /**
     * Incremental WGS-84 -> map-coordinate cache for the recorded track.
     *
     * <p>It never touches Android types, so the append / shrink / clear / tail-change
     * cases (the P0-1 ArrayIndexOutOfBoundsException) run as host unit tests.
     * {@code update} must be given the same {@code pts} list semantics as
     * {@link #setTrack}: the list is the full current track.
     */
    static final class TrackProjection {
        interface Mapper {
            double[] map(double wgsLat, double wgsLon);
        }

        private double[] lat = new double[0];
        private double[] lon = new double[0];
        private int count;
        private double lastLat = Double.NaN;
        private double lastLon = Double.NaN;
        /** Identity of the last input point, so clear+refill with the same count is rebuilt. */
        private TrackRecorder.Point lastSource;

        int count() {
            return count;
        }

        double lat(int i) {
            return lat[i];
        }

        double lon(int i) {
            return lon[i];
        }

        int capacity() {
            return lat.length;
        }

        void update(List<TrackRecorder.Point> pts, Mapper mapper) {
            int n = pts == null ? 0 : pts.size();
            int old = count;
            boolean rebuild = n < old || n == 0;
            if (!rebuild && old > 0) {
                TrackRecorder.Point last = pts.get(old - 1);
                rebuild = last != lastSource || last.lat != lastLat || last.lon != lastLon;
            }
            if (rebuild) {
                // Always allocate room for the rebuilt list; the old bug allocated
                // zero-length arrays here and then wrote tLat[0].
                lat = new double[Math.max(n, 16)];
                lon = new double[Math.max(n, 16)];
                count = 0;
                lastSource = null;
            } else if (n > lat.length) {
                int cap = Math.max(n, Math.max(16, lat.length * 2));
                lat = Arrays.copyOf(lat, cap);
                lon = Arrays.copyOf(lon, cap);
            }
            for (int i = count; i < n; i++) {
                TrackRecorder.Point p = pts.get(i);
                double[] g = mapper.map(p.lat, p.lon);
                lat[i] = g[0];
                lon[i] = g[1];
            }
            count = n;
            if (n > 0) {
                TrackRecorder.Point last = pts.get(n - 1);
                lastSource = last;
                lastLat = last.lat;
                lastLon = last.lon;
            } else {
                lastSource = null;
                lastLat = Double.NaN;
                lastLon = Double.NaN;
            }
        }
    }

    /**
     * One frame's tile list (logical tile coordinates; x wraps around the world).
     * Visible tiles come first, ordered centre-out, so the tile loader's bounded
     * queue always works on what the user can actually see. The one-tile seam ring
     * is only added while {@code count < maxTiles}.
     */
    static final class TilePlan {
        private static final double EPS = 1e-6;
        int count;
        int visibleCount;
        int[] tx = new int[0];
        int[] ty = new int[0];
        private double[] weight = new double[0];

        void compute(int w, int h, double left, double top, double tilePx, int n, int maxTiles) {
            count = 0;
            visibleCount = 0;
            if (w <= 0 || h <= 0 || tilePx <= 0 || n <= 0 || maxTiles <= 0) {
                return;
            }
            int vx0 = (int) Math.floor(left / tilePx);
            int vx1 = (int) Math.floor((left + w - EPS) / tilePx);
            int vy0 = (int) Math.floor(top / tilePx);
            int vy1 = (int) Math.floor((top + h - EPS) / tilePx);
            int ry0 = Math.max(0, vy0);
            int ry1 = Math.min(n - 1, vy1);
            if (vx1 < vx0 || ry1 < ry0) {
                return;
            }
            int cols = vx1 - vx0 + 1;
            int rows = ry1 - ry0 + 1;
            if ((long) cols * rows > maxTiles) {
                // Extreme viewport (absurd window/density): keep the visible tiles
                // nearest the centre, up to the cap. Never spend the budget on the ring.
                int ccx = vx0 + cols / 2;
                int ccy = ry0 + rows / 2;
                int maxR = Math.max(cols, rows);
                for (int r = 0; r <= maxR && count < maxTiles; r++) {
                    for (int dy = -r; dy <= r && count < maxTiles; dy++) {
                        for (int dx = -r; dx <= r && count < maxTiles; dx++) {
                            if (Math.max(Math.abs(dx), Math.abs(dy)) != r) {
                                continue;
                            }
                            int x = ccx + dx;
                            int y = ccy + dy;
                            if (x < vx0 || x > vx1 || y < ry0 || y > ry1) {
                                continue;
                            }
                            append(x, y, 0);
                        }
                    }
                }
                visibleCount = count;
                return;
            }
            double cx = w / 2.0;
            double cy = h / 2.0;
            ensure(cols * rows);
            for (int y = ry0; y <= ry1; y++) {
                for (int x = vx0; x <= vx1; x++) {
                    double dx = (x + 0.5) * tilePx - left - cx;
                    double dy = (y + 0.5) * tilePx - top - cy;
                    append(x, y, dx * dx + dy * dy);
                }
            }
            // Centre-out order: insertion sort by distance (already nearly sorted by rows).
            for (int i = 1; i < count; i++) {
                int x = tx[i];
                int y = ty[i];
                double k = weight[i];
                int j = i - 1;
                while (j >= 0 && weight[j] > k) {
                    tx[j + 1] = tx[j];
                    ty[j + 1] = ty[j];
                    weight[j + 1] = weight[j];
                    j--;
                }
                tx[j + 1] = x;
                ty[j + 1] = y;
                weight[j + 1] = k;
            }
            visibleCount = count;
            // One extra ring outside the viewport, clipped by the view; it prevents
            // hairlines when the grid is shifted. Only added with spare budget.
            int ringX0 = vx0 - 1;
            int ringX1 = vx1 + 1;
            int ringY0 = Math.max(0, vy0 - 1);
            int ringY1 = Math.min(n - 1, vy1 + 1);
            for (int y = ringY0; y <= ringY1 && count < maxTiles; y++) {
                for (int x = ringX0; x <= ringX1 && count < maxTiles; x++) {
                    if (y >= ry0 && y <= ry1 && x >= vx0 && x <= vx1) {
                        continue;
                    }
                    append(x, y, Double.MAX_VALUE);
                }
            }
        }

        private void ensure(int need) {
            if (tx.length >= need) {
                return;
            }
            int cap = Math.max(need, Math.max(16, tx.length * 2));
            tx = Arrays.copyOf(tx, cap);
            ty = Arrays.copyOf(ty, cap);
            weight = Arrays.copyOf(weight, cap);
        }

        private void append(int x, int y, double w) {
            if (count >= tx.length) {
                ensure(count + 1);
            }
            tx[count] = x;
            ty[count] = y;
            weight[count] = w;
            count++;
        }

        boolean contains(int x, int y) {
            for (int i = 0; i < count; i++) {
                if (tx[i] == x && ty[i] == y) {
                    return true;
                }
            }
            return false;
        }
    }
}
