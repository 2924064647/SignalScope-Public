package com.xinhaoshaobin.app.publicedition;

import android.content.Context;
import android.content.SharedPreferences;

/** Tiny preferences facade (no AndroidX needed). */
final class Prefs {

    private static final String FILE = "signalscope";

    static final String KEY_METRIC = "metric";      // RSRP / RSRQ / SINR / RSSI
    static final String KEY_INTERVAL = "interval";  // seconds
    static final String KEY_AUTOSAVE = "autosave";
    static final String KEY_PERSUB = "per_sub_query";
    static final String KEY_PERSUB_DECIDED = "per_sub_decided";
    static final String KEY_PERSUB_PROBE_VER = "per_sub_probe_ver";

    private final SharedPreferences sp;

    Prefs(Context c) {
        sp = c.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    String metric() {
        return sp.getString(KEY_METRIC, "RSRP");
    }

    void metric(String v) {
        sp.edit().putString(KEY_METRIC, v).apply();
    }

    int interval() {
        return sp.getInt(KEY_INTERVAL, 1);
    }

    void interval(int v) {
        sp.edit().putInt(KEY_INTERVAL, v).apply();
    }

    boolean autoSave() {
        return sp.getBoolean(KEY_AUTOSAVE, false);
    }

    void autoSave(boolean v) {
        sp.edit().putBoolean(KEY_AUTOSAVE, v).apply();
    }

    /** Try the per-subscription cell query (requestCellInfoUpdate / hidden API). */
    boolean perSubQuery() {
        return sp.getBoolean(KEY_PERSUB, false);
    }

    void perSubQuery(boolean v) {
        sp.edit().putBoolean(KEY_PERSUB, v).apply();
    }

    /** Whether the automatic per-SIM probe has already run once. */
    boolean perSubDecided() {
        return sp.getBoolean(KEY_PERSUB_DECIDED, false);
    }

    void perSubDecided(boolean v) {
        sp.edit().putBoolean(KEY_PERSUB_DECIDED, v).apply();
    }

    /** Version of the automatic per-SIM probe; bump to re-run it once after upgrade. */
    int perSubProbeVersion() {
        return sp.getInt(KEY_PERSUB_PROBE_VER, 0);
    }

    void perSubProbeVersion(int v) {
        sp.edit().putInt(KEY_PERSUB_PROBE_VER, v).apply();
    }
}
