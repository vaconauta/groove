package com.bruno.groove;

import android.os.SystemClock;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;

/**
 * Mixagem automática: transições por frase (o deck que entra é "armado" no motor e começa exatamente no
 * tempo 1 da frase do outro), mashup voz + base com stems, e Auto DJ (escolhe a próxima e mixa sozinho).
 * Roda no quadro da UI (~60 fps) lendo a fase dos decks; o tempo fino fica no motor.
 */
final class AutoMix {
    static final String[] RECIPES = {"Suave", "Corte no 1", "Saída com eco", "Filtro", "Troca de stems"};
    static final int SUAVE = 0, CORTE = 1, ECO = 2, FILTRO = 3, STEMS = 4;

    private final DjActivity a;
    int recipe = SUAVE;
    String status = "Escolha a transição e toque em Mixar.";

    // transição em andamento
    boolean running;
    private int out, in, rec, len, pre;
    private double boundary, yStartPh, mult = 1;
    private boolean yStarted;
    private final boolean[] fired = new boolean[8];

    // retrato do mixer/decks para desfazer a automação (cancelar transição, parar remix)
    private boolean snapValid;
    private final float[] snapFader = new float[2];
    private final float[][] snapKnob = new float[2][5];
    private float snapXf;
    private final boolean[] snapSync = new boolean[2], snapKeylock = new boolean[2];
    private final double[] snapTempo = new double[2], snapPos = new double[2];
    private final int[] snapShift = new int[2];
    private final float[][] snapStems = new float[2][];
    private final boolean[] snapPlaying = new boolean[2];

    // volta suave do andamento depois da transição
    private int tempoDeck = -1;
    private double tempoFrom, tempoStartPh;

    // Auto DJ
    boolean autoDj;
    private final Set<String> played = new HashSet<>();
    private String exitFor;
    private double exitPh;
    private long lastPick;
    private boolean picking;
    private final Random rnd = new Random();

    AutoMix(DjActivity a) {
        this.a = a;
    }

    private static String name(int d) {
        return d == 0 ? "A" : "B";
    }

    private static int lenOf(int r) {
        switch (r) {
            case CORTE: return 1;
            case ECO: return 8;
            case FILTRO: return 16;
            default: return 32;
        }
    }

    /** O deck que está no ar: tocando e com o fader mais alto. */
    int outgoing() {
        boolean p0 = a.decks[0].playing() && a.decks[0].loaded(), p1 = a.decks[1].playing() && a.decks[1].loaded();
        if (p0 && p1) return a.faderValue(0) >= a.faderValue(1) ? 0 : 1;
        return p0 ? 0 : (p1 ? 1 : -1);
    }

    /** Onde a próxima entra: o CUE marcado ou o primeiro compasso inteiro da música. */
    static double entryPoint(DjWave.Deck y) {
        if (y.cuePoint > y.srcRate() * 0.05) return BeatGrid.quantize(y.info, y.cuePoint);
        double ph0 = BeatGrid.phase(y.info, 0);
        return Math.max(0, BeatGrid.posAt(y.info, Math.ceil(ph0 / 4 - 1e-6) * 4));
    }

    private static double ease(double t) {
        t = Math.max(0, Math.min(1, t));
        return t * t * (3 - 2 * t);
    }

    /** Guarda faders, knobs, crossfader, sync, tempo, tom e stems antes de a automação mexer neles. */
    private void snapshot() {
        snapValid = true;
        snapXf = a.xfaderValue();
        for (int d = 0; d < 2; d++) {
            snapFader[d] = a.faderValue(d);
            for (int k = 1; k <= 4; k++) snapKnob[d][k] = a.knobValue(d, k);
            snapSync[d] = a.decks[d].has(Native.F_SYNC);
            snapKeylock[d] = a.decks[d].has(Native.F_KEYLOCK);
            snapTempo[d] = a.decks[d].tempo > 0 ? a.decks[d].tempo : 1;
            snapPos[d] = a.decks[d].pos;
            snapPlaying[d] = a.decks[d].playing();
            snapShift[d] = keyShiftOf(d);
            snapStems[d] = a.pads.stemsOf(d);
        }
    }

    /**
     * Volta o mixer e os decks ao retrato. Com transport, para e reposiciona o deck que
     * começou a tocar por causa da automação (transição cancelada).
     */
    private void restore(boolean transport) {
        if (!snapValid) return;
        snapValid = false;
        if (transport) {
            for (int d = 0; d < 2; d++) {
                if (snapPlaying[d] || !a.decks[d].playing()) continue;
                Native.dj(Native.D_PLAY, d, 0);
                Native.djd(Native.D_SEEK, d, snapPos[d]);
            }
        }
        for (int d = 0; d < 2; d++) {
            if (!a.decks[d].loaded()) continue;
            a.autoFader(d, snapFader[d]);
            for (int k = 1; k <= 4; k++) a.autoKnob(d, k, snapKnob[d][k]);
            Native.djd(Native.D_TEMPO, d, snapTempo[d]);
            Native.dj(Native.D_SYNC, d, snapSync[d] ? 1 : 0);
            Native.dj(Native.D_KEYLOCK, d, snapKeylock[d] ? 1 : 0);
            Native.dj(Native.D_KEYSHIFT, d, 0, snapShift[d], 0, 0);
            a.prefs.edit().putFloat("keyshift" + d, snapShift[d]).apply();
            a.pads.setStems(d, snapStems[d]);
        }
        a.autoXf(snapXf);
    }

    // ───────────────────────── transição ─────────────────────────

    String start(int r) {
        return startAt(r, -1);
    }

    /** Arma a transição: Y entra na fase atPhase de X (ou na próxima frase). Devolve o erro, ou null. */
    String startAt(int r, double atPhase) {
        if (running) cancel();
        int x = outgoing();
        if (x < 0) return "Dê play numa música primeiro";
        int y = 1 - x;
        DjWave.Deck X = a.decks[x], Y = a.decks[y];
        if (!Y.loaded()) return "Carregue a próxima música no deck " + name(y);
        if (X.info.bpm <= 0 || Y.info.bpm <= 0) return "Falta o BPM de uma das músicas (Grade → bater o BPM)";
        if (Y.playing()) return "O deck " + name(y) + " já está tocando: pause ele para mixar";
        String note = "";
        if (r == STEMS && (X.stems == null || Y.stems == null)) { r = SUAVE; note = " (sem stems: fiz a Suave)"; }

        double xBpm = X.effBpm > 0 ? X.effBpm : X.info.bpm;
        mult = BeatGrid.syncMult(Y.info.bpm, xBpm);
        double diff = Math.abs(xBpm / (Y.info.bpm * mult) - 1);
        if (diff > 0.12 && (r == SUAVE || r == FILTRO || r == STEMS)) {
            r = ECO;
            note = String.format(Locale.ROOT, " (andamentos muito diferentes, %.0f%%: saída com eco)", diff * 100);
        }
        boolean sync = diff <= 0.12;
        snapshot();
        // tom: Y casa com o que X toca (até 2 semitons, com key lock); tons distantes não se misturam devagar
        int hs = harmonicShift(X, x, Y);
        if (hs != Integer.MIN_VALUE) {
            if (Math.abs(hs) <= 2) {
                setKeyShift(y, hs);
                if (hs != 0) note += String.format(Locale.ROOT, " (tom %+d)", hs);
            } else if (r == SUAVE || r == FILTRO || r == STEMS) {
                r = ECO;
                note += " (tons distantes: saída com eco)";
            }
        }
        vocalSwap = X.stems != null && Y.stems != null && (r == SUAVE || r == FILTRO);
        int pr = r == ECO ? 2 : 0;
        double ph = X.beat(X.pos);
        double b = atPhase;
        if (b < 0) {
            double lead = 4 + pr;
            b = Math.ceil((ph + lead) / 32) * 32;
            if (b - ph > 20) b = Math.ceil((ph + lead) / 16) * 16;
        }
        double entry = entryPoint(Y);

        if (sync) {
            Native.dj(Native.D_SYNC, y, 1);
            if (diff > 0.02) Native.dj(Native.D_KEYLOCK, y, 1); // muda o andamento sem mudar o tom
        } else {
            Native.dj(Native.D_SYNC, y, 0);
            Native.djd(Native.D_TEMPO, y, 1.0);
        }
        // mixer de partida
        a.autoXf(0.5f);
        a.autoKnob(y, 1, 0.5f);
        a.autoKnob(y, 2, 0.5f);
        a.autoKnob(y, 3, r == SUAVE ? 0f : 0.5f);
        a.autoKnob(y, 4, r == FILTRO ? 0.15f : 0.5f);
        a.autoFader(y, 0f);
        if (vocalSwap) a.pads.setStems(y, new float[]{1, 1, 1, 0}); // Y entra sem voz: duas vozes juntas nunca
        Native.dj(Native.D_ARM, y, 1, (float) b, 0, entry);

        running = true;
        out = x; in = y; rec = r; len = lenOf(r); pre = pr; boundary = b;
        yStarted = false;
        Arrays.fill(fired, false);
        status = RECIPES[r] + ": " + name(y) + " entra no 1 da " + (b % 32 == 0 ? "próxima frase" : "próxima meia frase") + note;
        return null;
    }

    void cancel() {
        if (!running) return;
        Native.dj(Native.D_ARM, in, 0);
        restore(true);
        running = false;
        status = "Transição cancelada";
    }

    private void fader(int d, float v) {
        if (Math.abs(a.faderValue(d) - v) > 0.004f) a.autoFader(d, v);
    }

    void tick() {
        tempoTick();
        pendingTick();
        mashTick();
        for (DjWave.Deck d : a.decks) chromaOf(d); // tom de cada música carregada, pronto antes da transição
        if (autoDj && !mashOn) autoTick();
        if (!running) return;
        DjWave.Deck X = a.decks[out], Y = a.decks[in];
        if (!X.loaded() || !Y.loaded()) { running = false; status = "Transição parada (deck vazio)"; return; }
        double t;
        if (!yStarted) {
            if (Y.playing() && !Y.has(Native.F_ARMED)) {
                yStarted = true;
                yStartPh = Y.beat(Y.pos);
            } else if (!Y.has(Native.F_ARMED) && X.beat(X.pos) > boundary + 1) {
                running = false;
                status = "A entrada passou (houve um pulo): toque Mixar de novo";
                return;
            }
        }
        // antes da entrada conta pela fase de X; depois pela de Y (X pode até parar, como no eco)
        t = yStarted ? (Y.beat(Y.pos) - yStartPh) * mult : X.beat(X.pos) - boundary;
        if (t < 0) status = String.format(Locale.ROOT, "%s: %s entra em %d batidas", RECIPES[rec], name(in), (int) Math.ceil(-t));
        else status = String.format(Locale.ROOT, "%s: mixando %d/%d", RECIPES[rec], Math.min(len, (int) t + 1), len);
        apply(t);
        if (t >= len) finish();
    }

    private boolean vocalSwap;

    /** No ponto de troca, a voz passa de X para Y (com stems). */
    private void swapVoices() {
        if (!vocalSwap) return;
        a.pads.setStems(out, new float[]{1, 1, 1, 0});
        a.pads.setStems(in, new float[]{1, 1, 1, 1});
    }

    private void apply(double t) {
        switch (rec) {
            case SUAVE:
                if (t >= 0) fader(in, (float) ease(t / 16));
                if (t >= 16 && !fired[0]) { fired[0] = true; a.autoKnob(out, 3, 0f); a.autoKnob(in, 3, 0.5f); swapVoices(); } // troca de graves (e de voz) no 1
                if (t >= 16) fader(out, (float) (1 - ease((t - 16) / 16)));
                break;
            case CORTE:
                if (t >= 0 && !fired[0]) { fired[0] = true; a.autoFader(in, 1); a.autoFader(out, 0); }
                break;
            case ECO:
                if (t >= -pre && !fired[0]) { fired[0] = true; Native.dj(Native.M_FX, out, Native.FX_ECHO, 0.4f, 0.85f, 1); }
                if (t >= 0 && !fired[1]) { fired[1] = true; Native.dj(Native.D_PLAY, out, 0); a.autoFader(in, 1); }
                break;
            case FILTRO:
                if (t >= 0) {
                    fader(in, (float) ease(t / 4));
                    a.autoKnobIf(in, 4, (float) (0.15 + 0.35 * ease(t / 16)));
                    a.autoKnobIf(out, 4, (float) (0.5 + 0.42 * ease(t / 16)));
                }
                if (t >= 12 && !fired[2]) { fired[2] = true; swapVoices(); }
                if (t >= 12) fader(out, (float) (1 - ease((t - 12) / 4)));
                break;
            case STEMS: // entra a bateria, depois o baixo, a harmonia e por fim a voz
                float[][] yIn = {{1, 0, 0, 0}, {1, 1, 0, 0}, {1, 1, 1, 0}, {1, 1, 1, 1}};
                float[][] xOut = {{0, 1, 1, 1}, {0, 0, 1, 1}, {0, 0, 0, 1}, {0, 0, 0, 0}};
                for (int k = 0; k < 4; k++) {
                    if (t >= k * 8 && !fired[k]) {
                        fired[k] = true;
                        if (k == 0) a.autoFader(in, 1);
                        a.pads.setStems(in, yIn[k]);
                        a.pads.setStems(out, xOut[k]);
                    }
                }
                break;
        }
    }

    private void finish() {
        running = false;
        snapValid = false; // transição concluída: o estado novo é o certo
        Native.dj(Native.D_PLAY, out, 0);
        a.autoFader(out, 0);
        for (int k = 1; k <= 4; k++) a.autoKnob(out, k, 0.5f);
        Native.dj(Native.M_FX_OFF, out);
        if (a.decks[out].stems != null) a.pads.setStems(out, new float[]{1, 1, 1, 1});
        if (a.decks[in].stems != null) a.pads.setStems(in, new float[]{1, 1, 1, 1});
        a.autoFader(in, 1);
        a.autoKnob(in, 3, 0.5f);
        a.autoKnob(in, 4, 0.5f);
        DjWave.Deck Y = a.decks[in];
        if (Y.has(Native.F_SYNC)) Native.dj(Native.D_SYNC, in, 0);
        // devolve o andamento original aos poucos (32 batidas), se a diferença for pequena
        if (Math.abs(Y.tempo - 1) > 0.002 && Math.abs(Y.tempo - 1) < 0.08) {
            tempoDeck = in;
            tempoFrom = Y.tempo;
            tempoStartPh = Y.beat(Y.pos);
        }
        status = "Pronto: no ar o deck " + name(in);
    }

    private void tempoTick() {
        if (tempoDeck < 0) return;
        DjWave.Deck d = a.decks[tempoDeck];
        if (!d.playing() || d.has(Native.F_SYNC) || running) { tempoDeck = -1; return; }
        double p = (d.beat(d.pos) - tempoStartPh) / 32;
        if (p >= 1) { Native.djd(Native.D_TEMPO, tempoDeck, 1.0); tempoDeck = -1; return; }
        Native.djd(Native.D_TEMPO, tempoDeck, tempoFrom + (1 - tempoFrom) * ease(p));
    }

    // ───────────────────────── análise (cromagrama da mistura, em segundo plano) ─────────────────────────

    private final java.util.Map<String, float[]> chromaCache = new java.util.HashMap<>();
    private final Set<String> analyzing = new HashSet<>();

    /** Cromagrama da música inteira (por frase, ponderado pela energia), calculado uma vez por música. */
    private float[] chromaOf(DjWave.Deck d) {
        if (d.song == null || !d.loaded()) return null;
        String k = d.song.key();
        float[] c = chromaCache.get(k);
        if (c != null || analyzing.contains(k)) return c;
        analyzing.add(k);
        int h = d.handle;
        double[] rg = phraseRanges(d.info, 16);
        double sr = d.srcRate();
        new Thread(() -> {
            float[] per = Harmony.chroma(h, rg, sr), en = Harmony.energy(h, rg, sr);
            float[] sum = Harmony.sum(per, en);
            a.ui.post(() -> { chromaCache.put(k, sum); analyzing.remove(k); });
        }, "chroma").start();
        return null;
    }

    /** Trechos [início, fim) de `beats` batidas cobrindo a música toda (quadros da música). */
    private static double[] phraseRanges(TrackStore.Info i, int beats) {
        double p0 = Math.floor(BeatGrid.phase(i, 0) / beats) * beats, end = BeatGrid.phase(i, i.frames);
        int n = (int) Math.max(1, Math.ceil((end - p0) / beats));
        double[] rg = new double[n * 2];
        for (int k = 0; k < n; k++) {
            rg[2 * k] = Math.max(0, BeatGrid.posAt(i, p0 + beats * k));
            rg[2 * k + 1] = Math.min(i.frames, BeatGrid.posAt(i, p0 + beats * (k + 1)));
        }
        return rg;
    }

    private static float[] rotate(float[] c, int semis) {
        float[] r = new float[12];
        for (int k = 0; k < 12; k++) r[Math.floorMod(k + semis, 12)] = c[k];
        return r;
    }

    private int keyShiftOf(int d) {
        return Math.round(a.prefs.getFloat("keyshift" + d, 0));
    }

    private void setKeyShift(int d, int semis) {
        Native.dj(Native.D_KEYSHIFT, d, 0, semis, 0, 0);
        a.prefs.edit().putFloat("keyshift" + d, semis).apply();
        if (semis != 0) Native.dj(Native.D_KEYLOCK, d, 1);
    }

    /**
     * Semitons para Y casar com o que X está tocando (já com o key shift de X). Pelo cromagrama das duas
     * músicas; sem ele, pelo tom analisado. Integer.MIN_VALUE = não dá para saber.
     */
    private int harmonicShift(DjWave.Deck X, int x, DjWave.Deck Y) {
        float[] cx = chromaOf(X), cy = chromaOf(Y);
        if (cx != null && cy != null) {
            int[] r = Harmony.bestShift(cy, rotate(cx, keyShiftOf(x)));
            if (r[1] > 250) return r[0];
        }
        if (X.info.musicalKey >= 0 && Y.info.musicalKey >= 0) {
            TrackStore.Info xs = new TrackStore.Info();
            xs.musicalKey = Harmony.shiftKey(X.info.musicalKey, keyShiftOf(x));
            return DjActivity.matchShift(Y.info, xs);
        }
        return Integer.MIN_VALUE;
    }

    // ───────────────────────── mashup + remix contínuo ─────────────────────────

    /** Trecho cantado: âncora (tempo 1 da frase onde a voz "cai") e fim, em batidas de V. */
    private static final class Block {
        final double anchor, end;
        final float score;

        Block(double anchor, double end, float score) { this.anchor = anchor; this.end = end; this.score = score; }
    }

    boolean mashOn;
    private int mv = -1, mb = -1, blockIdx;
    private List<Block> blocks = new ArrayList<>();
    private double curEnd, echoOffPh = -1;
    private int bestBlock;

    /** Voz do deck v por cima da base (sem voz) do outro, e segue encaixando os trechos cantados nas frases da base. */
    String mashup(int v) {
        int b = 1 - v;
        DjWave.Deck V = a.decks[v], B = a.decks[b];
        if (!V.loaded() || !B.loaded()) return "Carregue uma música em cada deck";
        if (V.info.bpm <= 0 || B.info.bpm <= 0) return "Falta o BPM de uma das músicas";
        for (DjWave.Deck d : new DjWave.Deck[]{V, B})
            if (d.stems == null && !StemService.queued(d.song.key())) a.startStems(d.song);
        if (!V.fullStems() || B.stems == null) { // fica pendente: começa sozinho quando os stems ficarem prontos
            pendingMash = v;
            pendingKeys = V.song.key() + "|" + B.song.key();
            status = "Remix na fila: separando " + (!V.fullStems() ? "a voz de \"" + V.song.title + "\"" : "a base")
                    + "… começa sozinho quando terminar.";
            return null;
        }
        pendingMash = -1;
        if (running) cancel();
        mashOn = false;
        snapshot();

        // trechos cantados de V (energia da voz por compasso)
        blocks = vocalBlocks(V);
        if (blocks.isEmpty()) return "Não achei trechos cantados em \"" + V.song.title + "\"";
        bestBlock = 0;
        for (int i = 1; i < blocks.size(); i++) if (blocks.get(i).score > blocks.get(bestBlock).score) bestBlock = i;

        // tom: o que a voz canta contra a harmonia da base (baixo + outros), dividido entre as duas
        String keyNote;
        int shift = vocalShift(V, B);
        int[] sp = shift == Integer.MIN_VALUE ? new int[]{0, 0} : Harmony.splitShift(shift);
        setKeyShift(v, sp[0]);
        setKeyShift(b, sp[1]);
        Native.dj(Native.D_KEYLOCK, v, 1);
        Native.dj(Native.D_KEYLOCK, b, 1);
        keyNote = shift == Integer.MIN_VALUE ? "tom não analisado"
                : String.format(Locale.ROOT, "voz %+d, base %+d semitons", sp[0], sp[1]);

        // andamento: se forem bem diferentes, as duas andam metade do caminho (cada uma estica menos)
        double bEff = B.effBpm > 0 ? B.effBpm : B.info.bpm * B.tempo;
        double m = BeatGrid.syncMult(V.info.bpm, bEff);
        double ratio = bEff / (V.info.bpm * m);
        if (Math.abs(ratio - 1) > 0.06 && !B.has(Native.F_SYNC)) {
            double target = Math.sqrt(bEff * V.info.bpm * m);
            Native.djd(Native.D_TEMPO, b, target / B.info.bpm);
        }

        a.pads.setStems(v, new float[]{0, 0, 0, 1});
        a.pads.setStems(b, new float[]{1, 1, 1, 0});
        a.autoXf(0.5f);
        for (int d = 0; d < 2; d++) {
            a.autoFader(d, 1);
            for (int k = 1; k <= 4; k++) a.autoKnob(d, k, 0.5f);
        }
        if (!B.playing()) {
            double e = entryPoint(B);
            Native.djd(Native.D_SEEK, b, e);
            Native.dj(Native.D_PLAY, b, 1);
        }
        Native.dj(Native.D_SYNC, v, 1);
        mv = v;
        mb = b;
        blockIdx = bestBlock;
        mashOn = true;
        mashStart = SystemClock.uptimeMillis();
        scheduleBlock(true);
        status = String.format(Locale.ROOT, "Remix: voz de %s na base de %s (%s), %d trechos cantados",
                name(v), name(b), keyNote, blocks.size());
        return null;
    }

    void stopMash() {
        if (pendingMash >= 0) { pendingMash = -1; status = "Remix na fila cancelado"; return; }
        if (!mashOn) return;
        mashOn = false;
        Native.dj(Native.D_ARM, mv, 0);
        restore(false); // devolve tom, stems, faders e tempo de antes do remix
        status = "Remix parado";
    }

    /** Arma V para o trecho blockIdx cair no 1 da próxima frase da base. */
    private void scheduleBlock(boolean first) {
        DjWave.Deck V = a.decks[mv], B = a.decks[mb];
        Block bl = blocks.get(blockIdx);
        double phB = B.playing() ? B.beat(B.pos) : BeatGrid.phase(B.info, entryPoint(B));
        double nb = nextBoundary(B, phB, first ? 12 : 9);
        if (V.playing()) Native.dj(Native.D_PLAY, mv, 0);
        // V começa 2 compassos antes da âncora: a "puxada" de quem canta entra antes do 1, como no original
        double startPh = bl.anchor - 8;
        Native.dj(Native.D_ARM, mv, 1, (float) (nb - 8), 0, Math.max(0, BeatGrid.posAt(V.info, startPh)));
        curEnd = bl.end;
        curArmTarget = nb - 8;
    }

    /** Próximo começo de frase da base (16 batidas), preferindo onde começa uma seção (refrão, drop). */
    private static double nextBoundary(DjWave.Deck B, double ph, double minAhead) {
        double c = Math.ceil((ph + minAhead) / 16) * 16;
        for (BeatGrid.Section s : B.sections()) {
            double sp = Math.round(BeatGrid.phase(B.info, s.start) / 16) * 16;
            if (sp >= ph + minAhead && sp <= c + 16) return sp; // seção logo ali: entra nela
        }
        return c;
    }

    private void mashTick() {
        if (!mashOn) return;
        DjWave.Deck V = a.decks[mv], B = a.decks[mb];
        boolean grace = SystemClock.uptimeMillis() - mashStart < 800; // o play da base ainda não chegou ao estado lido
        if (!V.loaded() || !B.loaded() || (!B.playing() && !grace)) { stopMash(); status = "Remix parado (a base parou)"; return; }
        if (!B.playing()) return;
        double phB = B.beat(B.pos);
        if (echoOffPh >= 0 && phB >= echoOffPh) { Native.dj(Native.M_FX, mv, Native.FX_ECHO, 0.4f, 0.6f, 0); echoOffPh = -1; }
        if (V.has(Native.F_ARMED)) {
            status = String.format(Locale.ROOT, "Remix: trecho %d/%d da voz entra em %d batidas", blockIdx + 1, blocks.size(),
                    (int) Math.ceil(nextArmIn(B)));
            return;
        }
        if (!V.playing()) return;
        double vph = V.beat(V.pos);
        double left = curEnd - vph;
        status = String.format(Locale.ROOT, "Remix: cantando o trecho %d/%d · faltam %d batidas", blockIdx + 1, blocks.size(), (int) Math.max(0, Math.ceil(left)));
        if (vph >= curEnd) {
            // fim do trecho: joga a voz no eco (cauda no tempo) e encaixa o próximo trecho na próxima frase
            Native.dj(Native.M_FX, mv, Native.FX_ECHO, 0.4f, 0.6f, 1);
            echoOffPh = phB + 4;
            blockIdx = nextBlock();
            double endB = BeatGrid.phase(B.info, B.info.frames);
            if (phB + 24 > endB) { Native.dj(Native.D_PLAY, mv, 0); stopMash(); status = "Remix: a base está acabando"; return; }
            scheduleBlock(false);
        }
    }

    private double nextArmIn(DjWave.Deck B) {
        return Math.max(0, curArmTarget - B.beat(B.pos));
    }

    private double curArmTarget;

    /** Alterna: refrão (o trecho mais forte) e os outros em ordem, como um DJ montando o remix. */
    private int nextBlock() {
        if (blocks.size() == 1) return 0;
        if (blockIdx != bestBlock) return bestBlock;
        int n = (lastOther + 1) % blocks.size();
        if (n == bestBlock) n = (n + 1) % blocks.size();
        lastOther = n;
        return n;
    }

    private int lastOther = -1;
    int pendingMash = -1;
    private String pendingKeys;

    /** Remix pedido antes dos stems ficarem prontos: dispara quando ficarem (ou cancela se trocou a música). */
    private void pendingTick() {
        if (pendingMash < 0) return;
        DjWave.Deck V = a.decks[pendingMash], B = a.decks[1 - pendingMash];
        if (V.song == null || B.song == null || !(V.song.key() + "|" + B.song.key()).equals(pendingKeys)) {
            pendingMash = -1;
            status = "Remix na fila cancelado (trocou a música)";
            return;
        }
        if (V.fullStems() && B.stems != null) {
            int v = pendingMash;
            pendingMash = -1;
            String err = mashup(v);
            if (err != null) status = err;
        } else if (StemService.runningKey != null) {
            String who = StemService.runningKey.equals(V.song.key()) ? "a voz" : "a base";
            status = "Remix na fila: separando " + who + " (" + (int) (StemService.progress * 100) + "%)… começa sozinho.";
        }
    }
    private long mashStart;

    /** Semitons para a voz de V casar com a harmonia de B (cromagrama da voz × baixo + outros). */
    private int vocalShift(DjWave.Deck V, DjWave.Deck B) {
        double sr = V.srcRate();
        double[] rv = new double[blocks.size() * 2];
        for (int i = 0; i < blocks.size(); i++) {
            rv[2 * i] = Math.max(0, BeatGrid.posAt(V.info, blocks.get(i).anchor));
            rv[2 * i + 1] = Math.min(V.info.frames, BeatGrid.posAt(V.info, blocks.get(i).end));
        }
        float[] voice = Harmony.sum(Harmony.chroma(V.stems[3], rv, sr), null);
        double[] rb = phraseRanges(B.info, 16);
        float[] base;
        if (B.fullStems()) {
            float[] bb = Harmony.chroma(B.stems[1], rb, B.srcRate()), bo = Harmony.chroma(B.stems[2], rb, B.srcRate());
            float[] eb = Harmony.energy(B.stems[2], rb, B.srcRate());
            float[] comb = new float[bb.length];
            for (int i = 0; i < comb.length; i++) comb[i] = 1.2f * bb[i] + bo[i];
            base = Harmony.sum(comb, eb);
        } else base = Harmony.sum(Harmony.chroma(B.handle, rb, B.srcRate()), Harmony.energy(B.handle, rb, B.srcRate()));
        int[] r = Harmony.bestShift(voice, base);
        if (r[1] > 200) return r[0];
        return V.info.musicalKey >= 0 && B.info.musicalKey >= 0 ? DjActivity.matchShift(V.info, B.info) : Integer.MIN_VALUE;
    }

    /** Trechos cantados pela energia do stem de voz por compasso, presos à grade de 4 compassos. */
    private static List<Block> vocalBlocks(DjWave.Deck V) {
        TrackStore.Info i = V.info;
        double p0 = Math.floor(BeatGrid.phase(i, 0) / 4) * 4;
        double[] rg = phraseRanges(i, 4);
        int n = rg.length / 2;
        float[] e = Harmony.energy(V.stems[3], rg, V.srcRate());
        float[] sorted = e.clone();
        java.util.Arrays.sort(sorted);
        // o stem de voz sempre tem um resto de som: o limite é relativo aos compassos mais cantados
        float thr = Math.max(0.45f * sorted[(int) (sorted.length * 0.9f)], 1.3f * sorted[sorted.length / 4]);
        List<Block> out = new ArrayList<>();
        int bar0 = (int) Math.round(p0 / 4);
        int k = 0;
        while (k < n) {
            if (e[k] <= thr) { k++; continue; }
            int s = k, end = k;
            double sum = 0;
            while (k < n && (e[k] > thr || (k + 1 < n && e[k + 1] > thr))) { sum += e[k]; end = k; k++; }
            int sb = bar0 + s, eb = bar0 + end + 1;               // compassos absolutos (0 = 1º tempo 1)
            int mod = Math.floorMod(sb, 4);
            int anchor = mod == 3 ? sb + 1 : sb - mod;              // começa 1 compasso antes = puxada
            int endBar = (int) Math.ceil(eb / 4.0) * 4;
            if (endBar - anchor < 4) continue;
            // trecho longo vira frases de 8 compassos (o remix alterna frases, não toca a música inteira)
            for (int f = anchor; f < endBar; f += 8) {
                int fe = Math.min(endBar, f + 8);
                if (fe - f < 4) break;
                double fs = 0;
                int cnt = 0;
                for (int q = f; q < fe; q++) {
                    int idx = q - bar0;
                    if (idx >= 0 && idx < n) { fs += e[idx]; cnt++; }
                }
                out.add(new Block(f * 4.0, fe * 4.0, (float) (fs / Math.max(1, cnt) * Math.sqrt(fe - f))));
            }
        }
        return out;
    }

    // ───────────────────────── Auto DJ ─────────────────────────

    void setAutoDj(boolean on) {
        autoDj = on;
        exitFor = null;
        if (!on) { status = "Auto DJ desligado"; return; }
        played.clear();
        status = outgoing() < 0 ? "Auto DJ: dê play na primeira música" : "Auto DJ ligado";
    }

    private void autoTick() {
        if (running) return;
        int x = outgoing();
        if (x < 0) { status = "Auto DJ: dê play numa música"; return; }
        int y = 1 - x;
        DjWave.Deck X = a.decks[x], Y = a.decks[y];
        if (X.song == null || X.info == null || X.info.bpm <= 0) { status = "Auto DJ: a música no ar está sem BPM"; return; }
        played.add(X.song.key());
        if (Y.loading || picking) { status = "Auto DJ: preparando a próxima…"; return; }
        if (!Y.loaded() || Y.song == null || played.contains(Y.song.key())) {
            if (Y.playing()) return;
            long now = SystemClock.uptimeMillis();
            if (now - lastPick < 4000) return;
            lastPick = now;
            pickNext(X, y);
            return;
        }
        int r = chooseRecipe(X, Y);
        double ph = X.beat(X.pos);
        String key = X.song.key() + "|" + Y.song.key();
        if (!key.equals(exitFor)) {
            exitFor = key;
            exitPh = exitPhase(X, lenOf(r));
            if (exitPh < ph + 8) exitPh = Math.ceil((ph + 8) / 16) * 16;
        }
        int left = (int) Math.ceil(exitPh - ph);
        status = String.format(Locale.ROOT, "Auto DJ: \"%s\" entra em %d batidas (%s)", Y.song.title, left, RECIPES[r]);
        if (ph >= exitPh - 8 - (r == ECO ? 2 : 0)) {
            String err = startAt(r, exitPh);
            if (err != null) status = "Auto DJ: " + err;
        }
    }

    private int chooseRecipe(DjWave.Deck X, DjWave.Deck Y) {
        double xb = X.effBpm > 0 ? X.effBpm : X.info.bpm;
        double m = BeatGrid.syncMult(Y.info.bpm, xb);
        if (Math.abs(xb / (Y.info.bpm * m) - 1) > 0.12) return ECO;
        if (recipe == STEMS && (X.stems == null || Y.stems == null)) return SUAVE;
        return recipe;
    }

    /** Onde sair: no começo da SAÍDA (se houver) ou na última frase em que a transição cabe. */
    private static double exitPhase(DjWave.Deck X, int len) {
        double end = BeatGrid.phase(X.info, X.info.frames);
        double last = Math.floor((end - len - 4) / 16) * 16;
        List<BeatGrid.Section> s = X.sections();
        if (!s.isEmpty()) {
            BeatGrid.Section z = s.get(s.size() - 1);
            double zp = Math.round(BeatGrid.phase(X.info, z.start) / 16) * 16;
            if ("SAÍDA".equals(z.name) && zp <= last && zp > end - 128) return zp;
        }
        return last;
    }

    /** Escolhe a próxima (andamento perto, tom compatível, ainda não tocada) e carrega no deck y. */
    private void pickNext(DjWave.Deck X, int y) {
        picking = true;
        double xb = X.effBpm > 0 ? X.effBpm : X.info.bpm;
        TrackStore.Info xi = X.info;
        new Thread(() -> {
            MusicLibrary.Song best = null;
            double bestScore = 1e9;
            int analyzed = 0;
            for (MusicLibrary.Song s : MusicLibrary.all(a, false)) {
                if (played.contains(s.key())) continue;
                TrackStore.Info i = TrackStore.get(a, s.key());
                if (i == null || i.bpm <= 0) continue;
                analyzed++;
                double m = BeatGrid.syncMult(i.bpm, xb);
                double diff = Math.abs(Math.log(xb / (i.bpm * m))) * 100; // ~% de diferença
                double sc = diff;
                if (xi.musicalKey >= 0 && i.musicalKey >= 0) sc += xi.musicalKey == i.musicalKey ? -4 : (xi.compatible(i) ? -3 : 2);
                sc += rnd.nextDouble() * 1.5;
                if (sc < bestScore) { bestScore = sc; best = s; }
            }
            MusicLibrary.Song pick = best;
            int na = analyzed;
            a.ui.post(() -> {
                picking = false;
                if (!autoDj) return;
                if (pick == null) {
                    status = na == 0 ? "Auto DJ: analise a biblioteca primeiro (Biblioteca → Analisar tudo)"
                            : "Auto DJ: acabaram as músicas analisadas";
                    return;
                }
                a.load(y, pick);
            });
        }).start();
    }
}
