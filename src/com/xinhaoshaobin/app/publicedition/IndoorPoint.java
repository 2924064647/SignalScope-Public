package com.xinhaoshaobin.app.publicedition;

/** One sample of an indoor coverage test, in floor-plan pixel coordinates. */
final class IndoorPoint {

    float x;
    float y;
    int rsrp = CellReader.NA;
    int pci = CellReader.NA;
    String tech = "";
    long time;
    int rawRsrp = CellReader.NA;
    int rawLteRsrp = CellReader.NA, rawLteRsrq = CellReader.NA,
            rawLteSinr = CellReader.NA, rawLteRssi = CellReader.NA;
    int rawNrRsrp = CellReader.NA, rawNrRsrq = CellReader.NA, rawNrSinr = CellReader.NA;
    String networkMode = "";
    String source = "";
    boolean stale;

    IndoorPoint(float x, float y, int rsrp, int pci, String tech) {
        this.x = x;
        this.y = y;
        this.rsrp = rsrp;
        this.pci = pci;
        this.tech = tech == null ? "" : tech;
        this.time = System.currentTimeMillis();
    }

    /** Same four RSRP bands (and colours) as the indoor legend / track map legend. */
    static int colorForRsrp(int rsrp) {
        if (!validRsrp(rsrp)) {
            return 0xFF29E3FF;
        }
        if (rsrp >= -85) {
            return 0xFF34F5A0;
        }
        if (rsrp >= -95) {
            return 0xFFA5E868;
        }
        if (rsrp >= -105) {
            return 0xFFFFB547;
        }
        return 0xFFFF5D73;
    }

    /** RSRP is never positive and the collector's accepted range goes down to -200. */
    static boolean validRsrp(int rsrp) {
        return rsrp != CellReader.NA && rsrp <= 0 && rsrp >= -200;
    }

    int color() {
        return colorForRsrp(rsrp);
    }
}
