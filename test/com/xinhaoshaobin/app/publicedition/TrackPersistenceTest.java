package com.xinhaoshaobin.app.publicedition;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Host tests for P1-07: the crash-safe append-only line log used by
 * {@link TrackRecorder} and {@code IndoorActivity}.
 *
 * <p>The Android Base64 codec cannot run on the host JVM (stubbed android.jar), so
 * this test drives {@link TrackRecorder.LogFile} with a tiny integer codec to
 * cover the generic load/skip/rewrite/backup/append behaviour.
 */
public final class TrackPersistenceTest {
    private static int checks;

    private static void check(String what, boolean ok) {
        checks++;
        if (!ok) throw new AssertionError(what);
    }

    private static final TrackRecorder.LogFile.Codec<Integer> INT =
            new TrackRecorder.LogFile.Codec<Integer>() {
                @Override
                public String encode(Integer value) {
                    return "v" + value;
                }

                @Override
                public Integer decode(String line) throws Exception {
                    if (!line.startsWith("v")) {
                        throw new IllegalArgumentException("bad row");
                    }
                    return Integer.parseInt(line.substring(1));
                }
            };

    private static String text(File f) throws Exception {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8)
                .replace("\r\n", "\n");
    }

    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("signalscope-log-test").toFile();

        // 1) read() skips a corrupt line in the middle and keeps every valid row after it.
        File log = new File(dir, "track_active.log");
        Files.write(log.toPath(), Arrays.asList("v1", "bad-line", "v2", "", "v3", "v4"),
                StandardCharsets.UTF_8);
        TrackRecorder.LogFile.LoadResult<Integer> r = TrackRecorder.LogFile.read(log, INT);
        check("bad middle row skipped", r.items.equals(Arrays.asList(1, 2, 3, 4)));
        check("bad row counted", r.badLines == 1);
        check("no read error", !r.readError);

        // 2) rewrite is atomic (no tmp left), keeps a .bak of the previous content, compacts.
        String err = TrackRecorder.LogFile.rewrite(log, r.items, INT);
        check("rewrite ok", err == null);
        check("main compacted", text(log).equals("v1\nv2\nv3\nv4\n"));
        File bak = new File(dir, "track_active.log.bak");
        check("backup kept", bak.isFile());
        check("backup holds previous content", text(bak).contains("bad-line"));
        check("tmp removed", !new File(dir, "track_active.log.tmp").exists());
        check("reload after compaction",
                TrackRecorder.LogFile.readWithBackup(log, INT).items.equals(Arrays.asList(1, 2, 3, 4)));

        // 3) first line corrupt: later valid rows are still loaded; no stale backup used.
        Files.write(log.toPath(), Arrays.asList("oops", "v7", "oops2", "v8"), StandardCharsets.UTF_8);
        r = TrackRecorder.LogFile.readWithBackup(log, INT);
        check("first-line corruption keeps later rows", r.items.equals(Arrays.asList(7, 8)));
        check("valid main rows win over stale backup", !r.usedBackup);
        check("two bad rows", r.badLines == 2);
        // Compaction after skipping keeps all valid rows.
        check("compact after skip", TrackRecorder.LogFile.rewrite(log, r.items, INT) == null);
        check("compacted file readable", TrackRecorder.LogFile.read(log, INT).items.equals(Arrays.asList(7, 8)));

        // 4) crash between "main -> bak" and "tmp -> main": main missing, backup recovers.
        File log2 = new File(dir, "b.log");
        check("initial write", TrackRecorder.LogFile.rewrite(log2, Arrays.asList(10, 11), INT) == null);
        check("second rewrite creates bak",
                TrackRecorder.LogFile.rewrite(log2, Arrays.asList(10, 11, 12), INT) == null);
        check("bak has previous content", text(new File(dir, "b.log.bak")).equals("v10\nv11\n"));
        Files.write(new File(dir, "b.log.tmp").toPath(), "v10\nv11\nv12\n".getBytes(StandardCharsets.UTF_8));
        check("delete main to mimic crash", log2.delete());
        TrackRecorder.LogFile.LoadResult<Integer> recovered = TrackRecorder.LogFile.readWithBackup(log2, INT);
        check("backup recovered when main missing", recovered.items.equals(Arrays.asList(10, 11)));
        check("recovery flagged backup", recovered.usedBackup);
        check("repair rewrite", TrackRecorder.LogFile.rewrite(log2, recovered.items, INT) == null);
        check("main repaired", TrackRecorder.LogFile.read(log2, INT).items.equals(Arrays.asList(10, 11)));
        check("crash tmp cleaned", !new File(dir, "b.log.tmp").exists());

        // 5) main exists but every row is corrupt -> backup fallback (needs a .bak).
        File log3 = new File(dir, "c.log");
        check("c first write", TrackRecorder.LogFile.rewrite(log3, Arrays.asList(20, 21), INT) == null);
        check("c second write creates bak",
                TrackRecorder.LogFile.rewrite(log3, Arrays.asList(20, 21), INT) == null);
        Files.write(log3.toPath(), Arrays.asList("x", "y"), StandardCharsets.UTF_8);
        TrackRecorder.LogFile.LoadResult<Integer> c = TrackRecorder.LogFile.readWithBackup(log3, INT);
        check("all-bad main falls back to backup", c.items.equals(Arrays.asList(20, 21)) && c.usedBackup);

        // 6) clearing: rewrite empty => main is a valid empty file; reload must stay empty
        // and NOT resurrect the .bak copy.
        File log4 = new File(dir, "d.log");
        check("d write", TrackRecorder.LogFile.rewrite(log4, Arrays.asList(1, 2, 3), INT) == null);
        check("d rewrite creates bak",
                TrackRecorder.LogFile.rewrite(log4, Arrays.asList(1, 2, 3), INT) == null);
        check("bak holds old rows", text(new File(dir, "d.log.bak")).equals("v1\nv2\nv3\n"));
        check("clear rewrite", TrackRecorder.LogFile.rewrite(log4, new ArrayList<>(), INT) == null);
        check("main cleared", log4.length() == 0);
        check("bak still exists after clear", new File(dir, "d.log.bak").isFile());
        TrackRecorder.LogFile.LoadResult<Integer> cleared = TrackRecorder.LogFile.readWithBackup(log4, INT);
        check("cleared log stays empty", cleared.items.isEmpty() && !cleared.usedBackup);

        // 7) append adds one fsynced line; failures are reported instead of swallowed.
        check("append ok", TrackRecorder.LogFile.append(log4, "v99"));
        check("append visible", TrackRecorder.LogFile.read(log4, INT).items.equals(Arrays.asList(99)));
        check("append second line", TrackRecorder.LogFile.append(log4, "v100")
                && TrackRecorder.LogFile.read(log4, INT).items.equals(Arrays.asList(99, 100)));
        File dirAsFile = new File(dir, "dir-stand-in");
        check("mkdir stand-in", dirAsFile.mkdirs());
        check("append to directory fails", !TrackRecorder.LogFile.append(dirAsFile, "v1"));
        // A parent path that is a regular file (not a directory) cannot be created.
        File regularFile = new File(dir, "regular-file");
        Files.write(regularFile.toPath(), "x".getBytes(StandardCharsets.UTF_8));
        check("rewrite under a file-as-directory fails",
                TrackRecorder.LogFile.rewrite(new File(regularFile, "x.log"), Arrays.asList(1), INT) != null);

        // 8) missing file reads as empty without error.
        TrackRecorder.LogFile.LoadResult<Integer> none =
                TrackRecorder.LogFile.readWithBackup(new File(dir, "missing.log"), INT);
        check("missing read empty", none.items.isEmpty() && !none.readError && !none.usedBackup);

        // 9) temp/backup paths are siblings of the main file (same filesystem => atomic rename).
        File nested = new File(dir, "nested");
        check("nested mkdir", nested.mkdirs());
        File main = new File(nested, "indoor_active.log");
        check("sibling backup path", TrackRecorder.LogFile.sibling(main, ".bak")
                .equals(new File(nested, "indoor_active.log.bak")));
        check("rewrite into nested dir", TrackRecorder.LogFile.rewrite(main, Arrays.asList(5), INT) == null);
        check("nested readable", TrackRecorder.LogFile.read(main, INT).items.equals(Arrays.asList(5)));

        System.out.println("TRACK PERSISTENCE TESTS PASSED (" + checks + " checks)");
    }
}
