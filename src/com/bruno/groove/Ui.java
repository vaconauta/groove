package com.bruno.groove;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

/** Peças de interface com a cara do Groove (paleta em Views). */
final class Ui {
    final Context c;

    Ui(Context c) {
        this.c = c;
    }

    int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics()));
    }

    GradientDrawable round(int color, float r) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(r));
        return g;
    }

    TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        return t;
    }

    TextView label(String s) {
        TextView t = text(s.toUpperCase(), 11, Views.MUTED, true);
        t.setLetterSpacing(0.12f);
        return t;
    }

    TextView chip(String s, View.OnClickListener l) {
        TextView t = text(s, 14, Views.TEXT, true);
        t.setSingleLine(true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(14), dp(8), dp(14), dp(8));
        t.setBackground(round(Views.CARD2, 40));
        t.setOnClickListener(l);
        return t;
    }

    void setChip(TextView t, boolean on) {
        t.setBackground(round(on ? Views.ACCENT : Views.CARD2, 40));
        t.setTextColor(on ? Views.ON_ACCENT : Views.TEXT);
    }

    LinearLayout row() {
        LinearLayout l = new LinearLayout(c);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    LinearLayout col() {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    LinearLayout.LayoutParams gap(int rightDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.rightMargin = dp(rightDp);
        return lp;
    }

    HorizontalScrollView hscroll(View child) {
        HorizontalScrollView h = new HorizontalScrollView(c);
        h.setHorizontalScrollBarEnabled(false);
        h.addView(child);
        return h;
    }

    SeekBar seek(int max, int value, OnSeek l) {
        SeekBar s = new SeekBar(c);
        s.setMax(max);
        s.setProgress(value);
        s.setProgressTintList(ColorStateList.valueOf(Views.ACCENT));
        s.setThumbTintList(ColorStateList.valueOf(Views.ACCENT));
        s.setProgressBackgroundTintList(ColorStateList.valueOf(Views.LINE));
        s.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int v, boolean user) { if (user) l.changed(v); }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) { l.done(sb.getProgress()); }
        });
        return s;
    }

    interface OnSeek {
        void changed(int v);
        default void done(int v) {}
    }

    interface OnText {
        void ok(String s);
    }

    void askText(Activity a, String title, String value, boolean number, OnText ok) {
        EditText e = new EditText(a);
        e.setText(value);
        e.setSelectAllOnFocus(true);
        e.setTextColor(Views.TEXT);
        if (number) e.setInputType(InputType.TYPE_CLASS_NUMBER);
        LinearLayout box = col();
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(e);
        AlertDialog d = new AlertDialog.Builder(a)
                .setTitle(title)
                .setView(box)
                .setPositiveButton("OK", (di, w) -> ok.ok(e.getText().toString().trim()))
                .setNegativeButton("Cancelar", null)
                .create();
        d.show();
        e.requestFocus();
    }

    interface OnPick {
        void picked(int bank, int program);
    }

    /** Escolha de instrumento por família (+ kits de bateria). */
    void pickInstrument(Activity a, boolean drumsFirst, OnPick pick) {
        ScrollView sv = new ScrollView(a);
        LinearLayout list = col();
        list.setPadding(dp(20), dp(6), dp(20), dp(16));
        sv.addView(list);
        AlertDialog[] dlg = new AlertDialog[1];

        Runnable kits = () -> {
            list.addView(section("Baterias"));
            FlowLayout f = new FlowLayout(a, dp(8));
            for (Instruments.Item it : Instruments.KITS) {
                if (Native.findPreset(128, it.program) < 0) continue;
                f.addView(chip(it.name, v -> { dlg[0].dismiss(); pick.picked(128, it.program); }));
            }
            list.addView(f);
        };
        if (drumsFirst) kits.run();
        for (Instruments.Family fam : Instruments.ALL) {
            FlowLayout f = new FlowLayout(a, dp(8));
            for (Instruments.Item it : fam.items) {
                if (Native.findPreset(0, it.program) < 0) continue;
                f.addView(chip(it.name, v -> { dlg[0].dismiss(); pick.picked(0, it.program); }));
            }
            if (f.getChildCount() == 0) continue;
            list.addView(section(fam.name));
            list.addView(f);
        }
        if (!drumsFirst) kits.run();
        dlg[0] = new AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_NoActionBar)
                .setView(sv).create();
        dlg[0].show();
        if (dlg[0].getWindow() != null) {
            dlg[0].getWindow().setBackgroundDrawable(round(Views.CARD, 18));
            dlg[0].getWindow().setLayout((int) (c.getResources().getDisplayMetrics().widthPixels * 0.86f), -2);
        }
    }

    TextView section(String s) {
        TextView t = label(s);
        t.setPadding(0, dp(14), 0, dp(8));
        return t;
    }
}
