package com.xinhaoshaobin.app.publicedition;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** CSV writing + sharing helpers (UTF-8 with BOM so Excel opens it correctly). */
final class Csv {

    private Csv() {
    }

    /**
     * Escapes one CSV cell and neutralises spreadsheet formula injection. SSIDs and other
     * network-controlled text are attacker-controlled: a cell starting with = + - @ TAB
     * or CR (also after leading spaces) is executed as a formula by Excel/WPS. Such
     * text cells get a leading apostrophe and forced quotes. Plain finite numbers
     * (e.g. -90, 26.5, 1e-3) are exempt so existing numeric columns stay numeric.
     */
    static String esc(String s) {
        if (s == null) {
            return "";
        }
        boolean guarded = needsFormulaGuard(s);
        String v = guarded ? "'" + s : s;
        boolean needQuote = guarded || v.indexOf(',') >= 0 || v.indexOf('"') >= 0
                || v.indexOf('\n') >= 0 || v.indexOf('\r') >= 0 || v.indexOf('\t') >= 0;
        v = v.replace("\"", "\"\"");
        return needQuote ? "\"" + v + "\"" : v;
    }

    /** True for text that a spreadsheet could interpret as a formula. */
    static boolean needsFormulaGuard(String s) {
        if (s == null || s.length() == 0) {
            return false;
        }
        char c0 = s.charAt(0);
        if (c0 == '\t' || c0 == '\r' || c0 == '\n') {
            return true;
        }
        if (isPlainNumber(s.trim())) {
            return false;
        }
        int i = 0;
        while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '\t')) {
            i++;
        }
        if (i >= s.length()) {
            return false;
        }
        char c = s.charAt(i);
        return c == '=' || c == '+' || c == '-' || c == '@';
    }

    /** Digits with optional sign, decimal point and exponent - never a formula. */
    static boolean isPlainNumber(String s) {
        if (s == null || s.length() == 0) {
            return false;
        }
        int n = s.length();
        int i = 0;
        if (s.charAt(i) == '+' || s.charAt(i) == '-') {
            i++;
        }
        boolean digits = false;
        boolean dot = false;
        boolean exp = false;
        for (; i < n; i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                digits = true;
            } else if (c == '.' && !dot && !exp) {
                dot = true;
            } else if ((c == 'e' || c == 'E') && digits && !exp) {
                exp = true;
                if (i + 1 < n && (s.charAt(i + 1) == '+' || s.charAt(i + 1) == '-')) {
                    i++;
                }
                if (i + 1 >= n) {
                    return false;
                }
            } else {
                return false;
            }
        }
        return digits;
    }

    static String line(String... cells) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cells.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(esc(cells[i]));
        }
        return sb.append('\n').toString();
    }

    /** Writes to app-specific external storage: no runtime permission needed. */
    static File write(Context c, String prefix, String content) throws IOException {
        File tracks = tracksDir(c);
        if (tracks == null) {
            throw new IOException("\u65e0\u6cd5\u521b\u5efa\u5bfc\u51fa\u76ee\u5f55");
        }
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date());
        File f = null;
        for (int seq = 0; seq < 1000; seq++) {
            File candidate = new File(tracks, prefix + "_" + stamp
                    + (seq == 0 ? "" : "_" + seq) + ".csv");
            if (candidate.createNewFile()) {
                f = candidate;
                break;
            }
        }
        if (f == null) {
            throw new IOException("无法生成唯一的 CSV 文件名");
        }
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF});
            Writer w = new OutputStreamWriter(fos, "UTF-8");
            w.write(content);
            w.flush();
        }
        return f;
    }

    /**
     * Single directory resolver used by both the writer and ShareProvider:
     * {@code <externalFilesDir>/tracks} when available, otherwise
     * {@code <filesDir>/tracks}. Previously write() fell back to internal files (or the
     * external files root) while ShareProvider only looked at external/tracks, so every
     * export in that situation produced a file that could never be shared (P2-30).
     */
    static File tracksDir(Context c) {
        if (c == null) {
            return null;
        }
        try {
            File ext = c.getExternalFilesDir(null);
            if (ext != null) {
                File d = new File(ext, "tracks");
                if (ensureDir(d)) {
                    return d;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            File internal = c.getFilesDir();
            if (internal != null) {
                File d = new File(internal, "tracks");
                if (ensureDir(d)) {
                    return d;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean ensureDir(File d) {
        try {
            return d != null && (d.isDirectory() || d.mkdirs()) && d.canWrite();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Shares a file through {@link ShareProvider}.
     *
     * A file:// URI throws FileUriExposedException on Android 7+, which used to be
     * swallowed silently (tap 分享 -> nothing happened). Now the URI is a content://
     * one, read access is granted explicitly, and any failure is reported.
     */
    static void share(Context c, File f) {
        if (f == null || !f.isFile()) {
            toast(c, "\u5206\u4eab\u5931\u8d25\uff1a\u6587\u4ef6\u4e0d\u5b58\u5728");
            return;
        }
        try {
            Uri uri = ShareProvider.uriFor(c, f);
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("text/csv");
            i.putExtra(Intent.EXTRA_STREAM, uri);
            i.putExtra(Intent.EXTRA_SUBJECT, f.getName());
            i.putExtra(Intent.EXTRA_TITLE, f.getName());
            i.setClipData(ClipData.newUri(c.getContentResolver(), f.getName(), uri));
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Intent chooser = Intent.createChooser(i, "\u5206\u4eab " + f.getName());
            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            if (!(c instanceof android.app.Activity)) {
                chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            c.startActivity(chooser);
        } catch (android.content.ActivityNotFoundException e) {
            toast(c, "\u6ca1\u6709\u53ef\u7528\u7684\u5206\u4eab\u5e94\u7528");
        } catch (Exception e) {
            toast(c, "\u5206\u4eab\u5931\u8d25\uff1a" + e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : " " + e.getMessage()));
        }
    }

    private static void toast(Context c, String s) {
        try {
            Toast.makeText(c, s, Toast.LENGTH_LONG).show();
        } catch (Exception ignored) {
        }
    }

    static String dirHint(Context c) {
        File dir = tracksDir(c);
        return dir == null ? "" : dir.getAbsolutePath();
    }
}
