package com.bruno.groove;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Gerador de batidas por estilo com os instrumentos do SoundFont: bateria, baixo, acordes e melodia,
 * sempre no tom pedido. É procedural (regras de cada estilo + sorteio controlado): cada toque em Gerar
 * dá uma variação nova, mas sempre dentro da "cara" do estilo.
 * Tudo em passos de 1/16 (4 por batida), padrão de 4 compassos = 64 passos.
 */
final class BeatGen {
    static final int STEPS = 64, ROWS = 8;
    /** Linhas da bateria (também são os 8 pads BATERIA). A linha 5 (percussão) muda por estilo. */
    static final String[] ROW_NAMES = {"Bumbo", "Caixa", "Palma", "Chimbal", "Aberto", "Percussão", "Prato", "Aro"};
    static final int[] ROW_KEYS = {36, 38, 39, 42, 46, 63, 49, 37};

    static final class Genre {
        final String name;
        final float bpm, swing;   // swing: onde cai o contratempo da colcheia (0,5 = reto)
        final int kit, bass, chords, lead, perc;
        final boolean minor;      // modo preferido quando não há voz para dar o tom

        Genre(String name, float bpm, float swing, int kit, int bass, int chords, int lead, int perc, boolean minor) {
            this.name = name; this.bpm = bpm; this.swing = swing; this.kit = kit; this.bass = bass;
            this.chords = chords; this.lead = lead; this.perc = perc; this.minor = minor;
        }
    }

    // kit: banco 128 (0 padrão, 24 eletrônico, 25 TR-808). Instrumentos: programa GM.
    static final Genre[] GENRES = {
        new Genre("Funk", 130, 0.5f, 25, 38, 62, 80, 63, true),
        new Genre("Trap", 140, 0.5f, 25, 38, 89, 10, 56, true),
        new Genre("Boom bap", 90, 0.58f, 0, 33, 4, 11, 37, true),
        new Genre("House", 124, 0.5f, 24, 38, 90, 81, 75, true),
        new Genre("Sertanejo", 92, 0.5f, 0, 33, 25, 21, 70, false),
        new Genre("Reggaeton", 95, 0.5f, 25, 38, 81, 80, 75, true),
    };

    /** Nota de um padrão: posição/duração em batidas. */
    static final class Note {
        double beat, len;
        int key;
        float vel;

        Note(double beat, double len, int key, float vel) {
            this.beat = beat; this.len = len; this.key = key; this.vel = vel;
        }
    }

    // ───────────────────────── bateria ─────────────────────────

    private static void hit(float[][] g, int row, int step, float vel) {
        if (step >= 0 && step < STEPS) g[row][step] = Math.max(g[row][step], vel);
    }

    /** Preenche a grade (8 × 64) e devolve notas finas (rolos de chimbal do trap) fora da grade. */
    static List<Note> drums(int gi, Random r, float[][] g) {
        for (float[] row : g) java.util.Arrays.fill(row, 0);
        List<Note> extra = new ArrayList<>();
        boolean varA = r.nextBoolean();
        for (int bar = 0; bar < 4; bar++) {
            int o = bar * 16;
            boolean fill = bar == 3;
            switch (gi) {
                case 0: { // Funk: tamborzão
                    int[] k = varA ? new int[]{0, 3, 6, 10, 13} : new int[]{0, 3, 6, 8, 11, 14};
                    for (int s : k) hit(g, 0, o + s, s == 0 ? 1f : 0.85f);
                    hit(g, 1, o + 4, 0.9f); hit(g, 1, o + 12, 0.9f);
                    hit(g, 2, o + 4, 0.75f); hit(g, 2, o + 12, 0.75f);
                    if (r.nextFloat() < 0.6f) hit(g, 1, o + 7, 0.4f);
                    if (r.nextFloat() < 0.5f) hit(g, 1, o + 15, 0.45f);
                    for (int s : new int[]{2, 5, 7, 10, 15}) if (r.nextFloat() < 0.7f) hit(g, 5, o + s, 0.55f + 0.25f * r.nextFloat());
                    for (int s = 0; s < 16; s += 2) if (r.nextFloat() < 0.8f) hit(g, 3, o + s, s % 4 == 0 ? 0.5f : 0.32f);
                    if (fill) for (int s = 12; s < 16; s++) hit(g, 5, o + s, 0.5f + 0.1f * (s - 12));
                    break;
                }
                case 1: { // Trap (meio-tempo: caixa no 3)
                    hit(g, 0, o, 1f); hit(g, 0, o + 10, 0.9f);
                    if (r.nextFloat() < 0.5f) hit(g, 0, o + 7, 0.8f);
                    if (r.nextFloat() < 0.4f) hit(g, 0, o + 14, 0.75f);
                    hit(g, 1, o + 8, 0.95f); hit(g, 2, o + 8, 0.8f);
                    for (int s = 0; s < 16; s += 2) hit(g, 3, o + s, s % 4 == 0 ? 0.55f : 0.38f);
                    if (r.nextFloat() < 0.35f) hit(g, 4, o + 14, 0.45f);
                    if (bar % 2 == 1) { // rolo de chimbal na última batida (1/32 ou tercina)
                        boolean trip = r.nextBoolean();
                        int n = trip ? 6 : 8;
                        for (int s = 12; s < 16; s += 2) g[3][o + s] = 0;
                        for (int i = 0; i < n; i++)
                            extra.add(new Note(bar * 4 + 3 + i / (double) n, 0.05, ROW_KEYS[3], 0.3f + 0.35f * i / n));
                    }
                    break;
                }
                case 2: { // Boom bap
                    hit(g, 0, o, 1f); hit(g, 0, o + 7, 0.75f); hit(g, 0, o + 10, 0.85f);
                    if (r.nextFloat() < 0.3f) hit(g, 0, o + 3, 0.6f);
                    hit(g, 1, o + 4, 0.95f); hit(g, 1, o + 12, 0.95f);
                    for (int s = 0; s < 16; s += 2) hit(g, 3, o + s, s % 4 == 0 ? 0.55f : 0.35f + 0.1f * r.nextFloat());
                    if (r.nextFloat() < 0.4f) hit(g, 4, o + 14, 0.4f);
                    if (r.nextFloat() < 0.5f) hit(g, 7, o + 15, 0.35f);
                    break;
                }
                case 3: { // House
                    for (int s = 0; s < 16; s += 4) hit(g, 0, o + s, 1f);
                    hit(g, 2, o + 4, 0.85f); hit(g, 2, o + 12, 0.85f);
                    for (int s = 2; s < 16; s += 4) hit(g, 4, o + s, 0.5f);
                    for (int s = 0; s < 16; s++) if (s % 4 != 2 && r.nextFloat() < 0.55f) hit(g, 3, o + s, 0.22f + 0.12f * r.nextFloat());
                    if (r.nextFloat() < 0.6f) { hit(g, 5, o + 3, 0.45f); hit(g, 5, o + 11, 0.45f); }
                    if (fill) for (int s = 8; s < 16; s++) hit(g, 1, o + s, 0.3f + 0.06f * (s - 8));
                    break;
                }
                case 4: { // Sertanejo
                    hit(g, 0, o, 1f); hit(g, 0, o + 8, 0.9f);
                    if (r.nextFloat() < 0.5f) hit(g, 0, o + 10, 0.7f);
                    if (r.nextFloat() < 0.3f) hit(g, 0, o + 6, 0.6f);
                    hit(g, 1, o + 4, 0.9f); hit(g, 1, o + 12, 0.9f);
                    for (int s = 0; s < 16; s += 2) hit(g, 3, o + s, s % 4 == 0 ? 0.5f : 0.35f);
                    for (int s = 0; s < 16; s++) hit(g, 5, o + s, s % 2 == 0 ? 0.28f : 0.18f); // ganzá
                    if (fill) { hit(g, 1, o + 14, 0.6f); hit(g, 1, o + 15, 0.7f); }
                    break;
                }
                default: { // Reggaeton: dembow
                    for (int s = 0; s < 16; s += 4) hit(g, 0, o + s, 1f);
                    for (int s : new int[]{3, 6, 11, 14}) { hit(g, 1, o + s, 0.85f); hit(g, 7, o + s, 0.35f); }
                    for (int s = 0; s < 16; s += 2) hit(g, 3, o + s, 0.35f);
                    if (r.nextFloat() < 0.5f) hit(g, 5, o + 7, 0.45f);
                    break;
                }
            }
        }
        hit(g, 6, 0, 0.55f); // prato na entrada do laço
        return extra;
    }

    // ───────────────────────── harmonia ─────────────────────────

    private static final int[][] PROG_MAJOR = {{0, 4, 5, 3}, {5, 3, 0, 4}, {0, 3, 5, 4}, {0, 5, 3, 4}};
    private static final int[][] PROG_MINOR = {{0, 5, 2, 6}, {0, 3, 6, 2}, {0, 6, 5, 6}, {0, 5, 3, 4}};

    static int[] progression(int key, Random r) {
        int[][] p = Harmony.minor(key) ? PROG_MINOR : PROG_MAJOR;
        return p[r.nextInt(p.length)].clone();
    }

    /** {passo, duração em passos, intervalo (semitons sobre a raiz), vel} por compasso. */
    private static final float[][][] BASS = {
        {{0, 2, 0, .9f}, {3, 2, 0, .8f}, {6, 2, 0, .85f}, {10, 2, 0, .8f}, {13, 2, 12, .75f}},
        {{0, 7, 0, 1f}, {10, 5, 0, .9f}},
        {{0, 3, 0, .9f}, {7, 2, 0, .75f}, {10, 3, 0, .8f}, {14, 2, 7, .6f}},
        {{2, 1.5f, 0, .85f}, {6, 1.5f, 0, .85f}, {10, 1.5f, 0, .85f}, {14, 1.5f, 12, .75f}},
        {{0, 3, 0, .85f}, {6, 2, 7, .7f}, {8, 3, 0, .85f}, {12, 2, 7, .7f}},
        {{0, 3, 0, .9f}, {3, 1, 0, .7f}, {8, 3, 0, .9f}, {11, 1, 0, .7f}},
    };
    /** {passo, duração em passos, vel} por compasso. */
    private static final float[][][] CHORDS = {
        {{0, 1.5f, .75f}, {6, 1, .65f}, {10, 1.5f, .7f}},
        {{0, 16, .42f}},
        {{0, 6, .55f}, {8, 6, .5f}},
        {{2, 1, .55f}, {6, 1, .55f}, {10, 1, .55f}, {14, 1, .55f}},
        {{0, 2, .7f}, {2, 2, .42f}, {4, 2, .66f}, {6, 2, .42f}, {8, 2, .7f}, {10, 2, .42f}, {12, 2, .66f}, {14, 2, .42f}},
        {{0, 3, .5f}, {3, 2, .4f}, {8, 3, .5f}, {11, 2, .4f}},
    };

    /** Baixo de um compasso a partir de startBeat. */
    static void bassBar(int gi, Harmony.Chord c, double startBeat, List<Note> out) {
        int root = Harmony.near(c.root, 41); // E2..F3
        for (float[] h : BASS[gi]) {
            int k = root + (int) h[2];
            if (h[2] == 7 && k > 47) k -= 12;
            out.add(new Note(startBeat + h[0] / 4.0, h[1] / 4.0 * 0.95, k, h[3]));
        }
    }

    /** Acordes de um compasso; devolve a abertura usada (para a próxima ficar perto). */
    static int[] chordBar(int gi, Harmony.Chord c, double startBeat, int center, List<Note> out) {
        int[] v = Harmony.voicing(c, center);
        float[][] rh = CHORDS[gi];
        for (int i = 0; i < rh.length; i++) {
            float[] h = rh[i];
            boolean strum = gi == 4;
            boolean up = strum && i % 2 == 1;
            for (int j = 0; j < v.length; j++) {
                int idx = up ? v.length - 1 - j : j;
                double off = strum ? j * 0.012 : 0; // violão: as cordas não soam juntas
                out.add(new Note(startBeat + h[0] / 4.0 + off, h[1] / 4.0 * 0.92, v[idx], h[2]));
            }
        }
        return v;
    }

    /** Melodia simples (2 compassos, repetida com final diferente) com notas do acorde nos tempos fortes. */
    static void lead(int key, Harmony.Chord[] chords, Random r, List<Note> out) {
        int[] sc = Harmony.minor(key) ? Harmony.SCALE_MINOR : Harmony.SCALE_MAJOR;
        int tonic = Harmony.near(Harmony.root(key), 74);
        List<double[]> motif = new ArrayList<>(); // {beat, len, grau}
        double b = 0;
        int deg = 0;
        while (b < 8) {
            double len = r.nextFloat() < 0.6f ? 0.5 : (r.nextFloat() < 0.5f ? 0.25 : 1);
            if (b + len > 8) len = 8 - b;
            if (r.nextFloat() < 0.2f) { b += len; continue; } // respiro
            int bar = (int) (b / 4);
            boolean strong = Math.abs(b - Math.round(b)) < 1e-6 && ((int) Math.round(b)) % 2 == 0;
            if (strong) { // nota do acorde
                int[] t = chords[bar % chords.length].tones();
                int pc = t[r.nextInt(3)];
                deg = nearestDegree(sc, Math.floorMod(pc - Harmony.root(key), 12), deg);
            } else deg += r.nextInt(3) - 1;
            deg = Math.max(-3, Math.min(7, deg));
            motif.add(new double[]{b, len, deg});
            b += len;
        }
        for (int rep = 0; rep < 2; rep++) {
            for (int i = 0; i < motif.size(); i++) {
                double[] m = motif.get(i);
                int d = (int) m[2];
                if (rep == 1 && i >= motif.size() - 2) d = 0; // resolve na tônica
                int oct = Math.floorDiv(d, 7);
                int note = tonic + sc[Math.floorMod(d, 7)] + 12 * oct;
                out.add(new Note(rep * 8 + m[0], m[1] * 0.9, note, 0.6f + 0.15f * r.nextFloat()));
            }
        }
    }

    private static int nearestDegree(int[] sc, int semis, int around) {
        int best = around;
        int bd = 99;
        for (int d = around - 7; d <= around + 7; d++) {
            if (Math.floorMod(sc[Math.floorMod(d, 7)], 12) != semis) continue;
            if (Math.abs(d - around) < bd) { bd = Math.abs(d - around); best = d; }
        }
        return best;
    }

    private BeatGen() {}
}
