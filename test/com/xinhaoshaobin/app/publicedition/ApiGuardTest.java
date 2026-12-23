package com.xinhaoshaobin.app.publicedition;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Lightweight replacement for Android lint's NewApi check.  The project has no
 * Gradle/lint installation, so this guards the high-impact APIs that have
 * already caused real issues (see the 2026-12-18 audit).  Run from the project
 * root, like BuiltinGongcanCsvTest.
 */
public final class ApiGuardTest {
    private static int checks;

    private static void check(String what, boolean ok) {
        checks++;
        if (!ok) throw new AssertionError(what);
    }

    private static String read(String... parts) throws Exception {
        Path p = Paths.get("src", "com", "xinhaoshaobin", "app", "publicedition");
        for (String part : parts) p = p.resolve(part);
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
    }

    private static boolean guardedBefore(String source, String call, String guard) {
        int at = source.indexOf(call);
        if (at < 0) return false;
        int from = Math.max(0, at - 1200);
        return source.substring(from, at).contains(guard);
    }

    /** Every occurrence (not only the first) must have the guard just before it. */
    private static boolean guardedAll(String source, String call, String guard) {
        int from = 0;
        boolean found = false;
        while (true) {
            int at = source.indexOf(call, from);
            if (at < 0) return found;
            found = true;
            int window = Math.max(0, at - 1200);
            if (!source.substring(window, at).contains(guard)) return false;
            from = at + call.length();
        }
    }

    public static void main(String[] args) throws Exception {
        String se = read("SignalEngine.java");
        String cr = read("CellReader.java");

        check("getServiceState guarded to API 26",
                guardedBefore(se, "tm.getServiceState()", "Build.VERSION.SDK_INT >= 26"));
        check("getCellSignalStrengths guarded to API 29",
                guardedBefore(cr, "ss.getCellSignalStrengths()", "Build.VERSION.SDK_INT < 29"));
        check("requestCellInfoUpdate guarded to API 29",
                guardedBefore(cr, "t.requestCellInfoUpdate(", "Build.VERSION.SDK_INT < 29"));
        check("TelephonyCallback registration guarded to API 31",
                guardedBefore(se, "SignalCallback31.registerSignal(", "Build.VERSION.SDK_INT >= 31"));
        check("TelephonyCallback cell registration guarded to API 31",
                guardedAll(se, "SignalCallback31.registerCellInfo(",
                        "Build.VERSION.SDK_INT >= 31"));
        check("TelephonyCallback unregister guarded to API 31",
                guardedBefore(se, "SignalCallback31.unregister(", "Build.VERSION.SDK_INT >= 31"));
        check("every TelephonyCallback unregister call guarded to API 31",
                guardedAll(se, "SignalCallback31.unregister(", "Build.VERSION.SDK_INT >= 31"));

        String build = new String(Files.readAllBytes(Paths.get("build.ps1")),
                StandardCharsets.UTF_8);
        check("build.ps1 runs unit tests", build.contains("unit tests") && build.contains("*Test.java"));
        check("build.ps1 has no hard-coded signing password",
                !build.contains("storepass android") && !build.contains("pass:android"));

        System.out.println("API GUARD TESTS PASSED (" + checks + " checks)");
    }
}
