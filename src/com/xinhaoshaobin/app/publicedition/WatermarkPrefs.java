package com.xinhaoshaobin.app.publicedition;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * The 12 "what to show on the watermark" switches. Everything defaults to on; the card
 * itself (brand header + accent bar) is drawn even when every switch is off.
 *
 * <p>Stored in the private {@code signalscope_watermark} SharedPreferences file. No R
 * resources are referenced, so the class also works from a non-Activity context.
 */
final class WatermarkPrefs {

    static final String PREFS_NAME = "signalscope_watermark";

    public boolean showTime = true;
    public boolean showLocation = true;
    public boolean showAltitude = true;
    public boolean showHeading = true;
    public boolean showNetwork = true;
    public boolean showBand = true;
    public boolean showPci = true;
    public boolean showRsrp = true;
    public boolean showRsrq = true;
    public boolean showSinr = true;
    public boolean showSiteName = true;
    public boolean showDistance = true;

    /**
     * v1.25.1 style choice: false = translucent dark card (default); true = no background,
     * white/coloured text with a black outline for scenes where the card itself would hide
     * too much of the view (weak coverage, antenna height, bright sky).
     */
    public boolean outlineStyle = false;

    WatermarkPrefs() {
    }

    /** Loads the saved switches; missing keys (first launch / cleared data) default to on. */
    static WatermarkPrefs load(Context ctx) {
        WatermarkPrefs p = new WatermarkPrefs();
        if (ctx == null) {
            return p;
        }
        try {
            SharedPreferences sp = prefs(ctx);
            p.showTime = sp.getBoolean("showTime", true);
            p.showLocation = sp.getBoolean("showLocation", true);
            p.showAltitude = sp.getBoolean("showAltitude", true);
            p.showHeading = sp.getBoolean("showHeading", true);
            p.showNetwork = sp.getBoolean("showNetwork", true);
            p.showBand = sp.getBoolean("showBand", true);
            p.showPci = sp.getBoolean("showPci", true);
            p.showRsrp = sp.getBoolean("showRsrp", true);
            p.showRsrq = sp.getBoolean("showRsrq", true);
            p.showSinr = sp.getBoolean("showSinr", true);
            p.showSiteName = sp.getBoolean("showSiteName", true);
            p.showDistance = sp.getBoolean("showDistance", true);
            p.outlineStyle = sp.getBoolean("outlineStyle", false);
        } catch (Throwable ignored) {
            // A broken preferences file must never stop the camera from opening.
            return new WatermarkPrefs();
        }
        return p;
    }

    /** Persists the current switches asynchronously (apply()). */
    void save(Context ctx) {
        if (ctx == null) {
            return;
        }
        SharedPreferences.Editor e = prefs(ctx).edit();
        e.putBoolean("showTime", showTime);
        e.putBoolean("showLocation", showLocation);
        e.putBoolean("showAltitude", showAltitude);
        e.putBoolean("showHeading", showHeading);
        e.putBoolean("showNetwork", showNetwork);
        e.putBoolean("showBand", showBand);
        e.putBoolean("showPci", showPci);
        e.putBoolean("showRsrp", showRsrp);
        e.putBoolean("showRsrq", showRsrq);
        e.putBoolean("showSinr", showSinr);
        e.putBoolean("showSiteName", showSiteName);
        e.putBoolean("showDistance", showDistance);
        e.putBoolean("outlineStyle", outlineStyle);
        e.apply();
    }

    /** Independent copy for editing in a settings dialog before the user confirms. */
    WatermarkPrefs copy() {
        WatermarkPrefs p = new WatermarkPrefs();
        p.showTime = showTime;
        p.showLocation = showLocation;
        p.showAltitude = showAltitude;
        p.showHeading = showHeading;
        p.showNetwork = showNetwork;
        p.showBand = showBand;
        p.showPci = showPci;
        p.showRsrp = showRsrp;
        p.showRsrq = showRsrq;
        p.showSinr = showSinr;
        p.showSiteName = showSiteName;
        p.showDistance = showDistance;
        p.outlineStyle = outlineStyle;
        return p;
    }

    private static SharedPreferences prefs(Context ctx) {
        Context app = ctx.getApplicationContext();
        Context c = app != null ? app : ctx;
        return c.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
