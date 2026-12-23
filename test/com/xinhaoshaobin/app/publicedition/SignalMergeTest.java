package com.xinhaoshaobin.app.publicedition;

/** CellInfo-first merge checks: a stale SignalStrength must not overwrite measured cell fields. */
public class SignalMergeTest {
    static int n;

    static void eq(String what, int got, int want) {
        if (got != want) throw new AssertionError(what + " got=" + got + " want=" + want);
        n++;
    }

    static void truth(String what, boolean got, boolean want) {
        if (got != want) throw new AssertionError(what + " got=" + got + " want=" + want);
        n++;
    }

    public static void main(String[] args) {
        // NR: every fresh CellInfo value stays; the stale SS values may only fill missing fields.
        CellReader.Slot nr = new CellReader.Slot();
        nr.tech = "NR";
        nr.rsrp = -77;
        nr.rsrq = -10;
        nr.sinr = 21;
        nr.level = 4;
        CellReader.SubSignal staleNr = new CellReader.SubSignal();
        staleNr.rat = "NR";
        staleNr.rsrp = -74;
        staleNr.nrRsrp = -74;
        staleNr.nrRsrq = -11;
        staleNr.nrSinr = 19;
        staleNr.nrLevel = 5;
        truth("NR merge used", CellReader.fillMissingSignal(nr, staleNr), false);
        eq("NR RSRP kept", nr.rsrp, -77);
        eq("NR RSRQ kept", nr.rsrq, -10);
        eq("NR SINR kept", nr.sinr, 21);
        eq("NR level kept", nr.level, 4);

        // LTE on the RMX5010: CellInfo supplies RSRP/RSRQ/RSSI but leaves RSSNR invalid.
        CellReader.Slot lte = new CellReader.Slot();
        lte.tech = "LTE";
        lte.rsrp = -81;
        lte.rsrq = -6;
        lte.rssi = -53;
        lte.level = 4;
        CellReader.SubSignal staleLte = new CellReader.SubSignal();
        staleLte.rat = "LTE";
        staleLte.rsrp = -82;
        staleLte.lteRsrp = -82;
        staleLte.lteRsrq = -7;
        staleLte.lteSinr = 26;
        staleLte.lteRssi = -55;
        staleLte.lteLevel = 5;
        staleLte.lteTa = 7;
        truth("LTE merge used", CellReader.fillMissingSignal(lte, staleLte), true);
        eq("LTE RSRP kept", lte.rsrp, -81);
        eq("LTE RSRQ kept", lte.rsrq, -6);
        eq("LTE RSSI kept", lte.rssi, -53);
        eq("LTE level kept", lte.level, 4);
        eq("LTE missing SINR filled", lte.sinr, 26);
        eq("LTE missing TA filled", lte.ta, 7);

        // An empty CellInfo signal bank can be filled from SS, still guarded by null and RAT.
        CellReader.Slot missing = new CellReader.Slot();
        missing.tech = "NR";
        truth("NR missing fields used", CellReader.fillMissingSignal(missing, staleNr), true);
        eq("NR missing RSRP filled", missing.rsrp, -74);
        eq("NR missing RSRQ filled", missing.rsrq, -11);
        eq("NR missing SINR filled", missing.sinr, 19);
        truth("null SS", CellReader.fillMissingSignal(missing, null), false);
        staleNr.rat = "LTE";
        staleNr.rsrp = CellReader.NA;
        staleNr.nrRsrp = CellReader.NA;
        staleNr.nrRsrq = CellReader.NA;
        staleNr.nrSinr = CellReader.NA;
        staleNr.nrLevel = CellReader.NA;
        missing.rsrp = CellReader.NA;
        missing.rsrq = CellReader.NA;
        missing.sinr = CellReader.NA;
        truth("different RAT is ignored", CellReader.fillMissingSignal(missing, staleNr), false);
        eq("different RAT leaves NA", missing.rsrp, CellReader.NA);

        // Event-11 acceptance: a callback sample needs a serving cell and a usable RSRP.
        truth("null cell sample rejected", SignalEngine.usableCellSample(null), false);
        CellReader.Slot event11 = new CellReader.Slot();
        truth("signal-only cell sample rejected", SignalEngine.usableCellSample(event11), false);
        event11.hasCell = true;
        event11.rawRsrp = -77;
        truth("cell raw RSRP accepted", SignalEngine.usableCellSample(event11), true);
        event11.rawRsrp = CellReader.NA;
        event11.rsrp = -80;
        truth("cell smooth RSRP fallback accepted", SignalEngine.usableCellSample(event11), true);
        event11.rsrp = -300;
        truth("cell implausible RSRP rejected", SignalEngine.usableCellSample(event11), false);
        event11.rawRsrp = -78;
        event11.rsrp = -300;
        truth("cell raw RSRP takes priority", SignalEngine.usableCellSample(event11), true);

        // Map slot selection stays fixed: stale must never switch SLOT1 5G to SLOT2 4G.
        java.util.List<CellReader.Slot> mapSlots = new java.util.ArrayList<>();
        CellReader.Slot other = new CellReader.Slot();
        CellReader.Slot data = new CellReader.Slot();
        truth("null map slots", SignalEngine.pickServingSlot(null) == null, true);
        truth("empty map slots", SignalEngine.pickServingSlot(mapSlots) == null, true);
        other.hasCell = true;
        other.defaultData = false;
        other.stale = true;
        data.hasCell = true;
        data.defaultData = true;
        data.stale = true;
        mapSlots.add(other);
        mapSlots.add(data);
        truth("stale default data still wins", SignalEngine.pickServingSlot(mapSlots) == data, true);
        data.hasCell = false;
        truth("first serving slot is stable fallback",
                SignalEngine.pickServingSlot(mapSlots) == other, true);
        CellReader.Slot firstDefault = new CellReader.Slot();
        firstDefault.hasCell = true;
        firstDefault.defaultData = true;
        mapSlots.add(0, firstDefault);
        truth("first default data wins", SignalEngine.pickServingSlot(mapSlots) == firstDefault, true);
        other.hasCell = false;
        firstDefault.hasCell = false;
        truth("no map serving slot", SignalEngine.pickServingSlot(mapSlots) == null, true);

        System.out.println("SIGNAL MERGE TESTS PASSED (" + n + " checks)");
    }
}
