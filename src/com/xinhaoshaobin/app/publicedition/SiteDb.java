package com.xinhaoshaobin.app.publicedition;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.database.sqlite.SQLiteOpenHelper;
import android.database.sqlite.SQLiteStatement;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Local store for imported engineering parameters (工参), one layer per import. */
final class SiteDb extends SQLiteOpenHelper {

    private static final String NAME = "sites.db";
    private static final int VERSION = 2;
    private static final String SITE_COLS = "s.name,s.enodeb,s.cellid,s.pci,s.arfcn,s.band,s.lat,s.lon,s.azimuth,s.tech,s.layer_id";
    private static final String INSERT_SITE = "INSERT INTO sites"
            + "(layer_id,name,enodeb,cellid,pci,arfcn,band,lat,lon,azimuth,tech)"
            + " VALUES(?,?,?,?,?,?,?,?,?,?,?)";
    /** Sentinel returned by queryUnique() when several distinct cells match. */
    private static final Site AMBIGUOUS = new Site();

    static final class Layer {
        long id;
        String name = "";
        long importedAt;
        boolean visible = true;
        int count;
        int nr;
        int lte;
    }

    /** Progress tick on the caller's background thread (never on the UI thread). */
    interface ProgressListener {
        void onProgress(int done, int total);
    }

    /** Outcome of a streamed table import; counts reflect rows actually written. */
    static final class ImportResult {
        long layerId = -1;
        /** Data rows in the parsed table. */
        int total;
        /** Rows with usable coordinates. */
        int valid;
        /** Rows dropped for missing/out-of-range/non-finite coordinates. */
        int invalid;
        /** Rows actually inserted (equals valid unless something went wrong). */
        int inserted;
        int nr;
        int lte;
        boolean swappedLikely;
        boolean truncated;
    }

    SiteDb(Context c) {
        super(c.getApplicationContext(), NAME, null, VERSION);
        try {
            // WAL lets readers (MainActivity lookupSite, TrackActivity map load) keep
            // working while an import transaction writes, instead of blocking on the
            // single non-WAL connection (API 24-27 behaviour without this).
            setWriteAheadLoggingEnabled(true);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE sites("
                + "_id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "layer_id INTEGER NOT NULL DEFAULT 0,"
                + "name TEXT, enodeb INTEGER, cellid INTEGER, pci INTEGER, arfcn INTEGER,"
                + "band TEXT, lat REAL, lon REAL, azimuth INTEGER, tech TEXT)");
        createLayers(db);
        db.execSQL("CREATE INDEX idx_pci ON sites(pci, arfcn)");
        db.execSQL("CREATE INDEX idx_cell ON sites(cellid)");
        db.execSQL("CREATE INDEX idx_layer ON sites(layer_id)");
        db.execSQL("CREATE INDEX idx_tech_pci_arfcn ON sites(tech, pci, arfcn)");
    }

    private static void createLayers(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS layers("
                + "_id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "name TEXT NOT NULL, imported_at INTEGER NOT NULL,"
                + "visible INTEGER NOT NULL DEFAULT 1, count INTEGER NOT NULL DEFAULT 0,"
                + "nr INTEGER NOT NULL DEFAULT 0, lte INTEGER NOT NULL DEFAULT 0)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            createLayers(db);
            if (!hasColumn(db, "sites", "layer_id")) {
                db.execSQL("ALTER TABLE sites ADD COLUMN layer_id INTEGER NOT NULL DEFAULT 0");
            }
            Cursor n = db.rawQuery("SELECT COUNT(*) FROM sites WHERE layer_id=0", null);
            int orphan = 0;
            try { orphan = n.moveToFirst() ? n.getInt(0) : 0; } finally { n.close(); }
            if (orphan > 0) {
                long now = System.currentTimeMillis();
                ContentValues lv = new ContentValues();
                lv.put("name", "旧版工参");
                lv.put("imported_at", now);
                lv.put("visible", 1);
                long id = db.insertOrThrow("layers", null, lv);
                if (id > 0) {
                    db.execSQL("UPDATE sites SET layer_id=? WHERE layer_id=0", new Object[]{id});
                    refreshLayerStats(db, id);
                }
            }
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_layer ON sites(layer_id)");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_tech_pci_arfcn ON sites(tech, pci, arfcn)");
        }
    }

    private static boolean hasColumn(SQLiteDatabase db, String table, String col) {
        Cursor c = db.rawQuery("PRAGMA table_info(" + table + ")", null);
        try {
            while (c.moveToNext()) {
                if (col.equalsIgnoreCase(c.getString(1))) return true;
            }
        } finally { c.close(); }
        return false;
    }

    private static void refreshLayerStats(SQLiteDatabase db, long id) {
        Cursor c = db.rawQuery("SELECT COUNT(*),"
                + " SUM(CASE WHEN UPPER(COALESCE(tech,'')) LIKE '%NR%' THEN 1 ELSE 0 END),"
                + " SUM(CASE WHEN UPPER(COALESCE(tech,'')) LIKE '%LTE%' THEN 1 ELSE 0 END)"
                + " FROM sites WHERE layer_id=?", new String[]{String.valueOf(id)});
        try {
            if (c.moveToFirst()) {
                updateLayerStats(db, id, c.getInt(0), c.getInt(1), c.getInt(2));
            }
        } finally { c.close(); }
    }

    /** Writes the layer's statistics from the rows that were really inserted. */
    private static void updateLayerStats(SQLiteDatabase db, long id, int count, int nr, int lte) {
        ContentValues v = new ContentValues();
        v.put("count", count);
        v.put("nr", nr);
        v.put("lte", lte);
        int changed = db.update("layers", v, "_id=?", new String[]{String.valueOf(id)});
        if (changed != 1) {
            throw new SQLiteException("图层统计更新失败 id=" + id + " changed=" + changed);
        }
    }

    private static String normalizeLayerName(String name) {
        return name == null || name.trim().isEmpty() ? "未命名工参" : name.trim();
    }

    private static long insertLayerRow(SQLiteDatabase db, String name, int count, int nr, int lte) {
        ContentValues lv = new ContentValues();
        lv.put("name", normalizeLayerName(name));
        lv.put("imported_at", System.currentTimeMillis());
        lv.put("visible", 1);
        lv.put("count", count);
        lv.put("nr", nr);
        lv.put("lte", lte);
        long layerId = db.insertOrThrow("layers", null, lv);
        if (layerId < 0) {
            throw new SQLiteException("无法创建工参图层");
        }
        return layerId;
    }

    private static void bindSite(SQLiteStatement stmt, long layerId, Site s) {
        stmt.clearBindings();
        stmt.bindLong(1, layerId);
        stmt.bindString(2, s.name == null ? "" : s.name);
        stmt.bindLong(3, s.enodeb);
        stmt.bindLong(4, s.cellid);
        stmt.bindLong(5, s.pci);
        stmt.bindLong(6, s.arfcn);
        stmt.bindString(7, s.band == null ? "" : s.band);
        stmt.bindDouble(8, s.lat);
        stmt.bindDouble(9, s.lon);
        stmt.bindLong(10, s.azimuth);
        stmt.bindString(11, s.tech == null ? "" : s.tech);
    }

    /**
     * Every import is a new independent layer; earlier imports are kept.
     * Uses one compiled INSERT per row and insertOrThrow semantics, so a failed row
     * rolls the whole transaction back instead of silently committing fewer rows than
     * the layer's count claims (the old db.insert() result was ignored). Call from a
     * background thread; the layer statistics are updated from the actual inserted rows.
     */
    long importLayer(String name, List<Site> sites) {
        if (sites == null) {
            sites = Collections.emptyList();
        }
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            long layerId = insertLayerRow(db, name, 0, 0, 0);
            SQLiteStatement stmt = db.compileStatement(INSERT_SITE);
            int inserted = 0, nr = 0, lte = 0;
            try {
                for (Site s : sites) {
                    if (s == null || !s.hasPosition()) {
                        continue;
                    }
                    bindSite(stmt, layerId, s);
                    long rowId = stmt.executeInsert();
                    if (rowId < 0) {
                        throw new SQLiteException("写入工参失败 rowId=" + rowId);
                    }
                    inserted++;
                    if (Site.isNr(s.tech)) nr++;
                    else if (Site.isLte(s.tech)) lte++;
                }
            } finally {
                stmt.close();
            }
            updateLayerStats(db, layerId, inserted, nr, lte);
            db.setTransactionSuccessful();
            return layerId;
        } finally {
            db.endTransaction();
        }
    }

    /**
     * Streams a parsed CSV table straight into one new layer without building a
     * 200 000-element List&lt;Site&gt; first (P1-09 memory peak). Rows are validated while
     * inserting; counts come from the rows that were actually written (P2-25/P2-27).
     * If nothing valid is found, no layer is created and layerId stays -1. An
     * interrupted thread (activity destroyed) aborts and rolls the layer back.
     */
    ImportResult importTable(String name, SiteCsv.Table table, int[] map, String sourceName,
                             ProgressListener progress) {
        if (table == null) {
            throw new IllegalArgumentException("table == null");
        }
        ImportResult r = new ImportResult();
        r.total = table.rows.size();
        r.truncated = table.truncated;
        SiteCsv.BuildStats stats = new SiteCsv.BuildStats();
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            long layerId = insertLayerRow(db, name, 0, 0, 0);
            SQLiteStatement stmt = db.compileStatement(INSERT_SITE);
            try {
                int done = 0;
                for (String[] row : table.rows) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new IllegalStateException("导入已取消");
                    }
                    Site s = SiteCsv.buildRow(row, map, sourceName, stats);
                    if (s != null) {
                        bindSite(stmt, layerId, s);
                        long rowId = stmt.executeInsert();
                        if (rowId < 0) {
                            throw new SQLiteException("写入工参失败 rowId=" + rowId);
                        }
                        r.inserted++;
                        if (Site.isNr(s.tech)) r.nr++;
                        else if (Site.isLte(s.tech)) r.lte++;
                    }
                    done++;
                    if (progress != null && (done % 2000 == 0 || done == r.total)) {
                        progress.onProgress(done, r.total);
                    }
                }
            } finally {
                stmt.close();
            }
            r.valid = stats.valid;
            r.invalid = stats.invalid;
            r.swappedLikely = stats.swappedLikely;
            if (r.inserted == 0) {
                r.layerId = -1;
                return r; // nothing written: endTransaction() rolls the empty layer back
            }
            updateLayerStats(db, layerId, r.inserted, r.nr, r.lte);
            db.setTransactionSuccessful();
            r.layerId = layerId;
            return r;
        } finally {
            db.endTransaction();
        }
    }

    List<Layer> layers() {
        List<Layer> out = new ArrayList<>();
        Cursor c = getReadableDatabase().rawQuery(
                "SELECT _id,name,imported_at,visible,count,nr,lte FROM layers "
                        + "ORDER BY imported_at DESC, _id DESC", null);
        try {
            while (c.moveToNext()) {
                Layer l = new Layer();
                l.id = c.getLong(0);
                l.name = c.getString(1) == null ? "" : c.getString(1);
                l.importedAt = c.getLong(2);
                l.visible = c.getInt(3) != 0;
                l.count = c.getInt(4);
                l.nr = c.getInt(5);
                l.lte = c.getInt(6);
                out.add(l);
            }
        } finally { c.close(); }
        return out;
    }

    void setLayerVisible(long id, boolean visible) {
        ContentValues v = new ContentValues();
        v.put("visible", visible ? 1 : 0);
        getWritableDatabase().update("layers", v, "_id=?", new String[]{String.valueOf(id)});
    }

    void deleteLayer(long id) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            String[] a = {String.valueOf(id)};
            db.delete("sites", "layer_id=?", a);
            db.delete("layers", "_id=?", a);
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    int count() {
        Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM sites", null);
        try { return c.moveToFirst() ? c.getInt(0) : 0; } finally { c.close(); }
    }

    void clear() {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete("sites", null, null);
            db.delete("layers", null, null);
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    List<Site> all(int limit) {
        List<Site> out = new ArrayList<>();
        Cursor c = getReadableDatabase().rawQuery("SELECT " + SITE_COLS
                + " FROM sites s ORDER BY s.layer_id DESC, s._id ASC LIMIT " + Math.max(1, limit), null);
        try { while (c.moveToNext()) out.add(read(c)); } finally { c.close(); }
        return out;
    }

    /** All imported sites regardless of layer visibility (used for name matching). */
    List<Site> all() { return all(200000); }

    /** Nearest sites to a point, for the original base-station map. */
    List<Site> nearest(double lat, double lon, int limit) {
        List<Site> all = all(200000);
        final double la = lat;
        final double lo = lon;
        all.sort((a, b) -> Double.compare(
                Site.distanceMeters(la, lo, a.lat, a.lon),
                Site.distanceMeters(la, lo, b.lat, b.lon)));
        return all.size() > limit ? new ArrayList<>(all.subList(0, limit)) : all;
    }

    /** Sites in visible layers only, used for the map's sector layer. */
    List<Site> visibleSites() {
        List<Site> out = new ArrayList<>();
        Cursor c = getReadableDatabase().rawQuery("SELECT " + SITE_COLS
                + " FROM sites s JOIN layers l ON l._id=s.layer_id WHERE l.visible=1"
                + " ORDER BY l.imported_at DESC, l._id DESC, s._id ASC LIMIT 200000", null);
        try { while (c.moveToNext()) out.add(read(c)); } finally { c.close(); }
        return out;
    }

    /**
     * One visible-layer site for the tapped map sector, including its detail fields.
     * A cell-id fallback is only used when it identifies exactly one cell; previously
     * the second query dropped PCI and returned the first row it found.
     */
    Site visibleCell(String tech, long cellId, int pci) {
        String t = Site.isNr(tech) ? "NR" : Site.isLte(tech) ? "LTE" : null;
        if (t == null) return null;
        SQLiteDatabase db = getReadableDatabase();
        Site s = queryUnique(db, "l.visible=1 AND s.tech=? AND s.cellid=? AND s.pci=?",
                new String[]{t, String.valueOf(cellId), String.valueOf(pci)});
        if (s == AMBIGUOUS) return null;
        if (s != null) return s;
        s = queryUnique(db, "l.visible=1 AND s.tech=? AND s.cellid=?",
                new String[]{t, String.valueOf(cellId)});
        return s == AMBIGUOUS ? null : s;
    }

    /**
     * Finds the serving cell, preferring the newest imported matching layer.
     * Confidence tiers: cellId+pci+tech &gt; cellId+tech &gt; pci+arfcn+tech &gt; pci+tech
     * (then the same tiers without a tech filter). A tier that matches more than one
     * distinct cell is treated as ambiguous and returns null instead of showing a
     * random same-PCI cell as the live serving-cell name.
     */
    Site match(String tech, int pci, int arfcn, long cellId) {
        if (pci < 0 && cellId <= 0) return null;
        SQLiteDatabase db = getReadableDatabase();
        String t = Site.isNr(tech) ? "NR" : Site.isLte(tech) ? "LTE" : null;
        Site s = matchQuery(db, t, pci, arfcn, cellId);
        if (s == null && t != null) s = matchQuery(db, null, pci, arfcn, cellId);
        return s;
    }

    private Site matchQuery(SQLiteDatabase db, String tech, int pci, int arfcn, long cellId) {
        String tcond = tech == null ? "" : " AND s.tech=?";
        if (cellId > 0 && pci >= 0) {
            Site s = queryUnique(db, "s.cellid=? AND s.pci=?" + tcond, args2(tech, cellId, pci));
            if (s == AMBIGUOUS) return null;
            if (s != null) return s;
        }
        if (cellId > 0) {
            Site s = queryUnique(db, "s.cellid=?" + tcond,
                    tech == null ? new String[]{String.valueOf(cellId)}
                            : new String[]{String.valueOf(cellId), tech});
            if (s == AMBIGUOUS) return null;
            if (s != null) return s;
        }
        if (pci >= 0 && arfcn > 0) {
            Site s = queryUnique(db, "s.pci=? AND s.arfcn=?" + tcond, args(tech, pci, arfcn));
            if (s == AMBIGUOUS) return null;
            if (s != null) return s;
        }
        if (pci >= 0) {
            Site s = queryUnique(db, "s.pci=?" + tcond,
                    tech == null ? new String[]{String.valueOf(pci)}
                            : new String[]{String.valueOf(pci), tech});
            if (s == AMBIGUOUS) return null;
            if (s != null) return s;
        }
        return null;
    }

    private static String[] args(String t, int pci, int arfcn) {
        return t == null ? new String[]{String.valueOf(pci), String.valueOf(arfcn)}
                : new String[]{String.valueOf(pci), String.valueOf(arfcn), t};
    }

    private static String[] args2(String t, long cellId, int pci) {
        return t == null ? new String[]{String.valueOf(cellId), String.valueOf(pci)}
                : new String[]{String.valueOf(cellId), String.valueOf(pci), t};
    }

    /**
     * Newest matching row, or AMBIGUOUS when the query matches distinct cells. Several
     * layers holding the same cell (same tech/cellId/PCI/eNodeB) are not ambiguous.
     */
    private Site queryUnique(SQLiteDatabase db, String where, String[] args) {
        Cursor c = db.rawQuery("SELECT " + SITE_COLS + " FROM sites s JOIN layers l ON l._id=s.layer_id WHERE "
                + where + " ORDER BY l.imported_at DESC, l._id DESC, s._id ASC LIMIT 32", args);
        try {
            if (!c.moveToFirst()) return null;
            Site first = read(c);
            while (c.moveToNext()) {
                if (!sameCell(first, read(c))) return AMBIGUOUS;
            }
            return first;
        } finally { c.close(); }
    }

    private static boolean sameCell(Site a, Site b) {
        return a.cellid == b.cellid && a.pci == b.pci && a.enodeb == b.enodeb
                && a.tech.equalsIgnoreCase(b.tech);
    }

    private static Site read(Cursor c) {
        Site s = new Site();
        s.name = c.getString(0) == null ? "" : c.getString(0);
        s.enodeb = c.getLong(1);
        s.cellid = c.getLong(2);
        s.pci = c.getInt(3);
        s.arfcn = c.getInt(4);
        s.band = c.getString(5) == null ? "" : c.getString(5);
        s.lat = c.getDouble(6);
        s.lon = c.getDouble(7);
        s.azimuth = c.getInt(8);
        s.tech = c.getString(9) == null ? "" : c.getString(9);
        s.layerId = c.getColumnCount() > 10 ? c.getLong(10) : -1;
        return s;
    }
}
