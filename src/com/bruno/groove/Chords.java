package com.bruno.groove;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * Leitura de cifra no padrão brasileiro (Cifra Club): C, Am, G7, C7M, Am7(b5), Bº, D/F#,
 * E7(9), C9 (= add9, como se escreve aqui), A4 (= sus4), F#m7, Bb6...
 */
final class Chords {
    static final String[] NAMES = {"C", "C#", "D", "Eb", "E", "F", "F#", "G", "Ab", "A", "Bb", "B"};

    static int mod(int n) {
        return ((n % 12) + 12) % 12;
    }

    static final class Chord {
        final int root, bass;
        final int[] iv; // intervalos a partir da tônica (0 incluso)
        final String suffix;

        Chord(int root, int bass, int[] iv, String suffix) {
            this.root = mod(root);
            this.bass = mod(bass);
            this.iv = iv;
            this.suffix = suffix;
        }

        String name(int tr) {
            String s = NAMES[mod(root + tr)] + suffix;
            if (bass != root) s += "/" + NAMES[mod(bass + tr)];
            return s;
        }

        int interval(int... wanted) {
            for (int w : wanted) for (int i : iv) if (i == w) return i;
            return -1;
        }

        int third() {
            int t = interval(3, 4);
            return t < 0 ? (interval(5, 2) < 0 ? 4 : interval(5, 2)) : t;
        }

        int fifth() {
            int f = interval(7, 6, 8);
            return f < 0 ? 7 : f;
        }

        int seventh() {
            int s = interval(10, 11, 9);
            return s < 0 ? 10 : s;
        }

        /** Classes de altura para o teclado (sem repetição; corta a 5ª se passar de 4 notas). */
        int[] pitchClasses() {
            TreeSet<Integer> pcs = new TreeSet<>();
            for (int i : iv) pcs.add(mod(i));
            if (pcs.size() > 4 && fifth() == 7) pcs.remove(7);
            int[] out = new int[pcs.size()];
            int k = 0;
            for (int p : pcs) out[k++] = mod(root + p);
            return out;
        }
    }

    // ───────────────────────── reconhecimento ─────────────────────────

    /** Formas reconhecidas (sufixo em cifra brasileira + intervalos a partir da tônica). */
    private static final String[] SUFFIX = {
        "", "m", "5", "4", "2", "dim", "aug", "6", "m6", "7", "7M", "m7", "m7M",
        "dim7", "m7(b5)", "7(b5)", "7(#5)", "7(9)", "7M(9)", "m9", "m(9)", "6(9)", "7sus4", "9"
    };
    private static final int[][] TEMPLATE = {
        {0, 4, 7}, {0, 3, 7}, {0, 7}, {0, 5, 7}, {0, 2, 7}, {0, 3, 6}, {0, 4, 8},
        {0, 4, 7, 9}, {0, 3, 7, 9}, {0, 4, 7, 10}, {0, 4, 7, 11}, {0, 3, 7, 10}, {0, 3, 7, 11},
        {0, 3, 6, 9}, {0, 3, 6, 10}, {0, 4, 6, 10}, {0, 4, 8, 10},
        {0, 4, 7, 10, 2}, {0, 4, 7, 11, 2}, {0, 3, 7, 10, 2}, {0, 3, 7, 2}, {0, 4, 7, 9, 2},
        {0, 5, 7, 10}, {0, 4, 7, 2}
    };

    static String detect(int[] notes) {
        return detect(notes, notes == null ? 0 : notes.length);
    }

    /** Nome do acorde formado pelas notas MIDI (ex.: "C7M/E"), ou null se não houver notas. */
    static String detect(int[] notes, int count) {
        if (notes == null || count == 0) return null;
        boolean[] has = new boolean[12];
        int lowest = notes[0];
        for (int k = 0; k < count; k++) {
            int n = notes[k];
            has[mod(n)] = true;
            if (n < lowest) lowest = n;
        }
        int bass = mod(lowest);
        int distinct = 0;
        for (boolean b : has) if (b) distinct++;
        if (distinct == 1) return NAMES[bass];

        String best = null;
        int bestScore = Integer.MIN_VALUE;
        for (int root = 0; root < 12; root++) {
            if (!has[root]) continue;
            for (int t = 0; t < TEMPLATE.length; t++) {
                boolean[] in = new boolean[12];
                int matched = 0, missing = 0;
                for (int iv : TEMPLATE[t]) {
                    int pc = mod(root + iv);
                    in[pc] = true;
                    if (has[pc]) matched++; else missing++;
                }
                if (matched < 2) continue;
                int extra = 0;
                for (int pc = 0; pc < 12; pc++) if (has[pc] && !in[pc]) extra++;
                int score = matched * 3 - missing * 2 - extra * 2 + (root == bass ? 1 : 0);
                if (score > bestScore) {
                    bestScore = score;
                    best = NAMES[root] + SUFFIX[t] + (bass == root ? "" : "/" + NAMES[bass]);
                }
            }
        }
        return best;
    }

    private static int letter(char c) {
        switch (Character.toUpperCase(c)) {
            case 'C': return 0;
            case 'D': return 2;
            case 'E': return 4;
            case 'F': return 5;
            case 'G': return 7;
            case 'A': return 9;
            case 'B': return 11;
            default: return -1;
        }
    }

    /** Nota isolada ("F#", "Bb") ou Integer.MIN_VALUE. */
    private static int note(String s) {
        if (s.isEmpty()) return Integer.MIN_VALUE;
        int n = letter(s.charAt(0));
        if (n < 0 || !Character.isUpperCase(s.charAt(0))) return Integer.MIN_VALUE;
        if (s.length() == 1) return n;
        String a = s.substring(1);
        if (a.equals("#") || a.equals("♯")) return n + 1;
        if (a.equals("b") || a.equals("♭")) return n - 1;
        return Integer.MIN_VALUE;
    }

    private static boolean take(StringBuilder q, String pat) {
        int i = q.indexOf(pat);
        if (i < 0) return false;
        q.delete(i, i + pat.length());
        return true;
    }

    static Chord parse(String t) {
        t = t.trim();
        if (t.isEmpty() || !Character.isUpperCase(t.charAt(0))) return null;
        int root = letter(t.charAt(0));
        if (root < 0) return null;
        int i = 1;
        if (i < t.length() && (t.charAt(i) == '#' || t.charAt(i) == '♯')) { root++; i++; }
        else if (i < t.length() && (t.charAt(i) == 'b' || t.charAt(i) == '♭')) { root--; i++; }
        String rest = t.substring(i);
        int bass = root;
        int sl = rest.lastIndexOf('/');
        if (sl >= 0) {
            int b = note(rest.substring(sl + 1));
            if (b != Integer.MIN_VALUE) {
                bass = b;
                rest = rest.substring(0, sl);
            }
        }
        String suffix = rest;
        StringBuilder q = new StringBuilder(rest.replace("(", "").replace(")", "")
                .replace(" ", "").replace("/", "").replace(",", ""));

        boolean minor = false, dim = false;
        int third = 4, fifth = 7;
        TreeSet<Integer> ext = new TreeSet<>();

        if (take(q, "maj7") || take(q, "7M") || take(q, "M7") || take(q, "7+")) ext.add(11);
        if (q.indexOf("min") == 0) { minor = true; q.delete(0, 3); }
        else if (q.indexOf("m") == 0) { minor = true; q.delete(0, 1); }
        if (take(q, "dim") || take(q, "º") || take(q, "°") || (q.indexOf("o") == 0 && take(q, "o"))) {
            dim = true;
            minor = true;
            fifth = 6;
        }
        if (minor) third = 3;
        if (take(q, "sus4") || take(q, "sus")) third = 5;
        if (take(q, "sus2")) third = 2;
        if (take(q, "add9")) ext.add(14);
        if (take(q, "b9")) ext.add(13);
        if (take(q, "#9")) ext.add(15);
        if (take(q, "b13")) ext.add(20);
        if (take(q, "13")) ext.add(21);
        if (take(q, "#11")) ext.add(18);
        if (take(q, "11")) ext.add(17);
        if (take(q, "b5") || take(q, "5-")) fifth = 6;
        if (take(q, "#5") || take(q, "5+") || take(q, "aug") || take(q, "+")) fifth = 8;
        if (take(q, "9")) ext.add(14);
        if (take(q, "7")) ext.add(dim ? 9 : 10);
        if (take(q, "6")) ext.add(9);
        if (take(q, "4")) third = 5;
        if (take(q, "2")) third = 2;
        if (take(q, "5")) third = -1; // power chord (C5)
        if (q.length() > 0) return null; // sobrou algo que não é cifra (palavra da letra, por ex.)

        ArrayList<Integer> iv = new ArrayList<>();
        iv.add(0);
        if (third >= 0) iv.add(third);
        iv.add(fifth);
        iv.addAll(ext);
        int[] arr = new int[iv.size()];
        for (int k = 0; k < arr.length; k++) arr[k] = iv.get(k);
        return new Chord(root, bass, arr, suffix);
    }

    /** Progressão: lista de compassos; cada compasso tem 1+ acordes que dividem o tempo. */
    static final class Prog {
        final List<Chord[]> bars;
        final List<String> bad;

        Prog(List<Chord[]> bars, List<String> bad) {
            this.bars = bars;
            this.bad = bad;
        }

        Chord at(int bar, int step, int spb) {
            if (bars.isEmpty()) return null;
            Chord[] b = bars.get(mod2(bar, bars.size()));
            return b[Math.min(b.length - 1, step * b.length / spb)];
        }

        /** Próximo acorde diferente a partir de (bar, step): usado na nota de aproximação do baixo. */
        Chord next(int bar, int step, int spb) {
            Chord cur = at(bar, step, spb);
            Chord[] b = bars.get(mod2(bar, bars.size()));
            int slot = Math.min(b.length - 1, step * b.length / spb);
            if (slot + 1 < b.length) return b[slot + 1];
            return at(bar + 1, 0, spb) != null ? at(bar + 1, 0, spb) : cur;
        }

        private static int mod2(int a, int n) {
            return ((a % n) + n) % n;
        }
    }

    /**
     * "G D Em C" → 1 acorde por compasso. Com barras: "| Am7 D7 | G7M |" → acordes do mesmo compasso
     * dividem o tempo. "%" repete o compasso anterior. Palavras que não são cifra são ignoradas.
     */
    static Prog parseProg(String text) {
        List<Chord[]> bars = new ArrayList<>();
        List<String> bad = new ArrayList<>();
        String norm = text.replace('\n', ' ').trim();
        boolean barred = norm.contains("|");
        String[] groups = barred ? norm.split("\\|") : norm.split("\\s+");
        for (String g : groups) {
            g = g.trim();
            if (g.isEmpty()) continue;
            if (g.equals("%")) {
                if (!bars.isEmpty()) bars.add(bars.get(bars.size() - 1));
                continue;
            }
            List<Chord> cs = new ArrayList<>();
            for (String tok : g.split("\\s+")) {
                if (tok.isEmpty()) continue;
                Chord c = parse(tok);
                if (c != null) cs.add(c);
                else bad.add(tok);
            }
            if (!cs.isEmpty()) bars.add(cs.toArray(new Chord[0]));
        }
        return new Prog(bars, bad);
    }
}
