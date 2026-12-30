package com.bruno.groove;

import android.app.Activity;
import android.os.Bundle;
import android.view.WindowManager;

/**
 * Teste dos stems na NPU, no processo ":lab" (um abort da NPU não derruba o resto do app).
 * adb: am start -n com.bruno.groove/.LabActivity --es song "trecho do nome"
 */
public class LabActivity extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setBackgroundColor(Views.BG);
        if (b != null) return;
        String export = getIntent().getStringExtra("export");
        if (export != null) new Thread(() -> export(export)).start();
        else if (getIntent().getBooleanExtra("probe", false)) new Thread(this::probe).start();
        else if (getIntent().getBooleanExtra("stems", false)) AiLab.stemsTest(this, getIntent().getStringExtra("song"),
                getIntent().getBooleanExtra("cpu", false) ? "cpu" : getIntent().getBooleanExtra("gpu", false) ? "gpu" : "npu");
    }

    /** Copia análise e stems (e o áudio das músicas cujo nome contém filtro) para Android/data/.../files/export. */
    private void export(String filter) {
        java.io.File out = new java.io.File(getExternalFilesDir(null), "export");
        java.io.File[] tracks = new java.io.File(getFilesDir(), "tracks").listFiles();
        try {
            String want = filter.toLowerCase(java.util.Locale.ROOT), stemsKey = getIntent().getStringExtra("key");
            StringBuilder list = new StringBuilder();
            if (tracks != null) for (java.io.File t : tracks) {
                java.io.File meta = new java.io.File(t, "meta.json");
                String m = meta.exists() ? new String(java.nio.file.Files.readAllBytes(meta.toPath()), "UTF-8") : "";
                boolean hit = m.toLowerCase(java.util.Locale.ROOT).contains(want), main = t.getName().equals(stemsKey);
                list.append(t.getName()).append(' ').append(m).append(System.lineSeparator());
                if (!hit && !main) continue;
                java.io.File d = new java.io.File(out, t.getName());
                //noinspection ResultOfMethodCallIgnored
                d.mkdirs();
                java.io.File[] fs = t.listFiles();
                if (fs != null) for (java.io.File f : fs)
                    if (!f.getName().equals("wave.bin") && (main || !f.getName().endsWith(".pcm"))) copy(f, new java.io.File(d, f.getName()));
                if (t.getName().startsWith("au_")) {
                    java.io.File mp3 = new java.io.File(getFilesDir(), "online/audius/" + t.getName().substring(3) + ".mp3");
                    if (mp3.exists()) copy(mp3, new java.io.File(out, t.getName() + ".mp3"));
                }
            }
            java.nio.file.Files.write(new java.io.File(out, "songs.txt").toPath(), list.toString().getBytes("UTF-8"));
            android.util.Log.i("GrooveAI", "export fim");
        } catch (Exception e) {
            android.util.Log.e("GrooveAI", "export fim com erro: " + e);
        }
        runOnUiThread(this::finish);
    }

    /** Cópia por fluxo: o arquivo novo nasce com permissão que o adb consegue ler. */
    private static void copy(java.io.File from, java.io.File to) throws java.io.IOException {
        try (java.io.InputStream in = new java.io.FileInputStream(from); java.io.OutputStream o = new java.io.FileOutputStream(to)) {
            byte[] b = new byte[1 << 16];
            int n;
            while ((n = in.read(b)) > 0) o.write(b, 0, n);
        }
    }

    /** Compila na NPU cada probe_*.onnx da pasta externa (para achar qual operação a NPU não consegue montar). */
    private void probe() {
        memGuard();
        java.io.File[] fs = getExternalFilesDir(null).listFiles((d, n) -> n.startsWith("probe_"));
        if (fs == null) return;
        java.util.Arrays.sort(fs);
        for (java.io.File f : fs) {
            try {
                byte[] m = java.nio.file.Files.readAllBytes(f.toPath());
                android.util.Log.i("GrooveAI", f.getName() + " -> " + Native.aiBench(m, "npu", getApplicationInfo().nativeLibraryDir, 2));
            } catch (java.io.IOException e) {
                android.util.Log.i("GrooveAI", f.getName() + ": " + e);
            }
        }
        android.util.Log.i("GrooveAI", "probe fim");
    }

    private void memGuard() {
        Thread t = new Thread(() -> {
            while (true) {
                try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader("/proc/self/statm"))) {
                    long mb = Long.parseLong(r.readLine().split(" ")[1]) * 4096 / (1024 * 1024);
                    if (mb > 3000) { android.util.Log.e("GrooveAI", "probe fim: passou de " + mb + " MB, encerrando"); System.exit(3); }
                    Thread.sleep(200);
                } catch (Exception e) {
                    return;
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }
}
