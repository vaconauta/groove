package com.bruno.groove;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Clipes de áudio do estúdio: decodifica a fonte uma vez (música do celular ou stem salvo) e
 * renderiza o trecho esticado no BPM do projeto, sem mudar o tom. Tudo em segundo plano.
 */
final class AudioClips {
    private static final AtomicInteger nextId = new AtomicInteger(1000);
    private static final HashMap<String, Integer> handles = new HashMap<>();
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();
    private static final Handler ui = new Handler(Looper.getMainLooper());

    /** Handle decodificado da fonte (cacheado). Bloqueia. */
    static synchronized int handle(Context c, String src) {
        Integer h = handles.get(src);
        if (h != null && h != 0) return h;
        int nh = 0;
        if (src.startsWith("uri:")) nh = MusicLibrary.decode(c, Uri.parse(src.substring(4)));
        else if (src.startsWith("pcm:")) nh = Native.loadPcm(src.substring(4));
        if (nh != 0) handles.put(src, nh);
        return nh;
    }

    static double speedFor(Project p, Project.AudioRef r) {
        return r.srcBpm > 0 ? p.bpm / r.srcBpm : 1.0;
    }

    /** Prepara os clipes que ainda não têm buffer (ou todos, se force). done roda na UI. */
    static void prepare(Context ctx, Project p, boolean force, Runnable done) {
        Context c = ctx.getApplicationContext();
        ArrayList<Project.Clip> todo = new ArrayList<>();
        for (Project.Clip cl : p.playlist) if (cl.audio && cl.ref != null && (force || cl.clipId == 0)) todo.add(cl);
        if (todo.isEmpty()) {
            ui.post(done);
            return;
        }
        double speedSnapshot = p.bpm;
        worker.execute(() -> {
            for (Project.Clip cl : todo) {
                int h = handle(c, cl.ref.src);
                if (h == 0) continue;
                int id = nextId.incrementAndGet();
                if (Native.clipRender(id, h, cl.ref.start, cl.ref.frames, speedFor(p, cl.ref), cl.ref.semitones)) {
                    int old = cl.clipId;
                    cl.clipId = id;
                    if (old != 0) Native.clipDrop(old);
                }
            }
            ui.post(() -> {
                if (p.bpm == speedSnapshot) done.run();
                else prepare(c, p, true, done); // BPM mudou no meio: refaz
            });
        });
    }

    private AudioClips() {}
}
