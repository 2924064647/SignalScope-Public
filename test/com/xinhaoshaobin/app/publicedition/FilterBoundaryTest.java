package com.xinhaoshaobin.app.publicedition;

import java.lang.reflect.Method;

/** Bounded numeric checks for the invalid-signal filters used by SignalEngine. */
public class FilterBoundaryTest {
    static int n;
    static int call(String name, int v) throws Exception {
        Method m = SignalEngine.class.getDeclaredMethod(name, int.class);
        m.setAccessible(true);
        return (Integer) m.invoke(null, v);
    }
    static void same(String what, int got, int want) {
        if (got != want) throw new AssertionError(what + " got=" + got + " want=" + want);
        n++;
    }
    public static void main(String[] args) throws Exception {
        same("rsrp -200", call("goodRsrp", -200), -200);
        same("rsrp -100", call("goodRsrp", -100), -100);
        same("rsrp 0", call("goodRsrp", 0), CellReader.NA);
        same("rsrp +10", call("goodRsrp", 10), CellReader.NA);
        same("rsrp -201", call("goodRsrp", -201), CellReader.NA);
        same("rsrq -50", call("goodRsrq", -50), -50);
        same("rsrq 0", call("goodRsrq", 0), 0);
        same("rsrq +1", call("goodRsrq", 1), 1);
        same("rsrq +20", call("goodRsrq", 20), 20);
        same("rsrq +21", call("goodRsrq", 21), CellReader.NA);
        same("rsrq -51", call("goodRsrq", -51), CellReader.NA);
        same("sinr -30", call("goodSinr", -30), -30);
        same("sinr 60", call("goodSinr", 60), 60);
        same("sinr -31", call("goodSinr", -31), CellReader.NA);
        same("sinr 61", call("goodSinr", 61), CellReader.NA);
        System.out.println("FILTER BOUNDARY TESTS PASSED (" + n + " checks)");
    }
}
