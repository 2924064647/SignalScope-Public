package com.xinhaoshaobin.app.publicedition;

/**
 * Pure geometry/hit rules for the map's 工参 sectors.
 *
 * <p>The old hit test tried to compare the absolute angular difference but misplaced the
 * abs() in the expression, so negative differences always passed the wedge test.  Those
 * candidates were then chosen by distance from the click to the sector origin, which made
 * a click inside one wedge open a different, overlapping cell.  These helpers keep the
 * wedge test explicit and handle wrap-around through 0°/360°.</p>
 */
final class SectorHit {
    /** Half of the 65° horizontal lobe used when drawing. */
    static final float HALF_ANGLE = 32.5f;
    /** Unknown-azimuth cells are drawn as a small dot of this fraction of the radius. */
    static final float DOT_FACTOR = 0.42f;

    private SectorHit() {
    }

    /** Draw radius (and the matching wedge radius) for a normal, serving or selected cell. */
    static float outerRadius(float baseRadius, boolean serving, boolean selected) {
        return baseRadius * (serving || selected ? 1.2f : 1f);
    }

    /** Smaller means painted earlier / underneath.  Must match SectorLayer's draw order. */
    static int drawOrder(boolean nr, boolean serving, boolean selected) {
        if (selected) return 3;
        if (serving) return 2;
        return nr ? 1 : 0;
    }

    /**
     * True when the tap offset (dx, dy) from the sector origin lies in the sector shape.
     *
     * @param outerRadius drawn radius in px
     * @param azimuth     0=north, clockwise; &lt;0 means unknown (drawn as a dot)
     * @param innerRadius around the origin every wedge includes the tap (they overlap there)
     * @param slopRadius  extra radius used only by the tolerant second pass
     * @param slopAngle   extra half-angle used only by the tolerant second pass
     */
    static boolean contains(float dx, float dy, float outerRadius, int azimuth,
                            float innerRadius, float slopRadius, float slopAngle) {
        double d2 = (double) dx * dx + (double) dy * dy;
        if (azimuth < 0) {
            float r = Math.max(outerRadius * DOT_FACTOR, innerRadius) + slopRadius;
            return d2 <= (double) r * r;
        }
        double rr = outerRadius + slopRadius;
        if (d2 > rr * rr) return false;
        if (d2 <= (double) innerRadius * innerRadius) return true;
        return angleDifference(dx, dy, azimuth) <= HALF_ANGLE + slopAngle;
    }

    /** Absolute angular distance in degrees between the tap direction and the bisector (0..180). */
    static float angleDifference(float dx, float dy, int azimuth) {
        double ang = Math.toDegrees(Math.atan2(dx, -dy));
        double diff = (ang - azimuth) % 360.0;
        if (diff < 0) diff += 360.0;
        if (diff > 180.0) diff = 360.0 - diff;
        return (float) diff;
    }
}
