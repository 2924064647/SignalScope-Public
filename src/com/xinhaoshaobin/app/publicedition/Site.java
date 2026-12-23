package com.xinhaoshaobin.app.publicedition;

import java.util.Locale;

/** One row of an engineering-parameter (工参) CSV. */
final class Site {

    String name = "";
    long enodeb = -1;
    long cellid = -1;
    int pci = -1;
    int arfcn = -1;
    String band = "";
    double lat;
    double lon;
    int azimuth = Integer.MIN_VALUE;
    String tech = "";
    long layerId = -1;

    static boolean isNr(String t) {
        if (t == null) return false;
        String u = t.toUpperCase(Locale.US);
        return u.contains("NR") || u.contains("5G");
    }

    static boolean isLte(String t) {
        if (t == null) return false;
        String u = t.toUpperCase(Locale.US);
        return u.contains("LTE") || u.contains("4G");
    }

    static String normalizeTech(String raw) {
        if (isNr(raw)) return "NR";
        if (isLte(raw)) return "LTE";
        return raw == null ? "" : raw.trim();
    }

    boolean hasPosition() {
        return hasPosition(lat, lon);
    }

    /** Valid WGS-84 coordinates: finite, not the -9999 sentinel, and within range. */
    static boolean hasPosition(double lat, double lon) {
        return Double.isFinite(lat) && Double.isFinite(lon)
                && lat != -9999 && lon != -9999
                && Math.abs(lat) <= 90 && Math.abs(lon) <= 180;
    }

    String shortName() {
        if (name != null && name.length() > 0) {
            return name;
        }
        if (cellid > 0) {
            return "Cell " + cellid;
        }
        return "PCI " + pci;
    }

    String detail() {
        StringBuilder sb = new StringBuilder();
        if (tech != null && tech.length() > 0) {
            sb.append(tech).append("  ");
        }
        if (band != null && band.length() > 0) {
            sb.append(band).append("  ");
        }
        if (pci >= 0) {
            sb.append("PCI ").append(pci).append("  ");
        }
        if (arfcn > 0) {
            sb.append('#').append(arfcn).append("  ");
        }
        if (enodeb >= 0) {
            boolean nr = tech != null && tech.toUpperCase(Locale.US).contains("NR");
            sb.append(nr ? "gNB " : "eNB ").append(enodeb).append("  ");
        }
        if (cellid > 0) {
            sb.append("CI ").append(cellid);
        }
        return sb.toString().trim();
    }

    static double distanceMeters(double lat1, double lon1, double lat2, double lon2) {
        double r = 6371000;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * r * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    static int bearingDegrees(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1);
        double p2 = Math.toRadians(lat2);
        double dl = Math.toRadians(lon2 - lon1);
        double y = Math.sin(dl) * Math.cos(p2);
        double x = Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dl);
        return (int) ((Math.toDegrees(Math.atan2(y, x)) + 360) % 360);
    }

    static String distanceText(double m) {
        if (m < 1000) {
            return String.format(Locale.US, "%.0f m", m);
        }
        return String.format(Locale.US, "%.2f km", m / 1000);
    }
}
