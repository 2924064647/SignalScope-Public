package com.xinhaoshaobin.app.publicedition;

/** Pure checks for the indoor RSRP colour scale and adjacent-sample interpolation. */
public class IndoorColorTest {
    static int checks;

    static void check(String what, boolean ok) {
        if (!ok) throw new AssertionError(what);
        checks++;
    }

    static int c(int rsrp) {
        return IndoorPoint.colorForRsrp(rsrp);
    }

    public static void main(String[] args) {
        check("unknown NA cyan", c(CellReader.NA) == 0xFF29E3FF);
        check("unknown invalid cyan", c(5) == 0xFF29E3FF);
        check("negative out-of-range cyan", c(-201) == 0xFF29E3FF);
        check("-200 is accepted worst", c(-200) == 0xFFFF5D73);
        check("-85 good", c(-85) == 0xFF34F5A0);
        check("-86 fair", c(-86) == 0xFFA5E868);
        check("-95 fair", c(-95) == 0xFFA5E868);
        check("-96 warn", c(-96) == 0xFFFFB547);
        check("-105 warn", c(-105) == 0xFFFFB547);
        check("-106 bad", c(-106) == 0xFFFF5D73);

        check("linear midpoint -80..-110", IndoorView.interpolatedRsrp(-80, -110, .5f) == -95f);
        check("quarter -80..-110", IndoorView.interpolatedRsrp(-80, -110, .25f) == -87.5f);
        check("three-quarter -80..-110", IndoorView.interpolatedRsrp(-80, -110, .75f) == -102.5f);
        check("t=0 is real A", IndoorView.interpolatedRsrp(-80, -110, 0f) == -80f);
        check("t=1 is real B", IndoorView.interpolatedRsrp(-80, -110, 1f) == -110f);
        check("one side NA uses real other", IndoorView.interpolatedRsrp(CellReader.NA, -90, .5f) == -90f);
        check("other side NA uses real first", IndoorView.interpolatedRsrp(-91, CellReader.NA, .5f) == -91f);
        check("both NA stays unknown",
                Float.isNaN(IndoorView.interpolatedRsrp(CellReader.NA, CellReader.NA, .5f)));
        check("invalid positive treated as missing",
                IndoorView.interpolatedRsrp(8, -90, .5f) == -90f);
        check("invalid negative treated as missing",
                IndoorView.interpolatedRsrp(-201, -90, .5f) == -90f);

        // The interpolated display dots must not all use one colour.
        int c25 = c(Math.round(IndoorView.interpolatedRsrp(-80, -110, .25f)));
        int c50 = c(Math.round(IndoorView.interpolatedRsrp(-80, -110, .5f)));
        int c75 = c(Math.round(IndoorView.interpolatedRsrp(-80, -110, .75f)));
        check("interp .25 colours fair", c25 == 0xFFA5E868);
        check("interp .50 colours fair", c50 == 0xFFA5E868);
        check("interp .75 colours warn", c75 == 0xFFFFB547);
        check("interp colours change across segment", c25 != c75 || c50 != c75);
        check("unknown interpolation colour != measured colour",
                c(CellReader.NA) != c(-90));

        System.out.println("INDOOR COLOR TESTS PASSED (" + checks + " checks)");
    }
}
