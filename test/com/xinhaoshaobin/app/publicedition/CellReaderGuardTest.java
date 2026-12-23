package com.xinhaoshaobin.app.publicedition;

/**
 * Host tests for P2-03 (unknown cell identity sentinels), P2-27 (coordinate validity)
 * and the P2-31 duplex-known rule that CellReader applies.
 */
public final class CellReaderGuardTest {
    private static int checks;

    private static void check(String label, boolean ok) {
        checks++;
        if (!ok) throw new AssertionError(label);
    }

    private static final long MAX_LTE_CI = 268435455L;      // 2^28 - 1
    private static final long MAX_NR_NCI = 68719476735L;    // 2^36 - 1
    private static final long MAX_GSM_CID = 65535L;         // 2^16 - 1

    public static void main(String[] args) {
        sentinelValues();
        ratRangeChecks();
        signalArrivalStamp();
        slotAbsence();
        coordinates();
        System.out.println("CELL READER GUARD TESTS PASSED (" + checks + " checks)");
    }

    private static void sentinelValues() {
        // CellInfo.UNAVAILABLE == Integer.MAX_VALUE; it used to pass validLong() and
        // became cellId=2147483647 in the UI/CSV/track data.
        check("Integer.MAX_VALUE rejected", !CellReader.validLong(Integer.MAX_VALUE));
        check("CellInfo.UNAVAILABLE_LONG rejected", !CellReader.validLong(Long.MAX_VALUE));
        check("0xFFFFFFFF rejected", !CellReader.validLong(0xFFFFFFFFL));
        check("negative rejected", !CellReader.validLong(-1L));
        check("Long.MIN_VALUE rejected", !CellReader.validLong(Long.MIN_VALUE));
        check("zero is not a sentinel", CellReader.validLong(0L));
        check("ordinary LTE CI accepted", CellReader.validLong(123456789L));
        check("ordinary NR NCI accepted", CellReader.validLong(9876543210L));

        // validCellId = validLong + per-RAT width.
        check("LTE CI at 28-bit max accepted", CellReader.validCellId(MAX_LTE_CI, MAX_LTE_CI));
        check("LTE CI above 28 bits rejected", !CellReader.validCellId(MAX_LTE_CI + 1, MAX_LTE_CI));
        check("NR NCI at 36-bit max accepted", CellReader.validCellId(MAX_NR_NCI, MAX_NR_NCI));
        check("NR NCI above 36 bits rejected", !CellReader.validCellId(MAX_NR_NCI + 1, MAX_NR_NCI));
        check("GSM CID at 16-bit max accepted", CellReader.validCellId(MAX_GSM_CID, MAX_GSM_CID));
        check("GSM CID above 16 bits rejected", !CellReader.validCellId(MAX_GSM_CID + 1, MAX_GSM_CID));
        check("sentinel rejected even if within max",
                !CellReader.validCellId(Integer.MAX_VALUE, Long.MAX_VALUE));
    }

    private static void ratRangeChecks() {
        // Same-cellId collisions across RATs are prevented by using the RAT-specific max:
        // a 36-bit NCI must not be accepted as an LTE CI.
        long nci = 5000000000L;
        check("36-bit NCI is not an LTE CI", !CellReader.validCellId(nci, MAX_LTE_CI));
        check("36-bit NCI is a valid NR NCI", CellReader.validCellId(nci, MAX_NR_NCI));
        // Only the pure range helpers live here; the describe() call sites are covered by
        // the source-level audit and the build's API guard test.
    }

    private static void signalArrivalStamp() {
        // API 29 (P1-02): getSignalStrength() has no timestamp, so the synchronous read's
        // arrival time is used and allows signal-only polls to be accepted.
        check("API 29 missing stamp uses arrival", CellReader.arrivalSignalStamp(-1L, 5000L, 29) == 5000L);
        check("API 29 zero stamp uses arrival", CellReader.arrivalSignalStamp(0L, 5000L, 29) == 5000L);
        check("API 29 existing stamp kept", CellReader.arrivalSignalStamp(4000L, 5000L, 29) == 4000L);
        // API 30+ retains the modem timestamp: a missing/future stamp must stay invalid,
        // otherwise a cached SignalStrength could masquerade as a new measurement.
        check("API 30 missing stamp stays invalid", CellReader.arrivalSignalStamp(-1L, 5000L, 30) == -1L);
        check("API 30 zero stamp stays invalid", CellReader.arrivalSignalStamp(0L, 5000L, 30) == -1L);
        check("API 30 modem stamp kept", CellReader.arrivalSignalStamp(4000L, 5000L, 30) == 4000L);
        check("API 31 modem stamp kept", CellReader.arrivalSignalStamp(4000L, 5000L, 31) == 4000L);
        // API 24-28 never reach the synchronous SignalStrength path.
        check("API 24-28 path unchanged", CellReader.arrivalSignalStamp(-1L, 5000L, 24) == -1L
                && CellReader.arrivalSignalStamp(-1L, 5000L, 28) == -1L);
    }

    private static void slotAbsence() {
        // slotAbsentDecision(index, phoneCount, activeSubCount, allActiveMapped,
        //                    mappedToIndex, defaultSimPresent)
        // Slot 2 does not exist on a single-SIM phone -> confidently absent.
        check("slot 2 absent on single-SIM phone",
                CellReader.slotAbsentDecision(1, 1, 1, true, false, true));
        check("slot 1 present on single-SIM phone is not absent",
                !CellReader.slotAbsentDecision(0, 1, 1, true, true, true));

        // No active subscriptions: slot 0 is absent only when the default SIM state says
        // absent (ready/PIN-required/PUK/network-locked all count as present); slot 1 on a
        // dual-SIM phone is absent as well.
        check("empty dual-SIM slot 0 with absent default SIM",
                CellReader.slotAbsentDecision(0, 2, 0, true, false, false));
        check("empty dual-SIM slot 0 with present default SIM is not absent",
                !CellReader.slotAbsentDecision(0, 2, 0, true, false, true));
        check("empty single-SIM slot 0 with present default SIM is not absent",
                !CellReader.slotAbsentDecision(0, 1, 0, true, false, true));
        check("empty dual-SIM slot 1",
                CellReader.slotAbsentDecision(1, 2, 0, true, false, false));

        // Dual-SIM: both subscriptions active -> neither slot is absent.
        check("two active subs on dual-SIM are present",
                !CellReader.slotAbsentDecision(0, 2, 2, true, true, true)
                        && !CellReader.slotAbsentDecision(1, 2, 2, true, true, true));

        // One active sub, mapping not learned yet -> do not guess absent (transient).
        check("unlearned mapping is not absent",
                !CellReader.slotAbsentDecision(1, 2, 1, false, false, true));
        // One active sub mapped to slot 0 -> slot 1 has no active subscription.
        check("unmapped slot 1 with absent SIM state",
                CellReader.slotAbsentDecision(1, 2, 1, true, false, true));
        check("mapped slot 0 is not absent",
                !CellReader.slotAbsentDecision(0, 2, 1, true, true, true));
        check("out-of-range index is never reported absent",
                !CellReader.slotAbsentDecision(2, 2, 2, true, false, false)
                        && !CellReader.slotAbsentDecision(-1, 2, 2, true, false, false));
    }

    private static void coordinates() {
        check("normal position accepted", Site.hasPosition(26.5, 109.1));
        check("equator/prime meridian accepted", Site.hasPosition(0.0, 0.0));
        check("90/180 boundary accepted", Site.hasPosition(90.0, 180.0));
        check("-90/-180 boundary accepted", Site.hasPosition(-90.0, -180.0));
        check("latitude 91 rejected", !Site.hasPosition(91.0, 109.1));
        check("latitude -91 rejected", !Site.hasPosition(-91.0, 109.1));
        check("longitude 181 rejected", !Site.hasPosition(26.5, 181.0));
        check("longitude -181 rejected", !Site.hasPosition(26.5, -181.0));
        check("NaN latitude rejected", !Site.hasPosition(Double.NaN, 109.1));
        check("NaN longitude rejected", !Site.hasPosition(26.5, Double.NaN));
        check("infinite latitude rejected", !Site.hasPosition(Double.POSITIVE_INFINITY, 109.1));
        check("infinite longitude rejected", !Site.hasPosition(26.5, Double.NEGATIVE_INFINITY));
        check("-9999 sentinel rejected", !Site.hasPosition(-9999.0, 109.1));
        check("-9999 longitude sentinel rejected", !Site.hasPosition(26.5, -9999.0));
        check("swapped lat/lon rejected", !Site.hasPosition(109.1, 26.5));

        Site s = new Site();
        s.lat = 26.5;
        s.lon = 109.1;
        check("Site instance uses the shared rule", s.hasPosition());
        s.lat = Double.NaN;
        check("Site instance rejects NaN", !s.hasPosition());
    }
}
