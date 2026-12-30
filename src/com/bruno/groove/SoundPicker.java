package com.bruno.groove;

import android.app.Activity;
import android.app.AlertDialog;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Buscar sons livres (CC0 / CC-BY) online: ouve a prévia antes e baixa só o que vai usar.
 * Sem chave usa o Openverse (que traz o acervo do Freesound); com a chave grátis do Freesound, vai direto.
 */
final class SoundPicker {
    interface OnPick {
        void picked(MusicLibrary.Song file, Online.Sound meta);
    }

    static void show(Activity a, String title, OnPick pick) {
        Ui u = new Ui(a);
        Handler ui = new Handler(Looper.getMainLooper());
        List<Online.Sound> results = new ArrayList<>();
        MediaPlayer[] player = {null};
        String[] playing = {null};

        LinearLayout box = u.col();
        box.setPadding(u.dp(16), u.dp(6), u.dp(16), 0);
        LinearLayout top = u.row();
        EditText q = new EditText(a);
        q.setHint("Buscar (em inglês acha mais: kick, drum loop, vocal…)");
        q.setTextColor(Views.TEXT);
        q.setHintTextColor(Views.MUTED);
        q.setSingleLine(true);
        q.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        top.addView(q, new LinearLayout.LayoutParams(0, -2, 1f));
        box.addView(top);
        FlowLayout chips = new FlowLayout(a, u.dp(6));
        chips.setPadding(0, u.dp(4), 0, u.dp(4));
        box.addView(chips);
        TextView status = u.text("", 12, Views.MUTED, false);
        box.addView(status);
        ListView lv = new ListView(a);
        lv.setDivider(null);

        Runnable stop = () -> {
            if (player[0] != null) { try { player[0].release(); } catch (Exception ignored) {} }
            player[0] = null;
            playing[0] = null;
        };

        BaseAdapter[] ad = new BaseAdapter[1];
        AlertDialog[] dlg = new AlertDialog[1];
        ad[0] = new BaseAdapter() {
            @Override public int getCount() { return results.size(); }
            @Override public Object getItem(int i) { return results.get(i); }
            @Override public long getItemId(int i) { return i; }

            @Override public View getView(int i, View v, ViewGroup p) {
                Online.Sound s = results.get(i);
                LinearLayout row = u.row();
                row.setPadding(u.dp(6), u.dp(6), u.dp(4), u.dp(6));
                boolean isPlaying = s.url.equals(playing[0]);
                TextView play = u.chip(isPlaying ? "■" : "▶", x -> {
                    if (s.url.equals(playing[0])) { stop.run(); ad[0].notifyDataSetChanged(); return; }
                    stop.run();
                    MediaPlayer mp = new MediaPlayer();
                    player[0] = mp;
                    playing[0] = s.url;
                    try {
                        mp.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build());
                        mp.setDataSource(s.url);
                        mp.setOnPreparedListener(MediaPlayer::start);
                        mp.setOnCompletionListener(m -> { stop.run(); ad[0].notifyDataSetChanged(); });
                        mp.prepareAsync();
                    } catch (Exception e) {
                        stop.run();
                    }
                    ad[0].notifyDataSetChanged();
                });
                if (isPlaying) u.setChip(play, true);
                row.addView(play, new LinearLayout.LayoutParams(u.dp(46), u.dp(40)));
                LinearLayout txt = u.col();
                txt.setPadding(u.dp(10), 0, u.dp(6), 0);
                TextView t1 = u.text(s.title, 14, Views.TEXT, true);
                t1.setSingleLine(true);
                String meta = s.author + " · " + String.format(Locale.ROOT, "%.1f s", s.seconds)
                        + (s.bpm > 0 ? String.format(Locale.ROOT, " · %.0f BPM", s.bpm) : "") + " · " + s.licenseLabel();
                TextView t2 = u.text(meta, 11, "cc0".equals(s.license) ? 0xFF9AD16B : Views.MUTED, false);
                t2.setSingleLine(true);
                txt.addView(t1);
                txt.addView(t2);
                row.addView(txt, new LinearLayout.LayoutParams(0, -2, 1f));
                TextView use = u.chip("Usar", x -> {
                    stop.run();
                    status.setText("Baixando \"" + s.title + "\"…");
                    new Thread(() -> {
                        try {
                            MusicLibrary.Song f = Online.soundFile(a, s, pr -> ui.post(() -> status.setText("Baixando… " + (int) (pr * 100) + "%")));
                            ui.post(() -> { dlg[0].dismiss(); pick.picked(f, s); });
                        } catch (Exception e) {
                            ui.post(() -> status.setText("Não baixou: " + e.getMessage()));
                        }
                    }).start();
                });
                u.setChip(use, true);
                row.addView(use);
                return row;
            }
        };
        lv.setAdapter(ad[0]);
        box.addView(lv, new LinearLayout.LayoutParams(-1, (int) (a.getResources().getDisplayMetrics().heightPixels * 0.5f)));

        Runnable[] search = new Runnable[1];
        search[0] = () -> {
            String text = q.getText().toString().trim();
            if (text.isEmpty()) return;
            stop.run();
            status.setText("Buscando \"" + text + "\"…");
            new Thread(() -> {
                try {
                    List<Online.Sound> r = Online.sounds(a, text);
                    ui.post(() -> {
                        results.clear();
                        results.addAll(r);
                        ad[0].notifyDataSetChanged();
                        boolean fs = !Online.freesoundToken(a).isEmpty();
                        status.setText(r.isEmpty() ? "Nada encontrado. Tente em inglês (\"drum loop\", \"kick\")."
                                : r.size() + " sons livres · " + (fs ? "Freesound" : "Openverse (Freesound e outros)") + " · ▶ ouve antes de baixar");
                    });
                } catch (Exception e) {
                    ui.post(() -> status.setText("Busca falhou: " + e.getMessage()));
                }
            }).start();
        };
        for (String[] c : Online.SOUND_CHIPS) {
            TextView t = u.chip(c[0], v -> { q.setText(c[1]); search[0].run(); });
            t.setTextSize(12);
            chips.addView(t);
        }
        TextView key = u.chip(Online.freesoundToken(a).isEmpty() ? "Chave do Freesound (opcional)…" : "Freesound conectado ✓", v -> tokenDialog(a));
        key.setTextSize(12);
        chips.addView(key);
        q.setOnEditorActionListener((v, id, ev) -> {
            if (id == EditorInfo.IME_ACTION_SEARCH || (ev != null && ev.getKeyCode() == KeyEvent.KEYCODE_ENTER)) { search[0].run(); return true; }
            return false;
        });
        status.setText("Escolha um atalho ou busque. Só sons livres (CC0 e CC-BY).");

        dlg[0] = new AlertDialog.Builder(a).setTitle(title).setView(box).setNegativeButton("Fechar", null).create();
        dlg[0].setOnDismissListener(d -> stop.run());
        dlg[0].show();
    }

    static void tokenDialog(Activity a) {
        Ui u = new Ui(a);
        LinearLayout box = u.col();
        box.setPadding(u.dp(20), u.dp(8), u.dp(20), 0);
        TextView how = u.text("Sem chave a busca usa o Openverse (até 200 buscas por dia). Com a chave grátis do Freesound "
                + "não tem esse limite e vem o BPM dos loops.\n\n1) Crie uma conta em freesound.org\n2) Abra freesound.org/apiv2/apply e "
                + "crie uma credencial\n3) Cole aqui a \"Client secret/Api key\"", 13, Views.TEXT, false);
        box.addView(how);
        EditText e = new EditText(a);
        e.setSingleLine(true);
        e.setTextColor(Views.TEXT);
        e.setText(Online.freesoundToken(a));
        box.addView(e);
        new AlertDialog.Builder(a).setTitle("Chave do Freesound").setView(box)
                .setPositiveButton("Salvar", (d, w) -> a.getSharedPreferences("groove", Activity.MODE_PRIVATE).edit()
                        .putString("freesoundToken", e.getText().toString().trim()).apply())
                .setNegativeButton("Cancelar", null).show();
    }

    private SoundPicker() {}
}
