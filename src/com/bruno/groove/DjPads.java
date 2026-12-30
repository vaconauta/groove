package com.bruno.groove;

import android.app.AlertDialog;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Pads dos decks (6 modos) + painel de efeitos XY + sampler.
 * Cada pad diz o que faz (título + legenda) e tem cor por família, para ser autoexplicativo.
 */
final class DjPads {
    static final int CUES = 0, ROLL = 1, FX = 2, SAMPLER = 3, STEMS = 4, JUMP = 5, DRUMS = 6, NOTES = 7;
    private static final int C_DRUMS = 0xFFE4683C, C_NOTES = 0xFF6FC3E8;
    private static final int C_ROLL = 0xFF7FA7E8, C_FX = 0xFFC98BE0, C_SAMPLER = 0xFF9AD16B, C_JUMP = 0xFFF0A23B;
    private static final int[] STEM_COLORS = {0xFFE4683C, 0xFF3F7BE0, 0xFF9AD16B, 0xFFF0A23B}; // bateria, baixo, outros, voz

    private final DjActivity a;
    /** Modo em que cada pad foi pressionado: a soltura age no modo do toque, mesmo que a aba mude antes. */
    private final int[][] pressMode = new int[2][8];

    DjPads(DjActivity a) {
        this.a = a;
        for (int[] row : pressMode) java.util.Arrays.fill(row, -1);
    }

    // ───────────────────────── rótulos ─────────────────────────

    // em batidas: "1/16" = semicolcheia (1/4 de batida) … "8" = 8 compassos
    private static final float[] ROLLS = {0.25f, 0.5f, 1, 2, 4, 8, 16, 32};
    private static final String[] ROLL_NAMES = {"1/16", "1/8", "1/4", "1/2", "1", "2", "4", "8"};
    private static final float[] JUMPS = {-16, -4, -1, -0.5f, 0.5f, 1, 4, 16};

    /** Receitas de efeito dos pads FX: {título, legenda}. */
    private static final String[][] FX_PADS = {
        {"Build-up", "sobe por 8 batidas"}, {"Eco de saída", "segure e baixe o fader"},
        {"Freio", "vinil desligando"}, {"Spinback", "puxa o disco p/ trás"},
        {"Stutter", "picota em 1/8"}, {"Jato", "flanger no tempo"},
        {"Rádio velho", "som de AM"}, {"Afundar", "tira os agudos"},
    };

    /** Sons padrão do sampler: {título, legenda, tipo, a, b, c}. tipo: s = sintetizado, f = SoundFont. */
    static final String[][] SAMPLES = {
        {"Air horn", "a corneta do baile", "s", "0"}, {"Sirene", "dub siren", "s", "1"},
        {"Laser", "pew pew", "s", "2"}, {"Riser", "prepara a virada", "s", "3"},
        {"Impacto", "o drop chegou", "s", "4"}, {"Palmas", "clap", "f", "128", "0", "39", "1.2"},
        {"Prato", "crash", "f", "128", "0", "49", "2.5"}, {"Bumbo", "kick", "f", "128", "0", "36", "1"},
    };
    final String[] sampleName = new String[8], sampleSub = new String[8];

    void refresh() {
        for (int d = 0; d < 2; d++) {
            DjActivity.DeckUi k = a.dui[d];
            if (k == null || k.padGrid == null) continue;
            for (int i = 0; i < k.padTabs.getChildCount(); i++) {
                TextView t = (TextView) k.padTabs.getChildAt(i);
                boolean on = i == k.padMode;
                t.setBackground(a.u.round(on ? modeColor(i) : Views.CARD2, 8));
                t.setTextColor(on ? Views.ON_ACCENT : Views.MUTED);
            }
            label(d);
            k.padGrid.invalidate();
        }
    }

    private static int modeColor(int m) {
        switch (m) {
            case CUES: return Views.CORAL;
            case ROLL: return C_ROLL;
            case FX: return C_FX;
            case SAMPLER: return C_SAMPLER;
            case STEMS: return 0xFFE8D06F;
            case DRUMS: return C_DRUMS;
            case NOTES: return C_NOTES;
            default: return C_JUMP;
        }
    }

    private void label(int d) {
        DjActivity.DeckUi k = a.dui[d];
        DjWave.Deck dk = a.decks[d];
        DjViews.Pads g = k.padGrid;
        for (int i = 0; i < 8; i++) { g.lit[i] = false; g.dim[i] = false; g.sub[i] = ""; }
        switch (k.padMode) {
            case CUES:
                for (int i = 0; i < 8; i++) {
                    double h = dk.info != null ? dk.info.hot[i] : -1;
                    g.color[i] = DjWave.HOT_COLORS[i];
                    if (h < 0) {
                        g.title[i] = "+ " + (i + 1);
                        g.sub[i] = dk.loaded() ? "marcar aqui" : "";
                        g.dim[i] = true;
                    } else {
                        int s = (int) (h / dk.srcRate());
                        g.title[i] = String.valueOf(i + 1);
                        g.sub[i] = s / 60 + ":" + String.format(java.util.Locale.ROOT, "%02d", s % 60) + " · segure apaga";
                    }
                }
                break;
            case ROLL:
                for (int i = 0; i < 8; i++) {
                    g.color[i] = C_ROLL;
                    g.title[i] = ROLL_NAMES[i];
                    g.sub[i] = i < 4 ? "stutter" : (i == 4 ? "compasso" : "compassos");
                }
                break;
            case FX:
                for (int i = 0; i < 8; i++) {
                    g.color[i] = i < 2 ? 0xFFE07FA0 : (i < 4 ? 0xFFE4683C : C_FX);
                    g.title[i] = FX_PADS[i][0];
                    g.sub[i] = FX_PADS[i][1];
                }
                break;
            case SAMPLER:
                for (int i = 0; i < 8; i++) {
                    g.color[i] = C_SAMPLER;
                    g.title[i] = sampleName[i] == null ? SAMPLES[i][0] : sampleName[i];
                    g.sub[i] = (sampleSub[i] == null ? SAMPLES[i][1] : sampleSub[i]);
                }
                break;
            case STEMS:
                if (dk.stems == null) {
                    boolean busy = dk.song != null && StemService.queued(dk.song.key());
                    for (int i = 0; i < 8; i++) { g.title[i] = ""; g.dim[i] = true; g.color[i] = 0xFFE8D06F; }
                    g.dim[0] = !dk.loaded();
                    g.title[0] = busy ? "Separando…" : "Separar";
                    g.sub[0] = busy ? (int) (StemService.progress * 100) + "%" : (dk.loaded() ? "voz · bateria · baixo" : "carregue uma música");
                    g.dim[1] = g.dim[2] = g.dim[3] = true;
                    g.title[4] = "Acapella"; g.title[5] = "Instrumental"; g.title[6] = "Só batida"; g.title[7] = "Tudo";
                } else {
                    String[] names = {"Voz", "Bateria", "Baixo", "Outros"};
                    int[] stemIdx = {3, 0, 1, 2};
                    for (int i = 0; i < 4; i++) {
                        g.color[i] = STEM_COLORS[stemIdx[i]];
                        g.title[i] = names[i];
                        boolean on = stemGain[d][stemIdx[i]] > 0.5f;
                        g.sub[i] = on ? "ligado · toque tira" : "desligado";
                        g.lit[i] = on;
                    }
                    String[][] combos = {{"Acapella", "só a voz"}, {"Instrumental", "sem a voz"}, {"Só batida", "bateria + baixo"}, {"Tudo", "volta ao normal"}};
                    for (int i = 0; i < 4; i++) {
                        g.color[4 + i] = 0xFFE8D06F;
                        g.title[4 + i] = combos[i][0];
                        g.sub[4 + i] = combos[i][1];
                    }
                }
                break;
            case DRUMS: {
                BeatLab b = a.beatLab;
                for (int i = 0; i < 8; i++) {
                    g.color[i] = i == 0 ? C_DRUMS : (i < 3 ? 0xFFE8A04F : (i < 5 ? 0xFFE8D06F : 0xFFC98BE0));
                    g.title[i] = BeatGen.ROW_NAMES[i];
                    g.sub[i] = b.rec ? "grava no laço" : (b.playing ? "por cima da batida" : "toque livre");
                }
                break;
            }
            case NOTES: {
                BeatLab b = a.beatLab;
                for (int i = 0; i < 8; i++) {
                    g.color[i] = i == 0 || i == 7 ? C_NOTES : 0xFF8FB8D8;
                    g.title[i] = b.padNoteName(i) + (i == 7 ? "'" : "");
                    g.sub[i] = i == 0 ? "tônica · " + Harmony.keyName(b.key) : (b.rec ? "grava no laço" : "grau " + (i + 1));
                }
                break;
            }
            case JUMP:
                for (int i = 0; i < 8; i++) {
                    g.color[i] = C_JUMP;
                    float v = JUMPS[i];
                    g.title[i] = (v > 0 ? "+" : "−") + (Math.abs(v) == 0.5f ? "½" : String.valueOf((int) Math.abs(v)));
                    g.sub[i] = Math.abs(v) <= 1 ? "batida" : (Math.abs(v) == 4 ? "1 compasso" : "4 compassos");
                }
                break;
        }
    }

    /** ~20 fps: acende o que está ativo (rolls, sampler tocando, animação do build-up). */
    void tick() {
        for (int d = 0; d < 2; d++) {
            DjActivity.DeckUi k = a.dui[d];
            if (k == null || !k.showPads) continue;
            DjViews.Pads g = k.padGrid;
            boolean changed = false;
            if (k.padMode == SAMPLER) {
                for (int i = 0; i < 8; i++) {
                    boolean on = (a.samplerMask & (1 << i)) != 0;
                    if (g.lit[i] != on) { g.lit[i] = on; changed = true; }
                }
            } else if (k.padMode == STEMS && a.decks[d].stems == null && StemService.runningKey != null) {
                label(d);
                changed = true;
            } else if (k.padMode == FX) {
                boolean on = buildDeck == d;
                if (g.lit[0] != on) { g.lit[0] = on; changed = true; }
            }
            if (changed) g.invalidate();
        }
        if (buildDeck >= 0) buildUp();
    }

    // ───────────────────────── toques ─────────────────────────

    private final float[][] stemGain = {{1, 1, 1, 1}, {1, 1, 1, 1}};

    /** Cópia do estado dos stems do deck (o motor zera no load; a UI precisa acompanhar). */
    float[] stemsOf(int d) {
        return stemGain[d].clone();
    }

    /** Nova faixa no deck: o motor volta todos os stems a 100%, a UI também. */
    void resetStems(int d) {
        for (int k = 0; k < 4; k++) stemGain[d][k] = 1;
        label(d);
        if (a.dui[d] != null && a.dui[d].padGrid != null) a.dui[d].padGrid.invalidate();
    }

    /** Nova faixa no deck: desliga os FX para o eco/filtro da anterior não vazar na próxima. */
    void fxReset(int d) {
        Native.dj(Native.M_FX_OFF, d);
        if (buildDeck == d) buildDeck = -1;
        if (xy != null && xyTarget == d && xy.latched) { xy.latched = false; paintXy(); }
        if (a.dui[d] != null && a.dui[d].padGrid != null) a.dui[d].padGrid.invalidate();
    }

    void down(int d, int i) {
        DjWave.Deck dk = a.decks[d];
        pressMode[d][i] = a.dui[d].padMode;
        switch (a.dui[d].padMode) {
            case CUES: {
                if (!dk.loaded()) return;
                if (dk.info.hot[i] < 0) {
                    dk.info.hot[i] = a.quantize ? dk.quantized(dk.pos) : dk.pos;
                    TrackStore.save(a, dk.info);
                    label(d);
                } else Native.dj(Native.D_JUMP, d, 1, 0, 0, dk.info.hot[i]);
                break;
            }
            case ROLL:
                Native.dj(Native.D_ROLL, d, 0, ROLLS[i], 0, 0);
                break;
            case FX:
                fxDown(d, i);
                break;
            case SAMPLER:
                Native.dj(Native.S_TRIGGER, 0, i);
                break;
            case STEMS:
                stemPad(d, i);
                break;
            case JUMP:
                Native.dj(Native.D_BEATJUMP, d, 0, JUMPS[i], 0, 0);
                break;
            case DRUMS: a.beatLab.padDrum(i, true); break;
            case NOTES: a.beatLab.padNote(i, true); break;
        }
    }

    void up(int d, int i) {
        int m = pressMode[d][i];
        if (m < 0) return; // soltura sem toque registrado (ex.: já solto ao trocar de aba)
        pressMode[d][i] = -1;
        switch (m) {
            case ROLL: Native.dj(Native.D_ROLL, d, 0, 0, 0, 0); break;
            case FX: fxUp(d, i); break;
            case DRUMS: a.beatLab.padDrum(i, false); break;
            case NOTES: a.beatLab.padNote(i, false); break;
        }
    }

    /** Troca o modo dos pads soltando o que estiver pressionado (senão um roll fica preso). */
    void setMode(int d, int m) {
        releasePads(d);
        a.dui[d].padMode = m;
        a.prefs.edit().putInt("padMode" + d, m).apply();
        refresh();
    }

    /** Solta qualquer pad pressionado (troca de modo, carga/ejacção de faixa). */
    void releasePads(int d) {
        for (int i = 0; i < 8; i++) up(d, i);
    }

    void longPress(int d, int i) {
        DjWave.Deck dk = a.decks[d];
        int m = pressMode[d][i] >= 0 ? pressMode[d][i] : a.dui[d].padMode;
        pressMode[d][i] = -1;
        switch (m) {
            case CUES:
                if (dk.info != null && dk.info.hot[i] >= 0) {
                    dk.info.hot[i] = -1;
                    TrackStore.save(a, dk.info);
                    label(d);
                    a.dui[d].padGrid.invalidate();
                    Toast.makeText(a, "Hot cue " + (i + 1) + " apagado", Toast.LENGTH_SHORT).show();
                }
                break;
            case ROLL: Native.dj(Native.D_ROLL, d, 0, 0, 0, 0); break;
            case FX: fxUp(d, i); break;
            case SAMPLER: assignSample(d, i); break;
        }
    }

    /** Ganho dos 4 stems (bateria, baixo, outros, voz) vindo da automação; mantém os pads acesos certos. */
    void setStems(int d, float[] g) {
        for (int k = 0; k < 4; k++) {
            stemGain[d][k] = g[k];
            Native.dj(Native.D_STEM, d, k, g[k], 0, 0);
        }
        label(d);
        a.dui[d].padGrid.invalidate();
    }

    private void stemPad(int d, int i) {
        DjWave.Deck dk = a.decks[d];
        if (dk.stems == null) {
            if (i == 0 && dk.loaded()) a.startStems(dk.song);
            else if (dk.loaded()) Toast.makeText(a, "Primeiro separe os stems (pad \"Separar\")", Toast.LENGTH_SHORT).show();
            return;
        }
        float[] g = stemGain[d];
        int[] map = {3, 0, 1, 2};
        if (i < 4) g[map[i]] = g[map[i]] > 0.5f ? 0 : 1;
        else if (i == 4) { g[0] = 0; g[1] = 0; g[2] = 0; g[3] = 1; }
        else if (i == 5) { g[0] = 1; g[1] = 1; g[2] = 1; g[3] = 0; }
        else if (i == 6) { g[0] = 1; g[1] = 1; g[2] = 0; g[3] = 0; }
        else { g[0] = 1; g[1] = 1; g[2] = 1; g[3] = 1; }
        for (int s = 0; s < 4; s++) Native.dj(Native.D_STEM, d, s, g[s], 0, 0);
        label(d);
        a.dui[d].padGrid.invalidate();
    }

    // ───────────────────────── receitas de efeito (pads FX) ─────────────────────────

    private int buildDeck = -1;
    private long buildStart;

    private void fx(int target, int type, boolean on, float x, float y) {
        Native.dj(Native.M_FX, target, type, x, y, on ? 1 : 0);
    }

    private void fxDown(int d, int i) {
        switch (i) {
            case 0: buildDeck = d; buildStart = SystemClock.uptimeMillis(); buildUp(); break;
            case 1: fx(d, Native.FX_ECHO, true, 0.4f, 0.85f); break;                  // eco de 1/2 batida, cauda longa
            case 2: Native.dj(Native.D_BRAKE, d, 0, 1, 0, 0); break;                  // freio em 1 batida
            case 3: Native.dj(Native.D_SPINBACK, d, 0, 0.7f, 0, 0); break;
            case 4: fx(d, Native.FX_GATE, true, 0.25f, 0.95f); break;                // 1/8
            case 5: fx(d, Native.FX_FLANGER, true, 0.5f, 0.8f); break;
            case 6:
                fx(d, Native.FX_CRUSH, true, 0.35f, 0.45f);
                fx(d, Native.FX_FILTER, true, 0.62f, 0.55f);                          // passa-altas leve = rádio
                break;
            case 7: fx(d, Native.FX_FILTER, true, 0.18f, 0.5f); break;               // passa-baixas: "afunda"
        }
    }

    private void fxUp(int d, int i) {
        switch (i) {
            case 0:
                buildDeck = -1;
                fx(d, Native.FX_FILTER, false, 0.5f, 0.4f);
                fx(d, Native.FX_ECHO, false, 0.2f, 0.4f);
                fx(d, Native.FX_NOISE, false, 0, 0);
                break;
            case 1: fx(d, Native.FX_ECHO, false, 0.4f, 0.85f); break; // a cauda continua sozinha
            case 4: fx(d, Native.FX_GATE, false, 0.25f, 0.95f); break;
            case 5: fx(d, Native.FX_FLANGER, false, 0.5f, 0.8f); break;
            case 6: fx(d, Native.FX_CRUSH, false, 0, 0); fx(d, Native.FX_FILTER, false, 0.5f, 0.5f); break;
            case 7: fx(d, Native.FX_FILTER, false, 0.5f, 0.5f); break;
        }
    }

    /** Build-up: em 8 batidas o filtro abre por baixo, o eco encurta e o ruído sobe. */
    private void buildUp() {
        int d = buildDeck;
        double bpm = a.decks[d].effBpm > 0 ? a.decks[d].effBpm : 120;
        double beats = (SystemClock.uptimeMillis() - buildStart) / 60000.0 * bpm;
        float t = (float) Math.min(1, beats / 8);
        fx(d, Native.FX_FILTER, true, 0.5f + 0.42f * t, 0.35f + 0.4f * t);
        fx(d, Native.FX_ECHO, true, 0.4f - 0.3f * t, 0.25f + 0.55f * t);
        fx(d, Native.FX_NOISE, true, t, 0.15f + 0.7f * t);
    }

    // ───────────────────────── sampler ─────────────────────────

    private static boolean samplerReady;

    void initSampler() {
        try {
            JSONArray custom = new JSONArray(a.prefs.getString("sampler", "[]"));
            for (int i = 0; i < 8; i++) {
                JSONObject o = custom.optJSONObject(i);
                if (o != null && o.has("name")) { sampleName[i] = o.getString("name"); sampleSub[i] = o.optString("sub"); }
            }
        } catch (Exception ignored) {
        }
        if (samplerReady) return;
        samplerReady = true;
        new Thread(() -> {
            for (int i = 0; i < 8; i++) loadSample(i, slotDef(i));
        }).start();
    }

    private String[] slotDef(int i) {
        try {
            JSONArray custom = new JSONArray(a.prefs.getString("sampler", "[]"));
            JSONObject o = custom.optJSONObject(i);
            if (o != null && o.has("def")) {
                JSONArray d = o.getJSONArray("def");
                String[] r = new String[d.length()];
                for (int k = 0; k < r.length; k++) r[k] = d.getString(k);
                return r;
            }
        } catch (Exception ignored) {
        }
        return SAMPLES[i];
    }

    private void loadSample(int slot, String[] def) {
        if (def[2].equals("u")) { // som baixado (arquivo no app)
            int h = MusicLibrary.decode(a, android.net.Uri.fromFile(new java.io.File(def[3])));
            if (h == 0) return;
            long[] inf = Native.audioInfo(h);
            Native.samplerAudio(slot, h, 0, Math.min(inf[0], inf[1] * 12));
            Native.release(h);
            return;
        }
        if (def[2].equals("s")) Native.samplerSynth(slot, Integer.parseInt(def[3]));
        else if (def[2].equals("f")) Native.samplerSf2(slot, Integer.parseInt(def[3]), Integer.parseInt(def[4]),
                Integer.parseInt(def[5]), Float.parseFloat(def[6]));
    }

    private void saveSlot(int i, String name, String sub, String[] def) {
        try {
            JSONArray custom = new JSONArray(a.prefs.getString("sampler", "[]"));
            while (custom.length() <= i) custom.put(new JSONObject());
            JSONObject o = new JSONObject().put("name", name).put("sub", sub);
            if (def != null) o.put("def", new JSONArray(def));
            custom.put(i, o);
            a.prefs.edit().putString("sampler", custom.toString()).apply();
        } catch (Exception ignored) {
        }
        sampleName[i] = name;
        sampleSub[i] = sub;
        refresh();
    }

    private void assignSample(int d, int slot) {
        String[] opts = new String[SAMPLES.length + 3];
        for (int i = 0; i < SAMPLES.length; i++) opts[i] = SAMPLES[i][0] + " · " + SAMPLES[i][1];
        DjWave.Deck dk = a.decks[d];
        opts[SAMPLES.length] = "Trecho do deck " + (d == 0 ? "A" : "B") + (dk.has(Native.F_LOOP) ? " (o loop atual)" : " (1 batida daqui)");
        opts[SAMPLES.length + 1] = "Instrumento do SoundFont…";
        opts[SAMPLES.length + 2] = "Buscar som online (grátis)…";
        new AlertDialog.Builder(a).setTitle("Som do pad " + (slot + 1)).setItems(opts, (x, w) -> {
            if (w < SAMPLES.length) {
                loadSample(slot, SAMPLES[w]);
                saveSlot(slot, SAMPLES[w][0], SAMPLES[w][1], SAMPLES[w]);
            } else if (w == SAMPLES.length) {
                if (!dk.loaded() || dk.handle == 0) { Toast.makeText(a, "Carregue uma música no deck", Toast.LENGTH_SHORT).show(); return; }
                long start, frames;
                if (dk.has(Native.F_LOOP)) { start = (long) dk.loopIn; frames = (long) (dk.loopOut - dk.loopIn); }
                else { start = (long) dk.pos; frames = (long) (dk.beatFrames() > 0 ? dk.beatFrames() : dk.srcRate() * 0.5); }
                frames = Math.min(frames, (long) (dk.srcRate() * 12));
                Native.samplerAudio(slot, dk.handle, start, frames);
                saveSlot(slot, "Trecho", dk.song.title, null);
            } else if (w == SAMPLES.length + 2) {
                SoundPicker.show(a, "Som para o pad " + (slot + 1), (file, meta) -> {
                    String path = file.uri.getPath();
                    String[] def = {meta.title, "", "u", path};
                    Toast.makeText(a, "\"" + meta.title + "\" no pad " + (slot + 1), Toast.LENGTH_SHORT).show();
                    new Thread(() -> loadSample(slot, def)).start();
                    String name = meta.title.length() > 14 ? meta.title.substring(0, 14) : meta.title;
                    saveSlot(slot, name, meta.author, def);
                });
            } else {
                a.u.pickInstrument(a, true, (bank, prog) -> {
                    int key = bank == 128 ? 38 : 60;
                    Native.samplerSf2(slot, bank, prog, key, 2f);
                    String n = Instruments.name(bank, prog);
                    saveSlot(slot, n, bank == 128 ? "caixa do kit" : "nota dó", new String[]{n, "", "f", "" + bank, "" + prog, "" + key, "2"});
                });
            }
        }).show();
    }

    // ───────────────────────── painel XY ─────────────────────────

    private static final String[] XY_NAMES = {"Eco", "Reverb", "Flanger", "Phaser", "Filtro", "Bitcrush", "Gate", "Ruído"};
    private static final int[] XY_TYPES = {Native.FX_ECHO, Native.FX_REVERB, Native.FX_FLANGER, Native.FX_PHASER,
            Native.FX_FILTER, Native.FX_CRUSH, Native.FX_GATE, Native.FX_NOISE};
    private static final String[][] XY_AXES = {
        {"tempo do eco", "repetições"}, {"brilho", "tamanho"}, {"velocidade", "intensidade"}, {"velocidade", "intensidade"},
        {"grave ← → agudo", "ressonância"}, {"amostras", "menos bits"}, {"divisão", "profundidade"}, {"frequência", "volume"},
    };
    private static final String[][] XY_MARKS = {
        {"1/8", "1/4", "1/2", "3/4", "1", "2"}, null, {"½", "1", "2", "4", "8"}, {"½", "1", "2", "4", "8"},
        {"LP", "·", "HP"}, null, {"1/16", "1/8", "1/4", "1/2", "1"}, null,
    };
    private int xyFx, xyTarget = 2;
    private DjViews.XyPad xy;
    private TextView[] fxChips, targetChips;
    private TextView latchChip;

    View buildXy() {
        Ui u = a.u;
        LinearLayout col = u.col();
        col.setBackground(u.round(Views.CARD, 14));
        col.setPadding(u.dp(5), u.dp(5), u.dp(5), u.dp(5));
        LinearLayout r1 = u.row(), r2 = u.row();
        fxChips = new TextView[8];
        for (int i = 0; i < 8; i++) {
            int k = i;
            TextView t = u.text(XY_NAMES[i], 10.5f, Views.TEXT, true);
            t.setGravity(Gravity.CENTER);
            t.setOnClickListener(v -> selectXy(k));
            fxChips[i] = t;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, a.u.dp(24), 1f);
            lp.rightMargin = u.dp(3);
            (i < 4 ? r1 : r2).addView(t, lp);
        }
        col.addView(r1);
        LinearLayout.LayoutParams l2 = new LinearLayout.LayoutParams(-1, -2);
        l2.topMargin = u.dp(3);
        col.addView(r2, l2);

        LinearLayout r3 = u.row();
        r3.setPadding(0, u.dp(4), 0, u.dp(4));
        String[] tn = {"A", "B", "Master"};
        targetChips = new TextView[3];
        for (int i = 0; i < 3; i++) {
            int k = i;
            TextView t = u.text(tn[i], 10.5f, Views.TEXT, true);
            t.setGravity(Gravity.CENTER);
            t.setOnClickListener(v -> { offXy(); xyTarget = k; paintXy(); });
            targetChips[i] = t;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, u.dp(24), i == 2 ? 1.4f : 1f);
            lp.rightMargin = u.dp(3);
            r3.addView(t, lp);
        }
        latchChip = u.text("Travar", 10.5f, Views.TEXT, true);
        latchChip.setGravity(Gravity.CENTER);
        latchChip.setOnClickListener(v -> {
            xy.latched = !xy.latched;
            if (!xy.latched) offXy();
            paintXy();
        });
        r3.addView(latchChip, new LinearLayout.LayoutParams(0, u.dp(24), 1.3f));
        col.addView(r3);

        xy = new DjViews.XyPad(a);
        xy.listener = (on, x, y) -> Native.dj(Native.M_FX, xyTarget, XY_TYPES[xyFx], x, y, on ? 1 : 0);
        col.addView(xy, new LinearLayout.LayoutParams(-1, 0, 1f));
        selectXy(0);
        return col;
    }

    private void offXy() {
        Native.dj(Native.M_FX, xyTarget, XY_TYPES[xyFx], xy.x, xy.y, 0);
        xy.invalidate();
    }

    private void selectXy(int i) {
        if (i != xyFx) offXy();
        xyFx = i;
        xy.name = XY_NAMES[i];
        xy.xLabel = XY_AXES[i][0];
        xy.yLabel = XY_AXES[i][1];
        xy.xMarks = XY_MARKS[i];
        xy.color = i == 4 ? Views.ACCENT : (i < 2 ? 0xFFE07FA0 : C_FX);
        paintXy();
    }

    private void paintXy() {
        for (int i = 0; i < 8; i++) {
            fxChips[i].setBackground(a.u.round(i == xyFx ? C_FX : Views.CARD2, 8));
            fxChips[i].setTextColor(i == xyFx ? Views.ON_ACCENT : Views.TEXT);
        }
        for (int i = 0; i < 3; i++) {
            targetChips[i].setBackground(a.u.round(i == xyTarget ? Views.ACCENT : Views.CARD2, 8));
            targetChips[i].setTextColor(i == xyTarget ? Views.ON_ACCENT : Views.TEXT);
        }
        latchChip.setBackground(a.u.round(xy.latched ? Views.CORAL : Views.CARD2, 8));
        latchChip.setTextColor(xy.latched ? Views.ON_ACCENT : Views.TEXT);
        xy.invalidate();
    }
}
