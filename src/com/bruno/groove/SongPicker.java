package com.bruno.groove;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Escolher uma música do celular (busca por título/artista, sem acento). */
final class SongPicker {
    interface OnPick {
        void picked(MusicLibrary.Song s);
    }

    static String fold(String s) {
        if (s == null) return "";
        return Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT);
    }

    static void show(Activity a, String title, OnPick pick) {
        Ui u = new Ui(a);
        List<MusicLibrary.Song> all = MusicLibrary.all(a, false);
        List<MusicLibrary.Song> shown = new ArrayList<>(all);
        LinearLayout box = u.col();
        box.setPadding(u.dp(16), u.dp(8), u.dp(16), 0);
        EditText q = new EditText(a);
        q.setHint("Buscar música ou artista");
        q.setTextColor(Views.TEXT);
        q.setHintTextColor(Views.MUTED);
        q.setSingleLine(true);
        box.addView(q);
        ListView lv = new ListView(a);
        lv.setDivider(null);
        AlertDialog[] dlg = new AlertDialog[1];
        BaseAdapter ad = new BaseAdapter() {
            @Override public int getCount() { return shown.size(); }
            @Override public Object getItem(int i) { return shown.get(i); }
            @Override public long getItemId(int i) { return shown.get(i).id; }

            @Override public View getView(int i, View v, ViewGroup parent) {
                LinearLayout row = v instanceof LinearLayout ? (LinearLayout) v : null;
                if (row == null) {
                    row = u.col();
                    row.setPadding(u.dp(6), u.dp(9), u.dp(6), u.dp(9));
                    TextView t1 = u.text("", 15, Views.TEXT, true);
                    t1.setSingleLine(true);
                    TextView t2 = u.text("", 12, Views.MUTED, false);
                    t2.setSingleLine(true);
                    row.addView(t1);
                    row.addView(t2);
                }
                MusicLibrary.Song s = shown.get(i);
                TrackStore.Info inf = TrackStore.get(a, s.key());
                ((TextView) row.getChildAt(0)).setText(s.title);
                String meta = (s.artist == null || "<unknown>".equals(s.artist) ? "" : s.artist + " · ") + MusicLibrary.time(s.durationMs);
                if (inf != null && inf.bpm > 0) meta += String.format(Locale.ROOT, " · %.0f BPM", inf.bpm);
                if (inf != null && inf.musicalKey >= 0) meta += " · " + inf.camelot();
                if (inf != null && inf.stems) meta += " · stems";
                ((TextView) row.getChildAt(1)).setText(meta);
                return row;
            }
        };
        lv.setAdapter(ad);
        lv.setOnItemClickListener((p, v, i, id) -> {
            dlg[0].dismiss();
            pick.picked(shown.get(i));
        });
        box.addView(lv, new LinearLayout.LayoutParams(-1, (int) (a.getResources().getDisplayMetrics().heightPixels * 0.55f)));
        q.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a1, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a1, int b, int c) {}
            @Override public void afterTextChanged(Editable e) {
                String f = fold(e.toString().trim());
                shown.clear();
                for (MusicLibrary.Song s : all)
                    if (f.isEmpty() || fold(s.title).contains(f) || fold(s.artist).contains(f)) shown.add(s);
                ad.notifyDataSetChanged();
            }
        });
        if (all.isEmpty()) {
            TextView none = u.text("Nenhuma música encontrada no celular.", 14, Views.MUTED, false);
            none.setPadding(u.dp(6), u.dp(12), 0, u.dp(12));
            box.addView(none, 1);
        }
        dlg[0] = new AlertDialog.Builder(a).setTitle(title).setView(box).setNegativeButton("Fechar", null).create();
        dlg[0].show();
    }

    private SongPicker() {}
}
