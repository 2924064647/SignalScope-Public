package com.xinhaoshaobin.app.publicedition;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.location.Location;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Imported base stations on the AutoNavi map. */
public class SiteMapActivity extends Activity {

    private TileMapView map;
    private SiteDb db;
    private TextView status;
    private double myLat;
    private double myLon;
    private boolean hasMe;
    private int loadGeneration;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        db = new SiteDb(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.bg_app);

        LinearLayout bar = Ui.horizontal(this);
        bar.setPadding(Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 4));
        bar.setBackgroundResource(R.drawable.bg_header);
        bar.addView(Ui.chipGhost(this, "\u2039 \u8fd4\u56de", v -> finish()));
        TextView title = Ui.text(this, "  \u57fa\u7ad9\u5730\u56fe", 15f, getColor(R.color.text));
        title.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                android.graphics.Typeface.BOLD));
        bar.addView(title);
        View spacer = new View(this);
        bar.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
        bar.addView(Ui.chip(this, "\u5237\u65b0", v -> load()));
        root.addView(bar);

        map = new TileMapView(this);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        int m = Ui.dp(this, 8);
        mlp.setMargins(m, 0, m, Ui.dp(this, 4));
        root.addView(map, mlp);

        LinearLayout tools = Ui.horizontal(this);
        tools.setPadding(Ui.dp(this, 10), 0, Ui.dp(this, 10), Ui.dp(this, 2));
        tools.addView(Ui.chipGhost(this, "\u6211\u7684\u4f4d\u7f6e", v -> goMine()));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = Ui.dp(this, 6);
        tools.addView(Ui.chipGhost(this, "\u5168\u666f", v -> map.fitBounds()), lp);
        status = Ui.text(this, "", 11f, getColor(R.color.text_dim));
        status.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 10), Ui.dp(this, 4));
        root.addView(tools);
        root.addView(status);

        setContentView(root);
        map.setMarkerListener(this::showSite);
        locateMe();
        load();
    }

    private void locateMe() {
        try {
            LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
            Location best = null;
            for (String p : new String[]{LocationManager.GPS_PROVIDER,
                    LocationManager.NETWORK_PROVIDER}) {
                Location l = lm.getLastKnownLocation(p);
                if (l != null && (best == null || l.getTime() > best.getTime())) {
                    best = l;
                }
            }
            if (best != null) {
                hasMe = true;
                myLat = best.getLatitude();
                myLon = best.getLongitude();
            }
        } catch (Exception ignored) {
        }
    }

    private void goMine() {
        if (hasMe) {
            map.centerOn(myLat, myLon);
        } else {
            toast("\u6682\u65e0\u5b9a\u4f4d");
        }
    }

    private void load() {
        final int gen = ++loadGeneration;
        final boolean me = hasMe;
        final double lat = myLat, lon = myLon;
        status.setText("\u6b63\u5728\u52a0\u8f7d\u5de5\u53c2\u2026");
        new Thread(() -> {
            int total = 0;
            List<Site> sites = new ArrayList<>();
            try {
                total = db.count();
                if (total > 0) {
                    sites = me ? db.nearest(lat, lon, 3000) : db.all(3000);
                }
            } catch (Throwable t) {
                final String msg = t.getClass().getSimpleName();
                runOnUiThread(() -> {
                    if (gen == loadGeneration && !isFinishing() && !isDestroyed()) {
                        status.setText("\u5de5\u53c2\u52a0\u8f7d\u5931\u8d25\uff1a" + msg);
                    }
                });
                return;
            }
            final int totalF = total;
            final List<Site> sitesF = sites;
            runOnUiThread(() -> {
                if (gen != loadGeneration || isFinishing() || isDestroyed()) return;
                applyLoaded(totalF, sitesF, me);
            });
        }, "site-map-load").start();
    }

    private void applyLoaded(int total, List<Site> sites, boolean me) {
        if (total == 0) {
            map.setMarkers(new ArrayList<>());
            status.setText("\u5c1a\u672a\u5bfc\u5165\u5de5\u53c2\uff0c\u8bf7\u5148\u5728\u300c\u5de5\u53c2\u5bfc\u5165\u300d\u4e2d\u5bfc\u5165 CSV");
            return;
        }
        List<TileMapView.Marker> markers = new ArrayList<>();
        for (Site s : sites) {
            if (!s.hasPosition()) {
                continue;
            }
            int color = s.tech != null && s.tech.toUpperCase(Locale.US).contains("NR")
                    ? getColor(R.color.gold) : getColor(R.color.accent);
            String label = s.name != null && s.name.length() > 0 ? s.name
                    : (s.pci >= 0 ? "P" + s.pci : "CI" + s.cellid);
            markers.add(new TileMapView.Marker(s.lat, s.lon, label, color, s));
        }
        map.setMarkers(markers);
        if (sites.size() > 0) {
            Site first = sites.get(0);
            if (!me && first.hasPosition()) {
                map.centerOn(first.lat, first.lon);
            }
            map.fitBounds();
        }
        status.setText("\u5df2\u52a0\u8f7d " + markers.size() + " \u4e2a\u57fa\u7ad9\uff08\u5171 "
                + total + " \u6761\u5de5\u53c2\uff09");
    }

    private void showSite(TileMapView.Marker marker) {
        if (!(marker.tag instanceof Site)) {
            return;
        }
        Site s = (Site) marker.tag;
        StringBuilder sb = new StringBuilder();
        sb.append(s.detail()).append('\n');
        sb.append(String.format(Locale.US, "\u5750\u6807 %.6f, %.6f\n", s.lat, s.lon));
        if (s.azimuth != Integer.MIN_VALUE && s.azimuth != -1) {
            sb.append("\u65b9\u4f4d\u89d2 ").append(s.azimuth).append("\u00b0\n");
        }
        if (hasMe && s.hasPosition()) {
            double d = Site.distanceMeters(myLat, myLon, s.lat, s.lon);
            sb.append("\u8ddd\u6211 ").append(Site.distanceText(d)).append('\u00b7')
                    .append(" \u65b9\u4f4d ")
                    .append(Site.bearingDegrees(myLat, myLon, s.lat, s.lon)).append("\u00b0");
        }
        new AlertDialog.Builder(this)
                .setTitle(s.shortName())
                .setMessage(sb.toString())
                .setPositiveButton("\u5bfc\u822a", (d, w) -> navigate(s))
                .setNegativeButton("\u5173\u95ed", null)
                .show();
    }

    private void navigate(Site s) {
        try {
            Uri uri = Uri.parse(String.format(Locale.US,
                    "geo:%f,%f?q=%f,%f(%s)", s.lat, s.lon, s.lat, s.lon,
                    Uri.encode(s.shortName())));
            startActivity(new Intent(Intent.ACTION_VIEW, uri));
        } catch (Exception e) {
            toast("\u672a\u627e\u5230\u5730\u56fe\u5e94\u7528");
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
