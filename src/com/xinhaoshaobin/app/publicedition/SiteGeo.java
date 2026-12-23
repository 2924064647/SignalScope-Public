package com.xinhaoshaobin.app.publicedition;

import java.util.Arrays;
import java.util.List;

/** In-memory index built from the currently visible imported-工参 layers. */
final class SiteGeo {
    private static final double GRID = 0.02;
    private static final int MAX_COLLECT = 512;
    /** Dense grid budget (ints).  Wide imports fall back to a linear scan. */
    private static final long MAX_GRID_CELLS = 4_000_000L;

    final int n;
    final double[] lat;
    final double[] lon;
    final long[] cellId;
    final int[] pci;
    final int[] az;
    final long[] node;
    final byte[] tech;
    final String[] name;

    private final double lat0, lon0, step;
    private final int nLat, nLon;
    private final int[] head, next;
    private final float[] dist = new float[MAX_COLLECT];

    SiteGeo(int n, double[] lat, double[] lon, long[] cellId, int[] pci, int[] az,
            long[] node, byte[] tech, String[] name) {
        this.n = n; this.lat = lat; this.lon = lon; this.cellId = cellId; this.pci = pci;
        this.az = az; this.node = node; this.tech = tech; this.name = name;
        double minLat = 90, maxLat = -90, minLon = 180, maxLon = -180;
        for (int i = 0; i < n; i++) {
            minLat = Math.min(minLat, lat[i]); maxLat = Math.max(maxLat, lat[i]);
            minLon = Math.min(minLon, lon[i]); maxLon = Math.max(maxLon, lon[i]);
        }
        step = GRID; lat0 = minLat - step * 2; lon0 = minLon - step * 2;
        nLat = Math.max(1, (int) Math.ceil((maxLat - lat0) / step) + 2);
        nLon = Math.max(1, (int) Math.ceil((maxLon - lon0) / step) + 2);
        long cells = (long) nLat * nLon;
        if (cells <= MAX_GRID_CELLS) {
            head = new int[(int) cells];
            Arrays.fill(head, -1);
            next = new int[n];
            for (int i = 0; i < n; i++) {
                int b = bucket(lat[i], lon[i]); next[i] = head[b]; head[b] = i;
            }
        } else {
            // A global/wide CSV (or one stray coordinate) would otherwise allocate
            // hundreds of MB for the dense 0.02-degree grid and kill the process.
            // Correctness is preserved by scanning the arrays linearly instead.
            head = null;
            next = null;
        }
    }

    static SiteGeo empty() {
        return new SiteGeo(0, new double[0], new double[0], new long[0], new int[0],
                new int[0], new long[0], new byte[0], new String[0]);
    }

    static SiteGeo fromSites(List<Site> sites) {
        int c = 0;
        for (Site s : sites) if (s.hasPosition()) c++;
        double[] la = new double[c], lo = new double[c];
        long[] ci = new long[c], nd = new long[c];
        int[] pc = new int[c], az = new int[c];
        byte[] te = new byte[c]; String[] nm = new String[c];
        int n = 0;
        for (Site s : sites) {
            if (!s.hasPosition()) continue;
            double[] g = Coord.wgs2gcj(s.lat, s.lon);
            la[n] = g[0]; lo[n] = g[1]; ci[n] = s.cellid; pc[n] = s.pci;
            az[n] = s.azimuth < 0 ? -1 : ((s.azimuth % 360) + 360) % 360;
            nd[n] = s.enodeb; te[n] = (byte) (Site.isNr(s.tech) ? 1 : 0);
            nm[n] = s.name == null || s.name.length() == 0 ? null : s.name;
            n++;
        }
        return new SiteGeo(n, la, lo, ci, pc, az, nd, te, nm);
    }

    boolean isNr(int i) { return tech[i] == 1; }

    String nameOf(int i) { return i >= 0 && i < n ? name[i] : null; }

    private int bucketLat(double la) {
        int y = (int) Math.floor((la - lat0) / step);
        return y < 0 ? 0 : y >= nLat ? nLat - 1 : y;
    }

    private int bucketLon(double lo) {
        int x = (int) Math.floor((lo - lon0) / step);
        return x < 0 ? 0 : x >= nLon ? nLon - 1 : x;
    }

    private int bucket(double la, double lo) { return bucketLat(la) * nLon + bucketLon(lo); }

    int collect(double minLat, double maxLat, double minLon, double maxLon,
                double cLat, double cLon, int max, int[] out) {
        if (n == 0 || max <= 0) return 0;
        if (max > MAX_COLLECT) max = MAX_COLLECT;
        int y0 = bucketLat(minLat), y1 = bucketLat(maxLat);
        int x0 = bucketLon(minLon), x1 = bucketLon(maxLon);
        double kx = Math.cos(Math.toRadians(cLat)), kx2 = kx * kx;
        int count = 0;
        if (head == null) {
            for (int i = 0; i < n; i++) {
                double la = lat[i], lo = lon[i];
                if (la < minLat || la > maxLat || lo < minLon || lo > maxLon) continue;
                float d = (float) ((la - cLat) * (la - cLat)
                        + (lo - cLon) * (lo - cLon) * kx2);
                if (count < max) {
                    int p = count;
                    while (p > 0 && dist[p - 1] > d) {
                        dist[p] = dist[p - 1]; out[p] = out[p - 1]; p--;
                    }
                    dist[p] = d; out[p] = i; count++;
                } else if (d < dist[count - 1]) {
                    int p = count - 1;
                    while (p > 0 && dist[p - 1] > d) {
                        dist[p] = dist[p - 1]; out[p] = out[p - 1]; p--;
                    }
                    dist[p] = d; out[p] = i;
                }
            }
            return count;
        }
        for (int y = y0; y <= y1; y++) {
            int row = y * nLon;
            for (int x = x0; x <= x1; x++) {
                for (int i = head[row + x]; i >= 0; i = next[i]) {
                    double la = lat[i], lo = lon[i];
                    if (la < minLat || la > maxLat || lo < minLon || lo > maxLon) continue;
                    float d = (float) ((la - cLat) * (la - cLat) + (lo - cLon) * (lo - cLon) * kx2);
                    if (count < max) {
                        int p = count;
                        while (p > 0 && dist[p - 1] > d) { dist[p] = dist[p - 1]; out[p] = out[p - 1]; p--; }
                        dist[p] = d; out[p] = i; count++;
                    } else if (d < dist[count - 1]) {
                        int p = count - 1;
                        while (p > 0 && dist[p - 1] > d) { dist[p] = dist[p - 1]; out[p] = out[p - 1]; p--; }
                        dist[p] = d; out[p] = i;
                    }
                }
            }
        }
        return count;
    }

    /**
     * Indices of up to {@code max} other cells, sorted by straight-line distance from
     * {@code self}.  Ties use cellId then index so repeated taps show a stable list.
     */
    int[] nearest(int self, int max) {
        if (n < 2 || self < 0 || self >= n || max <= 0) {
            return new int[0];
        }
        int k = Math.min(max, n - 1);
        int[] out = new int[k];
        double[] dist = new double[k];
        int count = 0;
        for (int i = 0; i < n; i++) {
            if (i == self) continue;
            double d = Site.distanceMeters(lat[self], lon[self], lat[i], lon[i]);
            if (count == k && closer(d, cellId[i], i, dist[k - 1], cellId[out[k - 1]],
                    out[k - 1]) >= 0) {
                continue;
            }
            int at = count < k ? count : k - 1;
            while (at > 0 && closer(d, cellId[i], i, dist[at - 1], cellId[out[at - 1]],
                    out[at - 1]) < 0) {
                dist[at] = dist[at - 1];
                out[at] = out[at - 1];
                at--;
            }
            dist[at] = d;
            out[at] = i;
            if (count < k) count++;
        }
        return count == k ? out : Arrays.copyOf(out, count);
    }

    /** Negative when (da, ida, ia) should come before (db, idb, ib). */
    private static int closer(double da, long ida, int ia, double db, long idb, int ib) {
        int c = Double.compare(da, db);
        if (c != 0) return c;
        c = Long.compare(ida, idb);
        if (c != 0) return c;
        return Integer.compare(ia, ib);
    }

    /**
     * Match the serving cell within the currently visible geo index.
     *
     * Exact tech+cellId matches win; when the PCI is known it must agree. A cellId that
     * maps to several distinct PCIs is ambiguous and returns -1 instead of the first row.
     * The PCI fallback requires the eNodeB/gNodeB derived from cellId to match as well:
     * the old {@code node[i] == -1} wildcard let a row with an unknown node match any
     * serving cell of the same PCI (PCI is reused every few kilometres).
     */
    int findCell(String tech, long cellId, int pci) {
        if (n == 0) return -1;
        boolean nr = Site.isNr(tech);
        boolean lte = Site.isLte(tech);
        if (!nr && !lte) return -1;
        byte t = (byte) (nr ? 1 : 0);
        if (cellId > 0) {
            int first = -1;
            int firstPci = -1;
            boolean ambiguous = false;
            for (int i = 0; i < n; i++) {
                if (this.tech[i] != t || this.cellId[i] != cellId) continue;
                if (pci >= 0 && this.pci[i] == pci) return i;
                if (first < 0) {
                    first = i;
                    firstPci = this.pci[i];
                } else if (this.pci[i] != firstPci) {
                    ambiguous = true;
                }
            }
            if (first >= 0 && !ambiguous) return first;
            if (ambiguous) return -1;
        }
        long nd = cellId > 0 ? (nr ? cellId >> 12 : cellId >> 8) : -1;
        if (pci >= 0 && nd > 0) {
            int found = -1;
            for (int i = 0; i < n; i++) {
                if (this.tech[i] != t || this.pci[i] != pci || node[i] != nd) continue;
                if (found < 0) {
                    found = i;
                } else if (this.cellId[i] != this.cellId[found]) {
                    return -1; // several cells share this PCI/eNodeB: do not guess
                }
            }
            return found;
        }
        return -1;
    }
}
