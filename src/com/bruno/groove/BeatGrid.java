package com.bruno.groove;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Grade de batidas do lado Java: a mesma conta do motor (cpp/dj.hpp, Deck::phase/posAt) para desenhar,
 * quantizar e medir a fase; mais a edição da grade e as seções da música.
 * Fase 0 = um tempo 1; fase inteira = em cima da batida.
 */
final class BeatGrid {
    static final int PHRASE_BARS = 8; // uma frase = 8 compassos (32 batidas): é por frase que se mixa

    static boolean dyn(TrackStore.Info i) {
        return i != null && i.beats != null && i.beats.length >= 8;
    }

    static double fixedLen(TrackStore.Info i) {
        return i != null && i.bpm > 0 ? 60.0 / i.bpm * (i.rate > 0 ? i.rate : 44100) : 0;
    }

    private static double index(double[] b, double p) {
        int n = b.length;
        if (p <= b[0]) return (p - b[0]) / (b[1] - b[0]);
        if (p >= b[n - 1]) return (n - 1) + (p - b[n - 1]) / (b[n - 1] - b[n - 2]);
        int k = Arrays.binarySearch(b, p);
        int i = k >= 0 ? k : -k - 2;
        if (i >= n - 1) i = n - 2;
        return i + (p - b[i]) / (b[i + 1] - b[i]);
    }

    private static double indexPos(double[] b, double x) {
        int n = b.length;
        if (x <= 0) return b[0] + x * (b[1] - b[0]);
        if (x >= n - 1) return b[n - 1] + (x - (n - 1)) * (b[n - 1] - b[n - 2]);
        int i = (int) x;
        return b[i] + (x - i) * (b[i + 1] - b[i]);
    }

    static double phase(TrackStore.Info i, double p) {
        if (i == null || i.bpm <= 0) return 0;
        return dyn(i) ? index(i.beats, p) - i.downIdx : (p - i.firstBeat) / fixedLen(i);
    }

    static double posAt(TrackStore.Info i, double ph) {
        if (i == null || i.bpm <= 0) return 0;
        return dyn(i) ? indexPos(i.beats, ph + i.downIdx) : i.firstBeat + ph * fixedLen(i);
    }

    /** Duração da batida em p (média de ±4 batidas na grade dinâmica). */
    static double beatLenAt(TrackStore.Info i, double p) {
        if (!dyn(i)) return fixedLen(i);
        double[] b = i.beats;
        int n = b.length;
        int k = Math.max(0, Math.min(n - 1, (int) Math.floor(index(b, p))));
        int a = Math.max(0, k - 4), z = Math.min(n - 1, k + 4);
        return (b[z] - b[a]) / Math.max(1, z - a);
    }

    static double localBpm(TrackStore.Info i, double p) {
        double l = beatLenAt(i, p);
        return l > 0 ? 60.0 * i.rate / l : 0;
    }

    static double quantize(TrackStore.Info i, double p) {
        if (i == null || i.bpm <= 0) return p;
        return posAt(i, Math.round(phase(i, p)));
    }

    /** Mesmo critério do motor (Dj::syncMult): meu BPM × m ≈ BPM do mestre. */
    static double syncMult(double mine, double master) {
        if (mine <= 0 || master <= 0) return 1;
        double r = master / mine;
        if (r > 1.41421356) return 2;
        if (r < 0.70710678) return 0.5;
        return 1;
    }

    /** Manda a grade para o motor. */
    static void send(int deck, TrackStore.Info i) {
        if (i == null) return;
        Native.djGrid(deck, i.bpm, i.firstBeat, dyn(i) ? i.beats : null, i.downIdx);
    }

    // ───────────── edição ─────────────

    /** BPM ×2: na grade dinâmica, uma batida nova no meio de cada par. */
    static void doubleIt(TrackStore.Info i) {
        if (dyn(i)) {
            double[] b = i.beats, n = new double[b.length * 2 - 1];
            for (int k = 0; k < b.length; k++) {
                n[2 * k] = b[k];
                if (k + 1 < b.length) n[2 * k + 1] = (b[k] + b[k + 1]) / 2;
            }
            i.beats = n;
            i.downIdx *= 2;
        }
        i.bpm *= 2;
    }

    /** BPM ÷2: fica uma batida sim, outra não (mantendo o tempo 1). */
    static void halve(TrackStore.Info i) {
        if (dyn(i)) {
            double[] b = i.beats;
            int start = i.downIdx % 2;
            double[] n = new double[(b.length - start + 1) / 2];
            for (int k = 0; k < n.length; k++) n[k] = b[start + 2 * k];
            i.beats = n;
            i.downIdx = (i.downIdx - start) / 2;
        }
        i.bpm /= 2;
    }

    static void shift(TrackStore.Info i, double frames) {
        if (dyn(i)) for (int k = 0; k < i.beats.length; k++) i.beats[k] += frames;
        i.firstBeat += frames;
    }

    /** "O 1 é aqui": a batida mais próxima vira tempo 1 e a grade encosta exatamente em pos. */
    static void downbeatAt(TrackStore.Info i, double pos) {
        if (dyn(i)) {
            int k = (int) Math.round(index(i.beats, pos));
            k = Math.max(0, Math.min(i.beats.length - 1, k));
            shift(i, pos - i.beats[k]);
            i.downIdx = k;
            i.firstBeat = i.beats[k];
        } else {
            double bar = fixedLen(i) * 4;
            i.firstBeat = bar > 0 ? pos - Math.floor(pos / bar) * bar : pos;
        }
    }

    /** Volta para a grade fixa (BPM bpm, mantendo o tempo 1 atual). */
    static void toFixed(TrackStore.Info i, double bpm) {
        i.bpm = (float) bpm;
        i.beats = null;
        i.downIdx = 0;
    }

    // ───────────── seções ─────────────

    /** Trecho da música: frases seguidas com a mesma energia. */
    static final class Section {
        double start, end; // quadros
        int level;         // 0 baixo, 1 médio, 2 alto
        String name;
    }

    /**
     * Seções aproximadas pela energia de cada frase (8 compassos a partir do tempo 1):
     * baixa no começo = INTRO, no fim = SAÍDA, no meio = BREAK; alta = DROP; o resto = VERSO.
     */
    static List<Section> sections(TrackStore.Info i, byte[] wave) {
        List<Section> out = new ArrayList<>();
        if (i == null || wave == null || i.bpm <= 0 || i.frames <= 0) return out;
        int pts = wave.length / 3;
        double rate = i.rate > 0 ? i.rate : 44100;
        double wps = i.wavePerSec;
        int beats = PHRASE_BARS * 4;
        double ph0 = Math.floor(phase(i, 0) / beats) * beats;
        double phEnd = phase(i, i.frames);
        List<double[]> ph = new ArrayList<>(); // {início, fim, energia}
        for (double p = ph0; p < phEnd; p += beats) {
            double a = Math.max(0, posAt(i, p)), z = Math.min(i.frames, posAt(i, p + beats));
            if (z - a < rate) continue;
            int i0 = (int) (a / rate * wps), i1 = Math.min(pts, (int) (z / rate * wps));
            double e = 0;
            int n = 0;
            for (int k = Math.max(0, i0); k < i1; k++, n++)
                e += (wave[3 * k] & 0xFF) + 0.6 * (wave[3 * k + 1] & 0xFF) + 0.3 * (wave[3 * k + 2] & 0xFF);
            ph.add(new double[]{a, z, n > 0 ? e / n : 0});
        }
        if (ph.isEmpty()) return out;
        double[] es = new double[ph.size()];
        for (int k = 0; k < es.length; k++) es[k] = ph.get(k)[2];
        double[] sorted = es.clone();
        Arrays.sort(sorted);
        double ref = Math.max(1, sorted[(int) Math.min(sorted.length - 1, Math.floor(sorted.length * 0.8))]);
        for (int k = 0; k < es.length; k++) {
            double r = es[k] / ref;
            int lvl = r < 0.62 ? 0 : (r > 0.9 ? 2 : 1);
            double[] f = ph.get(k);
            Section last = out.isEmpty() ? null : out.get(out.size() - 1);
            if (last != null && last.level == lvl) last.end = f[1];
            else {
                Section s = new Section();
                s.start = f[0];
                s.end = f[1];
                s.level = lvl;
                out.add(s);
            }
        }
        for (int k = 0; k < out.size(); k++) {
            Section s = out.get(k);
            if (s.level == 2) s.name = "DROP";
            else if (s.level == 1) s.name = "VERSO";
            else s.name = k == 0 ? "INTRO" : (k == out.size() - 1 ? "SAÍDA" : "BREAK");
        }
        return out;
    }

    private BeatGrid() {}
}
