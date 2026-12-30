package com.bruno.groove;

/**
 * Teoria musical sobre o cromagrama (as 12 notas que soam de verdade num trecho): tom, transposição que faz
 * a melodia de uma música casar com a harmonia de outra, e acorde que combina com a voz em cada compasso.
 * Tom: 0..11 maior, 12..23 menor (igual ao TrackStore). Classe de nota: C = 0.
 */
final class Harmony {
    private static final double[] MAJOR = {6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88};
    private static final double[] MINOR = {6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17};
    static final String[] NAMES = {"C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"};

    /** Escala maior / menor natural (semitons a partir da tônica). */
    static final int[] SCALE_MAJOR = {0, 2, 4, 5, 7, 9, 11}, SCALE_MINOR = {0, 2, 3, 5, 7, 8, 10};

    static String keyName(int key) {
        return key < 0 ? "?" : NAMES[key % 12] + (key >= 12 ? "m" : "");
    }

    static int root(int key) { return key % 12; }

    static boolean minor(int key) { return key >= 12; }

    /** Tom transposto em semitons. */
    static int shiftKey(int key, int semis) {
        if (key < 0) return key;
        return Math.floorMod(key % 12 + semis, 12) + (key >= 12 ? 12 : 0);
    }

    /** Cromagrama de um áudio em trechos dados em quadros DA MÚSICA (mixRate): converte para a taxa do áudio. */
    static float[] chroma(int handle, double[] rangesMix, double mixRate) {
        long[] inf = Native.audioInfo(handle);
        double k = inf[1] > 0 && mixRate > 0 ? inf[1] / mixRate : 1;
        double[] r = new double[rangesMix.length];
        for (int i = 0; i < r.length; i++) r[i] = rangesMix[i] * k;
        return Native.rangeChroma(handle, r);
    }

    /** Energia RMS de trechos em quadros da música, num áudio que pode estar em outra taxa (stems a 44,1 kHz). */
    static float[] energy(int handle, double[] rangesMix, double mixRate) {
        long[] inf = Native.audioInfo(handle);
        double k = inf[1] > 0 && mixRate > 0 ? inf[1] / mixRate : 1;
        double[] r = new double[rangesMix.length];
        for (int i = 0; i < r.length; i++) r[i] = rangesMix[i] * k;
        return Native.rangeEnergy(handle, r);
    }

    /** Soma ponderada dos cromagramas de vários trechos (12 por trecho) → um vetor normalizado. */
    static float[] sum(float[] perRange, float[] weights) {
        float[] c = new float[12];
        int n = perRange.length / 12;
        for (int i = 0; i < n; i++) {
            float w = weights == null ? 1 : weights[i];
            for (int k = 0; k < 12; k++) c[k] += perRange[i * 12 + k] * w;
        }
        normalize(c);
        return c;
    }

    static void normalize(float[] c) {
        float s = 0;
        for (float v : c) s += v;
        if (s > 0) for (int k = 0; k < 12; k++) c[k] /= s;
    }

    private static double corr(double[] a, float[] b, int rot) {
        double ma = 0, mb = 0;
        for (int k = 0; k < 12; k++) { ma += a[k]; mb += b[k]; }
        ma /= 12;
        mb /= 12;
        double num = 0, da = 0, db = 0;
        for (int k = 0; k < 12; k++) {
            double x = a[k] - ma, y = b[Math.floorMod(k + rot, 12)] - mb;
            num += x * y;
            da += x * x;
            db += y * y;
        }
        return da > 0 && db > 0 ? num / Math.sqrt(da * db) : 0;
    }

    /** Tom pelo cromagrama (Krumhansl-Schmuckler). Devolve {tom, confiança×1000}. */
    static int[] key(float[] chroma) {
        int best = -1;
        double bv = -2, second = -2;
        for (int r = 0; r < 12; r++) {
            for (int m = 0; m < 2; m++) {
                double v = corr(m == 0 ? MAJOR : MINOR, chroma, r);
                if (v > bv) { second = bv; bv = v; best = r + 12 * m; } else if (v > second) second = v;
            }
        }
        return new int[]{best, (int) Math.round(Math.max(0, bv - second) * 1000)};
    }

    /**
     * Semitons para transpor a MELODIA (voz) e ela casar com a HARMONIA da base: correlação entre o cromagrama da
     * voz transposto e o da base, com uma leve preferência por transposições pequenas (soam mais naturais).
     * Devolve {semitons -6..+5, qualidade×1000}.
     */
    static int[] bestShift(float[] melody, float[] base) {
        int best = 0;
        double bv = -9;
        for (int s = -6; s <= 5; s++) {
            double num = 0, da = 0, db = 0, mm = 1 / 12.0;
            for (int k = 0; k < 12; k++) {
                double x = melody[Math.floorMod(k - s, 12)] - mm, y = base[k] - mm;
                num += x * y;
                da += x * x;
                db += y * y;
            }
            double v = (da > 0 && db > 0 ? num / Math.sqrt(da * db) : 0) - 0.015 * Math.abs(s);
            if (v > bv) { bv = v; best = s; }
        }
        return new int[]{best, (int) Math.round(bv * 1000)};
    }

    /**
     * Divide a transposição entre a voz e a base para nenhuma ir longe (voz muito transposta soa robótica):
     * {voz, base}, com voz - base = s.
     */
    static int[] splitShift(int s) {
        int a = Math.abs(s), sg = s < 0 ? -1 : 1;
        int[] voice = {0, 1, 2, 2, 2, 3, 3}; // |s| 0..6
        int v = sg * voice[Math.min(6, a)];
        return new int[]{v, v - s};
    }

    // ───────────────────────── acordes ─────────────────────────

    /** Acorde: raiz (classe de nota) + menor? */
    static final class Chord {
        final int root;
        final boolean minor;
        final int degree; // 0..6 no campo harmônico

        Chord(int root, boolean minor, int degree) {
            this.root = root;
            this.minor = minor;
            this.degree = degree;
        }

        int[] tones() { return new int[]{root, (root + (minor ? 3 : 4)) % 12, (root + 7) % 12}; }

        String name() { return NAMES[root] + (minor ? "m" : ""); }
    }

    /** Os 6 acordes úteis do campo harmônico (sem o diminuto). */
    static Chord[] diatonic(int key) {
        int t = root(key);
        int[] sc = minor(key) ? SCALE_MINOR : SCALE_MAJOR;
        boolean[] qual = minor(key) ? new boolean[]{true, false, false, true, true, false, false}
                : new boolean[]{false, true, true, false, false, true, false};
        java.util.List<Chord> out = new java.util.ArrayList<>();
        for (int d = 0; d < 7; d++) {
            if (!minor(key) && d == 6) continue; // vii° maior
            if (minor(key) && d == 1) continue;  // ii° menor
            out.add(new Chord((t + sc[d]) % 12, qual[d], d));
        }
        return out.toArray(new Chord[0]);
    }

    /** Acorde do grau d (0..6) do tom. */
    static Chord degree(int key, int d) {
        for (Chord c : diatonic(key)) if (c.degree == d) return c;
        return diatonic(key)[0];
    }

    /**
     * Harmoniza a voz: um acorde por compasso, escolhido pelas notas que a voz canta naquele compasso.
     * chroma: 12 por compasso; energy: energia da voz por compasso (compasso calado segue a progressão padrão).
     */
    static Chord[] harmonize(int key, float[] chroma, float[] energy, int[] fallbackDegrees) {
        Chord[] dia = diatonic(key);
        int n = chroma.length / 12;
        float max = 0;
        for (float e : energy) max = Math.max(max, e);
        Chord[] out = new Chord[n];
        Chord prev = null;
        for (int i = 0; i < n; i++) {
            if (energy[i] < max * 0.18f) {
                out[i] = degree(key, fallbackDegrees[i % fallbackDegrees.length]);
                prev = out[i];
                continue;
            }
            Chord best = dia[0];
            double bv = -9;
            for (Chord c : dia) {
                int[] t = c.tones();
                double v = 1.0 * chroma[i * 12 + t[0]] + 0.85 * chroma[i * 12 + t[1]] + 0.6 * chroma[i * 12 + t[2]];
                for (int k = 0; k < 12; k++) if (k != t[0] && k != t[1] && k != t[2]) v -= 0.25 * chroma[i * 12 + k];
                if (c.degree == 0 || c.degree == 3 || c.degree == 4 || c.degree == 5) v += 0.02; // graus fortes
                if (prev != null && prev.root == c.root) v += (i % 2 == 1) ? 0.05 : 0.02;   // harmonia muda de 2 em 2
                if (v > bv) { bv = v; best = c; }
            }
            out[i] = best;
            prev = best;
        }
        return out;
    }

    /** Nota MIDI da classe pc mais perto de center. */
    static int near(int pc, int center) {
        int n = center - Math.floorMod(center - pc, 12);
        if (center - n > 6) n += 12;
        return n;
    }

    /** Tríade com inversão perto de center (condução de vozes suave). */
    static int[] voicing(Chord c, int center) {
        int[] t = c.tones();
        int[] v = new int[3];
        for (int i = 0; i < 3; i++) v[i] = near(t[i], center);
        java.util.Arrays.sort(v);
        return v;
    }

    private Harmony() {}
}
