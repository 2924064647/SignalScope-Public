package com.xinhaoshaobin.app.publicedition;

/** Host tests for CSV formula-injection escaping and numeric-column exemption (P2-29). */
public final class CsvEscapeTest {
    private static int checks;

    private static void check(String label, boolean ok) {
        checks++;
        if (!ok) throw new AssertionError(label);
    }

    private static void eq(String label, Object got, Object want) {
        checks++;
        if (got == null ? want != null : !got.equals(want)) {
            throw new AssertionError(label + ": got=" + got + " want=" + want);
        }
    }

    public static void main(String[] args) {
        plainAndNumeric();
        formulaGuards();
        quoting();
        lines();
        System.out.println("CSV ESCAPE TESTS PASSED (" + checks + " checks)");
    }

    private static void plainAndNumeric() {
        eq("plain text unchanged", Csv.esc("abc"), "abc");
        eq("empty", Csv.esc(""), "");
        eq("null", Csv.esc(null), "");
        // Numeric columns must stay numeric: no apostrophe, no quotes.
        eq("negative RSSI stays numeric", Csv.esc("-90"), "-90");
        eq("negative NA stays numeric", Csv.esc("-2147483648"), "-2147483648");
        eq("decimal latitude stays numeric", Csv.esc("26.5"), "26.5");
        eq("signed positive numeric", Csv.esc("+26.5"), "+26.5");
        eq("exponent numeric", Csv.esc("1e-3"), "1e-3");
        eq("zero", Csv.esc("0"), "0");
        check("isPlainNumber 123", Csv.isPlainNumber("123"));
        check("isPlainNumber -1.5", Csv.isPlainNumber("-1.5"));
        check("isPlainNumber .5", Csv.isPlainNumber(".5"));
        check("isPlainNumber 1e+3", Csv.isPlainNumber("1e+3"));
        check("isPlainNumber rejects 1,234", !Csv.isPlainNumber("1,234"));
        check("isPlainNumber rejects NaN", !Csv.isPlainNumber("NaN"));
        check("isPlainNumber rejects 12a", !Csv.isPlainNumber("12a"));
        check("isPlainNumber rejects dangling exponent", !Csv.isPlainNumber("1e"));
        check("isPlainNumber rejects sign only", !Csv.isPlainNumber("-"));
    }

    private static void formulaGuards() {
        eq("equals formula prefixed+quoted", Csv.esc("=1+1"), "\"'=1+1\"");
        eq("plus formula", Csv.esc("+cmd"), "\"'+cmd\"");
        eq("minus text (not numeric)", Csv.esc("-cmd"), "\"'-cmd\"");
        eq("at formula", Csv.esc("@SUM(1)"), "\"'@SUM(1)\"");
        eq("leading spaces before formula", Csv.esc("  =1+1"), "\"'  =1+1\"");
        eq("leading tab text", Csv.esc("\tabc"), "\"'\tabc\"");
        eq("leading CR text", Csv.esc("\rabc"), "\"'\rabc\"");
        eq("HYPERLINK payload escaped", Csv.esc("=HYPERLINK(\"http://evil\",\"x\")"),
                "\"'=HYPERLINK(\"\"http://evil\"\",\"\"x\"\")\"");
        check("attacker SSID is guarded", Csv.esc("=cmd|' /C calc'!A0").startsWith("\"'="));
        check("DDE payload guarded", Csv.esc("=1+1+cmd|' /C calc'!A0").startsWith("\"'="));
        check("minus-prefixed SSID guarded", Csv.esc("--evil").startsWith("\"'-"));
        check("plain SSID is not guarded", !Csv.esc("Office WiFi 5G").startsWith("'"));
        check("ordinary negative number is not guarded", !Csv.esc("-75").startsWith("'"));
        check("needsFormulaGuard equals", Csv.needsFormulaGuard("=x"));
        check("needsFormulaGuard numeric false", !Csv.needsFormulaGuard("-75"));
        check("needsFormulaGuard empty false", !Csv.needsFormulaGuard(""));
        check("needsFormulaGuard blank false", !Csv.needsFormulaGuard("   "));
    }

    private static void quoting() {
        eq("comma quoted", Csv.esc("a,b"), "\"a,b\"");
        eq("quote doubled", Csv.esc("say \"hi\""), "\"say \"\"hi\"\"\"");
        eq("newline quoted", Csv.esc("a\nb"), "\"a\nb\"");
        eq("CR quoted", Csv.esc("a\rb"), "\"a\rb\"");
        eq("tab quoted", Csv.esc("a\tb"), "\"a\tb\"");
        eq("guarded field containing comma", Csv.esc("=A1,B1"), "\"'=A1,B1\"");
    }

    private static void lines() {
        eq("plain line", Csv.line("ssid", "rssi_dbm", "-45"), "ssid,rssi_dbm,-45\n");
        eq("guarded first cell", Csv.line("=1+1", "x"), "\"'=1+1\",x\n");
        eq("numeric cells stay numeric", Csv.line("a", "-90", "26.5", "1"), "a,-90,26.5,1\n");
        eq("empty cells", Csv.line("a", "", "b"), "a,,b\n");
    }
}
