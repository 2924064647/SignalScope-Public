package com.xinhaoshaobin.app.publicedition;

/** Main-thread tokens for Wi-Fi reads. Pausing discards automatic reads, not user requests. */
final class WifiRefreshGate {
    private long lifecycle;
    private long automatic;

    static final class Read {
        private final long lifecycle;
        private final long automatic;
        private final boolean manual;

        private Read(long lifecycle, long automatic, boolean manual) {
            this.lifecycle = lifecycle;
            this.automatic = automatic;
            this.manual = manual;
        }
    }

    Read begin(boolean manual) {
        return new Read(lifecycle, automatic, manual);
    }

    void pauseAutomatic() {
        automatic++;
    }

    void leaveScreen() {
        lifecycle++;
    }

    boolean accepts(Read read) {
        return read.lifecycle == lifecycle && (read.manual || read.automatic == automatic);
    }

    static boolean hasNewScan(long requestUs, long latestResultUs) {
        return requestUs > 0 && latestResultUs >= requestUs;
    }
}
