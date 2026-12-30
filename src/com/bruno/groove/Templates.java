package com.bruno.groove;

import java.util.Arrays;

/** Gera um projeto editável a partir de ritmo + progressão: o "arranjador" da banda. */
final class Templates {
    private static int seed = 12345;

    private static int humanize(int vel) {
        seed = seed * 1103515245 + 12345;
        int d = ((seed >> 16) & 0x7FFF) % 11 - 5; // ±5
        return Math.max(1, Math.min(127, vel + d));
    }

    private static int vel(char c) {
        switch (c) {
            case 'X': return 112;
            case 'x': return 88;
            case 'o': return 56;
            default: return 0;
        }
    }

    /** Duração em passos: o próprio passo + os '_' que seguem. */
    private static int hold(String pat, int abs) {
        int len = 1, n = pat.length();
        while (len < n && pat.charAt((abs + len) % n) == '_') len++;
        return len;
    }

    private static int bassMidi(int pc) {
        return 28 + Chords.mod(pc - 4); // E1 (28) a D#2 (39)
    }

    private static int bassNote(Chords.Chord ch, Chords.Chord next, char c, int tr) {
        int root = bassMidi(ch.root + tr);
        switch (c) {
            case 'R': return bassMidi(ch.bass + tr);
            case '3': return root + ch.third();
            case '5': return root + ch.fifth();
            case '6': return root + 9;
            case '7': return root + ch.seventh();
            case '8': return root + 12;
            case 'A':
                if (next == null || next.bass == ch.bass) return root + ch.fifth();
                return bassMidi(next.bass + tr) - 1;
            default: return root;
        }
    }

    /** Acorde em posição fechada a partir de `lo` (o voice leading sai de graça). */
    private static int[] voicing(Chords.Chord ch, int tr, int lo, int kind) {
        if (kind == Styles.Layer.POWER) {
            int root = lo + Chords.mod(ch.root + tr - lo);
            return new int[]{root, root + 7, root + 12};
        }
        int[] pcs = ch.pitchClasses();
        int[] out = new int[pcs.length];
        for (int i = 0; i < pcs.length; i++) out[i] = lo + Chords.mod(pcs[i] + tr - lo);
        Arrays.sort(out);
        return out;
    }

    static Project generate(Styles.Style s, String progText, int transpose) {
        Chords.Prog prog = Chords.parseProg(progText);
        Project p = new Project();
        p.style = s.name;
        p.bpm = s.bpm;
        p.swing = s.swing;
        p.beatsPerBar = s.beats();
        int nBars = Math.max(1, prog.bars.size());
        while (nBars < 4) nBars *= 2; // loop de pelo menos 4 compassos
        Project.Pattern groove = p.cur();
        groove.name = "Groove";
        groove.bars = nBars;
        String first = prog.bars.isEmpty() ? "" : prog.bars.get(0)[0].name(transpose);
        p.name = s.name + (first.isEmpty() ? "" : " em " + first);

        int step = Project.SIXTEENTH;
        p.addTrack("Bateria", Project.DRUMS, s.kit).volume = 0.85f;
        java.util.List<int[]> drums = p.notes(0);
        java.util.List<int[]> bass = null;
        if (!prog.bars.isEmpty()) {
            p.addTrack("Baixo", 0, s.bassProgram);
            bass = p.notes(1);
        }
        int nLayers = prog.bars.isEmpty() ? 0 : s.layers.length;
        @SuppressWarnings("unchecked")
        java.util.List<int[]>[] layers = new java.util.List[nLayers];
        for (int i = 0; i < nLayers; i++) {
            Project.Track lt = p.addTrack(s.layers[i].name, 0, s.layers[i].program);
            lt.volume = i == 0 ? 0.75f : 0.55f;
            lt.pan = i == 0 ? 0.42f : 0.62f;
            layers[i] = p.notes(2 + i);
        }

        for (int bar = 0; bar < nBars; bar++) {
            for (int st = 0; st < s.spb; st++) {
                int abs = bar * s.spb + st;
                int tick = abs * step;
                for (Styles.Row row : s.drums) {
                    int v = vel(row.p.charAt(abs % row.p.length()));
                    if (v > 0) drums.add(new int[]{tick, step, row.key, humanize(v)});
                }
                if (prog.bars.isEmpty()) continue;
                Chords.Chord ch = prog.at(bar, st, s.spb);

                char bc = s.bass.charAt(abs % s.bass.length());
                if (bc != '.' && bc != '_') {
                    int len = hold(s.bass, abs) * step;
                    int midi = bassNote(ch, prog.next(bar, st, s.spb), bc, transpose);
                    bass.add(new int[]{tick, len - 4, midi, humanize(bc == 'A' ? 80 : 100)});
                }

                for (int li = 0; li < layers.length; li++) {
                    Styles.Layer L = s.layers[li];
                    String pat = L.p != null ? L.p : s.keys;
                    char kc = pat.charAt(abs % pat.length());
                    int v = vel(kc);
                    if (v == 0) continue;
                    int len = hold(pat, abs) * step - 6;
                    int[] notes = voicing(ch, transpose, L.lo, L.kind);
                    if (L.kind == Styles.Layer.ARPEGGIO) {
                        // arpejo: uma nota por ataque, subindo e voltando
                        int idx = (abs / 2) % (notes.length * 2 - 2 > 0 ? notes.length * 2 - 2 : 1);
                        int ni = idx < notes.length ? idx : notes.length * 2 - 2 - idx;
                        layers[li].add(new int[]{tick, step * 2, notes[ni], humanize(v)});
                        continue;
                    }
                    // batida do violão: alterna para baixo/para cima e espalha as cordas (strum)
                    boolean up = L.strumMs > 0 && (st % 4) == 2;
                    int strumTicks = Math.max(0, Math.round(L.strumMs / 1000f * p.bpm / 60f * Project.PPQ));
                    for (int i = 0; i < notes.length; i++) {
                        int order = up ? notes.length - 1 - i : i;
                        int t = tick + order * strumTicks;
                        layers[li].add(new int[]{t, Math.max(6, len - order * strumTicks), notes[i],
                                humanize(up ? v - 14 : v)});
                    }
                }
            }
        }
        for (int t = 0; t < p.tracks.size(); t++) Project.sort(p.notes(t));
        arrange(p, nBars);
        return p;
    }

    /** Arranjo automático na playlist: Intro (harmonia) → Groove ×2 → Breque (bateria+baixo) → Groove ×2. */
    private static void arrange(Project p, int bars) {
        Project.Pattern intro = p.clonePattern(0, "Intro");
        intro.color = 0xFF7FA7E8;
        Project.notes(intro, 0).clear(); // sem bateria
        if (p.tracks.size() > 1) Project.notes(intro, 1).clear(); // sem baixo
        int brBars = Math.max(1, bars / 2);
        Project.Pattern breque = p.clonePattern(0, "Breque");
        breque.color = 0xFFE4683C;
        breque.bars = brBars;
        int brTicks = brBars * p.barTicks();
        for (int t = 0; t < p.tracks.size(); t++) {
            java.util.List<int[]> ns = Project.notes(breque, t);
            if (t >= 2) ns.clear(); // só bateria e baixo
            for (int i = ns.size() - 1; i >= 0; i--) if (ns.get(i)[0] >= brTicks) ns.remove(i);
        }
        int at = 0;
        at = place(p, 1, at, bars);
        at = place(p, 0, at, bars * 2);
        at = place(p, 2, at, brBars);
        place(p, 0, at, bars * 2);
        p.curPattern = 0;
    }

    private static int place(Project p, int pattern, int startBar, int len) {
        Project.Clip c = new Project.Clip();
        c.pattern = pattern;
        c.startBar = startBar;
        c.lenBars = len;
        c.lane = 0;
        p.playlist.add(c);
        return startBar + len;
    }

    static Project empty() {
        Project p = new Project();
        p.name = "Projeto em branco";
        p.bpm = 100;
        Project.Track d = p.addTrack("Bateria", Project.DRUMS, Styles.KIT_STANDARD);
        d.volume = 0.85f;
        p.addTrack("Baixo", 0, 33);
        p.addTrack("Piano", 0, 0);
        return p;
    }

    private Templates() {}
}
