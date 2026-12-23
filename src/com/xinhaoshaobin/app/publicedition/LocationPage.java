package com.xinhaoshaobin.app.publicedition;

import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Locale;

/** Location + GNSS page. */
final class LocationPage implements Geo.Listener {

    private final Context ctx;
    private final ScrollView root;
    private final KvView kv;
    private final KvView kvSat;
    private final TextView notice;

    LocationPage(Context c) {
        this.ctx = c;
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(c, 10);
        box.setPadding(p, p, p, Ui.dp(c, 4));

        notice = Ui.text(c, "", 11.5f, c.getColor(R.color.text_faint));
        notice.setPadding(Ui.dp(c, 4), 0, Ui.dp(c, 4), Ui.dp(c, 6));
        box.addView(notice);

        kv = new KvView(c);
        kv.header("\u4f4d\u7f6e");
        kv.put("\u7eac\u5ea6", "\u2014");
        kv.put("\u7ecf\u5ea6", "\u2014");
        kv.put("\u6d77\u62d4", "\u2014");
        kv.put("\u901f\u5ea6", "\u2014");
        kv.put("\u65b9\u4f4d\u89d2", "\u2014");
        kv.put("\u7cbe\u5ea6", "\u2014");
        kv.put("\u5b9a\u4f4d\u6765\u6e90", "\u2014");
        box.addView(kv);

        kvSat = new KvView(c);
        kvSat.header("\u536b\u661f");
        kvSat.put("\u53ef\u89c1/\u4f7f\u7528", "\u2014");
        kvSat.put("\u6700\u4f73\u4fe1\u566a\u6bd4", "\u2014");
        box.addView(kvSat);

        LinearLayout tip = Ui.card(c);
        TextView t = Ui.text(c, "\u63d0\u793a\uff1a\u5c0f\u533a\u4fe1\u606f\u4e0e WiFi \u626b\u63cf\u5728 Android 8+ \u4e0a\u9700\u8981\u5f00\u542f\u5b9a\u4f4d\u4e14\u5f00 GPS\u3002",
                11.5f, c.getColor(R.color.text_dim));
        tip.addView(t);
        box.addView(tip);

        root = new ScrollView(c);
        root.setFillViewport(true);
        root.addView(box);
    }

    View view() {
        return root;
    }

    void refresh(Geo g) {
        if (g == null) {
            return;
        }
        boolean enabled = Geo.providerEnabled(ctx);
        notice.setVisibility(enabled && g.hasFix() ? View.GONE : View.VISIBLE);
        notice.setText(!enabled ? "\u2014 \u5b9a\u4f4d\u672a\u5f00\u542f \u2014" : "\u2014 \u7b49\u5f85\u5b9a\u4f4d\u7ed3\u679c \u2014");

        kv.put("\u7eac\u5ea6", g.lat());
        kv.put("\u7ecf\u5ea6", g.lon());
        kv.put("\u6d77\u62d4", g.alt());
        kv.put("\u901f\u5ea6", g.speed());
        kv.put("\u65b9\u4f4d\u89d2", g.bearing());
        kv.put("\u7cbe\u5ea6", g.accuracy());
        kv.put("\u5b9a\u4f4d\u6765\u6e90", Ui.nz(g.provider));
        kvSat.put("\u53ef\u89c1/\u4f7f\u7528", g.satsVisible + " / " + g.satsUsed,
                ctx.getColor(R.color.text));
        kvSat.put("\u6700\u4f73\u4fe1\u566a\u6bd4", g.bestCn0 <= 0 ? "\u2014"
                : String.format(Locale.US, "%.1f dB-Hz", g.bestCn0),
                ctx.getColor(R.color.text));
    }

    @Override
    public void onGeoChanged(Geo geo) {
        refresh(geo);
    }
}