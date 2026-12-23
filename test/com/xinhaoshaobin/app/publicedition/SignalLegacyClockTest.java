package com.xinhaoshaobin.app.publicedition;

/**
 * Host tests for the API 24-29 legacy SignalStrength arrival-time clock (P1-02).
 * The clock is a pure state machine with an explicit elapsedRealtime argument, so the
 * "same value keeps arriving" scenario can be tested without a device or a real clock.
 */
public final class SignalLegacyClockTest {
    private static int checks;

    private static void check(String label, boolean ok) {
        checks++;
        if (!ok) throw new AssertionError(label);
    }

    private static final String LTE_A =
            "LTE|-80|-10|12|-55|-80|-10|12|-55|-2147483648|-2147483648|-2147483648";
    private static final String LTE_B =
            "LTE|-90|-12|8|-60|-90|-12|8|-60|-2147483648|-2147483648|-2147483648";

    public static void main(String[] args) {
        firstFrameReplayDropped();
        stableSameValueEventuallyStamped();
        valueChangeIsImmediate();
        acceptedSampleSetsTheQuietBaseline();
        newSessionResets();
        integratesWithNewMeasurement();
        System.out.println("SIGNAL LEGACY CLOCK TESTS PASSED (" + checks + " checks)");
    }

    private static void firstFrameReplayDropped() {
        SignalEngine.LegacySignalClock c = new SignalEngine.LegacySignalClock();
        // The first callback after registering is the modem's cached value. It must not
        // become a sample regardless of how long ago the app started.
        check("first frame has no stamp", c.stamp(LTE_A, 0L, -1L) == -1L);
        SignalEngine.LegacySignalClock late = new SignalEngine.LegacySignalClock();
        check("first frame at large clock has no stamp", late.stamp(LTE_A, 500000L, -1L) == -1L);
        SignalEngine.LegacySignalClock d = new SignalEngine.LegacySignalClock();
        check("first frame replay rejected", d.stamp(LTE_A, 1000L, -1L) == -1L);
        check("first frame does not feed newMeasurement",
                !SignalEngine.newMeasurement(-1L, 1000L));
    }

    private static void stableSameValueEventuallyStamped() {
        SignalEngine.LegacySignalClock c = new SignalEngine.LegacySignalClock();
        check("replay", c.stamp(LTE_A, 1000L, -1L) == -1L);
        check("same value 200 ms later dropped", c.stamp(LTE_A, 1200L, -1L) == -1L);
        check("same value 900 ms later dropped", c.stamp(LTE_A, 1900L, -1L) == -1L);
        check("same value after STABLE_MS accepted", c.stamp(LTE_A, 2000L, -1L) == 2000L);
        check("repeat 500 ms later dropped", c.stamp(LTE_A, 2500L, 2000L) == -1L);
        check("repeat 900 ms later dropped", c.stamp(LTE_A, 2900L, 2000L) == -1L);
        check("repeat after another STABLE_MS accepted", c.stamp(LTE_A, 3000L, 2000L) == 3000L);
        check("stable sample stamp is monotonic", c.stamp(LTE_A, 4000L, 3000L) == 4000L);
        // STABLE_MS boundary is inclusive on purpose.
        SignalEngine.LegacySignalClock edge = new SignalEngine.LegacySignalClock();
        check("boundary replay", edge.stamp(LTE_A, 0L, -1L) == -1L);
        check("boundary stable accepted at exactly 1000 ms",
                edge.stamp(LTE_A, SignalEngine.LegacySignalClock.STABLE_MS, -1L)
                        == SignalEngine.LegacySignalClock.STABLE_MS);
    }

    private static void valueChangeIsImmediate() {
        SignalEngine.LegacySignalClock c = new SignalEngine.LegacySignalClock();
        c.stamp(LTE_A, 1000L, -1L);
        check("change accepted immediately at 1100 ms", c.stamp(LTE_B, 1100L, -1L) == 1100L);
        check("another change immediately at 1150 ms", c.stamp(LTE_A, 1150L, 1100L) == 1150L);
        check("same value right after change is not stable yet",
                c.stamp(LTE_A, 1500L, 1150L) == -1L);
        check("same value one stable period later accepted", c.stamp(LTE_A, 2200L, 1150L) == 2200L);
    }

    private static void acceptedSampleSetsTheQuietBaseline() {
        // A CellInfo poll may accept a sample whose stamp is newer than the last legacy
        // stamp; repeated identical callbacks must not overwrite it every 500 ms.
        SignalEngine.LegacySignalClock c = new SignalEngine.LegacySignalClock();
        check("replay", c.stamp(LTE_A, 1000L, -1L) == -1L);
        check("stable replay stamped", c.stamp(LTE_A, 2000L, -1L) == 2000L);
        check("poll accepted at 2400 delays repeat", c.stamp(LTE_A, 2500L, 2400L) == -1L);
        check("accepted sample 900 ms old still delays", c.stamp(LTE_A, 3300L, 2400L) == -1L);
        check("accepted sample 1000 ms old allows repeat", c.stamp(LTE_A, 3400L, 2400L) == 3400L);
        check("future/large accepted stamp also delays", c.stamp(LTE_A, 3500L, 99999L) == -1L);
    }

    private static void newSessionResets() {
        // A new Stream (target change / stopWorkers / radio loss) creates a new clock:
        // the first callback is again treated as a cached replay.
        SignalEngine.LegacySignalClock c = new SignalEngine.LegacySignalClock();
        c.stamp(LTE_A, 1000L, -1L);
        check("session one stable", c.stamp(LTE_A, 2000L, -1L) == 2000L);
        SignalEngine.LegacySignalClock fresh = new SignalEngine.LegacySignalClock();
        check("new session first frame dropped", fresh.stamp(LTE_A, 3000L, -1L) == -1L);
        check("new session reaches stable after 1 s", fresh.stamp(LTE_A, 4000L, -1L) == 4000L);
        // null key is tolerated and treated as a key of its own.
        SignalEngine.LegacySignalClock n = new SignalEngine.LegacySignalClock();
        check("null key replay", n.stamp(null, 100L, -1L) == -1L);
        check("null key stable", n.stamp(null, 1100L, -1L) == 1100L);
    }

    private static void integratesWithNewMeasurement() {
        // The stamp returned by the clock is what SignalEngine.acceptLocked() compares
        // through checkedMeasurementTime()/newMeasurement().
        long now = 5000L;
        long replay = -1L;
        long stable = 5000L;
        check("replay is not a valid measurement time",
                SignalEngine.checkedMeasurementTime(replay, now) == -1L);
        check("stable stamp is a valid measurement time",
                SignalEngine.checkedMeasurementTime(stable, now) == stable);
        check("stable stamp accepted after older sample",
                SignalEngine.newMeasurement(stable, 4000L));
        check("stable stamp rejected when equal to accepted",
                !SignalEngine.newMeasurement(stable, stable));
        check("cached duplicate still rejected by newMeasurement",
                !SignalEngine.newMeasurement(50L, 50L));
    }
}
