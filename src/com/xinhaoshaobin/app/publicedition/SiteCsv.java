package com.xinhaoshaobin.app.publicedition;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** CSV reader for engineering parameters: encoding sniffing, delimiter sniffing, mapping. */
final class SiteCsv {

    static final String[] FIELD_KEYS = {
            "name", "enodeb", "cellid", "pci", "arfcn", "lat", "lon", "azimuth", "band", "tech"};
    static final String[] FIELD_LABELS = {
            "\u5c0f\u533a\u540d\u79f0", "eNodeB/gNodeB", "\u5c0f\u533a ID", "PCI",
            "\u9891\u70b9", "\u7eac\u5ea6", "\u7ecf\u5ea6", "\u65b9\u4f4d\u89d2", "BAND", "\u5236\u5f0f"};

    private SiteCsv() {
    }

    static final class Table {
        final List<String> header = new ArrayList<>();
        final List<String[]> rows = new ArrayList<>();
        String delimiter = ",";
        String charset = "UTF-8";
        boolean truncated;
    }

    /** Re-openable source: an import may be read twice when UTF-8 must fall back to GBK. */
    interface Opener {
        InputStream open() throws IOException;
    }

    private static final int MAX_ROWS = 200000;
    /** Hard upper bound (also used by the previous 64 MB reader). */
    private static final int MAX_READ_BYTES = 64 * 1024 * 1024;
    /** Never accept less than this even on a tiny heap; larger files are rejected early. */
    private static final int MIN_READ_BYTES = 2 * 1024 * 1024;
    private static final int SNIFF_CHARS = 8192;
    private static final int MAX_SNIFF_LINES = 20;

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final Charset UTF16LE = Charset.forName("UTF-16LE");
    private static final Charset UTF16BE = Charset.forName("UTF-16BE");
    private static final Charset GBK = Charset.forName("GBK");
    private static final Charset LATIN1 = Charset.forName("ISO-8859-1");

    // ------------------------------------------------------------- size limits

    /**
     * Byte cap for one import based on the Java heap: an 8th of maxMemory (leaving room
     * for the decoded text and the parsed table), clamped to [2 MB, 64 MB]. A 64 MB CSV
     * needed 250-350 MB of peak heap before (bytes + UTF-16 String + String[] rows), so
     * reading it on a 256 MB phone ended in OutOfMemoryError. Larger files are rejected
     * up front with a clear message instead of crashing.
     */
    static int readLimitBytes(long maxHeapBytes) {
        long byHeap = maxHeapBytes <= 0L ? 0L : maxHeapBytes / 8L;
        long v = Math.max((long) MIN_READ_BYTES, Math.min((long) MAX_READ_BYTES, byHeap));
        return (int) v;
    }

    /** Byte cap for this device, evaluated fresh so tests can exercise the pure helper. */
    static int maxReadBytes() {
        long heap;
        try {
            heap = Runtime.getRuntime().maxMemory();
        } catch (Throwable t) {
            heap = 0L;
        }
        return readLimitBytes(heap);
    }

    static String limitText(int bytes) {
        if (bytes >= 1024 * 1024) {
            return (bytes / (1024 * 1024)) + "MB";
        }
        return bytes + "B";
    }

    static byte[] readAll(InputStream in) throws Exception {
        return readAll(in, maxReadBytes());
    }

    static byte[] readAll(InputStream in, int maxBytes) throws Exception {
        if (in == null) {
            throw new IOException("\u65e0\u6cd5\u6253\u5f00\u6587\u4ef6");
        }
        int limit = maxBytes > 0 ? maxBytes : maxReadBytes();
        ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.min(limit, 1024 * 1024));
        byte[] buf = new byte[8192];
        int n;
        int total = 0;
        while ((n = in.read(buf)) > 0) {
            // Check before writing: the old code let the stream grow first and only then
            // rejected it, so it could still allocate more than the advertised cap.
            if (total + n > limit) {
                throw new IOException("\u6587\u4ef6\u8d85\u8fc7 " + limitText(limit) + " \u4e0a\u9650");
            }
            total += n;
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    // ---------------------------------------------------------------- decoding

    private static final class Encoding {
        final Charset charset;
        final int bom;
        final boolean strictUtf8;

        Encoding(Charset charset, int bom, boolean strictUtf8) {
            this.charset = charset;
            this.bom = bom;
            this.strictUtf8 = strictUtf8;
        }
    }

    /**
     * BOM first, then a NUL-byte heuristic for BOM-less UTF-16LE/BE, otherwise UTF-8 with
     * a strict decode and GBK fallback. The old code only knew the UTF-8 and UTF-16LE
     * BOMs, so UTF-16BE (and BOM-less UTF-16LE, which some Windows exports produce) was
     * decoded as UTF-8/GBK garbage.
     */
    private static Encoding sniffEncoding(byte[] sample, int len) {
        if (len >= 3 && (sample[0] & 0xFF) == 0xEF && (sample[1] & 0xFF) == 0xBB
                && (sample[2] & 0xFF) == 0xBF) {
            return new Encoding(UTF8, 3, false);
        }
        if (len >= 2 && (sample[0] & 0xFF) == 0xFF && (sample[1] & 0xFF) == 0xFE) {
            return new Encoding(UTF16LE, 2, false);
        }
        if (len >= 2 && (sample[0] & 0xFF) == 0xFE && (sample[1] & 0xFF) == 0xFF) {
            return new Encoding(UTF16BE, 2, false);
        }
        if (len >= 4) {
            int pairs = len / 2;
            int evenZero = 0;
            int oddZero = 0;
            for (int i = 0; i + 1 < len; i += 2) {
                if (sample[i] == 0) evenZero++;
                if (sample[i + 1] == 0) oddZero++;
            }
            // In ASCII-heavy UTF-16 one byte of each pair is NUL: high byte at the odd
            // position for LE, at the even position for BE. UTF-8 CSV/GBK has no NULs.
            int zeros = evenZero + oddZero;
            if (zeros >= Math.max(2, pairs / 4)) {
                if (oddZero > evenZero * 4) {
                    return new Encoding(UTF16LE, 0, false);
                }
                if (evenZero > oddZero * 4) {
                    return new Encoding(UTF16BE, 0, false);
                }
            }
        }
        return new Encoding(UTF8, 0, true);
    }

    /** Decodes with BOM / UTF-16 / strict UTF-8 / GBK fallback (Chinese Excel exports are often GBK). */
    static String decode(byte[] data) {
        if (data == null || data.length == 0) {
            return "";
        }
        Encoding enc = sniffEncoding(data, data.length);
        if (enc.bom > 0) {
            return new String(data, enc.bom, data.length - enc.bom, enc.charset);
        }
        if (enc.charset != UTF8) {
            return new String(data, enc.charset);
        }
        // new String(...) silently replaces invalid bytes, so decode strictly instead:
        // only a clean UTF-8 decode wins, otherwise assume GBK.
        CharsetDecoder dec = UTF8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return dec.decode(ByteBuffer.wrap(data)).toString();
        } catch (Exception notUtf8) {
            try {
                return new String(data, GBK);
            } catch (Exception e2) {
                return new String(data, LATIN1);
            }
        }
    }

    // ------------------------------------------------------------ stream input

    /**
     * Streams a CSV without first materialising the whole file as byte[] + String.
     * The byte cap still applies (counted while reading), the BOM/encoding is detected
     * from the first 64 KB, and a malformed UTF-8 stream is retried from the beginning
     * as GBK through the same {@link Opener}. Preferred entry point for imports.
     */
    static Table parseStream(Opener opener, int maxBytes) throws IOException {
        if (opener == null) {
            throw new IOException("\u65e0\u6cd5\u6253\u5f00\u6587\u4ef6");
        }
        int limit = maxBytes > 0 ? maxBytes : maxReadBytes();
        byte[] sample = readSample(opener, limit);
        Encoding enc = sniffEncoding(sample, sample.length);
        if (enc.charset == UTF16LE || enc.charset == UTF16BE) {
            return parseDecoded(opener, enc, limit);
        }
        if (enc.bom > 0) {
            return parseDecoded(opener, enc, limit);
        }
        try {
            return parseDecoded(opener, new Encoding(UTF8, 0, true), limit);
        } catch (CharacterCodingException malformed) {
            // A single invalid UTF-8 byte used to flip the whole file to GBK; here the
            // strict attempt fails at that byte and the parse restarts cleanly as GBK.
            return parseDecoded(opener, new Encoding(GBK, 0, false), limit);
        }
    }

    private static byte[] readSample(Opener opener, int limit) throws IOException {
        InputStream in = opener.open();
        if (in == null) {
            throw new IOException("\u65e0\u6cd5\u6253\u5f00\u6587\u4ef6");
        }
        try {
            int want = (int) Math.min(65536L, (long) limit + 1L);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.min(want, 8192));
            byte[] buf = new byte[8192];
            int total = 0;
            while (total < want) {
                int n = in.read(buf, 0, Math.min(buf.length, want - total));
                if (n < 0) {
                    break;
                }
                total += n;
                bos.write(buf, 0, n);
            }
            if (total > limit) {
                throw new IOException("\u6587\u4ef6\u8d85\u8fc7 " + limitText(limit) + " \u4e0a\u9650");
            }
            return bos.toByteArray();
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static Table parseDecoded(Opener opener, Encoding enc, int limit) throws IOException {
        InputStream raw = opener.open();
        if (raw == null) {
            throw new IOException("\u65e0\u6cd5\u6253\u5f00\u6587\u4ef6");
        }
        BoundedInputStream bin = new BoundedInputStream(raw, limit, limitText(limit));
        try {
            if (enc.bom > 0) {
                skipFully(bin, enc.bom);
            }
            CharsetDecoder decoder = enc.charset.newDecoder();
            if (enc.strictUtf8) {
                decoder.onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT);
            } else {
                decoder.onMalformedInput(CodingErrorAction.REPLACE)
                        .onUnmappableCharacter(CodingErrorAction.REPLACE);
            }
            Reader reader = new InputStreamReader(bin, decoder);
            return parseChars(reader, enc.charset.name());
        } finally {
            try {
                bin.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static void skipFully(InputStream in, int n) throws IOException {
        byte[] skip = new byte[Math.min(n, 8)];
        int left = n;
        while (left > 0) {
            int r = in.read(skip, 0, Math.min(skip.length, left));
            if (r < 0) {
                break;
            }
            left -= r;
        }
    }

    private static final class BoundedInputStream extends FilterInputStream {
        private final long limit;
        private final String label;
        private long total;

        BoundedInputStream(InputStream in, long limit, String label) {
            super(in);
            this.limit = limit;
            this.label = label;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b < 0) {
                return b;
            }
            if (++total > limit) {
                throw new IOException("\u6587\u4ef6\u8d85\u8fc7 " + label + " \u4e0a\u9650");
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            int n = super.read(b, off, len);
            if (n > 0) {
                total += n;
                if (total > limit) {
                    throw new IOException("\u6587\u4ef6\u8d85\u8fc7 " + label + " \u4e0a\u9650");
                }
            }
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            if (n <= 0) {
                return 0;
            }
            byte[] buf = new byte[(int) Math.min(8192L, n)];
            long done = 0;
            while (done < n) {
                int r = read(buf, 0, (int) Math.min(buf.length, n - done));
                if (r < 0) {
                    break;
                }
                done += r;
            }
            return done;
        }
    }

    /** Lets the parser consume the sniffed prefix and then the rest of the Reader. */
    private static final class PrefixedReader extends Reader {
        private final String prefix;
        private int prefixPos;
        private final Reader rest;
        private boolean closed;

        PrefixedReader(String prefix, Reader rest) {
            this.prefix = prefix;
            this.rest = rest;
        }

        @Override
        public int read(char[] cbuf, int off, int len) throws IOException {
            if (closed) {
                throw new IOException("closed");
            }
            if (len == 0) {
                return 0;
            }
            int n = 0;
            if (prefixPos < prefix.length()) {
                int k = Math.min(len, prefix.length() - prefixPos);
                prefix.getChars(prefixPos, prefixPos + k, cbuf, off);
                prefixPos += k;
                n = k;
                if (n == len) {
                    return n;
                }
            }
            int m = rest.read(cbuf, off + n, len - n);
            if (m < 0) {
                return n == 0 ? -1 : n;
            }
            return n + m;
        }

        @Override
        public void close() throws IOException {
            closed = true;
            rest.close();
        }
    }

    // ----------------------------------------------------------------- parsing

    static Table parse(String text) {
        if (text == null) {
            return new Table();
        }
        if (text.startsWith("\uFEFF")) {
            text = text.substring(1);
        }
        if (text.length() == 0) {
            return new Table();
        }
        try {
            return parseChars(new StringReader(text), "UTF-8");
        } catch (IOException e) {
            // StringReader never throws IOException; defensive only.
            return new Table();
        }
    }

    private static Table parseChars(Reader reader, String charsetName) throws IOException {
        Table t = new Table();
        t.charset = charsetName;
        // Peek at the first 8K chars for delimiter sniffing, then parse prefix + rest as
        // one continuous stream (no full-file copy on the streaming path).
        char[] head = new char[SNIFF_CHARS];
        int hn = 0;
        while (hn < head.length) {
            int n = reader.read(head, hn, head.length - hn);
            if (n < 0) {
                break;
            }
            hn += n;
        }
        String prefix = new String(head, 0, hn);
        if (prefix.startsWith("\uFEFF")) {
            prefix = prefix.substring(1);
        }
        t.delimiter = sniff(prefix);
        Reader full = new PrefixedReader(prefix, reader);
        final char sep = t.delimiter.charAt(0);
        RecordSink sink = new RecordSink(t);
        ArrayList<String> record = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        boolean quote = false;
        boolean fieldStart = true;
        final int none = -2;
        int pending = none;
        while (!t.truncated) {
            int ch;
            if (pending != none) {
                ch = pending;
                pending = none;
            } else {
                ch = full.read();
            }
            if (ch < 0) {
                break;
            }
            char c = (char) ch;
            if (quote) {
                if (c == '"') {
                    int nxt = full.read();
                    if (nxt == '"') {
                        sb.append('"');
                    } else {
                        quote = false;
                        pending = nxt;
                    }
                } else {
                    // Newlines inside a quoted field are data, not record separators.
                    sb.append(c);
                }
            } else if (c == '"' && fieldStart) {
                // A quote only opens a quoted field at the start of that field. Before,
                // any '"' anywhere opened quote mode, so A"B swallowed every following
                // separator and newline.
                quote = true;
                fieldStart = false;
            } else if (c == sep) {
                record.add(sb.toString());
                sb.setLength(0);
                fieldStart = true;
            } else if (c == '\n' || c == '\r') {
                if (c == '\r') {
                    int nxt = full.read();
                    if (nxt != '\n') {
                        pending = nxt;
                    }
                }
                record.add(sb.toString());
                sb.setLength(0);
                fieldStart = true;
                if (!sink.accept(record)) {
                    break;
                }
                record = new ArrayList<>();
            } else {
                sb.append(c);
                fieldStart = false;
            }
        }
        if (!t.truncated && (sb.length() > 0 || !record.isEmpty())) {
            record.add(sb.toString());
            sink.accept(record);
        }
        sink.finish();
        return t;
    }

    /**
     * Header/rows state machine. A single non-blank first line with one field is held
     * back: when the next non-blank line has several fields it was a title/preamble
     * row (common in Excel exports) and is skipped; when the next line is also a single
     * field the file really is single-column and the held line is the header.
     */
    private static final class RecordSink {
        private final Table t;
        private List<String> heldTitle;

        RecordSink(Table t) {
            this.t = t;
        }

        /** @return false only when the 200000-row cap was hit (truncated flag set). */
        boolean accept(List<String> record) {
            boolean allBlank = true;
            for (String cell : record) {
                if (cell != null && cell.trim().length() > 0) {
                    allBlank = false;
                    break;
                }
            }
            if (allBlank) {
                return true; // skip blank lines
            }
            if (t.header.isEmpty()) {
                if (record.size() == 1 && heldTitle == null) {
                    heldTitle = new ArrayList<>(record);
                    return true;
                }
                if (heldTitle != null) {
                    if (record.size() > 1) {
                        setHeader(record);
                        heldTitle = null;
                        return true;
                    }
                    setHeader(heldTitle);
                    heldTitle = null;
                } else {
                    setHeader(record);
                    return true;
                }
            }
            if (t.rows.size() >= MAX_ROWS) {
                t.truncated = true;
                return false;
            }
            t.rows.add(record.toArray(new String[0]));
            return true;
        }

        void finish() {
            if (t.header.isEmpty() && heldTitle != null) {
                setHeader(heldTitle);
                heldTitle = null;
            }
        }

        private void setHeader(List<String> record) {
            for (String c : record) {
                t.header.add(c == null ? "" : c.trim());
            }
        }
    }

    static String[] split(String line, char sep) {
        List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        boolean quote = false;
        boolean fieldStart = true;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quote) {
                if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        sb.append('"');
                        i++;
                    } else {
                        quote = false;
                    }
                } else {
                    sb.append(c);
                }
            } else if (c == '"' && fieldStart) {
                quote = true;
                fieldStart = false;
            } else if (c == sep) {
                out.add(sb.toString());
                sb.setLength(0);
                fieldStart = true;
            } else {
                sb.append(c);
                fieldStart = false;
            }
        }
        out.add(sb.toString());
        return out.toArray(new String[0]);
    }

    /**
     * Picks the delimiter from the line with the most separators outside quotes among
     * the first non-blank lines (so leading blank lines and a title line do not force
     * the comma default on a tab/semicolon-separated export).
     */
    private static String sniff(String text) {
        if (text == null) {
            return ",";
        }
        int best = 0;
        int bComma = 0;
        int bSemi = 0;
        int bTab = 0;
        int start = 0;
        int lines = 0;
        while (start < text.length() && lines < MAX_SNIFF_LINES) {
            int nl = text.indexOf('\n', start);
            int end = nl < 0 ? text.length() : nl;
            int lineEnd = end;
            if (lineEnd > start && text.charAt(lineEnd - 1) == '\r') {
                lineEnd--;
            }
            if (lineEnd > start) {
                String line = text.substring(start, lineEnd);
                if (line.trim().length() > 0) {
                    int comma = countOutsideQuotes(line, ',');
                    int semi = countOutsideQuotes(line, ';');
                    int tab = countOutsideQuotes(line, '\t');
                    int total = comma + semi + tab;
                    if (total > best) {
                        best = total;
                        bComma = comma;
                        bSemi = semi;
                        bTab = tab;
                    }
                }
            }
            if (nl < 0) {
                break;
            }
            start = nl + 1;
            lines++;
        }
        if (best > 0) {
            if (bTab > bComma && bTab >= bSemi) {
                return "\t";
            }
            if (bSemi > bComma) {
                return ";";
            }
        }
        return ",";
    }

    private static int countOutsideQuotes(String line, char ch) {
        boolean q = false;
        int n = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '"') {
                q = !q;
            } else if (c == ch && !q) {
                n++;
            }
        }
        return n;
    }

    // ------------------------------------------------------------ auto mapping

    private static final String[][] HINTS = {
            {"\u5c0f\u533a\u540d", "\u540d\u79f0", "name", "cellname", "cell_name", "sitename",
                    "\u7ad9\u540d", "\u5c0f\u533a\u6807\u8bc6\u540d"},
            {"enodeb", "gnodeb", "enb", "gnb", "nodeb", "duid", "bbuid", "\u57fa\u7ad9\u7f16\u53f7"},
            {"cellid", "cell_id", "eci", "nci", "ecgi", "\u5c0f\u533aid",
                    "\u5c0f\u533a\u6807\u8bc6", "\u5c0f\u533a\u7f16\u53f7", "cellidentity"},
            {"pci", "physcellid", "phycid", "\u7269\u7406\u5c0f\u533a", "\u7269\u7406id"},
            {"earfcn", "nrarfcn", "arfcn", "freq", "\u9891\u70b9", "\u4e0b\u884c\u9891\u70b9",
                    "\u4e2d\u5fc3\u9891\u70b9"},
            {"lat", "latitude", "\u7eac\u5ea6", "wd"},
            {"lon", "lng", "long", "longitude", "\u7ecf\u5ea6", "jd"},
            {"azimuth", "\u65b9\u4f4d\u89d2", "\u65b9\u5411\u89d2", "azimuths", "bearing"},
            {"band", "\u9891\u6bb5", "bandwidth"},
            {"tech", "\u5236\u5f0f", "rat", "network", "\u7f51\u7edc\u7c7b\u578b"},
    };

    /** Returns an array parallel to FIELD_KEYS with the guessed column index or -1. */
    static int[] autoMap(List<String> header) {
        int[] map = new int[FIELD_KEYS.length];
        for (int f = 0; f < FIELD_KEYS.length; f++) {
            map[f] = -1;
            for (int h = 0; h < header.size(); h++) {
                String col = header.get(h) == null ? "" : header.get(h).toLowerCase(Locale.US)
                        .replace(" ", "").replace("_", "").replace("-", "");
                for (String hint : HINTS[f]) {
                    String k = hint.toLowerCase(Locale.US).replace("_", "");
                    if (col.equals(k) || col.contains(k)) {
                        map[f] = h;
                        break;
                    }
                }
                if (map[f] >= 0) {
                    break;
                }
            }
        }
        return map;
    }

    // -------------------------------------------------------------- row building

    /** Validation counters filled while building: valid rows, dropped rows, swap hint. */
    static final class BuildStats {
        int rows;
        int valid;
        int invalid;
        int swapped;
        boolean swappedLikely;
    }

    static final class BuildResult {
        final List<Site> sites = new ArrayList<>();
        int rows;
        int valid;
        int invalid;
        boolean swappedLikely;
    }

    static List<Site> build(Table t, int[] map) {
        return build(t, map, "");
    }

    static List<Site> build(Table t, int[] map, String sourceName) {
        return buildChecked(t, map, sourceName).sites;
    }

    /**
     * Builds all usable sites and reports how many rows were dropped for missing or
     * out-of-range coordinates. Before, only the -9999 sentinel was checked, so rows with
     * lat=999 or swapped columns were stored/counted but then hidden by SiteGeo/map.
     */
    static BuildResult buildChecked(Table t, int[] map, String sourceName) {
        BuildResult r = new BuildResult();
        if (t == null) {
            return r;
        }
        BuildStats stats = new BuildStats();
        for (String[] row : t.rows) {
            Site s = buildRow(row, map, sourceName, stats);
            if (s != null) {
                r.sites.add(s);
            }
        }
        r.rows = stats.rows;
        r.valid = stats.valid;
        r.invalid = stats.invalid;
        r.swappedLikely = stats.swappedLikely;
        return r;
    }

    /**
     * Validates and converts one CSV row; null when its coordinates are unusable.
     * Package-visible so SiteDb can stream rows into SQLite without a 200k Site list.
     */
    static Site buildRow(String[] row, int[] map, String sourceName, BuildStats stats) {
        if (stats != null) {
            stats.rows++;
        }
        if (row == null || map == null || map.length < FIELD_KEYS.length) {
            if (stats != null) {
                stats.invalid++;
            }
            return null;
        }
        Site s = new Site();
        s.name = str(row, map[0]);
        s.enodeb = num(row, map[1]);
        s.cellid = num(row, map[2]);
        s.pci = (int) num(row, map[3]);
        s.arfcn = (int) num(row, map[4]);
        s.lat = dbl(row, map[5], Double.NaN);
        s.lon = dbl(row, map[6], Double.NaN);
        s.azimuth = (int) num(row, map[7]);
        s.band = str(row, map[8]);
        s.tech = classifyTech(str(row, map[9]), s.band, s.arfcn, sourceName);
        if (!s.hasPosition()) {
            // A site without usable coordinates cannot be drawn or matched by distance.
            if (stats != null) {
                stats.invalid++;
                if (looksSwapped(s.lat, s.lon)) {
                    stats.swapped++;
                }
                stats.swappedLikely = stats.swapped > 0
                        && stats.swapped * 2 >= Math.max(1, stats.invalid);
            }
            return null;
        }
        if (stats != null) {
            stats.valid++;
        }
        return s;
    }

    /** -9999 used to be the only sentinel; now anything non-finite/out of range is invalid. */
    static boolean looksSwapped(double lat, double lon) {
        return Double.isFinite(lat) && Double.isFinite(lon)
                && Math.abs(lat) > 90 && Math.abs(lat) <= 180 && Math.abs(lon) <= 90;
    }

    /** Per-row 4G/5G detection: explicit RAT first, then band, ARFCN and finally the file name. */
    static String classifyTech(String raw, String band, int arfcn, String sourceName) {
        String rt = Site.normalizeTech(raw);
        if (Site.isNr(rt)) return "NR";
        if (Site.isLte(rt)) return "LTE";
        String b = band == null ? "" : band.trim().toUpperCase(Locale.US);
        if (b.matches("(?s).*(^|[^A-Z])(N\\d+|NR).*") || b.contains("5G")) return "NR";
        if (b.matches("(?s).*(^|[^A-Z])(B\\d+|LTE).*") || b.contains("4G")) return "LTE";
        if (arfcn > 65535) return "NR";
        if (arfcn > 0) return "LTE";
        String f = sourceName == null ? "" : sourceName.toUpperCase(Locale.US);
        boolean five = f.contains("5G") || f.contains("NR");
        boolean four = f.contains("4G") || f.contains("LTE");
        if (five && !four) return "NR";
        if (four && !five) return "LTE";
        return rt;
    }

    private static String str(String[] row, int i) {
        if (i < 0 || i >= row.length || row[i] == null) {
            return "";
        }
        return row[i].trim();
    }

    private static long num(String[] row, int i) {
        String s = str(row, i);
        if (s.length() == 0) {
            return -1;
        }
        try {
            return (long) Double.parseDouble(s.replace(",", ""));
        } catch (Exception e) {
            return -1;
        }
    }

    private static double dbl(String[] row, int i, double def) {
        String s = str(row, i);
        if (s.length() == 0) {
            return def;
        }
        try {
            return Double.parseDouble(s.replace(",", ""));
        } catch (Exception e) {
            return def;
        }
    }

    static String preview(Table t, int rows) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(rows, t.rows.size()); i++) {
            String[] r = t.rows.get(i);
            sb.append(i + 1).append(": ");
            for (int c = 0; c < Math.min(r.length, 5); c++) {
                sb.append(r[c]).append(c == Math.min(r.length, 5) - 1 ? "" : " | ");
            }
            sb.append('\n');
        }
        return sb.toString();
    }
}
