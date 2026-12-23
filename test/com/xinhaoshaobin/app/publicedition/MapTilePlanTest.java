package com.xinhaoshaobin.app.publicedition;

/**
 * Host tests for P2-20 (tile plan includes every visible tile; the old fixed
 * 49-tile budget left the bottom/right of high-resolution screens blank) and
 * P2-18 (per-tile exponential backoff).
 */
public final class MapTilePlanTest {
    private static int checks;

    private static void check(String what, boolean ok) {
        checks++;
        if (!ok) throw new AssertionError(what);
    }

    private static boolean inPlan(TileMapView.TilePlan p, int x, int y) {
        return p.contains(x, y);
    }

    public static void main(String[] args) {
        // High-resolution tablet at density 1: 1920x1200 with 256 px tiles at an
        // aligned offset gives 8x6 visible tiles (48) + a 10x7 seam ring (70 total) -
        // the old loop stopped after ~49 tiles and left the right/bottom blank.
        TileMapView.TilePlan plan = new TileMapView.TilePlan();
        int n = 1 << 18;
        plan.compute(1920, 1200, 100.0, 100.0, 256.0, n, TileMapView.MAX_DRAW_TILES);
        check("large screen visible count", plan.visibleCount == 48);
        check("large screen includes ring", plan.count == 70);
        check("large screen exceeds old 49 budget", plan.count > 49);
        boolean allVisible = true;
        for (int y = 0; y <= 5; y++) {
            for (int x = 0; x <= 7; x++) {
                if (!inPlan(plan, x, y)) allVisible = false;
            }
        }
        check("all visible tiles requested", allVisible);
        check("seam ring present", inPlan(plan, -1, 0) && inPlan(plan, 8, 5));

        // No duplicates in the plan.
        int dup = 0;
        for (int i = 0; i < plan.count; i++) {
            for (int j = i + 1; j < plan.count; j++) {
                if (plan.tx[i] == plan.tx[j] && plan.ty[i] == plan.ty[j]) dup++;
            }
        }
        check("no duplicate tiles", dup == 0);

        // Centre-out order: the first tile is one of the four centre tiles for a 4x4
        // visible grid, and the first four cover exactly those centre tiles.
        TileMapView.TilePlan small = new TileMapView.TilePlan();
        small.compute(1024, 1024, 0, 0, 256.0, n, TileMapView.MAX_DRAW_TILES);
        check("4x4 visible count", small.visibleCount == 16);
        boolean centerFirst = true;
        for (int i = 0; i < 4; i++) {
            boolean inner = (small.tx[i] == 1 || small.tx[i] == 2)
                    && (small.ty[i] == 1 || small.ty[i] == 2);
            if (!inner) centerFirst = false;
        }
        check("centre tiles requested first", centerFirst);
        // top=0 clamps the northern ring row, so the ring is 6x5 - 16 = 14 tiles.
        check("ring ordered after visible", small.count == 30
                && (small.tx[16] < 0 || small.tx[16] > 3 || small.ty[16] < 0 || small.ty[16] > 3));

        // Tight budget: all of it goes to visible tiles, none to the ring, and the
        // count never exceeds the cap.
        TileMapView.TilePlan tight = new TileMapView.TilePlan();
        tight.compute(1024, 1024, 0, 0, 256.0, n, 6);
        check("tight budget respected", tight.count == 6);
        check("tight budget is visible only", tight.visibleCount == 6);
        boolean onlyVisible = true;
        for (int i = 0; i < tight.count; i++) {
            if (tight.tx[i] < 0 || tight.tx[i] > 3 || tight.ty[i] < 0 || tight.ty[i] > 3) {
                onlyVisible = false;
            }
        }
        check("tight budget drops ring, not visible tiles", onlyVisible);

        // Budget exactly equal to visible count: no ring.
        TileMapView.TilePlan exact = new TileMapView.TilePlan();
        exact.compute(1024, 1024, 0, 0, 256.0, n, 16);
        check("exact budget count", exact.count == 16 && exact.visibleCount == 16);

        // Extreme viewport: capped at maxTiles without O(n^2) blow-up; never exceeds cap.
        TileMapView.TilePlan huge = new TileMapView.TilePlan();
        huge.compute(100000, 100000, 0, 0, 256.0, n, TileMapView.MAX_DRAW_TILES);
        check("huge viewport capped", huge.count == TileMapView.MAX_DRAW_TILES);
        check("huge viewport visible count capped", huge.visibleCount == TileMapView.MAX_DRAW_TILES);
        boolean hugeAllVisible = true;
        for (int i = 0; i < huge.count; i++) {
            if (huge.tx[i] < 0 || huge.ty[i] < 0) hugeAllVisible = false;
        }
        check("huge viewport keeps visible tiles only", hugeAllVisible);

        // World wrap / row clamp: vertical tiles outside [0, n) are never requested.
        TileMapView.TilePlan north = new TileMapView.TilePlan();
        north.compute(512, 512, 0, -300, 256.0, n, TileMapView.MAX_DRAW_TILES);
        boolean rowsOk = true;
        for (int i = 0; i < north.count; i++) {
            if (north.ty[i] < 0 || north.ty[i] >= n) rowsOk = false;
        }
        check("rows clamped to world", rowsOk && north.count > 0);

        // Degenerate inputs.
        TileMapView.TilePlan empty = new TileMapView.TilePlan();
        empty.compute(0, 0, 0, 0, 256.0, n, 256);
        check("zero viewport yields empty plan", empty.count == 0);
        empty.compute(100, 100, 0, 0, 0, n, 256);
        check("zero tile size yields empty plan", empty.count == 0);
        empty.compute(100, 100, 0, 0, 256.0, n, 0);
        check("zero budget yields empty plan", empty.count == 0);

        // P2-18: 2s -> 4s -> ... -> 60s cap.
        check("backoff first failure", TileLoader.FailurePolicy.delayMs(1) == 2000L);
        check("backoff second failure", TileLoader.FailurePolicy.delayMs(2) == 4000L);
        check("backoff third failure", TileLoader.FailurePolicy.delayMs(3) == 8000L);
        check("backoff fourth failure", TileLoader.FailurePolicy.delayMs(4) == 16000L);
        check("backoff fifth failure", TileLoader.FailurePolicy.delayMs(5) == 32000L);
        check("backoff capped at 60s", TileLoader.FailurePolicy.delayMs(6) == 60000L);
        check("backoff stays capped", TileLoader.FailurePolicy.delayMs(100) == 60000L);

        System.out.println("MAP TILE PLAN TESTS PASSED (" + checks + " checks)");
    }
}
