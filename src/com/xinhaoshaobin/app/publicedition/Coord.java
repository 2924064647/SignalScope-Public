package com.xinhaoshaobin.app.publicedition;

/**
 * WGS-84 <-> GCJ-02 (高德/国测局"火星坐标").
 *
 * GPS and Android's LocationManager report WGS-84; AutoNavi (and every other Chinese
 * map provider) renders GCJ-02. Drawing raw GPS coordinates on an AMap tile puts the
 * track ~300-500 m away from where it really is, so the map layer converts on the fly
 * while the recorded/exported data stays WGS-84.
 */
final class Coord {

    private static final double PI = 3.1415926535897932384626;
    private static final double A = 6378245.0;              // Krasovsky 1940 semi-major
    private static final double EE = 0.00669342162296594323; // and its eccentricity

    private Coord() {
    }

    /** GCJ-02 is only defined inside China; outside, both systems are treated as equal. */
    static boolean outOfChina(double lat, double lon) {
        return lon < 72.004 || lon > 137.8347 || lat < 0.8293 || lat > 55.8271;
    }

    /** WGS-84 (GPS) -> GCJ-02 (what the map tiles use). */
    static double[] wgs2gcj(double lat, double lon) {
        if (outOfChina(lat, lon)) {
            return new double[]{lat, lon};
        }
        double dLat = transformLat(lon - 105.0, lat - 35.0);
        double dLon = transformLon(lon - 105.0, lat - 35.0);
        double radLat = lat / 180.0 * PI;
        double magic = Math.sin(radLat);
        magic = 1 - EE * magic * magic;
        double sqrtMagic = Math.sqrt(magic);
        dLat = (dLat * 180.0) / ((A * (1 - EE)) / (magic * sqrtMagic) * PI);
        dLon = (dLon * 180.0) / (A / sqrtMagic * Math.cos(radLat) * PI);
        return new double[]{lat + dLat, lon + dLon};
    }

    /** GCJ-02 -> WGS-84, solved iteratively (the forward transform has no closed inverse). */
    static double[] gcj2wgs(double lat, double lon) {
        if (outOfChina(lat, lon)) {
            return new double[]{lat, lon};
        }
        double wgLat = lat;
        double wgLon = lon;
        for (int i = 0; i < 6; i++) {
            double[] g = wgs2gcj(wgLat, wgLon);
            wgLat += lat - g[0];
            wgLon += lon - g[1];
        }
        return new double[]{wgLat, wgLon};
    }

    private static double transformLat(double x, double y) {
        double ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y
                + 0.2 * Math.sqrt(Math.abs(x));
        ret += (20.0 * Math.sin(6.0 * x * PI) + 20.0 * Math.sin(2.0 * x * PI)) * 2.0 / 3.0;
        ret += (20.0 * Math.sin(y * PI) + 40.0 * Math.sin(y / 3.0 * PI)) * 2.0 / 3.0;
        ret += (160.0 * Math.sin(y / 12.0 * PI) + 320.0 * Math.sin(y * PI / 30.0)) * 2.0 / 3.0;
        return ret;
    }

    private static double transformLon(double x, double y) {
        double ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y
                + 0.1 * Math.sqrt(Math.abs(x));
        ret += (20.0 * Math.sin(6.0 * x * PI) + 20.0 * Math.sin(2.0 * x * PI)) * 2.0 / 3.0;
        ret += (20.0 * Math.sin(x * PI) + 40.0 * Math.sin(x / 3.0 * PI)) * 2.0 / 3.0;
        ret += (150.0 * Math.sin(x / 12.0 * PI) + 300.0 * Math.sin(x / 30.0 * PI)) * 2.0 / 3.0;
        return ret;
    }

    /** Ground distance (m) between a WGS point and its GCJ counterpart. */
    static double offsetMeters(double lat, double lon) {
        double[] g = wgs2gcj(lat, lon);
        return Site.distanceMeters(lat, lon, g[0], g[1]);
    }
}