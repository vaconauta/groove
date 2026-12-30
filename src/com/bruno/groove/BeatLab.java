package com.bruno.groove;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Aba CRIAR do DJ: batida própria (bateria, baixo, acordes, melodia) com os instrumentos do SoundFont, presa à
 * fase do deck seguido (andamento, sync e pausa junto). Gera por estilo, no tom da música, e harmoniza com a
 * música original compasso a compasso (lê baixo + harmonia pelos stems): a voz sempre cai certa na batida nova.
 * Os pads BATERIA e NOTAS tocam por cima e, com GRAVAR ligado, entram no laço quantizados em 1/16.
 */
final class BeatLab {
    static final int CH_DRUMS = 0, CH_BASS = 1, CH_CHORDS = 2, CH_LEAD = 3, CH_NOTES = 4;
    static final String[] PARTS = {"Bateria", "Baixo", "Acordes", "Melodia"};

    private final DjActivity a;
    private final Random rnd = new Random();

    int genre;
    int follow = 0;              // deck que dá o tempo (-1 = relógio próprio)
    boolean playing, harmonize = true, rec, adjustTempo = true;
    final boolean[] on = {true, true, true, false};
    float volume = 0.8f;
    int key = 21;                // Am até analisar
    String keySource = "";
    double mult = 1;
    int notesProgram = -1;       // som dos pads NOTAS (-1 = o da melodia do estilo)

    final float[][] grid = new float[BeatGen.ROWS][BeatGen.STEPS];
    private float[][] baseGrid = new float[BeatGen.ROWS][BeatGen.STEPS];
    private List<BeatGen.Note> extra = new ArrayList<>(), bass = new ArrayList<>(), chords = new ArrayList<>(),
            lead = new ArrayList<>(), recNotes = new ArrayList<>(), absBass, absChords;
    private boolean absFromStems;
    private Harmony.Chord[] loopChords;
    private boolean generated, busy;
    String status = "Escolha um estilo e toque em GERAR.";

    // UI
    private TextView statusView, playBtn, recBtn, harmBtn, tempoBtn;
    private final TextView[] followBtn = new TextView[3], partBtn = new TextView[4];
    private StepGrid editor;
    private int editBar;

    BeatLab(DjActivity a) {
        this.a = a;
        genre = a.prefs.getInt("beatGenre", 0);
        volume = a.prefs.getFloat("beatVol", 0.8f);
    }

    BeatGen.Genre g() { return BeatGen.GENRES[genre]; }

    int rowKey(int row) { return row == 5 ? g().perc : BeatGen.ROW_KEYS[row]; }

    // ───────────────────────── gerar ─────────────────────────

    /** Gera uma batida nova no estilo atual (analisa o tom/acordes da música seguida numa thread). */
    void generate() {
        if (busy) return;
        busy = true;
        status = "Analisando a música…";
        int gi = genre;
        DjWave.Deck dk = follow >= 0 ? a.decks[follow] : null;
        new Thread(() -> {
            Analysis an = analyze(dk, gi);
            a.ui.post(() -> {
                busy = false;
                build(gi, an);
            });
        }, "beatgen").start();
    }

    /** O que a música seguida diz: tom e acordes por compasso do padrão. */
    private static final class Analysis {
        int key = -1;
        String source = "";
        float[] barChroma, barEnergy; // por compasso do padrão
        int firstBar;                 // índice do 1º compasso (pode ser negativo: introdução antes do 1)
        double mult = 1;
        boolean fromStems;
    }

    private Analysis analyze(DjWave.Deck dk, int gi) {
        Analysis an = new Analysis();
        BeatGen.Genre G = BeatGen.GENRES[gi];
        if (dk == null || !dk.loaded() || dk.info.bpm <= 0) return an;
        double bd = dk.effBpm > 0 ? dk.effBpm : dk.info.bpm * dk.tempo, best = 9;
        for (double m : new double[]{0.5, 1, 2}) {
            double e = Math.abs(Math.log(G.bpm / (bd * m)));
            if (e < best) { best = e; an.mult = m; }
        }
        TrackStore.Info inf = dk.info;
        double ph0 = BeatGrid.phase(inf, 0), ph1 = BeatGrid.phase(inf, inf.frames);
        int j0 = (int) Math.floor(ph0 * an.mult / 4), j1 = (int) Math.ceil(ph1 * an.mult / 4);
        int n = Math.max(1, j1 - j0);
        double[] rg = new double[n * 2];
        for (int j = 0; j < n; j++) {
            rg[2 * j] = Math.max(0, BeatGrid.posAt(inf, 4.0 * (j0 + j) / an.mult));
            rg[2 * j + 1] = Math.min(inf.frames, BeatGrid.posAt(inf, 4.0 * (j0 + j + 1) / an.mult));
        }
        an.firstBar = j0;
        double sr = dk.srcRate();
        float[] ch;
        float[] en;
        if (dk.fullStems()) { // harmonia original: baixo (raiz) + outros (acordes) + um pouco da voz
            float[] b = Harmony.chroma(dk.stems[1], rg, sr), o = Harmony.chroma(dk.stems[2], rg, sr), v = Harmony.chroma(dk.stems[3], rg, sr);
            float[] eb = Harmony.energy(dk.stems[1], rg, sr), eo = Harmony.energy(dk.stems[2], rg, sr);
            ch = new float[b.length];
            en = new float[n];
            for (int i = 0; i < b.length; i++) ch[i] = 1.2f * b[i] + 1f * o[i] + 0.4f * v[i];
            for (int i = 0; i < n; i++) en[i] = eb[i] + eo[i];
            an.fromStems = true;
        } else {
            ch = Harmony.chroma(dk.handle, rg, sr);
            en = Harmony.energy(dk.handle, rg, sr);
        }
        an.barChroma = ch;
        an.barEnergy = en;
        int[] k = Harmony.key(Harmony.sum(ch, en));
        int shift = Math.round(a.prefs.getFloat("keyshift" + dk.index, 0));
        if (k[0] >= 0 && k[1] > 15) { an.key = k[0]; an.source = an.fromStems ? "harmonia (stems)" : "cromagrama"; }
        else if (inf.musicalKey >= 0) { an.key = inf.musicalKey; an.source = "análise da música"; }
        if (an.key >= 0 && shift != 0) {
            an.key = Harmony.shiftKey(an.key, shift);
            // o cromagrama foi lido sem o key shift do deck: gira junto
            float[] r = new float[ch.length];
            for (int i = 0; i < ch.length / 12; i++)
                for (int c = 0; c < 12; c++) r[i * 12 + Math.floorMod(c + shift, 12)] = ch[i * 12 + c];
            an.barChroma = r;
        }
        return an;
    }

    private void build(int gi, Analysis an) {
        BeatGen.Genre G = BeatGen.GENRES[gi];
        if (an.key >= 0) { key = an.key; keySource = an.source; }
        else { key = G.minor ? 21 : 0; keySource = "padrão do estilo"; }
        mult = an.mult;
        extra = BeatGen.drums(gi, rnd, grid);
        for (int r = 0; r < grid.length; r++) baseGrid[r] = grid[r].clone();
        int[] prog = BeatGen.progression(key, rnd);
        loopChords = new Harmony.Chord[4];
        for (int i = 0; i < 4; i++) loopChords[i] = Harmony.degree(key, prog[i]);
        bass = new ArrayList<>();
        chords = new ArrayList<>();
        lead = new ArrayList<>();
        int[] voi = {60};
        for (int bar = 0; bar < 4; bar++) {
            BeatGen.bassBar(gi, loopChords[bar], bar * 4, bass);
            int[] v = BeatGen.chordBar(gi, loopChords[bar], bar * 4, voi[0], chords);
            voi[0] = (v[0] + v[2]) / 2;
        }
        BeatGen.lead(key, loopChords, rnd, lead);
        // harmonizado com a música: um acorde por compasso, na fase do deck
        absBass = absChords = null;
        absFromStems = an.fromStems;
        if (an.barChroma != null && follow >= 0) {
            Harmony.Chord[] hc = Harmony.harmonize(key, an.barChroma, an.barEnergy, prog);
            absBass = new ArrayList<>();
            absChords = new ArrayList<>();
            int center = 60;
            for (int i = 0; i < hc.length; i++) {
                double start = 4.0 * (an.firstBar + i); // batidas do padrão
                BeatGen.bassBar(gi, hc[i], start, absBass);
                int[] v = BeatGen.chordBar(gi, hc[i], start, center, absChords);
                center = (v[0] + v[2]) / 2;
            }
        }
        generated = true;
        applyTempo();
        applyInstruments();
        publish();
        status = String.format(Locale.ROOT, "%s em %s (%s)%s · %s", G.name, Harmony.keyName(key), keySource,
                mult != 1 ? (mult < 1 ? " · meio-tempo" : " · tempo dobrado") : "",
                absBass != null && harmonize ? "acordes da música" : "progressão " + chordNames());
        refreshUi();
    }

    private String chordNames() {
        StringBuilder sb = new StringBuilder();
        if (loopChords != null) for (Harmony.Chord c : loopChords) sb.append(sb.length() > 0 ? "-" : "").append(c.name());
        return sb.toString();
    }

    /** Andamento: segue o deck; se o estilo pede outro andamento perto (±12%), leva o deck até ele com key lock. */
    private void applyTempo() {
        BeatGen.Genre G = g();
        if (follow < 0) { Native.beat(Native.BEAT_BPM, 0, 0, G.bpm); return; }
        DjWave.Deck dk = a.decks[follow];
        if (!adjustTempo || !dk.loaded() || dk.info.bpm <= 0) return;
        double t = G.bpm / (mult * dk.info.bpm);
        if (Math.abs(t - 1) <= 0.12 && !dk.has(Native.F_SYNC)) {
            Native.dj(Native.D_KEYLOCK, follow, 1);
            Native.djd(Native.D_TEMPO, follow, t);
        }
    }

    void applyInstruments() {
        BeatGen.Genre G = g();
        int kit = Native.findPreset(128, G.kit) >= 0 ? G.kit : 0;
        Native.beat(Native.BEAT_PRESET, CH_DRUMS, (128 << 8) | kit, 0);
        Native.beat(Native.BEAT_PRESET, CH_BASS, G.bass, 0);
        Native.beat(Native.BEAT_PRESET, CH_CHORDS, G.chords, 0);
        Native.beat(Native.BEAT_PRESET, CH_LEAD, G.lead, 0);
        Native.beat(Native.BEAT_PRESET, CH_NOTES, notesProgram >= 0 ? notesProgram : G.lead, 0);
        applyVolumes();
    }

    void applyVolumes() {
        float[] mix = {1f, 0.9f, 0.55f, 0.6f, 0.75f};
        for (int c = 0; c < mix.length; c++) Native.beat(Native.BEAT_VOL, c, 0, volume * mix[c]);
    }

    /** Monta os eventos e manda para o motor (troca no próximo pedaço de áudio, sem parar). */
    void publish() {
        if (!generated) return;
        BeatGen.Genre G = g();
        List<double[]> ev = new ArrayList<>();
        if (on[0]) {
            for (int r = 0; r < BeatGen.ROWS; r++)
                for (int s = 0; s < BeatGen.STEPS; s++)
                    if (grid[r][s] > 0) ev.add(new double[]{stepBeat(s, G.swing), 0.25, CH_DRUMS, rowKey(r), grid[r][s], 0});
            for (BeatGen.Note n : extra) ev.add(new double[]{n.beat, n.len, CH_DRUMS, n.key, n.vel, 0});
        }
        boolean abs = harmonize && absBass != null && follow >= 0;
        if (on[1]) for (BeatGen.Note n : bass) ev.add(new double[]{n.beat, n.len, CH_BASS, n.key, n.vel, 1});
        if (on[2]) for (BeatGen.Note n : chords) ev.add(new double[]{n.beat, n.len, CH_CHORDS, n.key, n.vel, 1});
        if (on[3]) for (BeatGen.Note n : lead) ev.add(new double[]{n.beat, n.len, CH_LEAD, n.key, n.vel, 0});
        for (BeatGen.Note n : recNotes) ev.add(new double[]{n.beat, n.len, CH_NOTES, n.key, n.vel, 0});
        if (abs) { // eventos absolutos ficam na fase do deck: batidas do padrão / mult
            if (on[1]) for (BeatGen.Note n : absBass) ev.add(new double[]{n.beat / mult, n.len / mult, CH_BASS, n.key, n.vel, 2});
            if (on[2]) for (BeatGen.Note n : absChords) ev.add(new double[]{n.beat / mult, n.len / mult, CH_CHORDS, n.key, n.vel, 2});
        }
        double[] flat = new double[ev.size() * 7];
        for (int i = 0; i < ev.size(); i++) System.arraycopy(ev.get(i), 0, flat, i * 7, 6);
        Native.beatPattern(flat, 16, mult);
    }

    private static double stepBeat(int s, float swing) {
        double b = s / 4.0;
        return s % 4 == 2 ? Math.floor(b) + swing : b;
    }

    // ───────────────────────── tocar ─────────────────────────

    void setPlaying(boolean p) {
        if (p && !generated) { generate(); pendingPlay = true; return; }
        playing = p;
        Native.beat(Native.BEAT_FOLLOW, 0, follow, 0);
        Native.beat(Native.BEAT_PLAY, 0, p ? 1 : 0, 0);
        refreshUi();
    }

    private boolean pendingPlay;

    void setFollow(int d) {
        follow = d;
        Native.beat(Native.BEAT_FOLLOW, 0, d, 0);
        if (generated) generate(); // tom/andamento mudam com a música seguida
        refreshUi();
    }

    /** Remix de um toque: só a voz do deck d por cima de uma batida nova no tom e nos acordes da música. */
    void voiceRemix(int d) {
        DjWave.Deck dk = a.decks[d];
        if (!dk.loaded()) { Toast.makeText(a, "Carregue uma música no deck " + (d == 0 ? "A" : "B"), Toast.LENGTH_SHORT).show(); return; }
        if (dk.stems == null && !StemService.queued(dk.song.key())) a.startStems(dk.song);
        a.pads.setStems(d, new float[]{0, 0, 0, 1}); // vale assim que os stems ligarem (antes disso toca a mistura)
        follow = d;
        harmonize = true;
        on[0] = on[1] = on[2] = true;
        on[3] = false; // a melodia gerada brigaria com a voz
        Native.beat(Native.BEAT_FOLLOW, 0, d, 0);
        pendingPlay = true;
        generate();
        if (!dk.playing()) Native.dj(Native.D_PLAY, d, 1);
        a.autoFader(d, 1);
    }

    // ───────────────────────── pads ─────────────────────────

    private final double[] noteStart = new double[8];

    private double patternPhase() {
        double[] st = Native.beatState();
        return st[0] * mult;
    }

    void padDrum(int row, boolean down) {
        int k = rowKey(row);
        if (!down) { Native.beat(Native.BEAT_OFF, CH_DRUMS, k, 0); return; }
        Native.beat(Native.BEAT_ON, CH_DRUMS, k, 0.9f);
        if (rec && playing && generated) {
            int s = (int) Math.round(patternPhase() * 4);
            s = Math.floorMod(s, BeatGen.STEPS);
            grid[row][s] = 0.9f;
            publish();
            if (editor != null) editor.invalidate();
        }
    }

    /** Nota do pad i: escala do tom atual a partir da tônica (graus 1..8). */
    int padNote(int i) {
        int[] sc = Harmony.minor(key) ? Harmony.SCALE_MINOR : Harmony.SCALE_MAJOR;
        int tonic = Harmony.near(Harmony.root(key), 62);
        return tonic + (i < 7 ? sc[i] : 12);
    }

    String padNoteName(int i) {
        return Harmony.NAMES[Math.floorMod(padNote(i), 12)];
    }

    void padNote(int i, boolean down) {
        int k = padNote(i);
        if (down) {
            Native.beat(Native.BEAT_ON, CH_NOTES, k, 0.85f);
            noteStart[i] = patternPhase();
        } else {
            Native.beat(Native.BEAT_OFF, CH_NOTES, k, 0);
            if (rec && playing && generated) {
                double st = Math.round(noteStart[i] * 4) / 4.0, len = Math.max(0.25, Math.round((patternPhase() - noteStart[i]) * 4) / 4.0);
                recNotes.add(new BeatGen.Note(Math.floorMod((long) Math.round(st * 4), 64) / 4.0, Math.min(len, 8), k, 0.8f));
                publish();
            }
        }
    }

    void clearRecording() {
        recNotes.clear();
        for (int r = 0; r < grid.length; r++) grid[r] = baseGrid[r].clone();
        publish();
        if (editor != null) editor.invalidate();
    }

    // ───────────────────────── ciclo (~60 fps) ─────────────────────────

    private int frame;

    void tick() {
        if (pendingPlay && generated && !busy) { pendingPlay = false; setPlaying(true); }
        // stems acabaram de ficar completos: refaz a harmonia com baixo + harmonia separados (mais certeira)
        if (generated && !busy && harmonize && follow >= 0 && absBass != null && !absFromStems && a.decks[follow].fullStems()) {
            absFromStems = true;
            regenHarmony();
        }
        if (++frame % 4 == 0 && editor != null && editor.isShown()) editor.invalidate();
        if (frame % 15 == 0 && statusView != null) {
            String s = status;
            if (playing) {
                double[] st = Native.beatState();
                s += String.format(Locale.ROOT, "\n▶ %.0f BPM · compasso %d", st[1] * mult, (int) Math.floorMod((long) Math.floor(st[0] * mult / 4), 4) + 1);
            }
            if (!s.contentEquals(statusView.getText())) statusView.setText(s);
        }
    }

    /** Refaz só os acordes harmonizados (mantém bateria e gravação). */
    private void regenHarmony() {
        DjWave.Deck dk = a.decks[follow];
        int gi = genre;
        busy = true;
        new Thread(() -> {
            Analysis an = analyze(dk, gi);
            a.ui.post(() -> {
                busy = false;
                if (an.barChroma == null || an.key < 0) return;
                int[] prog = new int[]{0, 5, 3, 4};
                Harmony.Chord[] hc = Harmony.harmonize(key, an.barChroma, an.barEnergy, prog);
                absBass = new ArrayList<>();
                absChords = new ArrayList<>();
                int center = 60;
                for (int i = 0; i < hc.length; i++) {
                    double start = 4.0 * (an.firstBar + i);
                    BeatGen.bassBar(gi, hc[i], start, absBass);
                    int[] v = BeatGen.chordBar(gi, hc[i], start, center, absChords);
                    center = (v[0] + v[2]) / 2;
                }
                publish();
                status = status.replace("acordes da música", "acordes da música (stems)");
            });
        }, "beatharm").start();
    }

    // ───────────────────────── UI: aba CRIAR ─────────────────────────

    View buildPanel() {
        Ui u = a.u;
        ScrollView sv = new ScrollView(a);
        LinearLayout col = u.col();
        col.setBackground(u.round(Views.CARD, 14));
        col.setPadding(u.dp(8), u.dp(6), u.dp(8), u.dp(8));
        sv.addView(col);

        col.addView(u.text("REMIX DE UM TOQUE", 10, Views.MUTED, true));
        for (int d = 0; d < 2; d++) {
            int dd = d;
            TextView b = u.chip(d == 0 ? "🎤 Voz de A + batida nova" : "🎤 Voz de B + batida nova", v -> voiceRemix(dd));
            b.setTextSize(11);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.topMargin = u.dp(4);
            col.addView(b, lp);
        }

        TextView sh = u.text("ESTILO", 10, Views.MUTED, true);
        sh.setPadding(0, u.dp(10), 0, u.dp(2));
        col.addView(sh);
        FlowLayout gf = new FlowLayout(a, u.dp(5));
        TextView[] gb = new TextView[BeatGen.GENRES.length];
        for (int i = 0; i < gb.length; i++) {
            int k = i;
            gb[i] = u.chip(BeatGen.GENRES[i].name, v -> {
                genre = k;
                a.prefs.edit().putInt("beatGenre", k).apply();
                for (int j = 0; j < gb.length; j++) u.setChip(gb[j], j == k);
                generate();
            });
            gb[i].setTextSize(11);
            u.setChip(gb[i], i == genre);
            gf.addView(gb[i]);
        }
        col.addView(gf);

        TextView gen = u.chip("✨  GERAR BATIDA", v -> generate());
        u.setChip(gen, true);
        gen.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(-1, u.dp(40));
        glp.topMargin = u.dp(6);
        col.addView(gen, glp);
        playBtn = u.chip("▶  Tocar", v -> setPlaying(!playing));
        playBtn.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-1, -2);
        plp.topMargin = u.dp(4);
        col.addView(playBtn, plp);

        TextView fh = u.text("TEMPO DE QUEM", 10, Views.MUTED, true);
        fh.setPadding(0, u.dp(10), 0, u.dp(2));
        col.addView(fh);
        LinearLayout fr = u.row();
        String[] fl = {"Deck A", "Deck B", "Próprio"};
        int[] fv = {0, 1, -1};
        for (int i = 0; i < 3; i++) {
            int k = i;
            followBtn[i] = u.chip(fl[i], v -> setFollow(fv[k]));
            followBtn[i].setTextSize(11);
            fr.addView(followBtn[i], new LinearLayout.LayoutParams(0, -2, 1f));
        }
        col.addView(fr);

        TextView ph = u.text("PARTES", 10, Views.MUTED, true);
        ph.setPadding(0, u.dp(10), 0, u.dp(2));
        col.addView(ph);
        FlowLayout pf = new FlowLayout(a, u.dp(5));
        for (int i = 0; i < 4; i++) {
            int k = i;
            partBtn[i] = u.chip(PARTS[i], v -> { on[k] = !on[k]; publish(); refreshUi(); });
            partBtn[i].setTextSize(11);
            pf.addView(partBtn[i]);
        }
        col.addView(pf);
        FlowLayout of = new FlowLayout(a, u.dp(5));
        harmBtn = u.chip("Acordes da música", v -> { harmonize = !harmonize; publish(); refreshUi(); });
        tempoBtn = u.chip("Andamento do estilo", v -> { adjustTempo = !adjustTempo; if (adjustTempo) applyTempo(); refreshUi(); });
        harmBtn.setTextSize(11);
        tempoBtn.setTextSize(11);
        of.addView(harmBtn);
        of.addView(tempoBtn);
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(-1, -2);
        olp.topMargin = u.dp(4);
        col.addView(of, olp);

        TextView vh = u.text("VOLUME DA BATIDA", 10, Views.MUTED, true);
        vh.setPadding(0, u.dp(10), 0, u.dp(2));
        col.addView(vh);
        col.addView(u.seek(100, (int) (volume * 100), new Ui.OnSeek() {
            @Override public void changed(int v) { volume = v / 100f; applyVolumes(); }
            @Override public void done(int v) { a.prefs.edit().putFloat("beatVol", volume).apply(); }
        }));

        TextView rh = u.text("PADS (modos BATERIA e NOTAS nos decks)", 10, Views.MUTED, true);
        rh.setPadding(0, u.dp(10), 0, u.dp(2));
        col.addView(rh);
        LinearLayout rr = u.row();
        recBtn = u.chip("● Gravar", v -> { rec = !rec; refreshUi(); });
        recBtn.setTextSize(11);
        TextView clr = u.chip("Limpar", v -> clearRecording());
        clr.setTextSize(11);
        rr.addView(recBtn, new LinearLayout.LayoutParams(0, -2, 1f));
        rr.addView(clr, new LinearLayout.LayoutParams(0, -2, 1f));
        col.addView(rr);
        FlowLayout ef = new FlowLayout(a, u.dp(5));
        TextView ed = u.chip("Editar passos", v -> openEditor());
        TextView snd = u.chip("Som das notas", v -> u.pickInstrument(a, false, (bank, prog) -> {
            notesProgram = (bank << 8) | prog;
            Native.beat(Native.BEAT_PRESET, CH_NOTES, notesProgram, 0);
        }));
        ed.setTextSize(11);
        snd.setTextSize(11);
        ef.addView(ed);
        ef.addView(snd);
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(-1, -2);
        elp.topMargin = u.dp(4);
        col.addView(ef, elp);

        statusView = u.text(status, 12, Views.TEXT, false);
        statusView.setPadding(0, u.dp(10), 0, 0);
        col.addView(statusView);
        refreshUi();
        return sv;
    }

    void refreshUi() {
        Ui u = a.u;
        if (playBtn == null) return;
        playBtn.setText(playing ? "■  Parar batida" : "▶  Tocar batida");
        u.setChip(playBtn, playing);
        int[] fv = {0, 1, -1};
        for (int i = 0; i < 3; i++) u.setChip(followBtn[i], follow == fv[i]);
        for (int i = 0; i < 4; i++) u.setChip(partBtn[i], on[i]);
        u.setChip(harmBtn, harmonize);
        u.setChip(tempoBtn, adjustTempo);
        u.setChip(recBtn, rec);
        recBtn.setText(rec ? "● GRAVANDO" : "● Gravar");
        if (statusView != null) statusView.setText(status);
        a.pads.refresh();
    }

    // ───────────────────────── editor de passos (tela cheia) ─────────────────────────

    private void openEditor() {
        if (!generated) { Toast.makeText(a, "Gere uma batida primeiro", Toast.LENGTH_SHORT).show(); return; }
        Ui u = a.u;
        LinearLayout col = u.col();
        col.setBackgroundColor(Views.BG);
        col.setPadding(u.dp(10), u.dp(8), u.dp(10), u.dp(8));
        LinearLayout top = u.row();
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = u.text("Passos · " + g().name, 15, Views.TEXT, true);
        top.addView(t, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView[] bars = new TextView[5];
        String[] bl = {"1", "2", "3", "4", "Todos"};
        for (int i = 0; i < 5; i++) {
            int k = i;
            bars[i] = u.chip(bl[i], v -> {
                editBar = k;
                for (int j = 0; j < 5; j++) u.setChip(bars[j], j == k);
                editor.invalidate();
            });
            bars[i].setTextSize(11);
            u.setChip(bars[i], i == editBar);
            top.addView(bars[i], u.gap(4));
        }
        TextView close = u.chip("Fechar", v -> a.hideOverlay());
        top.addView(close);
        col.addView(top);
        TextView hint = u.text("Toque para ligar/desligar. \"Todos\" muda os 4 compassos de uma vez. Segure para acento.", 11, Views.MUTED, false);
        hint.setPadding(0, u.dp(4), 0, u.dp(6));
        col.addView(hint);
        editor = new StepGrid(a);
        col.addView(editor, new LinearLayout.LayoutParams(-1, 0, 1f));
        a.showOverlay(col);
    }

    /** Grade 8 linhas × 16 passos do compasso escolhido, com a agulha. */
    private final class StepGrid extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private long downAt;
        private int downRow = -1, downStep = -1;

        StepGrid(Context c) {
            super(c);
        }

        private float labelW() { return a.u.dp(78); }

        @Override protected void onDraw(Canvas c) {
            int rows = BeatGen.ROWS;
            float lw = labelW(), w = getWidth() - lw, h = getHeight();
            float cw = w / 16f, rh = h / rows;
            int bar = editBar == 4 ? 0 : editBar;
            double ph = playing ? Math.floorMod((long) Math.floor(patternPhase() * 4), 64) : -1;
            p.setTextSize(a.u.dp(12));
            for (int row = 0; row < rows; row++) {
                p.setColor(Views.MUTED);
                c.drawText(BeatGen.ROW_NAMES[row], 0, row * rh + rh * 0.62f, p);
                for (int s = 0; s < 16; s++) {
                    float x = lw + s * cw, y = row * rh;
                    r.set(x + 2, y + 2, x + cw - 2, y + rh - 2);
                    float v = grid[row][bar * 16 + s];
                    int base = s % 4 == 0 ? Views.LINE : Views.CARD2;
                    p.setColor(v > 0 ? (v > 0.8f ? Views.CORAL : Views.ACCENT) : base);
                    if (v > 0 && v <= 0.8f) p.setAlpha(110 + (int) (145 * v));
                    c.drawRoundRect(r, 6, 6, p);
                    p.setAlpha(255);
                    if (ph >= 0 && (editBar == 4 ? (int) ph % 16 == s : (int) ph == bar * 16 + s)) {
                        p.setColor(0x55FFFFFF);
                        c.drawRoundRect(r, 6, 6, p);
                    }
                }
            }
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            float lw = labelW();
            int row = (int) (e.getY() / (getHeight() / (float) BeatGen.ROWS));
            int s = (int) ((e.getX() - lw) / ((getWidth() - lw) / 16f));
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                if (row < 0 || row >= BeatGen.ROWS || s < 0 || s >= 16) return false;
                downAt = android.os.SystemClock.uptimeMillis();
                downRow = row;
                downStep = s;
                return true;
            }
            if (e.getActionMasked() == MotionEvent.ACTION_UP && downRow >= 0) {
                boolean accent = android.os.SystemClock.uptimeMillis() - downAt > 350;
                int bar = editBar == 4 ? 0 : editBar;
                float cur = grid[downRow][bar * 16 + downStep];
                float nv = accent ? 1f : (cur > 0 ? 0 : 0.75f);
                for (int b = 0; b < 4; b++) if (editBar == 4 || b == editBar) grid[downRow][b * 16 + downStep] = nv;
                if (downRow == 3) extra.clear(); // mexeu no chimbal: tira os rolos automáticos
                publish();
                invalidate();
                downRow = -1;
                return true;
            }
            return true;
        }
    }
}
