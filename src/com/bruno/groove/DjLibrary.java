package com.bruno.groove;

import android.app.AlertDialog;
import android.graphics.Color;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Biblioteca do DJ: busca, compatíveis (tom + BPM), histórico, playlists e análise em lote. */
final class DjLibrary {
    private static final int ALL = 0, MATCH_A = 1, MATCH_B = 2, HISTORY = 3, PLAYLISTS = 4, ONLINE = 5;

    private final DjActivity a;
    private int tab, forDeck = -1;
    private String query = "", playlist;
    private final List<MusicLibrary.Song> shown = new ArrayList<>();
    private final List<Online.Track> online = new ArrayList<>();
    private String genre, onlineFor = "\u0000";
    private int onlineReq;
    private BaseAdapter adapter;
    private TextView[] tabs;
    private TextView status;
    private LinearLayout plRow;
    private static volatile boolean analyzing;
    private static volatile String analyzeText = "";

    DjLibrary(DjActivity a) {
        this.a = a;
    }

    void reload() {
        MusicLibrary.all(a, true);
        refreshList();
    }

    /** Cor do tom na roda de Camelot (número = matiz; A mais escuro, B mais claro). */
    static int camelotColor(TrackStore.Info i) {
        if (i == null || i.musicalKey < 0) return Views.CARD2;
        float hue = ((i.camelotNum() - 1) * 30f + 10) % 360f;
        return Color.HSVToColor(new float[]{hue, 0.55f, i.minor() ? 0.75f : 0.95f});
    }

    View build(int deck) {
        forDeck = deck;
        Ui u = a.u;
        LinearLayout col = u.col();
        col.setBackgroundColor(0xF815110E);
        col.setPadding(u.dp(12), u.dp(6), u.dp(12), u.dp(6));
        col.setClickable(true);

        LinearLayout top = u.row();
        EditText q = new EditText(a);
        q.setHint("Buscar música ou artista");
        q.setText(query);
        q.setTextColor(Views.TEXT);
        q.setHintTextColor(Views.MUTED);
        q.setSingleLine(true);
        q.setTextSize(15);
        q.setBackground(u.round(Views.CARD2, 12));
        q.setPadding(u.dp(12), u.dp(6), u.dp(12), u.dp(6));
        q.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int x, int y, int z) {}
            @Override public void onTextChanged(CharSequence s, int x, int y, int z) {}
            @Override public void afterTextChanged(Editable e) { query = e.toString().trim(); refreshList(); }
        });
        top.addView(q, new LinearLayout.LayoutParams(u.dp(220), u.dp(38)));
        LinearLayout tabRow = u.row();
        String[] names = {"Todas", "Combina com A", "Combina com B", "Histórico", "Playlists", "Online (Audius)"};
        tabs = new TextView[names.length];
        for (int i = 0; i < names.length; i++) {
            int k = i;
            tabs[i] = u.chip(names[i], v -> { tab = k; playlist = null; paint(); refreshList(); });
            tabs[i].setTextSize(12);
            LinearLayout.LayoutParams lp = u.gap(6);
            lp.leftMargin = i == 0 ? u.dp(8) : 0;
            tabRow.addView(tabs[i], lp);
        }
        tabRow.addView(u.chip("Analisar tudo", v -> analyzeAll()), u.gap(6));
        top.addView(u.hscroll(tabRow), new LinearLayout.LayoutParams(0, -2, 1f));
        TextView close = u.chip("✕", v -> a.hideOverlay());
        top.addView(close, new LinearLayout.LayoutParams(u.dp(44), u.dp(38)));
        col.addView(top);

        plRow = u.row();
        plRow.setPadding(0, u.dp(6), 0, 0);
        col.addView(u.hscroll(plRow));
        status = u.text("", 12, Views.MUTED, false);
        status.setPadding(u.dp(4), u.dp(4), 0, u.dp(2));
        col.addView(status);

        ListView lv = new ListView(a);
        lv.setDivider(null);
        adapter = new BaseAdapter() {
            @Override public int getCount() { return tab == ONLINE ? online.size() : shown.size(); }
            @Override public Object getItem(int i) { return tab == ONLINE ? online.get(i) : shown.get(i); }
            @Override public long getItemId(int i) { return i; }
            @Override public View getView(int i, View v, ViewGroup p) { return tab == ONLINE ? onlineRow(i) : row(i, v); }
        };
        lv.setAdapter(adapter);
        col.addView(lv, new LinearLayout.LayoutParams(-1, 0, 1f));
        if (forDeck >= 0 && a.decks[1 - forDeck].loaded()) tab = forDeck == 0 ? MATCH_B : MATCH_A; // sugere o que combina
        paint();
        refreshList();
        if (!MusicLibrary.hasPermission(a)) {
            status.setText("O Groove precisa de permissão para ler suas músicas.");
            MusicLibrary.requestPermission(a);
        }
        return col;
    }

    private void paint() {
        for (int i = 0; i < tabs.length; i++) a.u.setChip(tabs[i], i == tab);
        plRow.removeAllViews();
        plRow.setVisibility(tab == PLAYLISTS || tab == ONLINE ? View.VISIBLE : View.GONE);
        if (tab == ONLINE) {
            TextView hot = a.u.chip("Em alta", v -> { genre = null; onlineFor = "\u0000"; paint(); refreshList(); });
            hot.setTextSize(12);
            a.u.setChip(hot, genre == null);
            plRow.addView(hot, a.u.gap(6));
            for (String g : Online.AUDIUS_GENRES) {
                TextView c = a.u.chip(g, v -> { genre = g; onlineFor = "\u0000"; paint(); refreshList(); });
                c.setTextSize(12);
                a.u.setChip(c, g.equals(genre));
                plRow.addView(c, a.u.gap(6));
            }
        }
        if (tab == PLAYLISTS) {
            for (String name : playlists().keySetList()) {
                TextView c = a.u.chip(name, v -> { playlist = name; paint(); refreshList(); });
                c.setTextSize(12);
                a.u.setChip(c, name.equals(playlist));
                c.setOnLongClickListener(v -> { deletePlaylist(name); return true; });
                plRow.addView(c, a.u.gap(6));
            }
            TextView add = a.u.chip("+ Nova playlist", v -> a.u.askText(a, "Nome da playlist", "", false, s -> {
                if (s.isEmpty()) return;
                Playlists p = playlists();
                p.put(s, new ArrayList<>());
                p.save();
                playlist = s;
                paint();
                refreshList();
            }));
            add.setTextSize(12);
            plRow.addView(add);
        }
    }

    void refreshList() {
        if (adapter == null) return;
        if (tab == ONLINE) { refreshOnline(); return; }
        List<MusicLibrary.Song> all = MusicLibrary.all(a, false);
        shown.clear();
        String f = SongPicker.fold(query);
        TrackStore.Info ref = null;
        if (tab == MATCH_A || tab == MATCH_B) {
            int idx = tab == MATCH_A ? 0 : 1;
            TrackStore.Info raw = a.decks[idx].info;
            if (raw != null) {
                // compara com o que está SOANDO: tom com key shift e BPM efetivo
                ref = new TrackStore.Info();
                ref.bpm = a.decks[idx].effBpm > 0 ? (float) a.decks[idx].effBpm : raw.bpm;
                int ks = Math.round(a.prefs.getFloat("keyshift" + idx, 0));
                ref.musicalKey = raw.musicalKey < 0 ? raw.musicalKey : Harmony.shiftKey(raw.musicalKey, ks);
            }
        }
        if (tab == PLAYLISTS) {
            if (playlist != null) {
                List<String> keys = playlists().get(playlist);
                for (String k : keys) for (MusicLibrary.Song s : all) if (s.key().equals(k)) { shown.add(s); break; }
            }
        } else {
            for (MusicLibrary.Song s : all) {
                if (!f.isEmpty() && !SongPicker.fold(s.title).contains(f) && !SongPicker.fold(s.artist).contains(f)) continue;
                TrackStore.Info inf = TrackStore.get(a, s.key());
                if (tab == MATCH_A || tab == MATCH_B) {
                    if (ref == null || inf == null || !inf.compatible(ref) || !bpmClose(inf.bpm, ref.bpm)) continue;
                }
                if (tab == HISTORY && (inf == null || inf.lastPlayed == 0)) continue;
                shown.add(s);
            }
            if (tab == HISTORY) Collections.sort(shown, (x, y) -> Long.compare(info(y).lastPlayed, info(x).lastPlayed));
        }
        String msg;
        if (analyzing) msg = analyzeText;
        else if ((tab == MATCH_A || tab == MATCH_B) && ref == null) msg = "Carregue uma música no deck " + (tab == MATCH_A ? "A" : "B") + " para ver o que combina.";
        else if ((tab == MATCH_A || tab == MATCH_B)) msg = "Tom compatível na roda de Camelot e BPM a até 6% (" + shown.size() + "). Analise a biblioteca para achar mais.";
        else if (tab == PLAYLISTS && playlist == null) msg = "Escolha ou crie uma playlist · segure uma música para adicionar.";
        else msg = shown.size() + (shown.size() == 1 ? " música" : " músicas") + (forDeck >= 0 ? " · toque para carregar no deck " + (forDeck == 0 ? "A" : "B") : " · use A / B para carregar");
        if (StemService.runningKey != null) msg += "  ·  " + StemService.stage;
        status.setText(msg);
        adapter.notifyDataSetChanged();
    }

    // ───────────────────────── Audius ─────────────────────────

    private void refreshOnline() {
        String key = query + "|" + genre;
        if (key.equals(onlineFor)) { adapter.notifyDataSetChanged(); return; }
        onlineFor = key;
        int req = ++onlineReq;
        String q = query, g = genre;
        status.setText(q.isEmpty() ? "Buscando o que está em alta" + (g == null ? "" : " em " + g) + "…" : "Buscando \"" + q + "\" no Audius…");
        // espera a digitação parar antes de buscar
        a.ui.postDelayed(() -> {
            if (req != onlineReq) return;
            new Thread(() -> {
                try {
                    List<Online.Track> r = Online.audius(q, q.isEmpty() ? g : null);
                    a.ui.post(() -> {
                        if (req != onlineReq) return;
                        online.clear();
                        online.addAll(r);
                        status.setText(r.size() + " faixas do Audius (artistas independentes, grátis) · A / B baixa e carrega");
                        adapter.notifyDataSetChanged();
                    });
                } catch (Exception e) {
                    a.ui.post(() -> { if (req == onlineReq) { status.setText("Audius: " + e.getMessage()); onlineFor = "\u0000"; } });
                }
            }).start();
        }, q.isEmpty() ? 0 : 600);
    }

    private View onlineRow(int i) {
        Ui u = a.u;
        Online.Track t = online.get(i);
        LinearLayout row = u.row();
        row.setPadding(u.dp(8), u.dp(5), u.dp(6), u.dp(5));
        row.setBackground(u.round(i % 2 == 0 ? Views.CARD : 0xFF1C1612, 10));
        LinearLayout txt = u.col();
        TextView tt = u.text(t.title, 14, Views.TEXT, true);
        tt.setSingleLine(true);
        TextView ar = u.text(t.artist + (t.genre.isEmpty() ? "" : " · " + t.genre), 11, Views.MUTED, false);
        ar.setSingleLine(true);
        txt.addView(tt);
        txt.addView(ar);
        row.addView(txt, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView bpm = u.text(t.bpm > 0 ? String.format(Locale.ROOT, "%.1f", t.bpm) : "—", 13, Views.TEXT, true);
        bpm.setGravity(Gravity.END);
        row.addView(bpm, new LinearLayout.LayoutParams(u.dp(52), -2));
        TrackStore.Info k = new TrackStore.Info();
        k.musicalKey = t.musicalKey;
        TextView key = u.text(t.musicalKey >= 0 ? k.camelot() : "—", 12, Views.ON_ACCENT, true);
        key.setGravity(Gravity.CENTER);
        key.setBackground(u.round(camelotColor(t.musicalKey >= 0 ? k : null), 8));
        LinearLayout.LayoutParams klp = new LinearLayout.LayoutParams(u.dp(40), u.dp(24));
        klp.leftMargin = u.dp(8);
        row.addView(key, klp);
        TextView dur = u.text(MusicLibrary.time(t.seconds * 1000L), 12, Views.MUTED, false);
        dur.setGravity(Gravity.END);
        row.addView(dur, new LinearLayout.LayoutParams(u.dp(48), -2));
        for (int d = 0; d < 2; d++) {
            int dd = d;
            TextView b = u.chip(d == 0 ? "A" : "B", x -> loadOnline(dd, t));
            b.setTextSize(13);
            b.setBackground(u.round(d == 0 ? Views.ACCENT : 0xFF6FC2A4, 10));
            b.setTextColor(Views.ON_ACCENT);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(u.dp(44), u.dp(34));
            lp.leftMargin = u.dp(8);
            row.addView(b, lp);
        }
        row.setOnClickListener(x -> { if (forDeck >= 0) loadOnline(forDeck, t); });
        LinearLayout wrap = u.col();
        wrap.setPadding(0, u.dp(2), 0, u.dp(2));
        wrap.addView(row);
        return wrap;
    }

    /** Baixa a faixa para o cache (só o app usa) e carrega no deck como qualquer música. */
    private void loadOnline(int d, Online.Track t) {
        a.hideOverlay();
        a.dui[d].title.setText(t.title);
        a.dui[d].meta.setText("baixando…");
        new Thread(() -> {
            try {
                MusicLibrary.Song s = Online.audiusSong(a, t, p -> a.ui.post(() -> a.dui[d].meta.setText("baixando " + (int) (p * 100) + "%")));
                a.ui.post(() -> a.load(d, s));
            } catch (Exception e) {
                a.ui.post(() -> {
                    a.dui[d].meta.setText("");
                    Toast.makeText(a, "Não baixou: " + e.getMessage(), Toast.LENGTH_LONG).show();
                });
            }
        }).start();
    }

    private TrackStore.Info info(MusicLibrary.Song s) {
        TrackStore.Info i = TrackStore.get(a, s.key());
        return i != null ? i : new TrackStore.Info();
    }

    private static boolean bpmClose(float b1, float b2) {
        if (b1 <= 0 || b2 <= 0) return false;
        for (float m : new float[]{1, 2, 0.5f}) if (Math.abs(b1 * m - b2) / b2 <= 0.06f) return true;
        return false;
    }

    private View row(int i, View v) {
        Ui u = a.u;
        MusicLibrary.Song s = shown.get(i);
        LinearLayout row = u.row();
        row.setPadding(u.dp(8), u.dp(5), u.dp(6), u.dp(5));
        row.setBackground(u.round(i % 2 == 0 ? Views.CARD : 0xFF1C1612, 10));
        LinearLayout txt = u.col();
        TextView t = u.text(s.title, 14, Views.TEXT, true);
        t.setSingleLine(true);
        TextView ar = u.text(s.artist == null || "<unknown>".equals(s.artist) ? "" : s.artist, 11, Views.MUTED, false);
        ar.setSingleLine(true);
        txt.addView(t);
        txt.addView(ar);
        row.addView(txt, new LinearLayout.LayoutParams(0, -2, 1f));
        TrackStore.Info inf = TrackStore.get(a, s.key());
        if (inf != null && TrackStore.hasStems(a, s.key())) {
            TextView st = u.text("STEMS", 9, 0xFFE8D06F, true);
            st.setPadding(u.dp(6), 0, u.dp(6), 0);
            row.addView(st);
        }
        TextView bpm = u.text(inf != null && inf.bpm > 0 ? String.format(Locale.ROOT, "%.1f", inf.bpm) : "—", 13, Views.TEXT, true);
        bpm.setGravity(Gravity.END);
        row.addView(bpm, new LinearLayout.LayoutParams(u.dp(52), -2));
        TextView key = u.text(inf != null && inf.musicalKey >= 0 ? inf.camelot() : "—", 12, Views.ON_ACCENT, true);
        key.setGravity(Gravity.CENTER);
        key.setBackground(u.round(camelotColor(inf), 8));
        LinearLayout.LayoutParams klp = new LinearLayout.LayoutParams(u.dp(40), u.dp(24));
        klp.leftMargin = u.dp(8);
        row.addView(key, klp);
        TextView dur = u.text(MusicLibrary.time(s.durationMs), 12, Views.MUTED, false);
        dur.setGravity(Gravity.END);
        row.addView(dur, new LinearLayout.LayoutParams(u.dp(48), -2));
        for (int d = 0; d < 2; d++) {
            int dd = d;
            TextView b = u.chip(d == 0 ? "A" : "B", x -> { a.hideOverlay(); a.load(dd, s); });
            b.setTextSize(13);
            b.setBackground(u.round(d == 0 ? Views.ACCENT : 0xFF6FC2A4, 10));
            b.setTextColor(Views.ON_ACCENT);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(u.dp(44), u.dp(34));
            lp.leftMargin = u.dp(8);
            row.addView(b, lp);
        }
        row.setOnClickListener(x -> {
            if (forDeck >= 0) { a.hideOverlay(); a.load(forDeck, s); }
        });
        row.setOnLongClickListener(x -> { rowMenu(x, s); return true; });
        LinearLayout wrap = u.col();
        wrap.setPadding(0, u.dp(2), 0, u.dp(2));
        wrap.addView(row);
        return wrap;
    }

    private void rowMenu(View anchor, MusicLibrary.Song s) {
        PopupMenu pm = new PopupMenu(a, anchor);
        pm.getMenu().add(0, 1, 0, "Adicionar à playlist…");
        if (tab == PLAYLISTS && playlist != null) pm.getMenu().add(0, 2, 1, "Tirar desta playlist");
        if (!TrackStore.hasStems(a, s.key())) pm.getMenu().add(0, 3, 2, "Separar stems");
        pm.getMenu().add(0, 4, 3, "Reanalisar BPM e tom");
        pm.setOnMenuItemClickListener(it -> {
            switch (it.getItemId()) {
                case 1: addToPlaylist(s); break;
                case 2: {
                    Playlists p = playlists();
                    p.get(playlist).remove(s.key());
                    p.save();
                    refreshList();
                    break;
                }
                case 3: a.startStems(s); break;
                case 4: analyzeOne(s); break;
            }
            return true;
        });
        pm.show();
    }

    private void addToPlaylist(MusicLibrary.Song s) {
        Playlists p = playlists();
        List<String> names = p.keySetList();
        String[] items = new String[names.size() + 1];
        items[0] = "＋ Nova playlist…";
        for (int i = 0; i < names.size(); i++) items[i + 1] = names.get(i);
        new AlertDialog.Builder(a).setTitle("Adicionar \"" + s.title + "\" em").setItems(items, (d, w) -> {
            if (w == 0) {
                a.u.askText(a, "Nome da playlist", "", false, n -> {
                    if (n.isEmpty()) return;
                    Playlists q = playlists();
                    List<String> l = new ArrayList<>();
                    l.add(s.key());
                    q.put(n, l);
                    q.save();
                    Toast.makeText(a, "Em \"" + n + "\"", Toast.LENGTH_SHORT).show();
                });
            } else {
                List<String> l = p.get(names.get(w - 1));
                if (!l.contains(s.key())) l.add(s.key());
                p.save();
                Toast.makeText(a, "Em \"" + names.get(w - 1) + "\"", Toast.LENGTH_SHORT).show();
            }
        }).show();
    }

    private void deletePlaylist(String name) {
        new AlertDialog.Builder(a).setMessage("Apagar a playlist \"" + name + "\"? (as músicas continuam no celular)")
                .setPositiveButton("Apagar", (d, w) -> {
                    Playlists p = playlists();
                    p.remove(name);
                    p.save();
                    if (name.equals(playlist)) playlist = null;
                    paint();
                    refreshList();
                }).setNegativeButton("Cancelar", null).show();
    }

    private void analyzeOne(MusicLibrary.Song s) {
        Toast.makeText(a, "Analisando \"" + s.title + "\"…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            int h = MusicLibrary.decode(a, s.uri);
            if (h != 0) {
                TrackStore.analyze(a, s.key(), h);
                Native.release(h);
            }
            a.ui.post(this::refreshList);
        }).start();
    }

    /** Analisa (BPM, tom, onda) todas as músicas que ainda não foram, em segundo plano. */
    private void analyzeAll() {
        if (analyzing) return;
        List<MusicLibrary.Song> todo = new ArrayList<>();
        for (MusicLibrary.Song s : MusicLibrary.all(a, false)) {
            TrackStore.Info inf = TrackStore.get(a, s.key());
            if (inf == null || inf.version < TrackStore.VERSION || inf.frames == 0) todo.add(s);
        }
        if (todo.isEmpty()) { Toast.makeText(a, "Todas já estão analisadas", Toast.LENGTH_SHORT).show(); return; }
        analyzing = true;
        new Thread(() -> {
            int n = 0;
            for (MusicLibrary.Song s : todo) {
                n++;
                analyzeText = "Analisando " + n + " de " + todo.size() + ": " + s.title;
                a.ui.post(this::refreshList);
                int h = MusicLibrary.decode(a, s.uri);
                if (h == 0) continue;
                TrackStore.analyze(a, s.key(), h);
                Native.release(h);
            }
            analyzing = false;
            a.ui.post(this::refreshList);
        }, "analisar").start();
    }

    // ───────────────────────── playlists ─────────────────────────

    private Playlists playlists() {
        return new Playlists(new File(a.getFilesDir(), "playlists.json"));
    }

    /** Playlists salvas em JSON: nome → chaves das músicas (ordem preservada). */
    static final class Playlists {
        private final File f;
        private final List<String> names = new ArrayList<>();
        private final List<List<String>> lists = new ArrayList<>();

        Playlists(File f) {
            this.f = f;
            try (FileInputStream in = new FileInputStream(f)) {
                byte[] b = new byte[(int) f.length()];
                int off = 0;
                while (off < b.length) { int n = in.read(b, off, b.length - off); if (n < 0) break; off += n; }
                JSONArray arr = new JSONArray(new String(b, StandardCharsets.UTF_8));
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    List<String> l = new ArrayList<>();
                    JSONArray ks = o.getJSONArray("songs");
                    for (int k = 0; k < ks.length(); k++) l.add(ks.getString(k));
                    names.add(o.getString("name"));
                    lists.add(l);
                }
            } catch (Exception ignored) {
            }
        }

        List<String> keySetList() { return new ArrayList<>(names); }

        List<String> get(String name) {
            int i = names.indexOf(name);
            return i < 0 ? new ArrayList<>() : lists.get(i);
        }

        void put(String name, List<String> l) {
            int i = names.indexOf(name);
            if (i < 0) { names.add(name); lists.add(l); } else lists.set(i, l);
        }

        void remove(String name) {
            int i = names.indexOf(name);
            if (i >= 0) { names.remove(i); lists.remove(i); }
        }

        void save() {
            try {
                JSONArray arr = new JSONArray();
                for (int i = 0; i < names.size(); i++) arr.put(new JSONObject().put("name", names.get(i)).put("songs", new JSONArray(lists.get(i))));
                try (FileOutputStream fo = new FileOutputStream(f)) { fo.write(arr.toString().getBytes(StandardCharsets.UTF_8)); }
            } catch (Exception ignored) {
            }
        }
    }
}
