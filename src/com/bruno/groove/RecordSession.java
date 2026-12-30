package com.bruno.groove;

import android.content.Context;
import android.util.SparseArray;

import java.util.ArrayList;
import java.util.List;

/**
 * Gravação do instrumento direto no piano roll: cada nota tocada vira nota no canal escolhido,
 * no padrão atual, com o tempo compensado pela latência do áudio. Sobrepõe (overdub) a cada volta.
 */
final class RecordSession {
    static RecordSession active;

    final Project project;
    final String projectId;
    final int track;
    final boolean quantize;
    private final double latencyTicks;
    private final SparseArray<int[]> open = new SparseArray<>();
    final ArrayList<int[]> captured = new ArrayList<>();

    RecordSession(Project p, int track, boolean quantize) {
        this.project = p;
        this.projectId = p.id;
        this.track = track;
        this.quantize = quantize;
        // o que você ouve agora saiu do motor "latência" atrás: desconta para a nota cair onde você tocou
        latencyTicks = Native.latencyMs() / 1000.0 * p.bpm / 60.0 * Project.PPQ;
    }

    private int loop() {
        return project.loopTicks();
    }

    private int now() {
        int t = (int) Math.round(Native.playhead() - latencyTicks);
        int l = loop();
        return ((t % l) + l) % l;
    }

    void noteOn(int finger, int key, float vel) {
        if (Native.isCounting()) return; // ainda na contagem
        if (open.get(finger) != null) noteOff(finger); // glissando: o mesmo dedo trocou de nota
        int[] n = {now(), 0, key, Math.max(1, Math.min(127, Math.round(vel * 127)))};
        open.put(finger, n);
    }

    void noteOff(int finger) {
        int[] n = open.get(finger);
        if (n == null) return;
        open.remove(finger);
        int len = now() - n[0];
        if (len <= 0) len += loop();
        n[1] = Math.max(Project.SIXTEENTH / 2, len);
        if (quantize) {
            int q = Project.SIXTEENTH;
            n[0] = (Math.round(n[0] / (float) q) * q) % loop();
            n[1] = Math.max(q, Math.round(n[1] / (float) q) * q);
        }
        captured.add(n);
        List<int[]> dst = project.notes(track);
        dst.add(n);
        Project.sort(dst);
        project.uploadNotes(); // já toca na próxima volta
    }

    /** Fecha notas presas e salva. */
    void finish(Context c) {
        int[] fingers = new int[open.size()];
        for (int i = 0; i < fingers.length; i++) fingers[i] = open.keyAt(i);
        for (int f : fingers) noteOff(f);
        project.save(c);
        active = null;
    }
}
