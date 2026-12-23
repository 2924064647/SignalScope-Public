package com.xinhaoshaobin.app.publicedition;

import java.util.ArrayList;
import java.util.List;

/**
 * Host tests for P0-1: the incremental track projection cache.
 *
 * <p>Covers every branch that used to throw or lose coordinates: initial fill,
 * append-only fast path, shrink (clear + fewer points), same-count tail change,
 * clear then append, and clear + refill with new Point objects.
 */
public final class TrackProjectionTest {
    private static int checks;

    private static void check(String what, boolean ok) {
        checks++;
        if (!ok) throw new AssertionError(what);
    }

    private static TrackRecorder.Point pt(double lat, double lon) {
        TrackRecorder.Point p = new TrackRecorder.Point();
        p.lat = lat;
        p.lon = lon;
        p.time = (long) (lat * 1000 + lon);
        return p;
    }

    public static void main(String[] args) {
        int[] mappers = {0};
        TileMapView.TrackProjection.Mapper mapper = (lat, lon) -> {
            mappers[0]++;
            return new double[]{lat + 100.0, lon + 200.0};
        };
        TileMapView.TrackProjection proj = new TileMapView.TrackProjection();
        List<TrackRecorder.Point> track = new ArrayList<>();
        track.add(pt(1, 2));
        track.add(pt(3, 4));
        proj.update(track, mapper);
        check("initial count", proj.count() == 2);
        check("initial converted lat", proj.lat(0) == 101.0 && proj.lat(1) == 103.0);
        check("initial converted lon", proj.lon(0) == 202.0 && proj.lon(1) == 204.0);
        check("initial maps both", mappers[0] == 2);
        check("initial capacity allocated", proj.capacity() >= 2);

        // Append-only fast path converts only the new suffix.
        track.add(pt(5, 6));
        proj.update(track, mapper);
        check("append count", proj.count() == 3);
        check("append maps only new point", mappers[0] == 3);
        check("append projected suffix", proj.lat(2) == 105.0 && proj.lon(2) == 206.0);
        check("append keeps prefix", proj.lat(0) == 101.0 && proj.lon(1) == 204.0);

        // Re-sending the same snapshot (same point objects, as rec.points() produces)
        // must not re-map anything.
        proj.update(new ArrayList<>(track), mapper);
        check("unchanged snapshot is a no-op", mappers[0] == 3);
        check("unchanged snapshot count", proj.count() == 3);

        // Shrink (clear + fewer points): the exact P0-1 crash branch. It must allocate
        // a real buffer and map the remaining points.
        List<TrackRecorder.Point> shrunk = new ArrayList<>(track.subList(0, 1));
        proj.update(shrunk, mapper);
        check("shrink count", proj.count() == 1);
        check("shrink maps the remaining point", mappers[0] == 4);
        check("shrink values", proj.lat(0) == 101.0 && proj.lon(0) == 202.0);

        // Append after shrink maps only the new point.
        List<TrackRecorder.Point> two = new ArrayList<>();
        two.add(track.get(0));
        two.add(pt(9, 9));
        proj.update(two, mapper);
        check("append after shrink count", proj.count() == 2);
        check("append after shrink maps one", mappers[0] == 5);
        check("append after shrink value", proj.lat(1) == 109.0 && proj.lon(1) == 209.0);

        // Same count, changed tail: must rebuild all points, not reuse the old tail.
        List<TrackRecorder.Point> tailChanged = new ArrayList<>();
        tailChanged.add(two.get(0));
        tailChanged.add(pt(30, 40));
        proj.update(tailChanged, mapper);
        check("tail change count", proj.count() == 2);
        check("tail change rebuilds both", mappers[0] == 7);
        check("tail change value", proj.lat(1) == 130.0 && proj.lon(1) == 240.0);
        check("tail change prefix", proj.lat(0) == 101.0);

        // Empty track resets; later append must allocate room again (n==0 then n>0).
        proj.update(new ArrayList<>(), mapper);
        check("clear count", proj.count() == 0);
        List<TrackRecorder.Point> one = new ArrayList<>();
        one.add(pt(7, 8));
        proj.update(one, mapper);
        check("append after clear works", proj.count() == 1);
        check("append after clear value", proj.lat(0) == 107.0 && proj.lon(0) == 208.0);

        // Clear + refill with the same COUNT and same coordinates but new Point objects
        // (a fresh recording run) must rebuild, not reuse stale conversions.
        List<TrackRecorder.Point> first = new ArrayList<>();
        first.add(pt(1, 2));
        first.add(pt(3, 4));
        TileMapView.TrackProjection p2 = new TileMapView.TrackProjection();
        int[] calls2 = {0};
        TileMapView.TrackProjection.Mapper m2 = (lat, lon) -> {
            calls2[0]++;
            return new double[]{lat + 1.0, lon + 1.0};
        };
        p2.update(first, m2);
        check("refill baseline maps 2", calls2[0] == 2);
        List<TrackRecorder.Point> refill = new ArrayList<>();
        refill.add(pt(1, 2));
        refill.add(pt(3, 4));
        p2.update(refill, m2);
        check("new objects same count rebuild", calls2[0] == 4);
        check("refill values", p2.lat(0) == 2.0 && p2.lat(1) == 4.0);

        // Growth beyond the initial capacity converts only the new suffix and keeps data.
        TileMapView.TrackProjection p3 = new TileMapView.TrackProjection();
        int[] calls3 = {0};
        TileMapView.TrackProjection.Mapper m3 = (lat, lon) -> {
            calls3[0]++;
            return new double[]{lat, lon};
        };
        List<TrackRecorder.Point> many = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            many.add(pt(i, i * 2.0));
            p3.update(many, m3);
        }
        check("growing append maps once per point", calls3[0] == 40);
        check("growing count", p3.count() == 40);
        check("growing last value", p3.lat(39) == 39.0 && p3.lon(39) == 78.0);
        check("growing first value", p3.lat(0) == 0.0 && p3.lon(0) == 0.0);
        check("capacity grew beyond 40", p3.capacity() >= 40);

        // Repeated clear + append cycles never throw and keep the right value.
        for (int round = 0; round < 3; round++) {
            p3.update(new ArrayList<>(), m3);
            List<TrackRecorder.Point> oneMore = new ArrayList<>();
            oneMore.add(pt(50 + round, 60 + round));
            p3.update(oneMore, m3);
            check("cycle " + round + " count", p3.count() == 1);
            check("cycle " + round + " value", p3.lat(0) == 50.0 + round
                    && p3.lon(0) == 60.0 + round);
        }

        System.out.println("TRACK PROJECTION TESTS PASSED (" + checks + " checks)");
    }
}
