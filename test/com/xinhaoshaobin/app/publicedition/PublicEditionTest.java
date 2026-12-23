package com.xinhaoshaobin.app.publicedition;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;

public final class PublicEditionTest {
    private static int checks;
    private static void check(String name, boolean ok) { checks++; if (!ok) throw new AssertionError(name); }
    private static String text(Path p) throws Exception { return new String(Files.readAllBytes(p), StandardCharsets.UTF_8); }
    public static void main(String[] args) throws Exception {
        check("home", SpeedTestPolicy.HOME.equals(SpeedTestPolicy.trustedNavigation(SpeedTestPolicy.HOME)));
        check("IPv6 upgrade", "https://test6.ustc.edu.cn/".equals(SpeedTestPolicy.trustedNavigation("http://test6.ustc.edu.cn/")));
        String[] reject = {"http://example.org/", "https://test.ustc.edu.cn.evil.org/", "https://test.ustc.edu.cn@evil.org/", "https://user@test.ustc.edu.cn/", "file:///etc/passwd", "content://test.ustc.edu.cn/a", "javascript:alert(1)", "https://test.ustc.edu.cn:444/", "//test.ustc.edu.cn/", "intent://test.ustc.edu.cn/", "https://evil.org/"};
        for (String url : reject) check("reject " + url, SpeedTestPolicy.trustedNavigation(url) == null);
        Path src = Paths.get("src/com/xinhaoshaobin/app/publicedition");
        boolean noPreloadedAssets = true;
        if (Files.exists(Paths.get("assets"))) {
            // Recursive: a preloaded file under assets/sites/ must be caught too.
            try (java.util.stream.Stream<Path> walk = Files.walk(Paths.get("assets"))) {
                noPreloadedAssets = walk.noneMatch(Files::isRegularFile);
            }
        }
        check("no preloaded assets", noPreloadedAssets);
        check("no builtin importer", !Files.exists(src.resolve("BuiltinSiteImporter.java")));
        check("no FTP client", !Files.exists(src.resolve("FtpClient.java")));
        check("no automatic import", !text(src.resolve("MainActivity.java")).contains("ensureBuiltinSites"));
        check("manual import retained", Files.exists(src.resolve("SiteImportActivity.java")));
        String web = text(src.resolve("SpeedTestActivity.java"));
        for (String rule : new String[]{"setAllowFileAccess(false)", "setAllowContentAccess(false)", "MIXED_CONTENT_NEVER_ALLOW", "handler.cancel()", "web.destroy()", "request.deny()"}) check(rule, web.contains(rule));
        check("no JS bridge", !web.contains("addJavascriptInterface"));
        check("no SSL bypass", !web.contains("handler.proceed"));
        check("safe browsing API guarded", web.contains("Build.VERSION.SDK_INT >= 26) s.setSafeBrowsingEnabled(true)"));
        check("public shell preserves theme", web.contains("R.drawable.bg_app") && web.contains("Ui.chipGhost"));
        check("retry tracks trusted page", web.contains("if (safe != null) current = safe"));
        String manifest = text(Paths.get("AndroidManifest.xml"));
        check("HTTPS only", manifest.contains("android:usesCleartextTraffic=\"false\""));
        check("no backup", manifest.contains("android:allowBackup=\"false\""));
        String strings = text(Paths.get("res/values/strings.xml"));
        check("about page has no stale 1.1 version", !strings.contains("SignalScope 1.1"));
        check("about page discloses the USTC speed-test site", strings.contains("test.ustc.edu.cn"));
        String staleTag = "\\u6570\\u636e\\u672a\\u66f4\\u65b0";
        check("home page does not show the stale tag",
                !text(src.resolve("SignalPage.java")).contains(staleTag));
        check("track map does not show the stale tag",
                !text(src.resolve("TrackActivity.java")).contains(staleTag));
        check("home status bar does not show the stale tag",
                !text(src.resolve("MainActivity.java")).contains(staleTag));
        // v1.25: integrated network-optimisation watermark camera.
        check("camera permission is declared",
                manifest.contains("android.permission.CAMERA"));
        check("watermark camera activity is declared",
                manifest.contains(".WatermarkCameraActivity"));
        check("legacy storage permission is scoped to API 28",
                manifest.contains("android.permission.WRITE_EXTERNAL_STORAGE")
                        && manifest.contains("android:maxSdkVersion=\"28\""));
        check("watermark camera is reachable from home",
                text(src.resolve("MainActivity.java")).contains("WatermarkCameraActivity"));
        check("watermark camera reuses the signal engine",
                text(src.resolve("WatermarkCameraActivity.java"))
                        .contains("SignalEngine.get(this)"));
        // v1.25.1 readability pass: translucent card, light labels, outline style,
        // and altitude auto-hidden when the location has no altitude.
        String wm = text(src.resolve("WatermarkUtils.java"));
        check("watermark labels use light grey",
                wm.contains("COLOR_LABEL = 0xFFB0C4DE"));
        check("watermark card is translucent",
                wm.contains("COLOR_CARD = 0xA60A1526"));
        check("watermark has a no-background outline style",
                wm.contains("outlineStyle")
                        && text(src.resolve("WatermarkPrefs.java")).contains("outlineStyle"));
        check("altitude is omitted unless actually measured",
                wm.contains("boolean hasAltitude = p.showAltitude"));
        System.out.println("PUBLIC EDITION TESTS PASSED (" + checks + " checks)");
    }
}
