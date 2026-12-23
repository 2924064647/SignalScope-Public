package com.xinhaoshaobin.app.publicedition;

public final class WifiRefreshGateTest {
    private static void check(boolean ok, String scenario) {
        if (!ok) throw new AssertionError(scenario);
    }

    public static void main(String[] args) {
        WifiRefreshGate gate = new WifiRefreshGate();
        WifiRefreshGate.Read periodic = gate.begin(false);
        WifiRefreshGate.Read manual = gate.begin(true);
        check(gate.accepts(periodic), "live periodic result accepted");
        gate.pauseAutomatic();
        check(!gate.accepts(periodic), "a delayed periodic result cannot repaint after pause");
        check(gate.accepts(manual), "an explicit manual scan survives pause");
        check(gate.accepts(gate.begin(false)), "a new periodic read uses the new epoch");
        gate.leaveScreen();
        check(!gate.accepts(manual), "leaving the activity discards manual results too");
        check(!WifiRefreshGate.hasNewScan(100, 99), "cache is older than request");
        check(!WifiRefreshGate.hasNewScan(100, 0), "no observation timestamp");
        check(!WifiRefreshGate.hasNewScan(0, 100), "no request in progress");
        check(WifiRefreshGate.hasNewScan(100, 100), "observation at request time");
        check(WifiRefreshGate.hasNewScan(100, 105), "new observation");
        System.out.println("WifiRefreshGateTest: 10 checks passed");
    }
}
