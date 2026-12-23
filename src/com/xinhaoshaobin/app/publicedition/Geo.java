package com.xinhaoshaobin.app.publicedition;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import java.util.Locale;

/** Location + GNSS satellite state. */
final class Geo implements LocationListener {

    interface Listener {
        void onGeoChanged(Geo geo);
    }

    Location last;
    int satsVisible;
    int satsUsed;
    float bestCn0;
    String provider = "";
    private LocationManager lm;
    private GnssStatus.Callback gnss;
    private Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean started;

    void start(Context ctx, Listener l) {
        this.listener = l;
        if (started) {
            return;
        }
        lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) {
            return;
        }
        // Android 12+ may grant only approximate location; NETWORK is still usable
        // with COARSE, so do not give up on the whole page just because FINE is absent.
        boolean fine = ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        boolean coarse = ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        if (!fine && !coarse) {
            lm = null;
            return;
        }
        boolean any = false;
        if (fine) {
            try {
                String p = LocationManager.GPS_PROVIDER;
                if (lm.isProviderEnabled(p)) {
                    lm.requestLocationUpdates(p, 1000L, 0f, this, Looper.getMainLooper());
                    any = true;
                    Location known = lm.getLastKnownLocation(p);
                    if (known != null && (last == null || known.getTime() > last.getTime())) {
                        last = known;
                        provider = p;
                    }
                }
            } catch (Exception ignored) {
                // GPS provider unavailable: NETWORK below still works.
            }
        }
        try {
            String p = LocationManager.NETWORK_PROVIDER;
            if (lm.isProviderEnabled(p)) {
                lm.requestLocationUpdates(p, 1000L, 0f, this, Looper.getMainLooper());
                any = true;
                Location known = lm.getLastKnownLocation(p);
                if (known != null && (last == null || known.getTime() > last.getTime())) {
                    last = known;
                    provider = p;
                }
            }
        } catch (Exception ignored) {
        }
        // GNSS satellite status needs the precise permission; COARSE-only gets positions only.
        if (fine) {
            try {
                gnss = new GnssStatus.Callback() {
                    @Override
                    public void onSatelliteStatusChanged(GnssStatus status) {
                        updateSats(status);
                    }
                };
                lm.registerGnssStatusCallback(gnss);
                any = true;
            } catch (Exception ignored) {
            }
        }
        // Only remember success once a real listener/callback was registered.  A
        // permission-denied first start must remain retryable after the user grants
        // location in system settings and returns to onResume().
        started = any;
    }

    void stop() {
        started = false;
        try {
            if (lm != null) {
                lm.removeUpdates(this);
                if (gnss != null) {
                    lm.unregisterGnssStatusCallback(gnss);
                }
            }
        } catch (Exception ignored) {
        }
        lm = null;
        gnss = null;
        // Do not keep a callback into a paused/destroyed Activity through Geo.
        listener = null;
    }

    private void updateSats(GnssStatus st) {
        int visible = 0;
        int used = 0;
        float best = 0;
        try {
            int n = st.getSatelliteCount();
            for (int i = 0; i < n; i++) {
                visible++;
                float cn0 = st.getCn0DbHz(i);
                if (cn0 > best) {
                    best = cn0;
                }
                if (st.usedInFix(i)) {
                    used++;
                }
            }
        } catch (Exception ignored) {
        }
        satsVisible = visible;
        satsUsed = used;
        bestCn0 = best;
        if (listener != null) {
            listener.onGeoChanged(this);
        }
    }

    @Override
    public void onLocationChanged(Location location) {
        last = location;
        provider = location.getProvider();
        if (listener != null) {
            listener.onGeoChanged(this);
        }
    }

    @Override
    public void onStatusChanged(String p, int status, Bundle extras) {
    }

    @Override
    public void onProviderEnabled(String p) {
    }

    @Override
    public void onProviderDisabled(String p) {
    }

    String lat() {
        return last == null ? "\u2014" : String.format(Locale.US, "%.6f", last.getLatitude());
    }

    String lon() {
        return last == null ? "\u2014" : String.format(Locale.US, "%.6f", last.getLongitude());
    }

    String alt() {
        if (last == null || !last.hasAltitude()) {
            return "\u2014";
        }
        return String.format(Locale.US, "%.1f m", last.getAltitude());
    }

    String speed() {
        if (last == null || !last.hasSpeed()) {
            return "\u2014";
        }
        return String.format(Locale.US, "%.1f km/h", last.getSpeed() * 3.6f);
    }

    String bearing() {
        if (last == null || !last.hasBearing()) {
            return "\u2014";
        }
        return String.format(Locale.US, "%.0f\u00b0", last.getBearing());
    }

    String accuracy() {
        if (last == null || !last.hasAccuracy()) {
            return "\u2014";
        }
        return String.format(Locale.US, "%.0f m", last.getAccuracy());
    }

    boolean hasFix() {
        return last != null;
    }

    static boolean providerEnabled(Context ctx) {
        try {
            LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            return lm != null && (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
                    || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER));
        } catch (Exception e) {
            return false;
        }
    }
}
