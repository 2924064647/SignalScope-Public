package com.xinhaoshaobin.app.publicedition;

/** Host tests for the visible geo index matching rules (P2-28). */
public final class SiteGeoMatchTest {
    private static int checks;

    private static void eq(String label, int got, int want) {
        checks++;
        if (got != want) throw new AssertionError(label + ": got=" + got + " want=" + want);
    }

    public static void main(String[] args) {
        int n = 6;
        long[] cellId = {512, 768, 1024, 300, 2000, 2000};
        int[] pci = {5, 5, 9, 6, 11, 12};
        long[] node = {2, 3, -1, 0, 7, 7};
        byte[] tech = {0, 0, 0, 1, 0, 0}; // 0 = LTE, 1 = NR
        double[] lat = {26.5, 26.51, 26.52, 26.53, 26.54, 26.55};
        double[] lon = {107.9, 107.91, 107.92, 107.93, 107.94, 107.95};
        int[] az = {-1, -1, -1, -1, -1, -1};
        String[] name = {"a", "b", "c", "d", "e", "f"};
        SiteGeo geo = new SiteGeo(n, lat, lon, cellId, pci, az, node, tech, name);

        // Exact tech + cellId.
        eq("LTE exact cell", geo.findCell("LTE", 512, 5), 0);
        eq("NR exact cell", geo.findCell("NR", 300, 6), 3);
        eq("NR does not match LTE cell", geo.findCell("NR", 512, 5), -1);
        eq("unknown tech rejected", geo.findCell("GSM", 512, 5), -1);

        // PCI fallback requires the eNodeB/gNodeB derived from cellId to match. The old
        // node[i] == -1 wildcard let row 2 (pci 9, unknown node) match any serving cell.
        eq("PCI fallback with matching node", geo.findCell("LTE", 600, 5), 0);
        eq("unknown node is not a wildcard", geo.findCell("LTE", 0, 9), -1);
        eq("known node does not match unknown-node row", geo.findCell("LTE", 600, 9), -1);
        eq("no node (cellId 0) skips PCI fallback", geo.findCell("LTE", 0, 5), -1);

        // Two distinct cells sharing cellId 2000: a PCI that agrees picks the right row,
        // an unrelated PCI is ambiguous (-1) rather than the first/newest row.
        eq("cellId + matching PCI", geo.findCell("LTE", 2000, 11), 4);
        eq("cellId + other matching PCI", geo.findCell("LTE", 2000, 12), 5);
        eq("ambiguous cellId returns -1", geo.findCell("LTE", 2000, 7), -1);
        eq("ambiguous cellId without pci returns -1", geo.findCell("LTE", 2000, -1), -1);

        System.out.println("SITE GEO MATCH TESTS PASSED (" + checks + " checks)");
    }
}
