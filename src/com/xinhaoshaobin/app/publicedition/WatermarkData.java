package com.xinhaoshaobin.app.publicedition;

/**
 * Everything the watermark card shows, captured once per preview tick / shutter press.
 *
 * <p>Plain data only: no Android types, so the class can be copied on the capture thread
 * without sharing mutable state with the preview. {@link #copy()} is a deep copy (every
 * field is a primitive or an immutable String).
 */
final class WatermarkData {

    /** Wall-clock capture time (System.currentTimeMillis). 0 means "not known yet". */
    long takenAtMs;

    boolean hasLocation;
    double latitude;
    double longitude;

    boolean hasAltitude;
    double altitudeMeters;

    boolean hasHeading;
    float headingDegrees;

    boolean hasCell;
    int slotIndex = -1;
    /** Serving cell identity (NCI/ECI), -1 when unknown; used for the capture-time site fallback. */
    long cellId = -1L;

    String tech = "";
    String networkMode = "";
    String band = "";
    int arfcn = CellReader.NA;
    int pci = CellReader.NA;
    int rsrp = CellReader.NA;
    int rsrq = CellReader.NA;
    int sinr = CellReader.NA;

    /** Per-subscription LTE RSSNR fallback (only used when {@link #sinr} is NA). */
    boolean hasReportedLteSinr;
    int reportedLteSinr = CellReader.NA;

    String siteName = "";
    boolean siteMatched;
    boolean hasDistance;
    double distanceMeters;

    WatermarkData() {
    }

    /** Deep, independent copy. Strings are immutable, so copying the references is enough. */
    WatermarkData copy() {
        WatermarkData c = new WatermarkData();
        c.takenAtMs = takenAtMs;
        c.hasLocation = hasLocation;
        c.latitude = latitude;
        c.longitude = longitude;
        c.hasAltitude = hasAltitude;
        c.altitudeMeters = altitudeMeters;
        c.hasHeading = hasHeading;
        c.headingDegrees = headingDegrees;
        c.hasCell = hasCell;
        c.slotIndex = slotIndex;
        c.cellId = cellId;
        c.tech = tech;
        c.networkMode = networkMode;
        c.band = band;
        c.arfcn = arfcn;
        c.pci = pci;
        c.rsrp = rsrp;
        c.rsrq = rsrq;
        c.sinr = sinr;
        c.hasReportedLteSinr = hasReportedLteSinr;
        c.reportedLteSinr = reportedLteSinr;
        c.siteName = siteName;
        c.siteMatched = siteMatched;
        c.hasDistance = hasDistance;
        c.distanceMeters = distanceMeters;
        return c;
    }
}
