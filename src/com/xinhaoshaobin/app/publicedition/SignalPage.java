package com.xinhaoshaobin.app.publicedition;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;
import java.util.Locale;

/**
 * "Serving cell + neighbours + live curve" page for one SIM slot.
 *
 * Layout follows Cellular-Z's density: one metric per line where values are long,
 * two per line where they are short, and a compact 5-row serving-cell block.
 */
final class SignalPage {

    interface MetricToggle {
        void onMetric(String metric);
    }

    private final Context ctx;
    private final int slotIndex;
    private final ScrollView root;
    private final KvView kvOperator;
    private final KvView kvServing;
    private final KvView kvSignal;
    private final KvView kvSite;
    private final KvView kvPrev;
    private final KvView kvNeighbor;
    private final SignalChartView chart;
    private final Bars bars;
    private final TextView notice;
    private final TextView[] chips = new TextView[4];
    private String metric;
    private final MetricToggle toggle;

    private String lastCellKey = "";
    /** Line describing the last displayed cell, used when that cell changes. */
    private String lastCellLine = "";
    private String prevText = "";
    private long prevTs;
    private String neighborSig = null;
    private long lastChartMeasurementMs = -1;
    private int chartSubId = -1;
    private String chartTech = "";
    private boolean chartGapOpen;
    /** True once this page has rendered any real snapshot (including a real "no SIM" one). */
    private boolean everUpdated;
    private boolean waitingShown;

    SignalPage(Context c, int slot, String metric, MetricToggle toggle) {
        this.ctx = c;
        this.slotIndex = slot;
        this.metric = metric;
        this.toggle = toggle;

        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(c, 8);
        box.setPadding(p, p, p, 0);

        kvOperator = new KvView(c);
        kvOperator.header("\u7f51\u7edc\u8fd0\u8425\u5546");
        kvOperator.put("nettype", "\u7f51\u7edc\u7c7b\u578b", "\u2014", Ui.DEF);
        kvOperator.put("mode", "4G/5G \u7ec4\u7f51", "\u2014", Ui.DEF);
        kvOperator.put("operator", "\u8fd0\u8425\u5546", "\u2014", Ui.DEF);
        kvOperator.put("mccmnc", "MCC/MNC", "\u2014", Ui.DEF);
        kvOperator.put("sim", "SIM \u72b6\u6001", "\u2014", Ui.DEF);
        kvOperator.put("roam", "\u6f2b\u6e38", "\u2014", Ui.DEF);
        box.addView(kvOperator);

        kvServing = new KvView(c);
        kvServing.header("\u670d\u52a1\u5c0f\u533a");
        kvServing.put("tech", "\u5236\u5f0f", "\u2014", Ui.DEF);
        kvServing.put("band", "\u9891\u6bb5", "\u2014", Ui.DEF);
        kvServing.put("arfcn", "\u9891\u70b9", "\u2014", Ui.DEF);
        kvServing.put("bw", "\u5e26\u5bbd", "\u2014", Ui.DEF);
        kvServing.put("pci", "PCI/PSC", "\u2014", Ui.DEF);
        kvServing.put("tac", "TAC/LAC", "\u2014", Ui.DEF);
        kvServing.put("node", "eNB/gNB", "\u2014", Ui.DEF);
        kvServing.put("duplex", "\u53cc\u5de5", "\u2014", Ui.DEF);
        kvServing.put("cellid", "\u5c0f\u533a ID", "\u2014", Ui.DEF);
        kvServing.put("gongcan", "\u73b0\u7f51\u5c0f\u533a\u540d\u79f0", "-", Ui.DEF);
        kvServing.put("freq", "\u9891\u7387", "\u2014", Ui.DEF);
        box.addView(kvServing);

        kvSignal = new KvView(c);
        LinearLayout sigHead = Ui.horizontal(c);
        TextView sigTitle = Ui.text(c, "\u4fe1\u53f7\u5f3a\u5ea6", 10.5f, c.getColor(R.color.accent));
        sigTitle.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                android.graphics.Typeface.BOLD));
        sigTitle.setLetterSpacing(0.10f);
        sigTitle.setText("\u25AE \u4fe1\u53f7\u5f3a\u5ea6");
        sigHead.addView(sigTitle);
        View gap = new View(c);
        sigHead.addView(gap, new LinearLayout.LayoutParams(0, 1, 1f));
        String[] ids = {"RSRP", "RSRQ", "SINR", "RSSI"};
        String[] labels = {"RSRP", "RSRQ", "SINR", "RSSI"};
        for (int i = 0; i < ids.length; i++) {
            final String id = ids[i];
            final int n = i;
            chips[i] = Ui.chipGhost(c, labels[i], v -> selectMetric(id));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = Ui.dp(c, 4);
            sigHead.addView(chips[i], lp);
        }
        kvSignal.addView(sigHead);
        sigHead.setPadding(0, Ui.dp(c, 5), 0, Ui.dp(c, 1));

        kvSignal.put("rsrp", "RSRP", "\u2014", Ui.DEF);
        kvSignal.put("rsrq", "RSRQ", "\u2014", Ui.DEF);
        kvSignal.put("sinr", "SINR", "\u2014", Ui.DEF);
        kvSignal.put("rssi", "RSSI", "\u2014", Ui.DEF);
        kvSignal.put("level", "\u4fe1\u53f7\u683c", "\u2014", Ui.DEF);
        kvSignal.put("ta", "TA", "\u2014", Ui.DEF);

        LinearLayout chartRow = Ui.horizontal(c);
        chartRow.setBackgroundResource(R.drawable.bg_chart);
        chartRow.setPadding(Ui.dp(c, 4), Ui.dp(c, 4), Ui.dp(c, 4), Ui.dp(c, 2));
        chart = new SignalChartView(c);
        chartRow.addView(chart, new LinearLayout.LayoutParams(0, Ui.dp(c, 64), 1f));
        bars = new Bars(c);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(Ui.dp(c, 13),
                Ui.dp(c, 64));
        blp.leftMargin = Ui.dp(c, 6);
        chartRow.addView(bars, blp);
        kvSignal.addView(chartRow);
        box.addView(kvSignal);

        // engineering parameters (filled when a CSV site matches the serving cell)
        kvSite = new KvView(c);
        kvSite.header("\u5de5\u53c2");
        kvSite.setVisibility(View.GONE);
        box.addView(kvSite);

        kvPrev = new KvView(c);
        kvPrev.header("\u524d\u4e00\u4e2a\u670d\u52a1\u5c0f\u533a");
        kvPrev.put("prev", "\u2014");
        kvPrev.setVisibility(View.GONE);
        box.addView(kvPrev);

        notice = Ui.text(c, "", 11f, c.getColor(R.color.text));
        notice.setPadding(Ui.dp(c, 2), 0, Ui.dp(c, 2), Ui.dp(c, 4));
        box.addView(notice);

        kvNeighbor = new KvView(c);
        kvNeighbor.header("\u90bb\u5c0f\u533a");
        kvNeighbor.put("n1", "\u90bb\u533a", "\u2014", Ui.DEF);
        box.addView(kvNeighbor);

        root = new ScrollView(c);
        root.setFillViewport(true);
        root.addView(box);
        applyMetric();
    }

    private void selectMetric(String id) {
        metric = id;
        resetChart();
        applyMetric();
        if (toggle != null) {
            toggle.onMetric(id);
        }
    }

    /** Keeps chip highlighting, chart label and axis range in sync with the metric. */
    private void applyMetric() {
        String[] ids = {"RSRP", "RSRQ", "SINR", "RSSI"};
        for (int i = 0; i < ids.length; i++) {
            boolean on = ids[i].equals(metric);
            chips[i].setTextColor(ctx.getColor(on ? R.color.bg : R.color.text_dim));
            chips[i].setBackgroundResource(on ? R.drawable.bg_chip_on
                    : R.drawable.bg_chip_ghost);
        }
        chart.setLabel(displayName(metric, techOfLastUpdate));
        float[] r;
        switch (metric) {
            case "RSRQ":
                r = new float[]{-20f, 0f};
                break;
            case "SINR":
                r = new float[]{-10f, 30f};
                break;
            case "RSSI":
                r = new float[]{-110f, -40f};
                break;
            default:
                r = new float[]{-125f, -40f};
                break;
        }
        chart.setRange(r[0], r[1]);
    }

    private String techOfLastUpdate = "";

    /** RSRP/RSRQ/SINR become SS-* on NR, RXLEV style names on 2G/3G. */
    static String displayName(String metric, String tech) {
        switch (metric) {
            case "RSRQ":
                return CellReader.labelRsrq(tech);
            case "SINR":
                return CellReader.labelSinr(tech);
            case "RSSI":
                return "RSSI";
            default:
                return CellReader.labelRsrp(tech);
        }
    }

    View view() {
        return root;
    }

    void setMetric(String m) {
        metric = m;
        resetChart();
        applyMetric();
    }

    private void resetChart() {
        lastChartMeasurementMs = -1;
        chartGapOpen = false;
        chart.reset();
    }

    static String sinrText(CellReader.Slot s) {
        if (s.sinr != CellReader.NA) return s.sinr + " dB";
        if (!s.present || s.noService || !"LTE".equals(s.tech) || s.subId < 0
                || s.reportedLteSinr < -30 || s.reportedLteSinr > 60) return "—";
        return s.reportedLteSinr + " dB";
    }

    /** A repaint (or reread of the same modem cache) is not a new sample. */
    void updateChart(CellReader.Slot s) {
        if (s == null || !s.present) {
            // A real no-SIM Slot clears the curve even when the previous slot also had
            // subId -1 (single-SIM default path), where the old subId guard skipped it.
            resetChart();
            chartSubId = -1;
            chartTech = "";
            return;
        }
        if (s.subId != chartSubId || !s.tech.equals(chartTech)) {
            resetChart();
            chartSubId = s.subId;
            chartTech = s.tech;
        }
        int value = metricValue(s, metric);
        if (s.stale || s.measurementElapsedRealtimeMs < 0 || value == CellReader.NA) {
            if (!chartGapOpen) chart.gap();
            chartGapOpen = true;
            return;
        }
        if (s.measurementElapsedRealtimeMs > lastChartMeasurementMs) {
            if (chartGapOpen) chart.gap();
            chartGapOpen = false;
            lastChartMeasurementMs = s.measurementElapsedRealtimeMs;
            chart.add(value);
        }
    }

    void update(CellReader.Slot s) {
        if (s != null) {
            everUpdated = true;
        }
        if (s == null || !s.present) {
            // present=false is a real "no SIM" Slot; null only when the caller
            // explicitly clears the page (not on a transient empty snapshot).
            showEmpty("\u5361\u69fd" + (slotIndex + 1) + " \u672a\u68c0\u6d4b\u5230 SIM \u5361");
            return;
        }
        int txt = ctx.getColor(R.color.text);

        kvOperator.put("nettype", "\u7f51\u7edc\u7c7b\u578b", Ui.nz(s.netType),
                s.netType.length() == 0 ? txt : ctx.getColor(R.color.accent));
        String mode = CellReader.resolveNetworkMode(s.networkMode, s.tech, s.netTypeInt,
                s.rawLteRsrp != CellReader.NA || s.rawLteSinr != CellReader.NA);
        kvOperator.put("mode", "4G/5G \u7ec4\u7f51", mode.length() == 0 ? "\u2014" : mode);
        kvOperator.put("operator", "\u8fd0\u8425\u5546", Ui.nz(s.operator));
        String plmn = s.mcc.length() == 0 ? "\u2014" : s.mcc + " / " + s.mnc;
        if (s.simMcc.length() > 0 && (!s.simMcc.equals(s.mcc) || !s.simMnc.equals(s.mnc))) {
            // e.g. China Broadnet roaming on China Mobile: registered 460/00, SIM 460/15
            plmn = plmn + "  \u00b7 SIM " + s.simMcc + "/" + s.simMnc;
        }
        kvOperator.put("mccmnc", "MCC/MNC", plmn);
        kvOperator.put("sim", "SIM \u72b6\u6001", Ui.nz(s.simState));
        kvOperator.put("roam", "\u6f2b\u6e38", s.roaming ? "\u662f" : "\u5426", txt);

        if (!s.hasCell) {
            clearServing();
            bars.setLevel(CellReader.NA);
            techOfLastUpdate = s.tech;
            notice.setVisibility(View.VISIBLE);
            if (s.noService) {
                notice.setText("当前 SIM 无网络服务");
                kvPrev.setVisibility(View.GONE);
            } else if (s.signalOnly && s.rsrp != CellReader.NA) {
                // The framework gives us no cell identity for this SIM, but the
                // per-subscription SignalStrength still is slot specific.
                boolean nr = CellReader.isNr(s.tech);
                kvSignal.put("rsrp", CellReader.labelRsrp(s.tech), dbm(s.rsrp),
                        Ui.dbmColor(ctx, s.rsrp));
                kvSignal.put("rsrq", CellReader.labelRsrq(s.tech), db(s.rsrq),
                        txt);
                kvSignal.put("sinr", CellReader.labelSinr(s.tech),
                    sinrText(s), txt);
                kvSignal.put("rssi", "RSSI", s.rssi == CellReader.NA ? "\u2014"
                        : s.rssi + " dBm", Ui.dbmColor(ctx, s.rssi));
                kvSignal.setVisible("rssi", !nr || s.rssi != CellReader.NA);
                kvSignal.setVisible("rsrq", s.rsrq != CellReader.NA);
                kvSignal.put("level", "\u4fe1\u53f7\u683c", s.level == CellReader.NA ? "\u2014"
                        : s.level + " / 4", txt);
                kvSignal.put("ta", "TA", s.ta == CellReader.NA ? "\u2014"
                        : String.valueOf(s.ta), txt);
                bars.setLevel(s.level);
                chips[0].setText(CellReader.labelRsrp(s.tech));
                chips[1].setText(CellReader.labelRsrq(s.tech));
                chips[2].setText(CellReader.labelSinr(s.tech));
                chips[3].setVisibility(nr ? View.GONE : View.VISIBLE);
                notice.setText("\u8be5\u5361\u4ec5\u53ef\u8bfb\u53d6\u4fe1\u53f7\u5f3a\u5ea6\uff1a"
                        + "\u7cfb\u7edf\u672a\u5411\u6b64\u5361\u5f00\u653e\u5c0f\u533a\u6807\u8bc6"
                        + "\uff08\u90e8\u5206\u673a\u578b\u9650\u5236\uff09");
            } else {
                notice.setText(s.defaultData
                        ? "\u672a\u83b7\u53d6\u5230\u5c0f\u533a\u4fe1\u606f\uff08\u8bf7\u5f00\u542f\u5b9a\u4f4d/GPS\uff0c\u90e8\u5206\u673a\u578b\u9700\u9ed8\u8ba4\u6570\u636e\u5361\uff09"
                        : "\u8be5\u5361\u672a\u83b7\u53d6\u5230\u5c0f\u533a\u4fe1\u606f\uff08\u7cfb\u7edf\u4ec5\u5411\u9ed8\u8ba4\u6570\u636e\u5361\u5f00\u653e\u5c0f\u533a\u63a5\u53e3\uff09");
            }
            applyMetric();
            neighborSig = null;
            kvNeighbor.reset();
            kvNeighbor.header("\u90bb\u5c0f\u533a");
            kvNeighbor.put("n1", "\u90bb\u533a", "\u65e0", txt);
            return;
        }
        notice.setVisibility(s.sharedCell || s.inferred || s.plmnMismatch
                ? View.VISIBLE : View.GONE);
        if (s.inferred) {
            notice.setText("\u5c0f\u533a\u6807\u8bc6\u6309\u5236\u5f0f\u63a8\u65ad"
                    + "\uff08\u4fe1\u53f7\u503c\u4e3a\u672c\u5361\u5b9e\u6d4b\uff09");
        } else if (s.sharedCell) {
            notice.setText("\u4e24\u5f20\u5361\u8bfb\u5230\u540c\u4e00\u5c0f\u533a\uff1a"
                    + "\u7cfb\u7edf\u672a\u5bf9\u6b64\u5361\u5355\u72ec\u5f52\u5c5e\u5c0f\u533a\uff0c"
                    + "\u5c0f\u533a\u6807\u8bc6\u53ef\u80fd\u6765\u81ea\u9ed8\u8ba4\u6570\u636e\u5361");
        } else if (s.plmnMismatch) {
            notice.setText("\u5c0f\u533a PLMN \u4e0e\u8be5\u5361\u8fd0\u8425\u5546\u4e0d\u4e00\u81f4\uff0c"
                    + "\u53ef\u80fd\u4e3a\u7cfb\u7edf\u5171\u4eab\u7684\u5c0f\u533a\u4fe1\u606f");
        }

        techOfLastUpdate = s.tech;
        boolean nr = CellReader.isNr(s.tech);

        kvServing.put("tech", "\u5236\u5f0f", s.tech, ctx.getColor(R.color.accent));
        kvServing.put("band", "\u9891\u6bb5", Ui.nz(s.band));
        kvServing.put("arfcn", nr ? "NR-ARFCN" : "\u9891\u70b9",
                s.arfcn == CellReader.NA ? "\u2014" : String.valueOf(s.arfcn));
        kvServing.put("bw", "\u5e26\u5bbd", s.bandwidthKhz > 0
                ? String.format(Locale.US, "%.1f MHz", s.bandwidthKhz / 1000f) : "\u2014");
        kvServing.put("pci", "PCI/PSC", s.pci == CellReader.NA ? "\u2014"
                : String.valueOf(s.pci));
        kvServing.put("tac", "TAC/LAC", s.tac == CellReader.NA ? "\u2014"
                : String.valueOf(s.tac));
        String node = "\u2014";
        if (s.cellId > 0) {
            node = (nr ? "gNB " : "eNB ")
                    + (s.cellId >> (nr ? 12 : 8));
        }
        kvServing.put("node", nr ? "gNB" : "eNB", node);
        String duplex = "\u2014";
        if (s.band != null && s.band.length() > 0) {
            duplex = s.duplexKnown ? (s.tdd ? "TDD" : "FDD") : "\u65e0\u6cd5\u786e\u5b9a";
        }
        kvServing.put("duplex", "\u53cc\u5de5", duplex);
        kvServing.put("cellid", "\u5c0f\u533a ID", s.cellId > 0
                ? s.cellId + "  " + CellReader.hex(s.cellId) : "\u2014");
        kvServing.put("freq", "\u9891\u7387", s.dlFreq > 0
                ? String.format(Locale.US, "%.3f MHz", s.dlFreq) : "\u2014");

        kvSignal.put("rsrp", CellReader.labelRsrp(s.tech), dbm(s.rsrp),
                Ui.dbmColor(ctx, s.rsrp));
        kvSignal.put("rsrq", CellReader.labelRsrq(s.tech), db(s.rsrq),
                txt);
        kvSignal.put("sinr", CellReader.labelSinr(s.tech),
                sinrText(s), txt);
        kvSignal.put("rssi", "RSSI", s.rssi == CellReader.NA ? "\u2014"
                : s.rssi + " dBm", Ui.dbmColor(ctx, s.rssi));
        kvSignal.setVisible("rssi", !nr || s.rssi != CellReader.NA);
        kvSignal.setVisible("rsrq", s.rsrq != CellReader.NA);
        kvSignal.put("level", "\u4fe1\u53f7\u683c", s.level == CellReader.NA ? "\u2014"
                : s.level + " / 4", txt);
        kvSignal.put("ta", "TA", s.ta == CellReader.NA ? "\u2014"
                : String.valueOf(s.ta), txt);
        bars.setLevel(s.level);

        // chips follow the RAT so NR shows SS-RSRP / SS-RSRQ / SS-SINR
        chips[0].setText(CellReader.labelRsrp(s.tech));
        chips[1].setText(CellReader.labelRsrq(s.tech));
        chips[2].setText(CellReader.labelSinr(s.tech));
        chips[3].setVisibility(nr ? View.GONE : View.VISIBLE);
        applyMetric();

        // previous serving cell
        String key = s.tech + "|" + s.pci + "|" + s.cellId;
        if (!key.equals(lastCellKey)) {
            if (lastCellKey.length() > 0) {
                // Use the snapshot saved on the previous sample.  Passing the new
                // s here displayed the NEW cell as "previous" after every handover.
                prevText = lastCellLine;
                prevTs = SystemClock.elapsedRealtime();
            }
            lastCellKey = key;
        }
        lastCellLine = prevLine(s);
        if (prevText.length() > 0
                && SystemClock.elapsedRealtime() - prevTs < 120_000) {
            kvPrev.setVisibility(View.VISIBLE);
            long ago = (SystemClock.elapsedRealtime() - prevTs) / 1000;
            kvPrev.put("prev", prevText + " \u00b7 " + ago + "s \u524d");
        } else {
            kvPrev.setVisibility(View.GONE);
        }

        renderNeighbors(s.neighbors);
    }

    /**
     * Cold start before the first snapshot: show a neutral waiting hint without
     * touching values, the 240-point chart, previous cell or neighbours.
     */
    void showWaiting() {
        if (everUpdated || waitingShown) {
            return;
        }
        waitingShown = true;
        notice.setVisibility(View.VISIBLE);
        notice.setText("\u6b63\u5728\u7b49\u5f85\u4fe1\u53f7\u6570\u636e\u2026");
    }

    /** Engineering-parameter match, provided by MainActivity once a CSV is imported. */
    void setSite(String title, String detail) {
        if (title == null) {
            kvSite.setVisibility(View.GONE);
            return;
        }
        kvSite.setVisibility(View.VISIBLE);
        kvSite.put("site", "\u5c0f\u533a\u540d\u79f0", title);
        kvSite.put("sitedetail", "\u5de5\u53c2", detail);
    }

    /** 现网小区名称, looked up in imported 工参 layers by MainActivity. */
    void setGongcanName(String name) {
        boolean ok = name != null && name.length() > 0;
        kvServing.put("gongcan", "\u73b0\u7f51\u5c0f\u533a\u540d\u79f0",
                ok ? name : "-",
                ctx.getColor(R.color.text));
    }

    private void showEmpty(String msg) {
        lastCellKey = "";
        lastCellLine = "";
        prevText = "";
        prevTs = 0;
        neighborSig = null;
        notice.setVisibility(View.VISIBLE);
        notice.setText(msg);
        int txt = ctx.getColor(R.color.text);
        String[][] opRows = {
                {"nettype", "\u7f51\u7edc\u7c7b\u578b"},
                {"mode", "4G/5G \u7ec4\u7f51"},
                {"operator", "\u8fd0\u8425\u5546"},
                {"mccmnc", "MCC/MNC"},
                {"sim", "SIM \u72b6\u6001"},
                {"roam", "\u6f2b\u6e38"}};
        for (String[] r : opRows) {
            kvOperator.put(r[0], r[1], "\u2014", txt);
        }
        clearServing();
        kvNeighbor.reset();
        kvNeighbor.header("\u90bb\u5c0f\u533a");
        kvNeighbor.put("n1", "\u90bb\u533a", "\u2014", txt);
        kvPrev.setVisibility(View.GONE);
        kvSite.setVisibility(View.GONE);
        resetChart();
        bars.setLevel(CellReader.NA);
        chips[0].setText("RSRP");
        chips[1].setText("RSRQ");
        chips[2].setText("SINR");
        chips[3].setVisibility(View.VISIBLE);
        techOfLastUpdate = "";
        applyMetric();
    }

    private void clearServing() {
        int txt = ctx.getColor(R.color.text);
        String[][] rows = {
                {"tech", "\u5236\u5f0f"}, {"band", "\u9891\u6bb5"}, {"arfcn", "\u9891\u70b9"},
                {"bw", "\u5e26\u5bbd"}, {"pci", "PCI/PSC"}, {"tac", "TAC/LAC"},
                {"node", "eNB/gNB"}, {"duplex", "\u53cc\u5de5"}, {"cellid", "\u5c0f\u533a ID"},
                {"gongcan", "\u73b0\u7f51\u5c0f\u533a\u540d\u79f0"}, {"freq", "\u9891\u7387"}};
        for (String[] r : rows) {
            kvServing.put(r[0], r[1], "gongcan".equals(r[0]) ? "-" : "\u2014", txt);
        }
        kvSignal.put("rsrp", "RSRP", "\u2014", txt);
        kvSignal.put("rsrq", "RSRQ", "\u2014", txt);
        kvSignal.put("sinr", "SINR", "\u2014", txt);
        kvSignal.put("rssi", "RSSI", "\u2014", txt);
        kvSignal.put("level", "\u4fe1\u53f7\u683c", "\u2014", txt);
        kvSignal.put("ta", "TA", "\u2014", txt);
        kvSignal.setVisible("rsrq", true);
        kvSignal.setVisible("rssi", true);
    }

    private void renderNeighbors(List<CellReader.Neighbor> ns) {
        StringBuilder sig = new StringBuilder();
        for (CellReader.Neighbor n : ns) {
            sig.append(n.tech).append('|').append(n.pci).append('|').append(n.arfcn)
                    .append('|').append(n.rsrp).append('|').append(n.band).append(';');
        }
        if (sig.toString().equals(neighborSig)) {
            return;
        }
        neighborSig = sig.toString();
        kvNeighbor.reset();
        kvNeighbor.header("\u90bb\u5c0f\u533a");
        if (ns.isEmpty()) {
            kvNeighbor.put("n1", "\u90bb\u533a", "\u65e0\uff08\u7cfb\u7edf\u672a\u8f93\u51fa\uff09",
                    ctx.getColor(R.color.text));
            return;
        }
        int shown = Math.min(ns.size(), 8);
        for (int i = 0; i < shown; i++) {
            CellReader.Neighbor n = ns.get(i);
            StringBuilder sb = new StringBuilder();
            sb.append(n.tech).append("  PCI ").append(n.pci == CellReader.NA ? "-" : n.pci);
            if (n.band != null && n.band.length() > 0) {
                sb.append("  ").append(n.band);
            }
            if (n.arfcn != CellReader.NA) {
                sb.append("  #").append(n.arfcn);
            }
            kvNeighbor.put("n" + i, String.format(Locale.US, "\u90bb\u533a %d", i + 1),
                    sb.toString(), Ui.DEF);
            kvNeighbor.put("nr" + i, CellReader.labelRsrp(n.tech), dbm(n.rsrp),
                    Ui.dbmColor(ctx, n.rsrp));
        }
        if (ns.size() > shown) {
            kvNeighbor.put("more", "\u2026", "\u5171 " + ns.size() + " \u4e2a\u90bb\u533a",
                    ctx.getColor(R.color.text));
        }
    }

    private String prevLine(CellReader.Slot s) {
        StringBuilder sb = new StringBuilder();
        sb.append(s.tech);
        if (s.band != null && s.band.length() > 0) {
            sb.append(' ').append(s.band);
        }
        if (s.pci != CellReader.NA) {
            sb.append(" PCI ").append(s.pci);
        }
        if (s.arfcn != CellReader.NA) {
            sb.append(" #").append(s.arfcn);
        }
        return sb.toString();
    }

    private static int metricValue(CellReader.Slot s, String metric) {
        switch (metric) {
            case "RSRQ":
                return s.rsrq;
            case "SINR":
                return s.sinr;
            case "RSSI":
                return s.rssi;
            default:
                return s.rsrp;
        }
    }

    private static String dbm(int v) {
        return v == CellReader.NA ? "\u2014" : v + " dBm";
    }

    private static String db(int v) {
        return v == CellReader.NA ? "\u2014" : v + " dB";
    }

    /** Five-bar signal indicator. */
    static final class Bars extends View {
        private int level = CellReader.NA;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();

        Bars(Context c) {
            super(c);
        }

        void setLevel(int l) {
            if (l != level) {
                level = l;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas c) {
            int w = getWidth();
            int h = getHeight();
            int n = 5;
            float gap = Ui.dp(getContext(), 1.2f);
            float bw = (w - gap * (n - 1)) / n;
            for (int i = 0; i < n; i++) {
                boolean on = level != CellReader.NA && i <= level;
                float bh = h * (0.30f + 0.175f * i);
                r.set(i * (bw + gap), h - bh, i * (bw + gap) + bw, h);
                p.setColor(on ? getContext().getColor(R.color.good)
                        : getContext().getColor(R.color.divider));
                c.drawRoundRect(r, gap, gap, p);
            }
        }
    }
}
