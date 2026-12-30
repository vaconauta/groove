package com.bruno.groove;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONException;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** Estúdio estilo FL: transporte + Canais + Piano Roll + Playlist + Mixer + exportar + gravar. */
public final class StudioActivity extends Activity implements PianoRollView.Listener, PlaylistView.Listener {
    static final String EXTRA_ID = "id";
    private static final int TAB_RACK = 0, TAB_ROLL = 1, TAB_PLAYLIST = 2, TAB_MIX = 3;
    private static final int[] SNAPS = {12, 24, 48, 96, 0};
    private static final String[] SNAP_NAMES = {"1/32", "1/16", "1/8", "1/4", "Compasso"};

    private final Handler ui = new Handler(Looper.getMainLooper());
    private Ui u;
    private Project p;
    private int tab = TAB_RACK, selTrack, snapIdx = 1;
    private FrameLayout content;
    private TextView nameView, bpmView, modeView, patView, metroView, recView, loadingView;
    private TextView tabRack, tabRoll, tabPlaylist, tabMix;
    private Views.PlayButton playBtn;
    private PianoRollView roll;
    private PlaylistView playlistView;
    private LinearLayout rollBar, rollTracks, editOps;
    private TextView toolBtn, snapBtn;
    private final List<MiniTrack> minis = new ArrayList<>();
    private final ArrayDeque<String> undo = new ArrayDeque<>();
    private boolean ready, wasPlaying, metronome;

    // ───────────────────────── ciclo de vida ─────────────────────────

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        u = new Ui(this);
        p = Project.load(this, getIntent().getStringExtra(EXTRA_ID));
        if (p == null) {
            Toast.makeText(this, "Projeto não encontrado", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(Views.BG);
        getWindow().setNavigationBarColor(Views.BG);

        LinearLayout root = u.col();
        root.setBackgroundColor(Views.BG);
        root.addView(buildTransport(), new LinearLayout.LayoutParams(-1, -2));
        LinearLayout body = u.row();
        body.setGravity(Gravity.TOP);
        body.addView(buildRail(), new LinearLayout.LayoutParams(u.dp(96), -1));
        content = new FrameLayout(this);
        body.addView(content, new LinearLayout.LayoutParams(0, -1, 1f));
        root.addView(body, new LinearLayout.LayoutParams(-1, 0, 1f));
        loadingView = u.text("Afinando os instrumentos…", 15, Views.MUTED, false);
        loadingView.setGravity(Gravity.CENTER);
        content.addView(loadingView, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        immersive();

        Bank.ensure(this, err -> {
            if (err != null) {
                loadingView.setText(err);
                return;
            }
            ready = true;
            Native.setMetronome(false);
            p.upload();
            Native.seek(0);
            showTab(TAB_RACK);
            updateTransport();
            ui.post(frame);
            prepareAudio(false);
        });
    }

    private void immersive() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        }
    }

    @Override protected void onStart() {
        super.onStart();
        Bank.acquire();
        if (ready) p.upload(); // o banco pode ter sido trocado no instrumento
    }

    @Override protected void onResume() {
        super.onResume();
        immersive();
        if (RecordSession.active == null && recView != null) styleRec(false);
        if (ready) { refresh(); updateTransport(); }
    }

    @Override protected void onPause() {
        saveNow();
        super.onPause();
    }

    @Override protected void onStop() {
        Bank.release();
        super.onStop();
    }

    @Override protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        if (isFinishing() && Native.loaded) {
            Native.stopSong();
            Native.setMetronome(false);
        }
        super.onDestroy();
    }

    private final Runnable saver = () -> p.save(this);

    private void saveSoon() {
        ui.removeCallbacks(saver);
        ui.postDelayed(saver, 700);
    }

    private void saveNow() {
        ui.removeCallbacks(saver);
        if (p != null) p.save(this);
    }

    /** ~60 fps: cursores de reprodução. */
    private final Runnable frame = new Runnable() {
        @Override public void run() {
            boolean playing = Native.isPlaying();
            if (playing != wasPlaying) {
                wasPlaying = playing;
                playBtn.setPlaying(playing);
            }
            double ph = Native.playhead();
            if (roll != null && roll.getParent() != null) {
                if (p.songMode) roll.setPlayhead(-1, false);
                else roll.setPlayhead(playing || ph > 0 ? ph : -1, playing);
                roll.invalidate();
            }
            if (playlistView != null && playlistView.getParent() != null) {
                playlistView.setPlayhead(p.songMode && (playing || ph > 0) ? ph : -1, playing && p.songMode);
                playlistView.invalidate();
            }
            for (MiniTrack m : minis) {
                m.playhead = playing && !p.songMode ? ph : -1;
                m.invalidate();
            }
            ui.postDelayed(this, 16);
        }
    };

    // ───────────────────────── transporte ─────────────────────────

    private View buildTransport() {
        LinearLayout bar = u.row();
        bar.setPadding(u.dp(8), u.dp(6), u.dp(8), u.dp(6));

        TextView back = u.text("‹", 28, Views.TEXT, true);
        back.setGravity(Gravity.CENTER);
        back.setOnClickListener(v -> finish());
        bar.addView(back, new LinearLayout.LayoutParams(u.dp(36), u.dp(40)));

        nameView = u.text(p.name, 16, Views.TEXT, true);
        nameView.setSingleLine(true);
        nameView.setMaxWidth(u.dp(150));
        nameView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        nameView.setPadding(0, 0, u.dp(10), 0);
        nameView.setOnClickListener(v -> u.askText(this, "Nome do projeto", p.name, false, s -> {
            if (s.isEmpty()) return;
            p.name = s;
            nameView.setText(s);
            saveSoon();
        }));
        bar.addView(nameView);

        playBtn = new Views.PlayButton(this);
        playBtn.setOnClickListener(v -> {
            if (!ready) return;
            if (Native.isPlaying()) Native.stopSong();
            else Native.play(0);
        });
        bar.addView(playBtn, new LinearLayout.LayoutParams(u.dp(48), u.dp(48)));

        TextView rew = u.chip("⏮", v -> { if (ready) Native.seek(0); });
        LinearLayout.LayoutParams rlp = u.gap(10);
        rlp.leftMargin = u.dp(6);
        bar.addView(rew, rlp);

        modeView = u.chip("PAT", v -> setSongMode(!p.songMode));
        bar.addView(modeView, u.gap(8));

        patView = u.chip("", this::patternMenu);
        patView.setMaxWidth(u.dp(170));
        patView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        bar.addView(patView, u.gap(8));

        bpmView = u.chip("", v -> bpmDialog());
        bar.addView(bpmView, u.gap(8));

        metroView = u.chip("Metrônomo", v -> {
            metronome = !metronome;
            Native.setMetronome(metronome);
            u.setChip(metroView, metronome);
        });
        bar.addView(metroView, u.gap(8));

        recView = u.chip("● Gravar", v -> recordDialog());
        styleRec(false);
        bar.addView(recView);
        return u.hscroll(bar);
    }

    private void styleRec(boolean on) {
        recView.setBackground(u.round(on ? Views.CORAL : Views.CARD2, 40));
        recView.setTextColor(on ? Views.ON_ACCENT : Views.CORAL);
    }

    private void updateTransport() {
        bpmView.setText((int) p.bpm + " BPM");
        modeView.setText(p.songMode ? "SONG" : "PAT");
        modeView.setBackground(u.round(p.songMode ? 0xFF6FC2A4 : Views.ACCENT, 40));
        modeView.setTextColor(Views.ON_ACCENT);
        Project.Pattern pt = p.cur();
        patView.setText("▣ " + pt.name + " · " + pt.bars + (pt.bars == 1 ? " comp." : " comps.") + "  ▾");
        patView.setTextColor(Views.ON_ACCENT);
        patView.setBackground(u.round(pt.color, 40));
    }

    private void setSongMode(boolean song) {
        p.songMode = song;
        Native.stopSong();
        p.uploadNotes();
        Native.seek(0);
        updateTransport();
        saveSoon();
        if (song && p.playlist.isEmpty())
            Toast.makeText(this, "A playlist está vazia: abra a Playlist e pinte os padrões", Toast.LENGTH_LONG).show();
    }

    private void selectPattern(int i) {
        p.curPattern = i;
        if (!p.songMode) p.uploadNotes();
        updateTransport();
        refresh();
        saveSoon();
    }

    private void patternMenu(View anchor) {
        PopupMenu pm = new PopupMenu(this, anchor);
        for (int i = 0; i < p.patterns.size(); i++) pm.getMenu().add(0, i, i, (i == p.curPattern ? "● " : "    ") + p.patterns.get(i).name);
        int base = 1000;
        pm.getMenu().add(1, base, 100, "＋ Novo padrão");
        pm.getMenu().add(1, base + 1, 101, "Duplicar este padrão");
        pm.getMenu().add(1, base + 2, 102, "Renomear");
        pm.getMenu().add(1, base + 3, 103, "Tamanho (compassos)…");
        if (p.patterns.size() > 1) pm.getMenu().add(1, base + 4, 104, "Excluir este padrão");
        pm.setOnMenuItemClickListener(it -> {
            int id = it.getItemId();
            if (id < base) { selectPattern(id); return true; }
            switch (id - base) {
                case 0:
                    snapshot();
                    p.addPattern("Padrão " + (p.patterns.size() + 1), p.cur().bars);
                    selectPattern(p.patterns.size() - 1);
                    break;
                case 1:
                    snapshot();
                    p.clonePattern(p.curPattern, p.cur().name + " 2");
                    selectPattern(p.patterns.size() - 1);
                    break;
                case 2:
                    u.askText(this, "Nome do padrão", p.cur().name, false, s -> {
                        if (s.isEmpty()) return;
                        p.cur().name = s;
                        updateTransport();
                        refresh();
                        saveSoon();
                    });
                    break;
                case 3:
                    u.askText(this, "Compassos do padrão", String.valueOf(p.cur().bars), true, s -> {
                        try {
                            snapshot();
                            p.cur().bars = Math.max(1, Math.min(64, Integer.parseInt(s)));
                            p.uploadNotes();
                            updateTransport();
                            refresh();
                            saveSoon();
                        } catch (NumberFormatException ignored) {}
                    });
                    break;
                case 4:
                    new AlertDialog.Builder(this)
                            .setMessage("Excluir o padrão \"" + p.cur().name + "\" e os clipes dele na playlist?")
                            .setPositiveButton("Excluir", (d, w) -> {
                                snapshot();
                                p.removePattern(p.curPattern);
                                p.uploadNotes();
                                updateTransport();
                                refresh();
                                saveSoon();
                            }).setNegativeButton("Cancelar", null).show();
                    break;
            }
            return true;
        });
        pm.show();
    }

    private void bpmDialog() {
        LinearLayout box = u.col();
        box.setPadding(u.dp(20), u.dp(10), u.dp(20), u.dp(6));
        LinearLayout row = u.row();
        TextView val = u.text((int) p.bpm + " BPM", 26, Views.TEXT, true);
        val.setGravity(Gravity.CENTER);
        long[] taps = new long[6];
        int[] tapN = {0};
        Runnable show = () -> val.setText((int) p.bpm + " BPM");
        row.addView(u.chip("− 5", v -> { setBpm(p.bpm - 5); show.run(); }), u.gap(6));
        row.addView(u.chip("−", v -> { setBpm(p.bpm - 1); show.run(); }), u.gap(6));
        row.addView(val, new LinearLayout.LayoutParams(0, -2, 1f));
        row.addView(u.chip("+", v -> { setBpm(p.bpm + 1); show.run(); }), u.gap(6));
        row.addView(u.chip("+ 5", v -> { setBpm(p.bpm + 5); show.run(); }));
        box.addView(row);
        TextView tap = u.chip("TAP  (toque no ritmo)", v -> {
            long now = android.os.SystemClock.elapsedRealtime();
            if (tapN[0] > 0 && now - taps[(tapN[0] - 1) % taps.length] > 2000) tapN[0] = 0;
            taps[tapN[0] % taps.length] = now;
            tapN[0]++;
            int n = Math.min(tapN[0], taps.length);
            if (n >= 2) {
                setBpm(60000f * (n - 1) / (now - taps[(tapN[0] - n) % taps.length]));
                show.run();
            }
        });
        u.setChip(tap, true);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(-1, u.dp(52));
        tl.topMargin = u.dp(14);
        box.addView(tap, tl);
        new AlertDialog.Builder(this).setTitle("Andamento").setView(box).setPositiveButton("OK", null).show();
    }

    private void setBpm(float v) {
        p.bpm = Math.max(30, Math.min(260, Math.round(v)));
        Native.setTempo(p.bpm, p.swing);
        updateTransport();
        saveSoon();
        ui.removeCallbacks(rerender);
        ui.postDelayed(rerender, 600); // clipes de áudio re-esticados no novo BPM
    }

    private final Runnable rerender = () -> prepareAudio(true);

    private void prepareAudio(boolean force) {
        boolean any = false;
        for (Project.Clip c : p.playlist) if (c.audio) { any = true; break; }
        if (!any) return;
        AudioClips.prepare(this, p, force, () -> {
            p.uploadNotes();
            if (playlistView != null) playlistView.invalidate();
        });
    }

    private void transpose(int d) {
        snapshot();
        for (Project.Pattern pt : p.patterns)
            for (int t = 0; t < p.tracks.size(); t++) {
                if (p.tracks.get(t).isDrums()) continue;
                for (int[] n : Project.notes(pt, t)) n[2] = Math.max(0, Math.min(127, n[2] + d));
            }
        edited();
        Toast.makeText(this, d > 0 ? "Tom +1 semitom" : "Tom −1 semitom", Toast.LENGTH_SHORT).show();
    }

    // ───────────────────────── gravar do instrumento ─────────────────────────

    private void recordDialog() {
        if (!ready) return;
        if (RecordSession.active != null) return;
        List<Integer> melodic = new ArrayList<>();
        for (int i = 0; i < p.tracks.size(); i++) if (!p.tracks.get(i).audio) melodic.add(i);
        if (melodic.isEmpty()) {
            Toast.makeText(this, "Crie um canal de instrumento primeiro", Toast.LENGTH_SHORT).show();
            return;
        }
        LinearLayout box = u.col();
        box.setPadding(u.dp(20), u.dp(6), u.dp(20), u.dp(6));
        box.addView(u.section("Gravar em qual canal (padrão \"" + p.cur().name + "\")"));
        FlowLayout tf = new FlowLayout(this, u.dp(8));
        int[] sel = {melodic.contains(selTrack) ? selTrack : melodic.get(0)};
        List<TextView> chips = new ArrayList<>();
        for (int i : melodic) {
            TextView c = u.chip(p.tracks.get(i).name, null);
            c.setOnClickListener(v -> { sel[0] = i; for (int k = 0; k < chips.size(); k++) u.setChip(chips.get(k), melodic.get(k) == i); });
            chips.add(c);
            tf.addView(c);
            u.setChip(c, i == sel[0]);
        }
        box.addView(tf);
        CheckBox q = new CheckBox(this);
        q.setText("Ajustar na grade (1/16) ao terminar");
        q.setTextColor(Views.TEXT);
        q.setChecked(true);
        box.addView(q);
        TextView hint = u.text("Conta 1 compasso no metrônomo e começa. O padrão toca em loop: cada volta soma notas. "
                + "Toque \"Parar\" no instrumento para terminar.", 12, Views.MUTED, false);
        hint.setPadding(0, u.dp(8), 0, 0);
        box.addView(hint);
        new AlertDialog.Builder(this).setTitle("Gravar").setView(box)
                .setPositiveButton("Gravar", (d, w) -> startRecording(sel[0], q.isChecked()))
                .setNegativeButton("Cancelar", null).show();
    }

    private void startRecording(int track, boolean quantize) {
        snapshot();
        if (p.songMode) setSongMode(false);
        selTrack = track;
        RecordSession.active = new RecordSession(p, track, quantize);
        Native.stopSong();
        Native.setMetronome(true);
        Native.seek(0);
        Native.play(p.barTicks()); // 1 compasso de contagem
        styleRec(true);
        Project.Track t = p.tracks.get(track);
        startActivity(new Intent(this, InstrumentActivity.class)
                .putExtra(InstrumentActivity.EXTRA_RECORD, true)
                .putExtra(InstrumentActivity.EXTRA_BANK, t.bank)
                .putExtra(InstrumentActivity.EXTRA_PROGRAM, t.program));
    }

    // ───────────────────────── trilho lateral ─────────────────────────

    private View buildRail() {
        LinearLayout rail = u.col();
        rail.setPadding(u.dp(8), u.dp(4), u.dp(4), u.dp(8));
        tabRack = railItem("Canais", v -> showTab(TAB_RACK));
        tabRoll = railItem("Piano\nRoll", v -> showTab(TAB_ROLL));
        tabPlaylist = railItem("Playlist", v -> showTab(TAB_PLAYLIST));
        tabMix = railItem("Mixer", v -> showTab(TAB_MIX));
        rail.addView(tabRack);
        rail.addView(tabRoll);
        rail.addView(tabPlaylist);
        rail.addView(tabMix);
        rail.addView(new View(this), new LinearLayout.LayoutParams(-1, 0, 1f));
        rail.addView(railItem("Exportar", v -> exportDialog()));
        TextView jam = railItem("Tocar\njunto ›", v -> startActivity(new Intent(this, InstrumentActivity.class)));
        jam.setBackground(u.round(Views.ACCENT, 14));
        jam.setTextColor(Views.ON_ACCENT);
        rail.addView(jam);
        return rail;
    }

    private TextView railItem(String s, View.OnClickListener l) {
        TextView t = u.chip(s, l);
        t.setSingleLine(false);
        t.setTextSize(13);
        t.setPadding(u.dp(6), u.dp(10), u.dp(6), u.dp(10));
        t.setBackground(u.round(Views.CARD2, 14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = u.dp(6);
        t.setLayoutParams(lp);
        return t;
    }

    private void paintRail(TextView t, boolean on) {
        t.setBackground(u.round(on ? Views.ACCENT : Views.CARD2, 14));
        t.setTextColor(on ? Views.ON_ACCENT : Views.TEXT);
    }

    // ───────────────────────── abas ─────────────────────────

    private void showTab(int t) {
        if (!ready) return;
        tab = t;
        paintRail(tabRack, t == TAB_RACK);
        paintRail(tabRoll, t == TAB_ROLL);
        paintRail(tabPlaylist, t == TAB_PLAYLIST);
        paintRail(tabMix, t == TAB_MIX);
        content.removeAllViews();
        minis.clear();
        roll = null;
        playlistView = null;
        if (t == TAB_RACK) content.addView(buildRack());
        else if (t == TAB_ROLL) content.addView(buildRoll());
        else if (t == TAB_PLAYLIST) content.addView(buildPlaylist());
        else content.addView(buildMixer());
    }

    private void refresh() {
        if (ready) showTab(tab);
    }

    // ───────────────────────── Canais ─────────────────────────

    private View buildRack() {
        ScrollView sv = new ScrollView(this);
        LinearLayout list = u.col();
        list.setPadding(u.dp(12), u.dp(4), u.dp(12), u.dp(16));
        sv.addView(list);
        for (int i = 0; i < p.tracks.size(); i++) list.addView(rackRow(i));

        LinearLayout add = u.row();
        add.setPadding(0, u.dp(10), 0, 0);
        if (p.tracks.size() < Project.MAX_TRACKS) {
            add.addView(u.chip("+ Canal", v -> u.pickInstrument(this, false, this::addTrack)), u.gap(8));
            add.addView(u.chip("+ Bateria", v -> u.pickInstrument(this, true, this::addTrack)), u.gap(8));
            add.addView(u.chip("+ Áudio (música / stem / loop)", v -> addAudioDialog()), u.gap(8));
            TextView gr = u.chip("+ Groove de baterista", v -> grooveDialog());
            u.setChip(gr, true);
            add.addView(gr, u.gap(8));
        }
        TextView hint = u.text("Toque no nome para abrir o piano roll · segure para mais opções", 12, Views.MUTED, false);
        hint.setPadding(u.dp(6), 0, 0, 0);
        add.addView(hint);
        list.addView(u.hscroll(add));
        return sv;
    }

    private void addTrack(int bank, int prog) {
        snapshot();
        Project.Track nt = p.addTrack(Instruments.name(bank, prog), bank, prog);
        p.uploadTrack(p.tracks.indexOf(nt));
        p.uploadMix();
        selTrack = p.tracks.size() - 1;
        saveSoon();
        refresh();
    }

    private View rackRow(int i) {
        Project.Track t = p.tracks.get(i);
        LinearLayout row = u.row();
        row.setBackground(u.round(Views.CARD, 14));
        row.setPadding(0, 0, u.dp(10), 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, u.dp(58));
        lp.topMargin = u.dp(6);
        row.setLayoutParams(lp);

        View strip = new View(this);
        strip.setBackground(u.round(t.color, 4));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(u.dp(6), -1);
        slp.setMargins(u.dp(6), u.dp(8), u.dp(10), u.dp(8));
        row.addView(strip, slp);

        LinearLayout names = u.col();
        TextView nm = u.text(t.name, 15, Views.TEXT, true);
        nm.setSingleLine(true);
        TextView inst = u.text(t.audio ? "Canal de áudio (clipes na Playlist)" : Instruments.name(t.bank, t.program), 12, Views.MUTED, false);
        inst.setSingleLine(true);
        names.addView(nm);
        names.addView(inst);
        names.setOnClickListener(v -> {
            selTrack = i;
            showTab(t.audio ? TAB_PLAYLIST : TAB_ROLL);
        });
        names.setOnLongClickListener(v -> { trackMenu(v, i); return true; });
        row.addView(names, new LinearLayout.LayoutParams(u.dp(170), -2));

        TextView m = u.chip("M", null), s = u.chip("S", null);
        styleMute(m, t.mute);
        styleSolo(s, t.solo);
        m.setOnClickListener(v -> { t.mute = !t.mute; styleMute(m, t.mute); p.uploadMix(); saveSoon(); });
        s.setOnClickListener(v -> { t.solo = !t.solo; styleSolo(s, t.solo); p.uploadMix(); saveSoon(); });
        row.addView(m, u.gap(6));
        row.addView(s, u.gap(10));

        MiniTrack mini = new MiniTrack(i);
        mini.setOnClickListener(v -> { selTrack = i; showTab(t.audio ? TAB_PLAYLIST : TAB_ROLL); });
        minis.add(mini);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(0, u.dp(42), 1f);
        mlp.rightMargin = u.dp(10);
        row.addView(mini, mlp);

        row.addView(u.seek(100, Math.round(t.volume * 100), new Ui.OnSeek() {
            @Override public void changed(int v) { t.volume = v / 100f; Native.trackVolume(i, t.volume); }
            @Override public void done(int v) { saveSoon(); }
        }), new LinearLayout.LayoutParams(u.dp(130), -2));
        return row;
    }

    private void styleMute(TextView v, boolean on) {
        v.setBackground(u.round(on ? Views.CORAL : Views.CARD2, 40));
        v.setTextColor(on ? Views.ON_ACCENT : Views.MUTED);
    }

    private void styleSolo(TextView v, boolean on) {
        v.setBackground(u.round(on ? 0xFF6FC2A4 : Views.CARD2, 40));
        v.setTextColor(on ? Views.ON_ACCENT : Views.MUTED);
    }

    private void trackMenu(View anchor, int i) {
        Project.Track t = p.tracks.get(i);
        PopupMenu pm = new PopupMenu(this, anchor);
        if (!t.audio) pm.getMenu().add(0, 1, 0, "Trocar instrumento");
        pm.getMenu().add(0, 2, 1, "Renomear");
        if (!t.audio && p.tracks.size() < Project.MAX_TRACKS) pm.getMenu().add(0, 3, 2, "Duplicar");
        if (!t.audio) pm.getMenu().add(0, 4, 3, "Limpar notas deste padrão");
        pm.getMenu().add(0, 5, 4, "Excluir canal");
        pm.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1:
                    u.pickInstrument(this, t.isDrums(), (bank, prog) -> {
                        boolean renamed = t.name.equals(Instruments.name(t.bank, t.program));
                        t.bank = bank;
                        t.program = prog;
                        if (renamed) t.name = Instruments.name(bank, prog);
                        p.uploadTrack(i);
                        saveSoon();
                        refresh();
                    });
                    break;
                case 2:
                    u.askText(this, "Nome do canal", t.name, false, s -> {
                        if (s.isEmpty()) return;
                        t.name = s;
                        saveSoon();
                        refresh();
                    });
                    break;
                case 3: {
                    snapshot();
                    Project.Track c = p.addTrack(t.name + " 2", t.bank, t.program);
                    c.volume = t.volume;
                    c.pan = t.pan;
                    int ni = p.tracks.size() - 1;
                    for (Project.Pattern pt : p.patterns)
                        for (int[] n : Project.notes(pt, i)) Project.notes(pt, ni).add(n.clone());
                    p.upload();
                    saveSoon();
                    refresh();
                    break;
                }
                case 4:
                    snapshot();
                    p.notes(i).clear();
                    edited();
                    refresh();
                    break;
                case 5:
                    new AlertDialog.Builder(this)
                            .setMessage("Excluir o canal \"" + t.name + "\" e tudo dele (notas e clipes)?")
                            .setPositiveButton("Excluir", (d, w) -> {
                                snapshot();
                                Native.panic();
                                p.removeTrack(i);
                                selTrack = Math.max(0, Math.min(selTrack, p.tracks.size() - 1));
                                p.upload();
                                saveSoon();
                                refresh();
                            })
                            .setNegativeButton("Cancelar", null).show();
                    break;
            }
            return true;
        });
        pm.show();
    }

    /** Miniatura das notas do canal no padrão atual (como no channel rack do FL). */
    private final class MiniTrack extends View {
        final int i;
        double playhead = -1;
        private final Paint f = new Paint(Paint.ANTI_ALIAS_FLAG);

        MiniTrack(int i) {
            super(StudioActivity.this);
            this.i = i;
        }

        @Override protected void onDraw(Canvas cv) {
            if (i >= p.tracks.size()) return;
            Project.Track t = p.tracks.get(i);
            float w = getWidth(), h = getHeight();
            f.setColor(0xFF15110E);
            cv.drawRoundRect(0, 0, w, h, u.dp(6), u.dp(6), f);
            if (t.audio) {
                f.setColor(t.color);
                f.setTextSize(u.dp(11));
                int n = 0;
                for (Project.Clip c : p.playlist) if (c.audio && c.track == i) n++;
                cv.drawText(n + (n == 1 ? " clipe na playlist" : " clipes na playlist"), u.dp(8), h / 2 + u.dp(4), f);
                return;
            }
            float loop = p.bars() * p.barTicks();
            f.setColor(0xFF2A221C);
            for (int b = 1; b < p.bars(); b++) {
                float x = w * b * p.barTicks() / loop;
                cv.drawRect(x, 0, x + 1, h, f);
            }
            List<int[]> ns = p.notes(i);
            int lo = 127, hi = 0;
            for (int[] n : ns) { lo = Math.min(lo, n[2]); hi = Math.max(hi, n[2]); }
            float range = Math.max(12, hi - lo + 1);
            f.setColor(t.color);
            for (int[] n : ns) {
                if (n[0] >= loop) continue;
                float x0 = w * n[0] / loop, x1 = Math.max(x0 + 2, w * Math.min(loop, n[0] + n[1]) / loop);
                float y = h - 4 - (n[2] - lo + 0.5f) / range * (h - 8);
                f.setAlpha(120 + n[3]);
                cv.drawRect(x0, y - 1.5f, x1, y + 1.5f, f);
            }
            if (playhead >= 0) {
                f.setColor(Views.ACCENT);
                float x = (float) (w * (playhead % loop) / loop);
                cv.drawRect(x - 1, 0, x + 1, h, f);
            }
        }
    }

    // ───────────────────────── Piano Roll ─────────────────────────

    private View buildRoll() {
        LinearLayout box = u.col();
        rollBar = u.row();
        rollBar.setPadding(u.dp(10), 0, u.dp(10), u.dp(6));

        List<Integer> melodic = new ArrayList<>();
        for (int i = 0; i < p.tracks.size(); i++) if (!p.tracks.get(i).audio) melodic.add(i);
        if (melodic.isEmpty()) {
            TextView empty = u.text("Sem canais de instrumento. Volte em Canais e toque em \"+ Canal\".", 15, Views.MUTED, false);
            empty.setGravity(Gravity.CENTER);
            box.addView(empty, new LinearLayout.LayoutParams(-1, -1));
            return box;
        }
        if (!melodic.contains(selTrack)) selTrack = melodic.get(0);

        rollTracks = u.row();
        for (int i : melodic) {
            Project.Track t = p.tracks.get(i);
            TextView c = u.chip("●  " + t.name, v -> selectRollTrack(i));
            c.setTag(new int[]{i, t.color});
            rollTracks.addView(c, u.gap(6));
        }
        editOps = u.row();
        editOps.addView(op("Tudo", v -> roll.selectAll()));
        editOps.addView(op("Copiar", v -> { if (roll.copy()) Toast.makeText(this, "Copiado", Toast.LENGTH_SHORT).show(); }));
        editOps.addView(op("Colar", v -> roll.paste()));
        editOps.addView(op("Duplicar", v -> roll.duplicate()));
        editOps.addView(op("Apagar", v -> roll.deleteSelection()));
        editOps.addView(op("Quantizar", v -> roll.quantize()));
        editOps.addView(op("−1", v -> roll.transpose(-1)));
        editOps.addView(op("+1", v -> roll.transpose(1)));
        editOps.addView(op("−8ª", v -> roll.transpose(-12)));
        editOps.addView(op("+8ª", v -> roll.transpose(12)));
        editOps.setVisibility(View.GONE);
        FrameLayout swap = new FrameLayout(this);
        swap.addView(u.hscroll(rollTracks));
        swap.addView(u.hscroll(editOps));
        rollBar.addView(swap, new LinearLayout.LayoutParams(0, -2, 1f));

        toolBtn = u.chip("✎ Lápis", v -> setTool(!roll.selectTool));
        LinearLayout.LayoutParams tlp = u.gap(8);
        tlp.leftMargin = u.dp(8);
        rollBar.addView(toolBtn, tlp);
        snapBtn = u.chip("", this::snapMenu);
        rollBar.addView(snapBtn, u.gap(8));
        rollBar.addView(u.chip("Desfazer", v -> undo()));
        box.addView(rollBar, new LinearLayout.LayoutParams(-1, -2));

        roll = new PianoRollView(this);
        roll.listener = this;
        roll.setTrack(p, selTrack);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, 0, 1f);
        rlp.setMargins(u.dp(6), 0, u.dp(6), u.dp(6));
        box.addView(roll, rlp);
        setSnap(snapIdx);
        selectRollTrack(selTrack);
        return box;
    }

    private TextView op(String s, View.OnClickListener l) {
        TextView t = u.chip(s, l);
        t.setTextSize(13);
        t.setLayoutParams(u.gap(6));
        return t;
    }

    private void setTool(boolean select) {
        roll.selectTool = select;
        if (!select) roll.clearSelection();
        toolBtn.setText(select ? "⬚ Seleção" : "✎ Lápis");
        u.setChip(toolBtn, select);
        rollTracks.setVisibility(select ? View.GONE : View.VISIBLE);
        editOps.setVisibility(select ? View.VISIBLE : View.GONE);
    }

    private void snapMenu(View anchor) {
        PopupMenu pm = new PopupMenu(this, anchor);
        for (int i = 0; i < SNAP_NAMES.length; i++) pm.getMenu().add(0, i, i, "Grade " + SNAP_NAMES[i]);
        pm.setOnMenuItemClickListener(it -> { setSnap(it.getItemId()); return true; });
        pm.show();
    }

    private void selectRollTrack(int i) {
        selTrack = i;
        for (int k = 0; k < rollTracks.getChildCount(); k++) {
            TextView c = (TextView) rollTracks.getChildAt(k);
            int[] tag = (int[]) c.getTag();
            boolean on = tag[0] == i;
            c.setBackground(u.round(on ? tag[1] : Views.CARD2, 40));
            c.setTextColor(on ? Views.ON_ACCENT : Views.TEXT);
        }
        if (roll != null) roll.setTrack(p, i);
    }

    private void setSnap(int idx) {
        snapIdx = idx;
        if (roll != null) roll.snap = SNAPS[idx] == 0 ? p.barTicks() : SNAPS[idx];
        if (snapBtn != null) snapBtn.setText("Grade " + SNAP_NAMES[idx] + " ▾");
    }

    // ── PianoRollView.Listener / PlaylistView.Listener ──

    /** Retrato do projeto inteiro (notas, padrões, playlist) para o Desfazer. */
    private void snapshot() {
        try {
            undo.push(p.toJson().toString());
            while (undo.size() > 50) undo.removeLast();
        } catch (JSONException ignored) {}
    }

    @Override public void beforeEdit() {
        snapshot();
    }

    @Override public void edited() {
        p.uploadNotes();
        saveSoon();
        for (MiniTrack m : minis) m.invalidate();
    }

    @Override public void preview(int key, boolean on) {
        if (on) Native.trackNoteOn(selTrack, key, 0.85f);
        else Native.trackNoteOff(selTrack, key);
    }

    @Override public void seek(int tick) {
        Native.seek(tick);
    }

    @Override public void selectionChanged(int count) {
        if (toolBtn != null && roll != null && roll.selectTool)
            toolBtn.setText(count > 0 ? "⬚ " + count + (count == 1 ? " nota" : " notas") : "⬚ Seleção");
    }

    @Override public void open(Project.Clip c) {
        if (!c.audio) {
            selectPattern(c.pattern);
            showTab(TAB_ROLL);
            return;
        }
        PopupMenu pm = new PopupMenu(this, playlistView);
        pm.getMenu().add(0, 1, 0, "Tom −1");
        pm.getMenu().add(0, 2, 1, "Tom +1");
        pm.getMenu().add(0, 3, 2, "Duplicar clipe à frente");
        pm.getMenu().add(0, 4, 3, "Excluir clipe");
        pm.setOnMenuItemClickListener(it -> {
            snapshot();
            switch (it.getItemId()) {
                case 1: c.ref.semitones -= 1; c.clipId = 0; prepareAudio(false); break;
                case 2: c.ref.semitones += 1; c.clipId = 0; prepareAudio(false); break;
                case 3: {
                    Project.Clip d = new Project.Clip();
                    d.audio = true;
                    d.track = c.track;
                    d.lane = c.lane;
                    d.startBar = c.startBar + c.lenBars;
                    d.lenBars = c.lenBars;
                    d.ref = c.ref;
                    d.clipId = c.clipId;
                    p.playlist.add(d);
                    break;
                }
                case 4: p.playlist.remove(c); break;
            }
            edited();
            if (playlistView != null) playlistView.invalidate();
            return true;
        });
        pm.show();
    }

    private void undo() {
        String s = undo.poll();
        if (s == null) {
            Toast.makeText(this, "Nada para desfazer", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            Project old = Project.fromJson(new org.json.JSONObject(s));
            // mantém buffers de áudio já prontos (clipId não vai para o JSON)
            ArrayList<Project.Clip> prev = new ArrayList<>(p.playlist);
            p.tracks.clear();
            p.tracks.addAll(old.tracks);
            p.patterns.clear();
            p.patterns.addAll(old.patterns);
            p.playlist.clear();
            p.playlist.addAll(old.playlist);
            for (Project.Clip c : p.playlist)
                if (c.audio) for (Project.Clip q : prev)
                    if (q.audio && q.ref != null && c.ref != null && q.ref.src.equals(c.ref.src)
                            && q.ref.start == c.ref.start && q.ref.semitones == c.ref.semitones) { c.clipId = q.clipId; break; }
            p.curPattern = Math.min(old.curPattern, p.patterns.size() - 1);
            p.songMode = old.songMode;
            p.bpm = old.bpm;
            p.swing = old.swing;
            p.beatsPerBar = old.beatsPerBar;
            p.style = old.style;
            p.upload();
            prepareAudio(false);
            saveSoon();
            updateTransport();
            refresh();
        } catch (JSONException e) {
            Toast.makeText(this, "Não deu para desfazer", Toast.LENGTH_SHORT).show();
        }
    }

    // ───────────────────────── Playlist ─────────────────────────

    private View buildPlaylist() {
        LinearLayout box = u.col();
        LinearLayout top = u.row();
        top.setPadding(u.dp(10), 0, u.dp(10), u.dp(6));
        LinearLayout pats = u.row();
        for (int i = 0; i < p.patterns.size(); i++) {
            int idx = i;
            Project.Pattern pt = p.patterns.get(i);
            TextView c = u.chip(pt.name, v -> {
                playlistView.brush = idx;
                selectPattern(idx);
            });
            boolean on = i == p.curPattern;
            c.setBackground(u.round(on ? pt.color : Views.CARD2, 40));
            c.setTextColor(on ? Views.ON_ACCENT : Views.TEXT);
            pats.addView(c, u.gap(6));
        }
        pats.addView(u.chip("+ Padrão", v -> {
            snapshot();
            p.addPattern("Padrão " + (p.patterns.size() + 1), p.cur().bars);
            selectPattern(p.patterns.size() - 1);
        }), u.gap(6));
        top.addView(u.hscroll(pats), new LinearLayout.LayoutParams(0, -2, 1f));
        TextView songChip = u.chip(p.songMode ? "Tocando a playlist" : "Ouvir a playlist ›",
                v -> { if (!p.songMode) { setSongMode(true); refresh(); } });
        if (p.songMode) u.setChip(songChip, true);
        top.addView(songChip, u.gap(8));
        top.addView(u.chip("Desfazer", v -> undo()));
        box.addView(top, new LinearLayout.LayoutParams(-1, -2));

        playlistView = new PlaylistView(this);
        playlistView.listener = this;
        playlistView.brush = p.curPattern;
        playlistView.setProject(p);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, 0, 1f);
        lp.setMargins(u.dp(6), 0, u.dp(6), u.dp(4));
        box.addView(playlistView, lp);
        TextView hint = u.text("Escolha um padrão acima e toque na pista para pintar · toque no clipe para apagar · "
                + "arraste para mover · puxe a borda para repetir · segure para abrir", 11, Views.MUTED, false);
        hint.setPadding(u.dp(12), 0, u.dp(12), u.dp(6));
        box.addView(hint);
        return box;
    }

    // ───────────────────────── + Áudio ─────────────────────────

    private void addAudioDialog() {
        String[] opts = {"Música do celular (inteira, voz, batida…)", "Loop ou som online (grátis, CC0/CC-BY)"};
        new AlertDialog.Builder(this).setTitle("Adicionar áudio").setItems(opts, (d, w) -> {
            if (w == 1) { SoundPicker.show(this, "Sons livres", (file, meta) -> loadForClip(file)); return; }
            if (!MusicLibrary.hasPermission(this)) { MusicLibrary.requestPermission(this); return; }
            SongPicker.show(this, "Escolha a música", this::loadForClip);
        }).show();
    }

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req == MusicLibrary.REQ_AUDIO && MusicLibrary.hasPermission(this)) addAudioDialog();
    }

    private void loadForClip(MusicLibrary.Song song) {
        AlertDialog wait = progressDialog("Preparando \"" + song.title + "\"…");
        new Thread(() -> {
            int h = AudioClips.handle(this, "uri:" + song.uri);
            TrackStore.Info info = h == 0 ? null : TrackStore.get(this, song.key());
            if (h != 0 && (info == null || info.frames == 0)) info = TrackStore.analyze(this, song.key(), h);
            if (info != null && info.bpm <= 0 && song.hintBpm > 0) { // loop curto: usa o BPM do serviço/nome
                info.bpm = song.hintBpm;
                info.firstBeat = 0;
                TrackStore.save(this, info);
            }
            TrackStore.Info fi = info;
            ui.post(() -> {
                wait.dismiss();
                if (h == 0 || fi == null) {
                    Toast.makeText(this, "Não consegui abrir: " + Native.lastError(), Toast.LENGTH_LONG).show();
                    return;
                }
                clipDialog(song, fi);
            });
        }).start();
    }

    private AlertDialog progressDialog(String msg) {
        LinearLayout box = u.row();
        box.setPadding(u.dp(22), u.dp(20), u.dp(22), u.dp(20));
        box.addView(new ProgressBar(this), new LinearLayout.LayoutParams(u.dp(36), u.dp(36)));
        TextView t = u.text(msg, 15, Views.TEXT, false);
        t.setPadding(u.dp(16), 0, 0, 0);
        box.addView(t);
        AlertDialog d = new AlertDialog.Builder(this).setView(box).setCancelable(false).create();
        d.show();
        return d;
    }

    private void clipDialog(MusicLibrary.Song song, TrackStore.Info info) {
        boolean stems = TrackStore.hasStems(this, song.key());
        if (info.bpm <= 0) info.bpm = p.bpm; // sem BPM detectado: assume o do projeto (dá para corrigir)
        double beat = 60.0 / info.bpm * info.rate;
        int songBars = (int) Math.max(1, Math.round((info.frames - info.firstBeat) / (beat * 4)));
        LinearLayout box = u.col();
        box.setPadding(u.dp(20), u.dp(4), u.dp(20), u.dp(4));
        String meta = (info.bpm > 0 ? String.format(java.util.Locale.ROOT, "%.1f BPM", info.bpm) : "BPM não detectado")
                + (info.musicalKey >= 0 ? " · " + info.keyName() + " (" + info.camelot() + ")" : "")
                + " · " + songBars + " compassos";
        box.addView(u.text(meta, 13, Views.MUTED, false));

        int[] start = {1}, len = {Math.min(8, songBars)}, stem = {-1};
        float[] srcBpm = {info.bpm};
        TextView bv = u.text("", 16, Views.TEXT, true);
        Runnable paintBpm = () -> bv.setText(String.format(java.util.Locale.ROOT, "BPM do áudio: %.1f", srcBpm[0]));
        LinearLayout rb = u.row();
        rb.setPadding(0, u.dp(8), 0, 0);
        rb.addView(u.chip("÷2", v -> { srcBpm[0] /= 2; paintBpm.run(); }), u.gap(4));
        rb.addView(u.chip("−", v -> { srcBpm[0] = Math.max(40, srcBpm[0] - 1); paintBpm.run(); }), u.gap(8));
        rb.addView(bv, new LinearLayout.LayoutParams(u.dp(190), -2));
        rb.addView(u.chip("+", v -> { srcBpm[0] = Math.min(250, srcBpm[0] + 1); paintBpm.run(); }), u.gap(4));
        rb.addView(u.chip("×2", v -> { srcBpm[0] *= 2; paintBpm.run(); }));
        paintBpm.run();
        TextView sv = u.text("", 16, Views.TEXT, true), lv = u.text("", 16, Views.TEXT, true);
        Runnable paint = () -> {
            sv.setText("Do compasso " + start[0]);
            lv.setText(len[0] + (len[0] == 1 ? " compasso" : " compassos"));
        };
        box.addView(u.section("Trecho"));
        LinearLayout r1 = u.row();
        r1.addView(u.chip("−8", v -> { start[0] = Math.max(1, start[0] - 8); paint.run(); }), u.gap(4));
        r1.addView(u.chip("−", v -> { start[0] = Math.max(1, start[0] - 1); paint.run(); }), u.gap(8));
        r1.addView(sv, new LinearLayout.LayoutParams(u.dp(170), -2));
        r1.addView(u.chip("+", v -> { start[0] = Math.min(songBars, start[0] + 1); paint.run(); }), u.gap(4));
        r1.addView(u.chip("+8", v -> { start[0] = Math.min(songBars, start[0] + 8); paint.run(); }));
        box.addView(r1);
        LinearLayout r2 = u.row();
        r2.setPadding(0, u.dp(8), 0, 0);
        r2.addView(u.chip("÷2", v -> { len[0] = Math.max(1, len[0] / 2); paint.run(); }), u.gap(4));
        r2.addView(u.chip("−", v -> { len[0] = Math.max(1, len[0] - 1); paint.run(); }), u.gap(8));
        r2.addView(lv, new LinearLayout.LayoutParams(u.dp(170), -2));
        r2.addView(u.chip("+", v -> { len[0] = Math.min(64, len[0] + 1); paint.run(); }), u.gap(4));
        r2.addView(u.chip("×2", v -> { len[0] = Math.min(64, len[0] * 2); paint.run(); }));
        box.addView(r2);
        box.addView(rb);
        paint.run();

        box.addView(u.section(stems ? "O que pegar" : "O que pegar (separe os stems no DJ para isolar voz/bateria)"));
        FlowLayout sf = new FlowLayout(this, u.dp(8));
        String[] names = {"Música inteira", "Voz", "Bateria", "Baixo", "Outros"};
        int[] map = {-1, 3, 0, 1, 2};
        List<TextView> chips = new ArrayList<>();
        for (int k = 0; k < names.length; k++) {
            if (k > 0 && !stems) break;
            int kk = k;
            TextView c = u.chip(names[k], null);
            c.setOnClickListener(v -> { stem[0] = map[kk]; for (int j = 0; j < chips.size(); j++) u.setChip(chips.get(j), j == kk); });
            chips.add(c);
            sf.addView(c);
        }
        u.setChip(chips.get(0), true);
        box.addView(sf);
        TextView hint = u.text("O trecho é esticado para o BPM do projeto (" + (int) p.bpm + ") sem mudar o tom.",
                12, Views.MUTED, false);
        hint.setPadding(0, u.dp(10), 0, 0);
        box.addView(hint);
        ScrollView wrap = new ScrollView(this);
        wrap.addView(box);

        new AlertDialog.Builder(this).setTitle(song.display()).setView(wrap)
                .setPositiveButton("Adicionar", (d, w) -> {
                    snapshot();
                    Project.AudioRef ref = new Project.AudioRef();
                    ref.src = stem[0] < 0 ? "uri:" + song.uri : "pcm:" + TrackStore.stemFile(this, song.key(), stem[0]).getPath();
                    ref.title = song.title + (stem[0] < 0 ? "" : " · " + TrackStore.STEM_NAMES[stem[0]]);
                    ref.rate = info.rate;
                    ref.srcBpm = srcBpm[0];
                    double sb = 60.0 / srcBpm[0] * info.rate; // batida com o BPM confirmado
                    ref.start = (long) (info.firstBeat + (start[0] - 1) * sb * 4);
                    ref.frames = (long) Math.max(1, Math.min(len[0] * sb * 4, info.frames - ref.start));
                    if (srcBpm[0] != info.bpm && song.customKey != null) { info.bpm = srcBpm[0]; TrackStore.save(this, info); }
                    Project.Track t = p.addTrack(ref.title, 0, 0); // canal de áudio próprio para o clipe
                    t.audio = true;
                    Project.Clip c = new Project.Clip();
                    c.audio = true;
                    c.track = p.tracks.size() - 1;
                    c.ref = ref;
                    c.lenBars = len[0];
                    c.startBar = 0;
                    c.lane = freeLane(0, len[0]);
                    p.playlist.add(c);
                    p.upload();
                    saveSoon();
                    if (!p.songMode) setSongMode(true);
                    prepareAudio(false);
                    showTab(TAB_PLAYLIST);
                    Toast.makeText(this, "Clipe na Playlist (modo SONG). Arraste para posicionar.", Toast.LENGTH_LONG).show();
                })
                .setNegativeButton("Cancelar", null).show();
    }

    // ───────────────────────── grooves de bateristas (Groove MIDI) ─────────────────────────

    private void grooveDialog() {
        if (GrooveMidi.ready(this)) { grooveList(); return; }
        AlertDialog wait = progressDialog("Baixando os grooves (3 MB, só na 1ª vez)…");
        new Thread(() -> {
            try {
                GrooveMidi.ensure(this, null);
                ui.post(() -> { wait.dismiss(); grooveList(); });
            } catch (Exception e) {
                ui.post(() -> { wait.dismiss(); Toast.makeText(this, "Não baixou: " + e.getMessage(), Toast.LENGTH_LONG).show(); });
            }
        }).start();
    }

    private void grooveList() {
        List<GrooveMidi.Groove> all;
        try {
            all = GrooveMidi.catalog(this);
        } catch (Exception e) {
            Toast.makeText(this, "Catálogo ilegível", Toast.LENGTH_SHORT).show();
            return;
        }
        java.util.LinkedHashMap<String, Integer> styles = new java.util.LinkedHashMap<>();
        for (GrooveMidi.Groove g : all) styles.merge(g.main(), 1, Integer::sum);
        LinearLayout box = u.col();
        box.setPadding(u.dp(16), u.dp(4), u.dp(16), 0);
        FlowLayout chips = new FlowLayout(this, u.dp(6));
        box.addView(chips);
        TextView info = u.text("", 12, Views.MUTED, false);
        info.setPadding(0, u.dp(6), 0, u.dp(4));
        box.addView(info);
        android.widget.ListView lv = new android.widget.ListView(this);
        lv.setDivider(null);
        List<GrooveMidi.Groove> shown = new ArrayList<>();
        android.widget.BaseAdapter ad = new android.widget.BaseAdapter() {
            @Override public int getCount() { return shown.size(); }
            @Override public Object getItem(int i) { return shown.get(i); }
            @Override public long getItemId(int i) { return i; }

            @Override public View getView(int i, View v, android.view.ViewGroup par) {
                GrooveMidi.Groove g = shown.get(i);
                LinearLayout row = u.col();
                row.setPadding(u.dp(6), u.dp(8), u.dp(6), u.dp(8));
                row.addView(u.text(g.styleName(), 15, Views.TEXT, true));
                row.addView(u.text(g.bpm + " BPM · " + GrooveMidi.barsOf(g) + " compassos · "
                        + g.drummer.replace("drummer", "baterista "), 12, Views.MUTED, false));
                return row;
            }
        };
        lv.setAdapter(ad);
        box.addView(lv, new LinearLayout.LayoutParams(-1, (int) (getResources().getDisplayMetrics().heightPixels * 0.55f)));
        AlertDialog[] dlg = new AlertDialog[1];
        java.util.function.Consumer<String> filter = st -> {
            shown.clear();
            for (GrooveMidi.Groove g : all) if (st == null || g.main().equals(st)) shown.add(g);
            java.util.Collections.sort(shown, (x, y) -> Integer.compare(Math.abs(x.bpm - (int) p.bpm), Math.abs(y.bpm - (int) p.bpm)));
            info.setText(shown.size() + " batidas de bateristas reais · as mais perto de " + (int) p.bpm + " BPM primeiro");
            ad.notifyDataSetChanged();
        };
        List<TextView> cs = new ArrayList<>();
        TextView allC = u.chip("Todos", null);
        allC.setTextSize(12);
        cs.add(allC);
        chips.addView(allC);
        allC.setOnClickListener(v -> { for (TextView t : cs) u.setChip(t, t == allC); filter.accept(null); });
        for (java.util.Map.Entry<String, Integer> e : styles.entrySet()) {
            TextView c = u.chip(GrooveMidi.pt(e.getKey()) + " (" + e.getValue() + ")", null);
            c.setTextSize(12);
            c.setOnClickListener(v -> { for (TextView t : cs) u.setChip(t, t == c); filter.accept(e.getKey()); });
            cs.add(c);
            chips.addView(c);
        }
        u.setChip(allC, true);
        filter.accept(null);
        lv.setOnItemClickListener((par, v, i, id) -> { dlg[0].dismiss(); grooveImport(shown.get(i)); });
        dlg[0] = new AlertDialog.Builder(this).setTitle("Grooves de bateristas (Magenta, CC BY)").setView(box)
                .setNegativeButton("Fechar", null).create();
        dlg[0].show();
    }

    private void grooveImport(GrooveMidi.Groove g) {
        int total = GrooveMidi.barsOf(g);
        LinearLayout box = u.col();
        box.setPadding(u.dp(20), u.dp(6), u.dp(20), 0);
        int[] start = {1}, quant = {0};
        boolean[] useBpm = {Math.abs(g.bpm - p.bpm) > 2}, add = {false};
        TextView sv = u.text("", 15, Views.TEXT, true);
        Runnable paint = () -> sv.setText("A partir do compasso " + start[0] + " de " + total);
        LinearLayout r1 = u.row();
        r1.addView(u.chip("−", v -> { start[0] = Math.max(1, start[0] - 1); paint.run(); }), u.gap(8));
        r1.addView(sv, new LinearLayout.LayoutParams(0, -2, 1f));
        r1.addView(u.chip("+", v -> { start[0] = Math.min(total, start[0] + 1); paint.run(); }));
        box.addView(u.section("Trecho (" + p.cur().bars + " compassos, o tamanho do padrão)"));
        box.addView(r1);
        paint.run();
        box.addView(u.section("Grade"));
        FlowLayout qf = new FlowLayout(this, u.dp(6));
        String[] qn = {"Original (suingue do baterista)", "Meio a meio", "Na grade (1/16)"};
        int[] qv = {0, 50, 100};
        List<TextView> qs = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            int k = i;
            TextView c = u.chip(qn[i], null);
            c.setTextSize(12);
            c.setOnClickListener(v -> { quant[0] = qv[k]; for (int j = 0; j < 3; j++) u.setChip(qs.get(j), j == k); });
            qs.add(c);
            qf.addView(c);
        }
        u.setChip(qs.get(0), true);
        box.addView(qf);
        FlowLayout of = new FlowLayout(this, u.dp(6));
        of.setPadding(0, u.dp(10), 0, 0);
        TextView bpmC = u.chip("Usar " + g.bpm + " BPM no projeto", null);
        bpmC.setOnClickListener(v -> { useBpm[0] = !useBpm[0]; u.setChip(bpmC, useBpm[0]); });
        u.setChip(bpmC, useBpm[0]);
        TextView addC = u.chip("Somar à bateria que já tem", null);
        addC.setOnClickListener(v -> { add[0] = !add[0]; u.setChip(addC, add[0]); });
        of.addView(bpmC);
        of.addView(addC);
        box.addView(of);
        new AlertDialog.Builder(this).setTitle(g.styleName() + " · " + g.bpm + " BPM").setView(box)
                .setPositiveButton("Colocar e tocar", (d, w) -> {
                    try {
                        List<int[]> notes = GrooveMidi.read(this, g, start[0] - 1, p.cur().bars, quant[0]);
                        snapshot();
                        int drum = -1;
                        for (int i = 0; i < p.tracks.size(); i++) if (p.tracks.get(i).isDrums()) { drum = i; break; }
                        if (drum < 0) {
                            if (p.tracks.size() >= Project.MAX_TRACKS) {
                                Toast.makeText(this, "Projeto cheio (16 canais)", Toast.LENGTH_SHORT).show();
                                return;
                            }
                            p.addTrack("Bateria (groove)", Project.DRUMS, 0).volume = 0.85f;
                            drum = p.tracks.size() - 1;
                            p.uploadTrack(drum);
                            p.uploadMix();
                        }
                        List<int[]> dst = p.notes(drum);
                        if (!add[0]) dst.clear();
                        dst.addAll(notes);
                        Project.sort(dst);
                        if (useBpm[0]) setBpm(g.bpm);
                        if (p.songMode) setSongMode(false);
                        edited();
                        Credits.add(this, "Groove MIDI Dataset", g.styleName(), g.drummer, "CC BY 4.0 (Google Magenta)");
                        Native.seek(0);
                        Native.play(0);
                        refresh();
                        Toast.makeText(this, notes.size() + " batidas colocadas · não curtiu? Desfazer", Toast.LENGTH_LONG).show();
                    } catch (Exception e) {
                        Toast.makeText(this, "Não deu para ler: " + e.getMessage(), Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton("Voltar", (d, w) -> grooveList()).show();
    }


    private int freeLane(int start, int len) {
        for (int lane = 0; lane < Project.LANES; lane++) {
            boolean busy = false;
            for (Project.Clip c : p.playlist)
                if (c.lane == lane && c.startBar < start + len && c.startBar + c.lenBars > start) { busy = true; break; }
            if (!busy) return lane;
        }
        return Project.LANES - 1;
    }

    // ───────────────────────── Mixer ─────────────────────────

    private View buildMixer() {
        ScrollView sv = new ScrollView(this);
        LinearLayout list = u.col();
        list.setPadding(u.dp(16), u.dp(4), u.dp(16), u.dp(16));
        sv.addView(list);

        android.content.SharedPreferences pr = getSharedPreferences("groove", MODE_PRIVATE);
        list.addView(mixLine("Volume geral", pr.getInt("master", 82), v -> {
            Native.setVolume(v / 100f * 1.1f);
            pr.edit().putInt("master", v).apply();
        }));
        list.addView(mixLine("Reverb", pr.getInt("reverb", 30), v -> {
            Native.setReverb(v / 100f * 0.6f);
            pr.edit().putInt("reverb", v).apply();
        }));
        list.addView(mixLine("Swing", Math.round(p.swing * 100 / 0.5f), v -> {
            p.swing = v / 100f * 0.5f;
            Native.setTempo(p.bpm, p.swing);
            saveSoon();
        }));

        LinearLayout tone = u.row();
        tone.setPadding(0, u.dp(6), 0, u.dp(6));
        tone.addView(u.text("Tom do projeto", 14, Views.TEXT, true), new LinearLayout.LayoutParams(u.dp(170), -2));
        tone.addView(u.chip("− 1 semitom", v -> transpose(-1)), u.gap(8));
        tone.addView(u.chip("+ 1 semitom", v -> transpose(1)), u.gap(10));
        tone.addView(u.text("todos os padrões, menos a bateria", 12, Views.MUTED, false));
        list.addView(tone);

        list.addView(u.section("Canais  ·  volume e pan (esquerda ↔ direita)"));
        for (int i = 0; i < p.tracks.size(); i++) {
            int idx = i;
            Project.Track t = p.tracks.get(i);
            LinearLayout row = u.row();
            row.setPadding(0, u.dp(4), 0, u.dp(4));
            View dot = new View(this);
            dot.setBackground(u.round(t.color, 10));
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(u.dp(10), u.dp(10));
            dlp.rightMargin = u.dp(10);
            row.addView(dot, dlp);
            TextView nm = u.text(t.name, 14, Views.TEXT, true);
            nm.setSingleLine(true);
            row.addView(nm, new LinearLayout.LayoutParams(u.dp(150), -2));
            row.addView(u.seek(100, Math.round(t.volume * 100), new Ui.OnSeek() {
                @Override public void changed(int v) { t.volume = v / 100f; Native.trackVolume(idx, t.volume); }
                @Override public void done(int v) { saveSoon(); }
            }), new LinearLayout.LayoutParams(0, -2, 2f));
            row.addView(u.seek(100, Math.round(t.pan * 100), new Ui.OnSeek() {
                @Override public void changed(int v) { t.pan = v / 100f; Native.trackPan(idx, t.pan); }
                @Override public void done(int v) { saveSoon(); }
            }), new LinearLayout.LayoutParams(0, -2, 1f));
            TextView m = u.chip("M", null), s = u.chip("S", null);
            styleMute(m, t.mute);
            styleSolo(s, t.solo);
            m.setOnClickListener(v -> { t.mute = !t.mute; styleMute(m, t.mute); p.uploadMix(); saveSoon(); });
            s.setOnClickListener(v -> { t.solo = !t.solo; styleSolo(s, t.solo); p.uploadMix(); saveSoon(); });
            row.addView(m, u.gap(6));
            row.addView(s);
            list.addView(row);
        }
        return sv;
    }

    private interface IntSink { void set(int v); }

    private View mixLine(String name, int value, IntSink sink) {
        LinearLayout row = u.row();
        row.setPadding(0, u.dp(6), 0, u.dp(6));
        row.addView(u.text(name, 14, Views.TEXT, true), new LinearLayout.LayoutParams(u.dp(170), -2));
        row.addView(u.seek(100, value, sink::set), new LinearLayout.LayoutParams(0, -2, 1f));
        return row;
    }

    // ───────────────────────── Exportar ─────────────────────────

    private void exportDialog() {
        if (!ready) return;
        LinearLayout box = u.col();
        box.setPadding(u.dp(20), u.dp(6), u.dp(20), u.dp(6));
        int[] what = {p.songMode && !p.playlist.isEmpty() ? 0 : 1};
        FlowLayout wf = new FlowLayout(this, u.dp(8));
        TextView a = u.chip("Música inteira (Playlist · " + p.songBars() + " comp.)", null);
        TextView b2 = u.chip("Padrão \"" + p.cur().name + "\" × 4 voltas", null);
        a.setOnClickListener(v -> { what[0] = 0; u.setChip(a, true); u.setChip(b2, false); });
        b2.setOnClickListener(v -> { what[0] = 1; u.setChip(a, false); u.setChip(b2, true); });
        if (p.playlist.isEmpty()) a.setEnabled(false);
        u.setChip(a, what[0] == 0);
        u.setChip(b2, what[0] == 1);
        wf.addView(a);
        wf.addView(b2);
        box.addView(u.section("O que exportar"));
        box.addView(wf);
        TextView hint = u.text("Sai em M4A (AAC 256 kbps) na pasta Música/Groove, pronto para mandar no WhatsApp.",
                12, Views.MUTED, false);
        hint.setPadding(0, u.dp(10), 0, 0);
        box.addView(hint);
        new AlertDialog.Builder(this).setTitle("Exportar \"" + p.name + "\"").setView(box)
                .setPositiveButton("Exportar", (d, w) -> runExport(what[0] == 0))
                .setNegativeButton("Cancelar", null).show();
    }

    private void runExport(boolean song) {
        Native.stopSong();
        int[] notes, clips;
        int loop;
        boolean was = p.songMode;
        if (song) {
            p.songMode = true;
            notes = p.flatNotes();
            clips = p.flatClips();
            loop = p.loopTicks();
        } else {
            p.songMode = false;
            int[] one = p.flatNotes();
            int pl = p.bars() * p.barTicks();
            notes = new int[one.length * 4];
            for (int rep = 0; rep < 4; rep++)
                for (int i = 0; i < one.length; i += 5) {
                    int k = rep * one.length + i;
                    System.arraycopy(one, i, notes, k, 5);
                    notes[k + 1] += rep * pl;
                }
            clips = new int[0];
            loop = pl * 4;
        }
        p.songMode = was;
        int n = p.tracks.size();
        int[] ti = new int[n * 3];
        float[] tf = new float[n * 2];
        for (int i = 0; i < n; i++) {
            Project.Track t = p.tracks.get(i);
            ti[3 * i] = t.bank;
            ti[3 * i + 1] = t.program;
            ti[3 * i + 2] = p.audible(t) ? 1 : 0;
            tf[2 * i] = t.volume;
            tf[2 * i + 1] = t.pan;
        }
        float reverb = getSharedPreferences("groove", MODE_PRIVATE).getInt("reverb", 30) / 100f * 0.6f;

        LinearLayout box = u.col();
        box.setPadding(u.dp(22), u.dp(18), u.dp(22), u.dp(10));
        TextView msg = u.text("Renderizando…", 15, Views.TEXT, false);
        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        box.addView(msg);
        box.addView(bar, new LinearLayout.LayoutParams(-1, u.dp(24)));
        AlertDialog dlg = new AlertDialog.Builder(this).setView(box).setCancelable(false)
                .setNegativeButton("Cancelar", (d, w) -> Native.cancelExport()).create();
        dlg.show();
        boolean[] encoding = {false};
        Runnable poll = new Runnable() {
            @Override public void run() {
                if (!dlg.isShowing()) return;
                if (!encoding[0]) bar.setProgress((int) (Native.exportProgress() * 700));
                ui.postDelayed(this, 100);
            }
        };
        ui.post(poll);
        File wav = new File(getCacheDir(), "export.wav");
        String title = p.name;
        new Thread(() -> {
            boolean ok = Native.exportSong(wav.getPath(), Project.PPQ, loop, p.beatsPerBar, notes, clips, ti, tf,
                    p.bpm, p.swing, reverb);
            Uri uri = null;
            String err = null;
            if (ok) {
                encoding[0] = true;
                ui.post(() -> msg.setText("Compactando em M4A…"));
                try {
                    uri = AudioFiles.wavToM4a(this, wav, title, f -> ui.post(() -> bar.setProgress(700 + (int) (f * 300))));
                } catch (Exception e) {
                    err = e.getMessage();
                }
            } else err = "cancelado";
            //noinspection ResultOfMethodCallIgnored
            wav.delete();
            Uri fu = uri;
            String fe = err;
            ui.post(() -> {
                dlg.dismiss();
                if (fu == null) {
                    Toast.makeText(this, "Exportação: " + fe, Toast.LENGTH_LONG).show();
                    return;
                }
                new AlertDialog.Builder(this).setTitle("Pronto!")
                        .setMessage("\"" + title + ".m4a\" está em Música/Groove.")
                        .setPositiveButton("Mandar…", (d, w) -> AudioFiles.share(this, fu, title))
                        .setNegativeButton("OK", null).show();
            });
        }).start();
    }
}
