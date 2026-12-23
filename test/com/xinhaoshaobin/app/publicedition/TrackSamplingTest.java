package com.xinhaoshaobin.app.publicedition;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Host tests for P2-16 (fix / RF-sample time alignment) and P2-17 (fresh-slot
 * selection instead of blindly preferring the default-data SIM's stale reading).
 */
public final class TrackSamplingTest {
    private static int checks;

    private static void check(String what, boolean ok) {
        checks++;
        if (!ok) throw new AssertionError(what);
    }

    private static CellReader.Slot slot(int index, boolean present, boolean hasCell, int rsrp,
                                        boolean defaultData, long measurementMs) {
        CellReader.Slot s = new CellReader.Slot();
        s.slotIndex = index;
        s.present = present;
        s.hasCell = hasCell;
        s.rsrp = rsrp;
        s.defaultData = defaultData;
        s.measurementElapsedRealtimeMs = measurementMs;
        s.tech = "LTE";
        return s;
    }

    public static void main(String[] args) {
        final long now = 100_000L;

        // ---- P2-16: fresh + aligned
        CellReader.Slot aligned = slot(0, true, true, -90, true, now - 500L);
        check("fresh and aligned within 1.5s", SignalCollectionService.signalAlignedWithFix(
                aligned, now, now));
        check("aligned at exact skew boundary", SignalCollectionService.signalAlignedWithFix(
                slot(0, true, true, -90, true, now - 1500L), now, now));
        check("misaligned by 1.6s rejected", !SignalCollectionService.signalAlignedWithFix(
                slot(0, true, true, -90, true, now - 1600L), now, now));
        // The old rule accepted this: fresh at 2.9 s while the fix is brand new.
        check("fresh but 2.9s older than fix rejected", !SignalCollectionService.signalAlignedWithFix(
                slot(0, true, true, -90, true, now - 2900L), now, now));
        // Fix 2s old + measurement 2.9s old: signal is fresh and skew is only 0.9s -> OK.
        check("old fix with proportionally old signal accepted",
                SignalCollectionService.signalAlignedWithFix(
                        slot(0, true, true, -90, true, now - 2900L), now, now - 2000L));
        // Signal at the 3s UI stale cutoff is rejected even if skew is small.
        check("signal at stale cutoff rejected", !SignalCollectionService.signalAlignedWithFix(
                slot(0, true, true, -90, true, now - 3000L), now, now - 100L));
        // Missing / invalid metadata is never aligned.
        check("missing measurement timestamp rejected", !SignalCollectionService.signalAlignedWithFix(
                slot(0, true, true, -90, true, -1L), now, now));
        check("missing fix timestamp rejected", !SignalCollectionService.signalAlignedWithFix(
                aligned, now, 0L));
        check("absent slot rejected", !SignalCollectionService.signalAlignedWithFix(
                slot(0, false, true, -90, true, now - 100L), now, now));
        check("cell-less slot rejected", !SignalCollectionService.signalAlignedWithFix(
                slot(0, true, false, CellReader.NA, true, now - 100L), now, now));
        check("null slot rejected", !SignalCollectionService.signalAlignedWithFix(null, now, now));

        // ---- P2-17: default-data stable reading is stale, other SIM is fresh -> use fresh
        CellReader.Slot defaultStale = slot(0, true, true, -90, true, now - 3500L);
        CellReader.Slot otherFresh = slot(1, true, true, -95, false, now - 200L);
        List<CellReader.Slot> both = new ArrayList<>(Arrays.asList(defaultStale, otherFresh));
        CellReader.Slot picked = SignalCollectionService.pickTrackSlot(both, now, now - 100L);
        check("stale default SIM does not shadow fresh SIM", picked == otherFresh);

        // Both fresh: default-data wins (existing stable-pick preference).
        CellReader.Slot defaultFresh = slot(0, true, true, -91, true, now - 300L);
        CellReader.Slot otherFresh2 = slot(1, true, true, -95, false, now - 200L);
        both = new ArrayList<>(Arrays.asList(otherFresh2, defaultFresh));
        picked = SignalCollectionService.pickTrackSlot(both, now, now - 100L);
        check("fresh default SIM preferred", picked == defaultFresh);

        // Default SIM fresh but not aligned with the fix; other SIM aligned -> other wins.
        CellReader.Slot defaultMisaligned = slot(0, true, true, -91, true, now - 2500L);
        CellReader.Slot otherAligned = slot(1, true, true, -95, false, now - 200L);
        both = new ArrayList<>(Arrays.asList(defaultMisaligned, otherAligned));
        picked = SignalCollectionService.pickTrackSlot(both, now, now - 100L);
        check("misaligned default SIM does not shadow aligned SIM", picked == otherAligned);

        // Neither fresh: fall back to the old stable pick (default-data) so the point is
        // still saved, and pointOf marks it stale because signalAlignedWithFix is false.
        CellReader.Slot defaultVeryStale = slot(0, true, true, -90, true, now - 6000L);
        CellReader.Slot otherStale = slot(1, true, true, -95, false, now - 5000L);
        both = new ArrayList<>(Arrays.asList(otherStale, defaultVeryStale));
        picked = SignalCollectionService.pickTrackSlot(both, now, now);
        check("all stale falls back to stable default pick", picked == defaultVeryStale);
        check("fallback is treated as stale RF", !SignalCollectionService.signalAlignedWithFix(
                picked, now, now));

        // Fresh but misaligned only -> no RF fields; fallback pick still comes from stable pick.
        both = new ArrayList<>(Arrays.asList(
                slot(0, true, true, -90, true, now - 2900L),
                slot(1, true, true, -95, false, now - 2800L)));
        picked = SignalCollectionService.pickTrackSlot(both, now, now);
        check("no aligned slot -> fallback", picked != null && !SignalCollectionService.signalAlignedWithFix(
                picked, now, now));

        // Empty / null / cell-less snapshots.
        check("empty snapshot picks null", SignalCollectionService.pickTrackSlot(
                new ArrayList<>(), now, now) == null);
        check("null snapshot picks null", SignalCollectionService.pickTrackSlot(null, now, now) == null);
        List<CellReader.Slot> noCells = new ArrayList<>(Arrays.asList(
                slot(0, true, false, CellReader.NA, true, now - 100L),
                slot(1, false, false, CellReader.NA, false, now - 100L)));
        check("no cell-bearing slot picks null", SignalCollectionService.pickTrackSlot(
                noCells, now, now) == null);

        // Existing 2-arg freshness semantics stay intact (regression: SignalFreshnessTest).
        check("2-arg fresh check unchanged", SignalCollectionService.hasFreshTrackSignal(aligned, now));
        check("2-arg stale check unchanged", !SignalCollectionService.hasFreshTrackSignal(
                defaultStale, now));

        // P2-16 tightened fix age: 2s old accepted, 3.1s old rejected (old limit was 5s).
        long nowNs = 100_000_000_000L;
        long nowW = 1_800_000_000_000L;
        check("2s old fix accepted", SignalCollectionService.fixFresh(
                nowNs - 2_000_000_000L, 0, nowNs, nowW));
        check("3.1s old fix rejected", !SignalCollectionService.fixFresh(
                nowNs - 3_100_000_000L, 0, nowNs, nowW));

        System.out.println("TRACK SAMPLING TESTS PASSED (" + checks + " checks)");
    }
}
