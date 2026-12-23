package com.xinhaoshaobin.app.publicedition;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.Button;
import android.widget.TextView;

/** Small view-factory helpers so the UI can be built without dozens of layout files. */
final class Ui {

    /** Sentinel telling KvView.put() to use its default text colour. */
    static final int DEF = 0x7FFFFFFF;

    private Ui() {
    }

    static int dp(Context c, float v) {
        return (int) (v * c.getResources().getDisplayMetrics().density + 0.5f);
    }

    static int color(Context c, int res) {
        return c.getColor(res);
    }

    static TextView text(Context c, CharSequence s, float sp, int color) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        return t;
    }

    /** Section title inside a card. */
    static TextView section(Context c, CharSequence s) {
        TextView t = text(c, s, 10.5f, color(c, R.color.accent));
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        t.setLetterSpacing(0.08f);
        t.setText("\u25AE " + s);
        t.setPadding(0, dp(c, 7), 0, dp(c, 1));
        return t;
    }

    /** Rounded panel. */
    static LinearLayout card(Context c) {
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundResource(R.drawable.bg_card);
        int p = dp(c, 10);
        box.setPadding(p, dp(c, 2), p, dp(c, 6));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(c, 6);
        box.setLayoutParams(lp);
        return box;
    }

    static LinearLayout horizontal(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    static Drawable divider(Context c) {
        ColorDrawable d = new ColorDrawable(c.getColor(R.color.divider));
        d.setBounds(0, 0, 1, Math.max(1, dp(c, 1)));
        return d;
    }

    /** A clickable pill button. */
    static TextView chip(Context c, CharSequence label, View.OnClickListener l) {
        TextView t = text(c, label, 12f, color(c, R.color.accent));
        t.setBackgroundResource(R.drawable.bg_chip);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setLetterSpacing(0.02f);
        int px = dp(c, 9);
        t.setPadding(px, dp(c, 6), px, dp(c, 6));
        t.setGravity(Gravity.CENTER);
        t.setOnClickListener(l);
        t.setClickable(true);
        accessibleButton(t, c);
        return t;
    }

    /** Secondary (outline) pill. */
    static TextView chipGhost(Context c, CharSequence label, View.OnClickListener l) {
        TextView t = text(c, label, 11.5f, color(c, R.color.text));
        t.setBackgroundResource(R.drawable.bg_chip_ghost);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setLetterSpacing(0.02f);
        int px = dp(c, 9);
        t.setPadding(px, dp(c, 6), px, dp(c, 6));
        t.setGravity(Gravity.CENTER);
        t.setOnClickListener(l);
        t.setClickable(true);
        accessibleButton(t, c);
        return t;
    }

    static void accessibleButton(TextView t, Context c) {
        t.setMinHeight(dp(c, 48));
        t.setFocusable(true);
        t.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host,
                    android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(Button.class.getName());
            }
        });
    }

    /** Value colour by RSRP style thresholds (dBm). */
    static int dbmColor(Context c, float dbm) {
        if (dbm > 0) {
            return color(c, R.color.text_faint);
        }
        if (dbm >= -85) {
            return color(c, R.color.good);
        }
        if (dbm >= -95) {
            return color(c, R.color.fair);
        }
        if (dbm >= -105) {
            return color(c, R.color.warn);
        }
        return color(c, R.color.bad);
    }

    static String nz(String s) {
        return s == null || s.length() == 0 ? "\u2014" : s;
    }
}
