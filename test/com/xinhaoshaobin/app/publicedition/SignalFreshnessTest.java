package com.xinhaoshaobin.app.publicedition;

/** Host tests for the timestamp, selection and GPS ordering decisions. */
public final class SignalFreshnessTest {
    private static int checks;

    private static void check(String label, boolean ok) {
        checks++;
        if (!ok) throw new AssertionError(label);
    }

    public static void main(String[] args) {
        check("radio off clears cached LTE", CellReader.confirmsNoService(3, 13));
        check("voice out with data is not loss", !CellReader.confirmsNoService(1, 13));
        check("out of service without data", CellReader.confirmsNoService(1, 0));
        check("voice still registered", !CellReader.confirmsNoService(0, 0));
        check("future stamp is invalid", SignalEngine.checkedMeasurementTime(1001L, 1000L) == -1L);
        check("missing stamp is stale", SignalEngine.measurementAgeMs(-1L, 1000L) == Long.MAX_VALUE);
        check("cache does not refresh age", SignalEngine.measurementAgeMs(50L, 4000L) == 3950L);
        check("cached duplicate rejected", !SignalEngine.newMeasurement(50L, 50L));
        check("out-of-order candidate rejected", !SignalEngine.newMeasurement(49L, 50L));
        check("independent later sample considered", SignalEngine.newMeasurement(51L, 50L));

        CellReader.Slot cell = new CellReader.Slot();
        cell.measurementElapsedRealtimeMs = 1000L;
        cell.cellIdentityElapsedRealtimeMs = 950L;
        cell.present = cell.hasCell = true;
        cell.rsrp = -90;
        check("cached CellInfo cannot mask newer callback", !SignalEngine.preferCellMeasurement(cell, 1001L));
        check("newer CellInfo wins", SignalEngine.preferCellMeasurement(cell, 999L));
        check("CellInfo wins measurement tie", SignalEngine.preferCellMeasurement(cell, 1000L));
        CellReader.Slot copy = SignalEngine.copySlot(cell);
        check("snapshot preserves both clocks", copy.measurementElapsedRealtimeMs == 1000L
                && copy.cellIdentityElapsedRealtimeMs == 950L);
        check("track accepts current signal", SignalCollectionService.hasFreshTrackSignal(copy, 3999L));
        check("track rejects stale signal at cutoff", !SignalCollectionService.hasFreshTrackSignal(copy, 4000L));
        check("track rejects missing serving cell", !SignalCollectionService.hasFreshTrackSignal(null, 3000L));
        cell.tech = "LTE";
        cell.subId = 2;
        cell.reportedLteSinr = 25;
        cell.reportedLteSinrMs = 1000L;
        CellReader.Slot display = SignalEngine.copySlot(cell);
        check("LTE SIM 2 shows only RSSNR and unit", "25 dB".equals(SignalPage.sinrText(display)));
        check("reference is not a track or chart sample", display.sinr == CellReader.NA && display.rawSinr == CellReader.NA
                && display.measurementElapsedRealtimeMs == 1000L);
        display.sinr = 0;
        check("zero dB cell sample wins", "0 dB".equals(SignalPage.sinrText(display)));
        display.sinr = CellReader.NA;
        display.tech = "NR";
        check("never use LTE RSSNR for NR", "—".equals(SignalPage.sinrText(display)));
        display.tech = "LTE";
        display.noService = true;
        check("no fallback after loss", "—".equals(SignalPage.sinrText(display)));
        display.noService = false;
        display.reportedLteSinr = Integer.MAX_VALUE;
        check("unavailable stays empty", "—".equals(SignalPage.sinrText(display)));

        CellReader.Neighbor good = new CellReader.Neighbor();
        good.tech = "LTE";
        good.rsrp = -100;
        CellReader.Neighbor missing = new CellReader.Neighbor();
        missing.tech = "LTE";
        CellReader.SubSignal ref = new CellReader.SubSignal();
        ref.lteRsrp = -70;
        check("missing RSRP is not an exact match", CellReader.rating(good, "LTE", true, ref, null)
                < CellReader.rating(missing, "LTE", true, ref, "LTE|-2147483648|-2147483648|-1"));
        check("missing SignalStrength is handled", CellReader.rating(good, "LTE", true, null, null) == 0);
        check("retry backs off independently", SignalEngine.registrationDelayMs(1) == 1000L
                && SignalEngine.registrationDelayMs(3) == 4000L && SignalEngine.registrationDelayMs(10) == 30000L);

        TrackRecorder.FixDeduplicator fixes = new TrackRecorder.FixDeduplicator();
        check("first fix recorded", fixes.accept(100L, 200L));
        check("same fix with provider wall jitter rejected", !fixes.accept(100L, 201L));
        check("older fix rejected", !fixes.accept(99L, 202L));
        check("new fix at same wall time recorded", fixes.accept(101L, 200L));
        check("missing fix time rejected", !fixes.accept(0L, 0L));
        fixes.reset();
        check("new session has fresh dedup state", fixes.accept(100L, 200L));
        System.out.println("SIGNAL FRESHNESS TESTS PASSED (" + checks + " checks)");
    }
}
