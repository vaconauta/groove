package com.bruno.groove;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayDeque;

/**
 * Separação em stems em primeiro plano (continua mesmo saindo da tela), com fila.
 * Na 1ª vez baixa o modelo HT-Demucs (demucs.cpp, MIT) do Hugging Face: ~84 MB, grátis.
 */
public final class StemService extends Service {
    static final String MODEL_URL = "https://huggingface.co/datasets/Retrobear/demucs.cpp/resolve/main/ggml-model-htdemucs-4s-f16.bin";
    static final long MODEL_SIZE = 83_994_361L;
    private static final String CH = "stems";
    private static final int NOTE = 7;

    interface Listener {
        void stemsChanged();
    }

    // estado lido pela UI
    static volatile String runningKey, stage = "";
    static volatile float progress;
    static volatile String lastError;
    // stems progressivos: enquanto liveKey != null, Native.stemsLiveHandles() dá os buffers parciais dessa música
    static volatile String liveKey, liveFailedKey;
    static volatile double focusFrames = -1; // agulha do deck que tem a música (a UI escreve; a separação prioriza dali)
    static Listener listener;
    private static final ArrayDeque<String[]> queue = new ArrayDeque<>(); // {chave, uri, título}
    private static final Handler ui = new Handler(Looper.getMainLooper());
    private boolean working;

    static File model(Context c) {
        File d = new File(c.getFilesDir(), "models");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return new File(d, "htdemucs-4s-f16.bin");
    }

    static boolean modelReady(Context c) {
        File f = model(c);
        return f.exists() && f.length() == MODEL_SIZE;
    }

    static synchronized boolean queued(String key) {
        if (key.equals(runningKey)) return true;
        for (String[] q : queue) if (q[0].equals(key)) return true;
        return false;
    }

    static void enqueue(Context c, MusicLibrary.Song s) {
        synchronized (StemService.class) {
            if (queued(s.key())) return;
            queue.add(new String[]{s.key(), s.uri.toString(), s.title});
        }
        Intent i = new Intent(c, StemService.class);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
        else c.startService(i);
    }

    static void cancel() {
        synchronized (StemService.class) { queue.clear(); }
        Native.cancelStems();
    }

    @Override public IBinder onBind(Intent i) {
        return null;
    }

    private Notification note(String text, int pct) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CH) == null)
            nm.createNotificationChannel(new NotificationChannel(CH, "Separação de stems", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, DjActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CH) : new Notification.Builder(this);
        return b.setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Groove · stems")
                .setContentText(text)
                .setProgress(100, pct, pct < 0)
                .setOngoing(true)
                .setContentIntent(open)
                .build();
    }

    private void update(String text, float p) {
        stage = text;
        progress = p;
        getSystemService(NotificationManager.class).notify(NOTE, note(text, p < 0 ? -1 : (int) (p * 100)));
        ui.post(() -> { if (listener != null) listener.stemsChanged(); });
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        Notification n = note("Preparando…", -1);
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        else startForeground(NOTE, n);
        if (!working) {
            working = true;
            new Thread(this::loop, "stems").start();
        }
        return START_NOT_STICKY;
    }

    private void loop() {
        while (true) {
            String[] job;
            synchronized (StemService.class) {
                job = queue.poll();
                runningKey = job == null ? null : job[0];
            }
            if (job == null) break;
            lastError = null;
            try {
                run(job[0], Uri.parse(job[1]), job[2]);
            } catch (Exception e) {
                lastError = e.getMessage();
            }
        }
        working = false;
        runningKey = null;
        ui.post(() -> {
            if (listener != null) listener.stemsChanged();
            stopForeground(true);
            stopSelf();
        });
    }

    /** Rede neural em pedaços ONNX para a NPU (tools/export_htdemucs_parts.py), em Android/data/.../files. */
    static File npuModel(Context c) {
        return c.getExternalFilesDir(null);
    }

    static boolean npuModelPresent(Context c) {
        File d = npuModel(c);
        return d != null && new File(d, "htdemucs_parts.txt").length() > 0;
    }

    static File npuCtx(Context c) {
        return new File(c.getFilesDir(), "npu_ctx");
    }

    /** Só vira o caminho normal depois que o teste no processo separado (LabActivity) passou. */
    static File npuOk(Context c) {
        return new File(c.getFilesDir(), "npu_ok");
    }

    static boolean npuReady(Context c) {
        return npuModelPresent(c) && npuOk(c).exists();
    }

    static volatile String lastNpuInfo;

    private void run(String key, Uri uri, String title) throws Exception {
        // progressivo, no ONNX Runtime (CPU: 4,4x mais rápido que o demucs.cpp e 1,7x mais rápido que o tempo real, medido 07/12)
        if (npuModelPresent(this) && runLive(key, uri, title)) return;
        if (!modelReady(this)) download();
        update("Lendo \"" + title + "\"…", -1);
        int h = MusicLibrary.decode(this, uri);
        if (h == 0) throw new Exception("não consegui abrir a música");
        String[] outs = new String[4];
        for (int i = 0; i < 4; i++) outs[i] = TrackStore.stemFile(this, key, i).getPath();
        int threads = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() - 2));
        boolean[] done = {false};
        Thread poll = new Thread(() -> {
            while (!done[0]) {
                update("Separando \"" + title + "\"… " + (int) (Native.stemsProgress() * 100) + "%", Native.stemsProgress());
                try { Thread.sleep(700); } catch (InterruptedException ignored) { break; }
            }
        });
        poll.start();
        long t0 = System.currentTimeMillis();
        boolean ok = Native.stems(model(this).getPath(), h, outs, threads);
        done[0] = true;
        poll.interrupt();
        Native.release(h);
        if (!ok) {
            for (String o : outs) //noinspection ResultOfMethodCallIgnored
                new File(o).delete();
            throw new Exception(Native.lastError());
        }
        TrackStore.Info inf = TrackStore.get(this, key);
        if (inf != null) { inf.stems = true; TrackStore.save(this, inf); }
        update("Pronto: \"" + title + "\" em " + (System.currentTimeMillis() - t0) / 1000 + " s", 1);
    }

    /**
     * Stems progressivos: os buffers nascem vazios e vão sendo preenchidos a partir da agulha do deck; a UI já liga
     * os stems no deck (onde falta, ele toca a mistura). Se falhar, devolve false e o demucs.cpp assume.
     */
    private boolean runLive(String key, Uri uri, String title) {
        update("Lendo \"" + title + "\"…", -1);
        int h = MusicLibrary.decode(this, uri);
        if (h == 0) return false;
        String[] outs = new String[4];
        for (int i = 0; i < 4; i++) outs[i] = TrackStore.stemFile(this, key, i).getPath();
        boolean npu = npuReady(this);
        String where = npu ? "NPU" : "CPU";
        focusFrames = -1;
        liveFailedKey = null;
        boolean[] done = {false};
        Thread poll = new Thread(() -> {
            while (!done[0]) {
                float r = Native.stemsLiveReady();
                if (r >= 0 && liveKey == null) liveKey = key; // os buffers existem: a UI pode ligar no deck
                if (focusFrames >= 0) Native.stemsLiveFocus(focusFrames);
                update(r < 0 ? "Preparando a separação…"
                        : "Stems ao vivo de \"" + title + "\": " + (int) (r * 100) + "% prontos", Math.max(0, r));
                try { Thread.sleep(400); } catch (InterruptedException ignored) { break; }
            }
        });
        poll.start();
        long t0 = System.currentTimeMillis();
        String info = Native.stemsLive(npuModel(this).getPath(), npuCtx(this).getPath() + (npu ? "" : "_cpu"),
                getApplicationInfo().nativeLibraryDir, h, outs);
        done[0] = true;
        poll.interrupt();
        try { poll.join(1000); } catch (InterruptedException ignored) {}
        liveKey = null;
        Native.release(h);
        if (info == null) {
            lastNpuInfo = where + " (progressivo) falhou: " + Native.lastError();
            android.util.Log.w("GrooveAI", lastNpuInfo);
            liveFailedKey = key;
            for (String o : outs) //noinspection ResultOfMethodCallIgnored
                new File(o).delete();
            return false;
        }
        lastNpuInfo = info;
        android.util.Log.i("GrooveAI", "stems " + title + ": " + info);
        TrackStore.Info inf = TrackStore.get(this, key);
        if (inf != null) { inf.stems = true; TrackStore.save(this, inf); }
        update("Pronto (" + where + "): \"" + title + "\" em " + (System.currentTimeMillis() - t0) / 1000 + " s", 1);
        return true;
    }

    /** Tenta na NPU (ou, com cpu, no ONNX Runtime da CPU); se falhar, devolve false e o demucs.cpp assume. */
    private boolean runNpu(String key, Uri uri, String title, boolean cpu) {
        String where = cpu ? "CPU" : "NPU";
        update("Lendo \"" + title + "\"…", -1);
        int h = MusicLibrary.decode(this, uri);
        if (h == 0) return false;
        String[] outs = new String[4];
        for (int i = 0; i < 4; i++) outs[i] = TrackStore.stemFile(this, key, i).getPath();
        boolean[] done = {false};
        boolean first = !cpu && !npuCtx(this).exists();
        Thread poll = new Thread(() -> {
            while (!done[0]) {
                float p = Native.stemsProgress();
                update(p <= 0.01f && first ? "Preparando o modelo para a NPU (só na 1ª vez)…"
                        : "Separando na " + where + " \"" + title + "\"… " + (int) (p * 100) + "%", p);
                try { Thread.sleep(500); } catch (InterruptedException ignored) { break; }
            }
        });
        poll.start();
        long t0 = System.currentTimeMillis();
        String info = Native.stemsNpu(npuModel(this).getPath(), npuCtx(this).getPath() + (cpu ? "_cpu" : ""),
                getApplicationInfo().nativeLibraryDir, h, outs);
        done[0] = true;
        poll.interrupt();
        Native.release(h);
        if (info == null) {
            lastNpuInfo = where + " (ONNX) falhou: " + Native.lastError();
            android.util.Log.w("GrooveAI", lastNpuInfo);
            for (String o : outs) //noinspection ResultOfMethodCallIgnored
                new File(o).delete();
            return false;
        }
        lastNpuInfo = info;
        TrackStore.Info inf = TrackStore.get(this, key);
        if (inf != null) { inf.stems = true; TrackStore.save(this, inf); }
        update("Pronto na " + where + ": \"" + title + "\" em " + (System.currentTimeMillis() - t0) / 1000 + " s", 1);
        return true;
    }

    private void download() throws Exception {
        File f = model(this), tmp = new File(f.getPath() + ".part");
        update("Baixando o modelo de stems (84 MB, só na 1ª vez)…", 0);
        HttpURLConnection con = (HttpURLConnection) new URL(MODEL_URL).openConnection();
        con.setInstanceFollowRedirects(true);
        con.setConnectTimeout(15000);
        con.setReadTimeout(30000);
        long have = 0;
        try (InputStream in = con.getInputStream(); FileOutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[1 << 16];
            int n;
            long lastUi = 0;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                have += n;
                long now = System.currentTimeMillis();
                if (now - lastUi > 400) {
                    lastUi = now;
                    update("Baixando o modelo… " + have / (1 << 20) + " de 80 MB", have / (float) MODEL_SIZE);
                }
            }
        } finally {
            con.disconnect();
        }
        if (tmp.length() != MODEL_SIZE) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new Exception("download do modelo veio incompleto");
        }
        //noinspection ResultOfMethodCallIgnored
        tmp.renameTo(f);
    }
}
