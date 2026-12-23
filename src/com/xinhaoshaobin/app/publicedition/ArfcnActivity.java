package com.xinhaoshaobin.app.publicedition;

import android.app.Activity;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;
import java.util.Locale;

/** LTE / NR / GSM channel-number calculator with a band reference table. */
public class ArfcnActivity extends Activity {

    private String tech = "LTE";
    private EditText input;
    private KvView result;
    private ScrollView sv;
    private final TextView[] modeChips = new TextView[3];
    private static final String STATE_TECH = "arfcn_tech";
    private static final String STATE_INPUT = "arfcn_input";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.bg_app);

        LinearLayout bar = Ui.horizontal(this);
        bar.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 14), Ui.dp(this, 4));
        bar.setBackgroundResource(R.drawable.bg_header);
        bar.addView(Ui.chipGhost(this, "\u2039 \u8fd4\u56de", v -> finish()));
        TextView title = Ui.text(this, "  \u9891\u70b9\u8ba1\u7b97\u5668", 16f, getColor(R.color.text));
        title.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                android.graphics.Typeface.BOLD));
        bar.addView(title);
        root.addView(bar);

        sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(this, 12);
        box.setPadding(p, p, p, p);

        // mode selector
        LinearLayout modes = Ui.horizontal(this);
        String[] names = {"LTE", "NR", "GSM"};
        for (int i = 0; i < names.length; i++) {
            final String t = names[i];
            TextView chip = Ui.chip(this, names[i], v -> setTech(t));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) {
                lp.leftMargin = Ui.dp(this, 8);
            }
            modes.addView(chip, lp);
            modeChips[i] = chip;
        }
        box.addView(modes);

        // input card
        LinearLayout inputCard = Ui.card(this);
        TextView hint = Ui.text(this, "\u8f93\u5165\u4fe1\u9053\u53f7", 12f,
                getColor(R.color.text_dim));
        inputCard.addView(hint);
        LinearLayout row = Ui.horizontal(this);
        row.setPadding(0, Ui.dp(this, 8), 0, 0);
        input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setSingleLine(true);
        input.setImeOptions(EditorInfo.IME_ACTION_DONE);
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                query();
                return true;
            }
            return false;
        });
        input.setHint("0");
        input.setTextSize(15f);
        input.setTextColor(getColor(R.color.text));
        input.setHintTextColor(getColor(R.color.text_faint));
        input.setBackgroundResource(R.drawable.bg_input);
        int ip = Ui.dp(this, 12);
        input.setPadding(ip, Ui.dp(this, 8), ip, Ui.dp(this, 8));
        row.addView(input, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qlp.leftMargin = Ui.dp(this, 10);
        row.addView(Ui.chip(this, "\u67e5\u8be2", v -> query()), qlp);
        inputCard.addView(row);
        box.addView(inputCard);

        // result
        result = new KvView(this);
        result.header("\u67e5\u8be2\u7ed3\u679c");
        result.put("\u63d0\u793a", "\u8f93\u5165\u4fe1\u9053\u53f7\u540e\u70b9\u51fb\u67e5\u8be2",
                getColor(R.color.text_faint));
        box.addView(result);

        // band table
        LinearLayout tableCard = Ui.card(this);
        tableCard.addView(Ui.section(this, "\u9891\u6bb5\u5bf9\u7167\u8868"));
        bandBox = new LinearLayout(this);
        bandBox.setOrientation(LinearLayout.VERTICAL);
        tableCard.addView(bandBox);
        box.addView(tableCard);

        sv.addView(box);
        root.addView(sv);
        setContentView(root);

        String startTech = "LTE";
        String startInput = "";
        if (savedInstanceState != null) {
            startTech = savedInstanceState.getString(STATE_TECH, "LTE");
            startInput = savedInstanceState.getString(STATE_INPUT, "");
        }
        setTech(startTech);
        if (!startInput.isEmpty()) {
            input.setText(startInput);
            query();
        }
    }

    private LinearLayout bandBox;

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString(STATE_TECH, tech);
        state.putString(STATE_INPUT, input == null ? "" : input.getText().toString());
    }

    private void resetResult() {
        result.reset();
        result.header("\u67e5\u8be2\u7ed3\u679c");
        result.put("\u63d0\u793a", "\u8f93\u5165\u4fe1\u9053\u53f7\u540e\u70b9\u51fb\u67e5\u8be2",
                getColor(R.color.text_faint));
    }

    private void setTech(String t) {
        tech = t;
        for (int i = 0; i < modeChips.length; i++) {
            boolean on = modeChips[i].getText().toString().equals(t);
            modeChips[i].setAlpha(on ? 1f : 0.45f);
            modeChips[i].setTextColor(getColor(on ? R.color.accent : R.color.text_dim));
            modeChips[i].setSelected(on);
        }
        input.setHint("NR".equals(t) ? "NR-ARFCN" : ("GSM".equals(t) ? "ARFCN" : "EARFCN"));
        // Switching the radio technology must not leave the previous technology's
        // result on screen as if it belonged to the newly selected one.
        resetResult();
        renderBandTable();
    }

    private void renderBandTable() {
        bandBox.removeAllViews();
        List<String[]> rows = Arfcn.bandTable(tech);
        for (String[] r : rows) {
            LinearLayout line = Ui.horizontal(this);
            TextView name = Ui.text(this, r[0], 11.5f, getColor(R.color.text));
            name.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                    android.graphics.Typeface.NORMAL));
            line.addView(name, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 0.28f));
            TextView freq = Ui.text(this, r[1], 11f, getColor(R.color.text_dim));
            line.addView(freq, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 0.42f));
            TextView ch = Ui.text(this, r[2], 11f, getColor(R.color.text_faint));
            ch.setGravity(Gravity.END);
            line.addView(ch, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 0.30f));
            line.setPadding(0, Ui.dp(this, 3), 0, Ui.dp(this, 3));
            line.setFocusable(true);
            line.setContentDescription(r[0] + " " + r[1] + " \u4fe1\u9053 " + r[2]
                    + "\uff0c\u70b9\u51fb\u67e5\u8be2");
            line.setOnClickListener(v -> {
                String[] parts = r[2].split(" - ");
                input.setText(parts[0].trim());
                query();
            });
            bandBox.addView(line);
        }
    }

    private void query() {
        String raw = input.getText().toString().trim();
        if (raw.length() == 0) {
            Toast.makeText(this, "\u8bf7\u8f93\u5165\u4fe1\u9053\u53f7", Toast.LENGTH_SHORT).show();
            return;
        }
        int n;
        try {
            n = Integer.parseInt(raw);
        } catch (Exception e) {
            Toast.makeText(this, "\u65e0\u6548\u7684\u6570\u5b57", Toast.LENGTH_SHORT).show();
            return;
        }
        hideKeyboard();
        sv.post(() -> sv.smoothScrollTo(0, result.getTop()));
        result.reset();
        result.header("\u67e5\u8be2\u7ed3\u679c");
        if ("LTE".equals(tech)) {
            Arfcn.Info i = Arfcn.lte(n);
            if (!i.ok) {
                result.put("\u7ed3\u679c", "EARFCN " + n + " \u65e0\u5339\u914d\u9891\u6bb5"
                                + "\uff08\u53ef\u80fd\u672a\u6536\u5f55\uff09",
                        getColor(R.color.bad));
                return;
            }
            result.put("\u5236\u5f0f", "LTE");
            result.put("\u9891\u6bb5", i.band);
            result.put("\u4e0b\u884c\u9891\u7387", String.format(Locale.US, "%.1f MHz", i.dl));
            if (i.uplinkKnown && Double.isFinite(i.ul)) {
                result.put("\u4e0a\u884c\u9891\u7387", String.format(Locale.US, "%.1f MHz", i.ul));
            } else {
                result.put("\u4e0a\u884c\u9891\u7387", "\u65e0\u914d\u5bf9\u4e0a\u884c"
                                + "\uff08\u8865\u5145\u4e0b\u884c\uff09", getColor(R.color.warn));
            }
            result.put("\u53cc\u5de5\u95f4\u9694",
                    i.tdd || !i.uplinkKnown || !Double.isFinite(i.spacing) ? "\u2014"
                            : String.format(Locale.US, "%.0f MHz", i.spacing));
            result.put("\u53cc\u5de5\u65b9\u5f0f", i.tdd ? "TDD" : "FDD");
            result.put("\u4fe1\u9053\u8303\u56f4", i.channelRange);
        } else if ("NR".equals(tech)) {
            if (n < 0 || n > Arfcn.NR_ARFCN_MAX) {
                result.put("\u7ed3\u679c", "NR-ARFCN \u8d85\u51fa\u8303\u56f4 0 .. "
                        + Arfcn.NR_ARFCN_MAX, getColor(R.color.bad));
                return;
            }
            Arfcn.Info i = Arfcn.nr(n);
            double f = i.dl;
            result.put("\u5236\u5f0f", "NR");
            if (i.ok) {
                result.put("\u9891\u6bb5", i.band);
            } else {
                result.put("\u9891\u6bb5", "\u65e0\u5bf9\u5e94\u6bb5\uff08\u4ec5\u9891\u7387\uff09",
                        getColor(R.color.warn));
            }
            result.put("\u9891\u7387", String.format(Locale.US, "%.3f MHz", f));
            if (i.ok) {
                if (i.uplinkKnown && Double.isFinite(i.ul)) {
                    result.put("\u4e0a\u884c\u9891\u7387", String.format(Locale.US,
                            "%.3f MHz", i.ul));
                } else {
                    result.put("\u4e0a\u884c\u9891\u7387", "\u65e0\u6cd5\u552f\u4e00\u786e\u5b9a"
                            + "\uff08\u65e0\u914d\u5bf9\u4e0a\u884c\u6216\u91cd\u53e0\u9891\u6bb5\uff09",
                            getColor(R.color.warn));
                }
                if (i.duplexKnown) {
                    result.put("\u53cc\u5de5\u65b9\u5f0f", i.tdd ? "TDD" : "FDD");
                } else {
                    result.put("\u53cc\u5de5\u65b9\u5f0f", "\u65e0\u6cd5\u552f\u4e00\u786e\u5b9a"
                            + "\uff08\u91cd\u53e0\u9891\u6bb5\uff09", getColor(R.color.warn));
                }
                result.put("\u6bb5\u5185\u8303\u56f4", i.channelRange);
            }
            result.put("\u53cd\u7b97 NR-ARFCN", String.valueOf(Arfcn.nrArfcn(f)));
        } else {
            List<Arfcn.Info> list = Arfcn.gsm(n);
            if (list.isEmpty()) {
                result.put("\u7ed3\u679c", "ARFCN " + n + " \u65e0\u5bf9\u5e94\u9891\u6bb5",
                        getColor(R.color.bad));
                return;
            }
            // A channel band may overlap (GSM 512-810 belongs to both DCS1800 and
            // PCS1900).  Every candidate needs its own row keys or the last one
            // silently overwrites the earlier one in KvView.
            for (int gi = 0; gi < list.size(); gi++) {
                Arfcn.Info i = list.get(gi);
                String prefix = list.size() > 1 ? ("\u5019\u9009" + (gi + 1) + " / "
                        + list.size() + " \u00b7 ") : "";
                String k = "g" + gi + "_";
                result.put(k + "band", prefix + "\u9891\u6bb5", i.band,
                        getColor(gi == 0 ? R.color.text : R.color.accent));
                result.put(k + "dl", "\u4e0b\u884c\u9891\u7387",
                        String.format(Locale.US, "%.1f MHz", i.dl));
                result.put(k + "ul", "\u4e0a\u884c\u9891\u7387",
                        String.format(Locale.US, "%.1f MHz", i.ul));
                result.put(k + "sp", "\u53cc\u5de5\u95f4\u9694",
                        String.format(Locale.US, "%.0f MHz", i.spacing));
                result.put(k + "ch", "\u4fe1\u9053\u8303\u56f4", i.channelRange);
            }
        }
    }

    private void hideKeyboard() {
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null && input != null) {
                imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
            }
        } catch (Exception ignored) {
        }
    }
}
