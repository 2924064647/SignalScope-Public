package com.xinhaoshaobin.app.publicedition;

import java.net.URI;

/** Pure-Java navigation rules, shared with host-side regression tests. */
final class SpeedTestPolicy {
    static final String HOME = "https://test.ustc.edu.cn/";
    private SpeedTestPolicy() {}
    static String trustedNavigation(String raw) {
        try {
            URI u = new URI(raw);
            String host = u.getHost();
            if (!("test.ustc.edu.cn".equalsIgnoreCase(host)
                    || "test6.ustc.edu.cn".equalsIgnoreCase(host))) return null;
            if (u.getRawUserInfo() != null || (u.getPort() != -1 && u.getPort() != 443)) return null;
            if (!("https".equalsIgnoreCase(u.getScheme()) || "http".equalsIgnoreCase(u.getScheme()))) return null;
            // The official IPv4/IPv6 links use HTTP; upgrade before dispatch.
            return new URI("https", null, host.toLowerCase(java.util.Locale.ROOT), -1,
                    u.getPath().isEmpty() ? "/" : u.getPath(), u.getQuery(), u.getFragment()).toASCIIString();
        } catch (Exception e) { return null; }
    }
}
