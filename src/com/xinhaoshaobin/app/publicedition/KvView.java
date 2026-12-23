package com.xinhaoshaobin.app.publicedition;

import android.content.Context;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Compact card with section headers and key/value rows.
 *
 * Rows are keyed by a stable id so the label can change at runtime
 * (e.g. RSRP -> SS-RSRP when the serving cell is NR) without rebuilding
 * the view tree, and so a 1 Hz refresh never re-creates rows.
 */
final class KvView extends LinearLayout {

    private static final int DEF = 0x7FFFFFFF;

    private final Map<String, TextView> labels = new LinkedHashMap<>();
    private final Map<String, TextView> values = new LinkedHashMap<>();
    private final Map<String, View> rows = new LinkedHashMap<>();

    KvView(Context c) {
        super(c);
        setOrientation(VERTICAL);
        setBackgroundResource(R.drawable.bg_card);
        int p = Ui.dp(c, 10);
        setPadding(p, Ui.dp(c, 2), p, Ui.dp(c, 6));
        LayoutParams lp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = Ui.dp(c, 6);
        setLayoutParams(lp);
    }

    void header(CharSequence s) {
        TextView t = Ui.text(getContext(), s, 10.5f,
                getContext().getColor(R.color.accent));
        t.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                android.graphics.Typeface.BOLD));
        t.setLetterSpacing(0.10f);
        t.setText("\u25AE " + s);
        t.setPadding(0, Ui.dp(getContext(), 7), 0, Ui.dp(getContext(), 1));
        addView(t);
    }

    void put(String key, String value) {
        put(key, key, value, DEF);
    }

    void put(String key, String value, int color) {
        put(key, key, value, color);
    }

    void put(String key, String label, String value) {
        put(key, label, value, DEF);
    }

    void put(String key, String label, String value, int color) {
        Context c = getContext();
        TextView tv = values.get(key);
        if (tv == null) {
            LinearLayout row = new LinearLayout(c);
            row.setOrientation(HORIZONTAL);
            row.setGravity(Gravity.TOP);

            TextView l = new TextView(c);
            l.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            l.setTextColor(c.getColor(R.color.text_dim));
            l.setPadding(0, Ui.dp(c, 2), Ui.dp(c, 6), Ui.dp(c, 2));
            row.addView(l, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 0.40f));
            labels.put(key, l);

            tv = new TextView(c);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            tv.setTypeface(android.graphics.Typeface.create("monospace",
                    android.graphics.Typeface.NORMAL));
            tv.setTextIsSelectable(true);
            tv.setPadding(0, Ui.dp(c, 2), 0, Ui.dp(c, 2));
            row.addView(tv, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 0.60f));
            addView(row);
            values.put(key, tv);
            rows.put(key, row);
        }
        labels.get(key).setText(label);
        if (!value.contentEquals(tv.getText())) {
            tv.setText(value);
        }
        tv.setTextColor(color == DEF ? c.getColor(R.color.text) : color);
    }

    /** Two metrics on one line, each half width — used to keep pages dense. */
    void put2(String k1, String l1, String v1, int c1,
              String k2, String l2, String v2, int c2) {
        Context c = getContext();
        String id = k1 + "\u0000" + k2;
        TextView[] cells = (TextView[]) null;
        View rowView = rows.get(id);
        if (rowView == null) {
            LinearLayout row = new LinearLayout(c);
            row.setOrientation(HORIZONTAL);
            LinearLayout left = new LinearLayout(c);
            left.setOrientation(LinearLayout.HORIZONTAL);
            TextView l1v = new TextView(c);
            l1v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            l1v.setTextColor(c.getColor(R.color.text_faint));
            l1v.setPadding(0, Ui.dp(c, 2), Ui.dp(c, 4), Ui.dp(c, 2));
            left.addView(l1v);
            TextView v1v = new TextView(c);
            v1v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            v1v.setTypeface(android.graphics.Typeface.create("monospace",
                    android.graphics.Typeface.NORMAL));
            v1v.setTextIsSelectable(true);
            left.addView(v1v);
            row.addView(left, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 0.5f));

            LinearLayout right = new LinearLayout(c);
            right.setOrientation(LinearLayout.HORIZONTAL);
            TextView l2v = new TextView(c);
            l2v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            l2v.setTextColor(c.getColor(R.color.text_faint));
            l2v.setPadding(0, Ui.dp(c, 2), Ui.dp(c, 4), Ui.dp(c, 2));
            right.addView(l2v);
            TextView v2v = new TextView(c);
            v2v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            v2v.setTypeface(android.graphics.Typeface.create("monospace",
                    android.graphics.Typeface.NORMAL));
            v2v.setTextIsSelectable(true);
            right.addView(v2v);
            row.addView(right, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 0.5f));
            addView(row);
            rows.put(id, row);
            labels.put(k1, l1v);
            labels.put(k2, l2v);
            values.put(k1, v1v);
            values.put(k2, v2v);
        }
        labels.get(k1).setText(l1);
        labels.get(k2).setText(l2);
        values.get(k1).setText(v1);
        values.get(k1).setTextColor(c1);
        values.get(k2).setText(v2);
        values.get(k2).setTextColor(c2);
    }

    void setVisible(String key, boolean visible) {
        View v = rows.get(key);
        if (v != null) {
            v.setVisibility(visible ? VISIBLE : GONE);
        }
    }

    /** Re-colours an existing value without rebuilding its row (used for stale data). */
    void setValueColor(String key, int color) {
        TextView tv = values.get(key);
        if (tv != null) {
            tv.setTextColor(color);
        }
    }

    void remove(String key) {
        View v = rows.remove(key);
        if (v != null) {
            removeView(v);
        }
        labels.remove(key);
        values.remove(key);
    }

    /** Removes every row (used when a page switches to a different data shape). */
    void reset() {
        removeAllViews();
        labels.clear();
        values.clear();
        rows.clear();
    }

    int rowCount() {
        return values.size();
    }
}
