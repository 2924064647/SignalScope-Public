package com.xinhaoshaobin.app.publicedition;

import android.telephony.TelephonyManager;

/**
 * Plain-JVM checks for the "4G/5G 组网" label fallback.
 *
 * <p>Some ROMs deliver a serving NR cell without a usable SignalStrength timestamp or
 * without LTE/NR values in SignalStrength; the old code then left networkMode empty
 * and the home page displayed "—". resolveNetworkMode must still produce SA/NSA/LTE
 * from the serving RAT and data network type.
 */
public final class NetworkModeTest {
    private static int failed;

    public static void main(String[] args) {
        int nr = TelephonyManager.NETWORK_TYPE_NR;
        int lte = TelephonyManager.NETWORK_TYPE_LTE;
        int unknown = TelephonyManager.NETWORK_TYPE_UNKNOWN;

        expect("NR cell + NR data -> SA",
                CellReader.resolveNetworkMode("", "NR", nr, false), "SA");
        expect("NR cell + LTE data -> NSA",
                CellReader.resolveNetworkMode("", "NR", lte, false), "NSA");
        expect("NR cell + LTE anchor leg -> NSA",
                CellReader.resolveNetworkMode("", "NR", unknown, true), "NSA");
        expect("NR cell + unknown data type still yields SA",
                CellReader.resolveNetworkMode("", "NR", unknown, false), "SA");
        expect("known ServiceState NSA wins",
                CellReader.resolveNetworkMode("NSA", "NR", nr, false), "NSA");
        expect("known ServiceState SA wins",
                CellReader.resolveNetworkMode("SA", "NR", lte, true), "SA");
        expect("stale LTE label on NR cell is corrected",
                CellReader.resolveNetworkMode("LTE", "NR", nr, false), "SA");
        expect("LTE cell -> LTE",
                CellReader.resolveNetworkMode("", "LTE", lte, false), "LTE");
        expect("LTE cell with NSA evidence -> NSA",
                CellReader.resolveNetworkMode("NSA", "LTE", lte, true), "NSA");
        expect("LTE cell from NR data type fallback",
                CellReader.resolveNetworkMode("", "LTE", nr, false), "LTE");
        expect("no cell + NR data -> SA",
                CellReader.resolveNetworkMode("", "", nr, false), "SA");
        expect("no cell + LTE data -> LTE",
                CellReader.resolveNetworkMode("", "", lte, false), "LTE");
        expect("GSM with LTE data -> LTE",
                CellReader.resolveNetworkMode("", "GSM", lte, false), "LTE");
        expect("nothing known -> empty",
                CellReader.resolveNetworkMode("", "", unknown, false), "");
        expect("null inputs -> empty",
                CellReader.resolveNetworkMode(null, null, unknown, false), "");
        expect("existing label preserved for other RATs",
                CellReader.resolveNetworkMode("ENDC", "WCDMA", unknown, false), "ENDC");

        System.out.println(failed == 0 ? "NETWORK MODE TESTS PASSED (" + 16 + " checks)"
                : failed + " TEST(S) FAILED");
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static void expect(String what, Object actual, Object expected) {
        if (!expected.equals(actual)) {
            failed++;
            System.out.println("FAIL " + what + ": expected " + expected + " got " + actual);
        }
    }
}
