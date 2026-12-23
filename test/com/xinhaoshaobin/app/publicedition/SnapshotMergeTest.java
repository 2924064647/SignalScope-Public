package com.xinhaoshaobin.app.publicedition;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Host tests for P1-05: an empty snapshot is not "no SIM"; only a real Slot
 * (present or present=false) may replace the shown snapshot.
 */
public final class SnapshotMergeTest {
    private static int checks;

    private static void check(String what, boolean ok) {
        checks++;
        if (!ok) throw new AssertionError(what);
    }

    private static CellReader.Slot slot(int index, boolean present) {
        CellReader.Slot s = new CellReader.Slot();
        s.slotIndex = index;
        s.present = present;
        s.tech = present ? "LTE" : "";
        s.hasCell = present;
        s.rsrp = present ? -90 : CellReader.NA;
        return s;
    }

    public static void main(String[] args) {
        // Empty / null reads are ignored wholesale.
        check("null read ignored", MainActivity.SnapshotMerge.incoming(null) == null);
        check("empty read ignored", MainActivity.SnapshotMerge.incoming(
                new ArrayList<>()) == null);
        check("read with only null elements ignored", MainActivity.SnapshotMerge.incoming(
                Arrays.asList((CellReader.Slot) null)) == null);
        check("out-of-range slot ignored", MainActivity.SnapshotMerge.incoming(
                Arrays.asList(slot(2, true), slot(-1, true))) == null);

        // Empty read must leave the existing in-memory slots completely untouched.
        CellReader.Slot old0 = slot(0, true);
        CellReader.Slot old1 = slot(1, true);
        CellReader.Slot[] slots = {old0, old1};
        MainActivity.SnapshotMerge.merge(slots, MainActivity.SnapshotMerge.incoming(
                new ArrayList<>()));
        check("empty read keeps slot 0", slots[0] == old0);
        check("empty read keeps slot 1", slots[1] == old1);

        // A non-empty read with only slot 0: slot 1 must KEEP its previous snapshot
        // (a transient worker restart for one SIM is not "no SIM").
        CellReader.Slot new0 = slot(0, true);
        CellReader.Slot[] in = MainActivity.SnapshotMerge.incoming(Arrays.asList(new0));
        check("single-slot read has slot 0", in != null && in[0] == new0);
        check("single-slot read leaves slot 1 empty", in != null && in[1] == null);
        MainActivity.SnapshotMerge.merge(slots, in);
        check("real slot 0 replaces old", slots[0] == new0);
        check("missing slot 1 keeps old data", slots[1] == old1);

        // A real Slot with present=false is meaningful: it replaces the old value so
        // the page can show "no SIM".
        CellReader.Slot absent0 = slot(0, false);
        in = MainActivity.SnapshotMerge.incoming(Arrays.asList(absent0));
        check("present=false slot accepted", in != null && in[0] == absent0);
        MainActivity.SnapshotMerge.merge(slots, in);
        check("present=false replaces old slot", slots[0] == absent0);
        check("other slot still kept", slots[1] == old1);

        // A later present slot recovers the page.
        CellReader.Slot back0 = slot(0, true);
        in = MainActivity.SnapshotMerge.incoming(Arrays.asList(back0));
        MainActivity.SnapshotMerge.merge(slots, in);
        check("present slot after absent replaces", slots[0] == back0);

        // Duplicate slotIndex: first wins (same as the old applyRead loop).
        CellReader.Slot d0 = slot(0, true);
        CellReader.Slot d1 = slot(0, true);
        in = MainActivity.SnapshotMerge.incoming(Arrays.asList(d0, d1));
        check("duplicate index keeps first", in != null && in[0] == d0);

        // Both slots in one read.
        CellReader.Slot b0 = slot(0, true);
        CellReader.Slot b1 = slot(1, false);
        in = MainActivity.SnapshotMerge.incoming(Arrays.asList(b0, slot(5, true), b1));
        MainActivity.SnapshotMerge.merge(slots, in);
        check("two slots merged", slots[0] == b0 && slots[1] == b1);

        // merge(null, ...) is a no-op.
        MainActivity.SnapshotMerge.merge(null, in);
        check("null current tolerated", slots[0] == b0);

        System.out.println("SNAPSHOT MERGE TESTS PASSED (" + checks + " checks)");
    }
}
