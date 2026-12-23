package com.xinhaoshaobin.app.publicedition;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.List;

/**
 * Host tests for the CSV import hardening: quote start rules, delimiter sniffing
 * (blank lines/title row/quotes), UTF-16BE and BOM-less UTF-16, streamed parse with
 * GBK fallback, heap-based size cap, and coordinate validation / swap hints.
 */
public final class SiteCsvTest {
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

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final Charset GBK = Charset.forName("GBK");
    private static final Charset UTF16LE = Charset.forName("UTF-16LE");
    private static final Charset UTF16BE = Charset.forName("UTF-16BE");

    public static void main(String[] args) throws Exception {
        quoting();
        sniffing();
        headerHandling();
        decoding();
        streaming();
        sizeLimits();
        buildingAndValidation();
        System.out.println("SITE CSV TESTS PASSED (" + checks + " checks)");
    }

    private static void quoting() {
        // A quote in the middle of an unquoted field is data; it must not swallow the
        // following separator/newline (the old parser entered quote mode on any '"').
        SiteCsv.Table t = SiteCsv.parse("name,note\nA\"B,x\nC,next\n");
        eq("mid-field quote keeps record", t.rows.size(), 2);
        eq("mid-field quote is literal", t.rows.get(0)[0], "A\"B");
        eq("field after literal quote", t.rows.get(0)[1], "x");
        eq("next row survives", t.rows.get(1)[0], "C");

        SiteCsv.Table q = SiteCsv.parse("name,note\nA\"B,\"C,D\"\n");
        eq("valid quoted field after literal quote", q.rows.get(0)[0], "A\"B");
        eq("quoted comma stays in one field", q.rows.get(0)[1], "C,D");

        SiteCsv.Table d = SiteCsv.parse("name,note\n\"say \"\"hi\"\"\",ok\n");
        eq("doubled quote unescaped", d.rows.get(0)[0], "say \"hi\"");
        eq("field after quoted field", d.rows.get(0)[1], "ok");

        String[] sp = SiteCsv.split("A\"B,\"C,D\",E", ',');
        eq("split size", sp.length, 3);
        eq("split mid quote literal", sp[0], "A\"B");
        eq("split quoted comma", sp[1], "C,D");
        eq("split last", sp[2], "E");
    }

    private static void sniffing() {
        SiteCsv.Table semi = SiteCsv.parse("\n\nname;lat;lon\nA;26.5;109.1\n");
        eq("leading blank lines do not force comma", semi.delimiter, ";");
        eq("semicolon header columns", semi.header.size(), 3);
        eq("semicolon rows", semi.rows.size(), 1);
        eq("semicolon last field", semi.rows.get(0)[2], "109.1");

        SiteCsv.Table tab = SiteCsv.parse("\n \nname\tlat\tlon\nA\t26.5\t109.1\n");
        eq("tab after blank/space lines", tab.delimiter, "\t");
        eq("tab header columns", tab.header.size(), 3);

        SiteCsv.Table quotedSemi = SiteCsv.parse("name;note\nA;\"x;y\"\n");
        eq("semicolon delimiter with quoted semicolon", quotedSemi.delimiter, ";");
        eq("quoted semicolon is data", quotedSemi.rows.get(0)[1], "x;y");

        SiteCsv.Table quotedComma = SiteCsv.parse("tag,note\n\"a,b\",x\n");
        eq("quoted comma does not win sniff", quotedComma.delimiter, ",");
        eq("quoted comma data", quotedComma.rows.get(0)[0], "a,b");
        eq("second field after quoted comma", quotedComma.rows.get(0)[1], "x");
    }

    private static void headerHandling() {
        // A one-cell title row before the real header is skipped; a genuinely
        // single-column CSV still uses its first line as the header.
        SiteCsv.Table titled = SiteCsv.parse("\u5de5\u53c2\u5bfc\u51fa\nname,lat,lon\nA,26.5,109.1\n");
        eq("title row skipped: header columns", titled.header.size(), 3);
        eq("title row skipped: first header", titled.header.get(0), "name");
        eq("title row skipped: rows", titled.rows.size(), 1);
        eq("title row skipped: row data", titled.rows.get(0)[0], "A");

        SiteCsv.Table single = SiteCsv.parse("name\nA\nB\n");
        eq("single-column header kept", single.header.size(), 1);
        eq("single-column header name", single.header.get(0), "name");
        eq("single-column rows", single.rows.size(), 2);
        eq("single-column row B", single.rows.get(1)[0], "B");

        SiteCsv.Table bom = SiteCsv.parse("\uFEFFname,lat\nA,1\n");
        eq("string BOM stripped", bom.header.get(0), "name");

        // Row cap still enforced on the streamed parser.
        StringBuilder sb = new StringBuilder("a,b\n");
        for (int i = 0; i < 200001; i++) sb.append(i).append(",x\n");
        SiteCsv.Table big = SiteCsv.parse(sb.toString());
        eq("200000 row cap", big.rows.size(), 200000);
        check("row cap sets truncated", big.truncated);
    }

    private static void decoding() throws Exception {
        byte[] be = "\uFEFFname,lat\nA,26.5\n".getBytes(UTF16BE);
        eq("UTF-16BE BOM decoded", SiteCsv.decode(be), "name,lat\nA,26.5\n");

        byte[] leNoBom = "name,lat\nA,26.5\n".getBytes(UTF16LE);
        eq("BOM-less UTF-16LE sniffed", SiteCsv.decode(leNoBom), "name,lat\nA,26.5\n");

        byte[] beNoBom = "name,lat\nA,26.5\n".getBytes(UTF16BE);
        eq("BOM-less UTF-16BE sniffed", SiteCsv.decode(beNoBom), "name,lat\nA,26.5\n");

        byte[] gbk = "\u540d\u79f0,\u7ef4\u5ea6\n\u57fa\u7ad9A,26.5\n".getBytes(GBK);
        eq("GBK fallback", SiteCsv.decode(gbk), "\u540d\u79f0,\u7ef4\u5ea6\n\u57fa\u7ad9A,26.5\n");

        byte[] utf8 = "\u540d\u79f0,\u7ef4\u5ea6\n\u57fa\u7ad9A,26.5\n".getBytes(UTF8);
        eq("clean UTF-8", SiteCsv.decode(utf8), "\u540d\u79f0,\u7ef4\u5ea6\n\u57fa\u7ad9A,26.5\n");

        byte[] bomUtf8 = new byte[3 + utf8.length];
        bomUtf8[0] = (byte) 0xEF;
        bomUtf8[1] = (byte) 0xBB;
        bomUtf8[2] = (byte) 0xBF;
        System.arraycopy(utf8, 0, bomUtf8, 3, utf8.length);
        eq("UTF-8 BOM decoded", SiteCsv.decode(bomUtf8), "\u540d\u79f0,\u7ef4\u5ea6\n\u57fa\u7ad9A,26.5\n");
    }

    private static void streaming() throws Exception {
        byte[] utf8 = "\u540d\u79f0,\u7ecf\u5ea6,\u7ef4\u5ea6\n\u57fa\u7ad9A,109.1,26.5\n".getBytes(UTF8);
        SiteCsv.Table t = SiteCsv.parseStream(() -> new ByteArrayInputStream(utf8), 1 << 20);
        eq("stream UTF-8 header", t.header.size(), 3);
        eq("stream UTF-8 row", t.rows.get(0)[0], "\u57fa\u7ad9A");
        eq("stream UTF-8 lat", t.rows.get(0)[2], "26.5");

        byte[] gbk = "\u540d\u79f0,\u7ecf\u5ea6,\u7ef4\u5ea6\n\u57fa\u7ad9A,109.1,26.5\n".getBytes(GBK);
        SiteCsv.Table g = SiteCsv.parseStream(() -> new ByteArrayInputStream(gbk), 1 << 20);
        eq("stream GBK fallback header", g.header.get(0), "\u540d\u79f0");
        eq("stream GBK fallback row", g.rows.get(0)[0], "\u57fa\u7ad9A");
        eq("stream GBK charset", g.charset, "GBK");

        byte[] le = "\uFEFF\u540d\u79f0,\u7ef4\u5ea6\n\u57fa\u7ad9A,26.5\n".getBytes(UTF16LE);
        SiteCsv.Table u = SiteCsv.parseStream(() -> new ByteArrayInputStream(le), 1 << 20);
        eq("stream UTF-16LE BOM header", u.header.get(0), "\u540d\u79f0");
        eq("stream UTF-16LE BOM row", u.rows.get(0)[0], "\u57fa\u7ad9A");

        byte[] titled = "\u5de5\u53c2\u5bfc\u51fa\nname;lat;lon\nA;26.5;109.1\n".getBytes(UTF8);
        SiteCsv.Table s = SiteCsv.parseStream(() -> new ByteArrayInputStream(titled), 1 << 20);
        eq("stream title row + semicolon header", s.header.size(), 3);
        eq("stream title row + semicolon delimiter", s.delimiter, ";");
        eq("stream title row + semicolon rows", s.rows.size(), 1);
    }

    private static void sizeLimits() throws Exception {
        eq("heap/8 cap (128MB heap)", SiteCsv.readLimitBytes(128L * 1024 * 1024), 16 * 1024 * 1024);
        eq("hard 64MB ceiling", SiteCsv.readLimitBytes(1024L * 1024 * 1024), 64 * 1024 * 1024);
        eq("2MB floor on tiny heap", SiteCsv.readLimitBytes(8L * 1024 * 1024), 2 * 1024 * 1024);
        eq("0 heap -> floor", SiteCsv.readLimitBytes(0L), 2 * 1024 * 1024);
        int live = SiteCsv.maxReadBytes();
        check("live cap within [2MB,64MB]", live >= 2 * 1024 * 1024 && live <= 64 * 1024 * 1024);

        boolean threw = false;
        try {
            SiteCsv.readAll(new ByteArrayInputStream(new byte[100]), 50);
        } catch (IOException e) {
            threw = true;
            check("readAll limit message names the cap", e.getMessage() != null
                    && e.getMessage().contains("\u4e0a\u9650"));
        }
        check("readAll enforces a custom byte cap", threw);

        threw = false;
        try {
            SiteCsv.parseStream(() -> new ByteArrayInputStream(new byte[200]), 100);
        } catch (IOException e) {
            threw = true;
        }
        check("parseStream enforces the byte cap early", threw);

        threw = false;
        try {
            SiteCsv.parseStream(() -> null, 1024);
        } catch (IOException e) {
            threw = true;
        }
        check("null stream is reported", threw);
    }

    private static void buildingAndValidation() {
        SiteCsv.Table t = SiteCsv.parse("name,pci,lat,lon,tech\n"
                + "A,1,26.5,109.1,LTE\n"      // valid
                + "B,2,999,109.1,LTE\n"       // latitude out of range
                + "C,3,109.1,26.5,LTE\n"      // lat/lon look swapped
                + "D,4,NaN,109.1,LTE\n"       // NaN
                + "E,5,,109.1,LTE\n"          // missing
                + "F,6,26.5,181,LTE\n");      // longitude out of range
        int[] map = SiteCsv.autoMap(t.header);
        check("autoMap mapped lat", map[5] == 2);
        check("autoMap mapped lon", map[6] == 3);
        check("autoMap mapped tech", map[9] == 4);
        SiteCsv.BuildResult r = SiteCsv.buildChecked(t, map, "t.csv");
        eq("rows counted", r.rows, 6);
        eq("valid rows", r.valid, 1);
        eq("invalid rows", r.invalid, 5);
        eq("build result size", r.sites.size(), 1);
        eq("valid site name", r.sites.get(0).name, "A");
        check("one stray swap is not flagged as likely swap", !r.swappedLikely);
        eq("legacy build() keeps only valid sites", SiteCsv.build(t, map, "t.csv").size(), 1);

        SiteCsv.Table swapped = SiteCsv.parse("name,pci,lat,lon,tech\n"
                + "A,1,109.1,26.5,LTE\n"
                + "B,2,109.2,26.6,LTE\n"
                + "C,3,abc,109.1,LTE\n");
        SiteCsv.BuildResult s = SiteCsv.buildChecked(swapped, SiteCsv.autoMap(swapped.header), "s.csv");
        eq("swapped table invalid rows", s.invalid, 3);
        eq("swapped table valid rows", s.valid, 0);
        check("majority of invalid rows look swapped", s.swappedLikely);
        check("swapped table yields no sites", s.sites.isEmpty());

        check("looksSwapped positive", SiteCsv.looksSwapped(109.1, 26.5));
        check("looksSwapped normal is false", !SiteCsv.looksSwapped(26.5, 109.1));
        check("looksSwapped NaN is false", !SiteCsv.looksSwapped(Double.NaN, 26.5));
        check("looksSwapped out-of-longitude is false", !SiteCsv.looksSwapped(999, 26.5));

        List<Site> none = SiteCsv.build(SiteCsv.parse("name,lat,lon\nA,91,109\n"),
                new int[]{0, -1, -1, -1, -1, 1, 2, -1, -1, -1}, "");
        check("invalid coordinates never reach the importer", none.isEmpty());
    }
}
