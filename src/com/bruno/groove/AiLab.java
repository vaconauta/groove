package com.bruno.groove;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.Locale;

/**
 * Lab de IA: prova e mede o acesso ao hardware de IA do aparelho. Roda o mesmo modelo (codificador
 * convolucional no formato do separador de stems, ~6 bilhões de multiplicações) na CPU, na NPU Hexagon
 * (Qualcomm QNN HTP) e na GPU Adreno (QNN GPU), e compara os tempos.
 */
final class AiLab {
    private static final String[][] BACKENDS = {{"cpu", "CPU (4 núcleos)"}, {"npu", "NPU Hexagon (QNN HTP, fp16)"}, {"gpu", "GPU Adreno (QNN GPU)"}};

    static void show(Activity a) {
        show(a, false);
    }

    static void show(Activity a, boolean autoRun) {
        Ui u = new Ui(a);
        ScrollView sv = new ScrollView(a);
        LinearLayout box = u.col();
        box.setPadding(u.dp(20), u.dp(8), u.dp(20), u.dp(8));
        sv.addView(box);
        TextView info = u.text("Aparelho: " + Build.MODEL + " · " + (Build.VERSION.SDK_INT >= 31 ? Build.SOC_MODEL : Build.HARDWARE) + "\n\n"
                + "Roda um modelo parecido com o separador de stems (6 bilhões de multiplicações) em cada processador "
                + "e mede quanto tempo leva. A 1ª vez na NPU demora para preparar o modelo.", 13, Views.MUTED, false);
        box.addView(info);
        TextView log = u.text("", 14, Views.TEXT, false);
        log.setPadding(0, u.dp(12), 0, 0);
        box.addView(log);
        AlertDialog dlg = new AlertDialog.Builder(a).setTitle("Lab de IA").setView(sv)
                .setPositiveButton("Medir", null).setNegativeButton("Fechar", null).create();
        dlg.setOnShowListener(x -> {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> run(a, log, dlg));
            if (autoRun) run(a, log, dlg);
        });
        dlg.show();
    }

    private static void run(Activity a, TextView log, AlertDialog dlg) {
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
        Handler ui = new Handler(Looper.getMainLooper());
        log.setText("Carregando o modelo…\n");
        String libDir = a.getApplicationInfo().nativeLibraryDir;
        new Thread(() -> {
            byte[] model;
            try (InputStream in = a.getAssets().open("ai_bench.onnx")) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                model = bo.toByteArray();
            } catch (Exception e) {
                ui.post(() -> {
                    log.append("Não abriu o modelo: " + e.getMessage());
                    dlg.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(true);
                });
                return;
            }
            double cpu = 0;
            for (String[] b : BACKENDS) {
                ui.post(() -> log.append("\n" + b[1] + ": medindo…"));
                String r = Native.aiBench(model, b[0], libDir, 10);
                String line;
                if (r.startsWith("OK|")) {
                    String[] p = r.split("\\|");
                    double create = Double.parseDouble(p[1]), first = Double.parseDouble(p[2]), avg = Double.parseDouble(p[3]), best = Double.parseDouble(p[4]);
                    if (b[0].equals("cpu")) cpu = avg;
                    String speed = cpu > 0 && !b[0].equals("cpu") ? String.format(Locale.ROOT, "  →  %.1f× a CPU", cpu / avg) : "";
                    line = String.format(Locale.ROOT, "%.1f ms por execução (melhor %.1f)%s\n   preparar %.0f ms · 1ª execução %.0f ms",
                            avg, best, speed, create, first);
                } else line = r;
                String fl = line;
                ui.post(() -> {
                    CharSequence cur = log.getText();
                    String s = cur.toString();
                    int k = s.lastIndexOf("medindo…");
                    log.setText(k >= 0 ? s.substring(0, k) + fl : s + fl);
                });
            }
            ui.post(() -> {
                log.append("\n\nPronto.");
                dlg.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(true);
            });
        }).start();
    }

    /** Separa 30 s de uma música na NPU e na CPU e compara (tempo e quanto o resultado se parece). */
    static void stemsTest(Activity a, String nameFilter) {
        stemsTest(a, nameFilter, "npu");
    }

    /** mode npu | gpu | cpu (mesma cadeia no ONNX Runtime da CPU); a saída chama de "NPU" o lado comparado com o demucs.cpp. */
    static void stemsTest(Activity a, String nameFilter, String mode) {
        boolean gpu = !"npu".equals(mode);
        Ui u = new Ui(a);
        TextView log = u.text("Procurando a música…", 14, Views.TEXT, false);
        log.setPadding(u.dp(20), u.dp(10), u.dp(20), u.dp(10));
        ScrollView sv = new ScrollView(a);
        sv.addView(log);
        new AlertDialog.Builder(a).setTitle("Stems: NPU x CPU").setView(sv).setPositiveButton("OK", null).show();
        Handler ui = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            MusicLibrary.Song pick = null;
            String f = nameFilter == null ? "" : nameFilter.toLowerCase(Locale.ROOT);
            for (MusicLibrary.Song s : MusicLibrary.all(a, false))
                if (s.durationMs > 40_000 && (f.isEmpty() || s.display().toLowerCase(Locale.ROOT).contains(f))) { pick = s; break; }
            if (pick == null) { ui.post(() -> log.setText("Nenhuma música encontrada")); return; }
            MusicLibrary.Song song = pick;
            ui.post(() -> log.setText("Música: " + song.display() + "\nSeparando 30 s na NPU (a 1ª vez prepara o modelo, pode levar minutos) e depois na CPU…"));
            int h = MusicLibrary.decode(a, song.uri);
            java.io.File dir = new java.io.File(a.getCacheDir(), "stemtest");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            String r = Native.aiStemsTest(h, 30f, StemService.model(a).getPath(), StemService.npuModel(a).getPath(),
                    StemService.npuCtx(a).getPath() + (gpu ? "_" + mode : ""), a.getApplicationInfo().nativeLibraryDir, dir.getPath());
            Native.release(h);
            if (!gpu) approve(a, r);
            android.util.Log.i("GrooveAI", "stemsTest fim (" + mode + ") " + song.display() + "\n" + r);
            ui.post(() -> log.setText("Música: " + song.display() + "\n\n" + r));
        }).start();
    }

    /** Libera a NPU para o uso normal só se os 4 stems saíram parecidos com os da CPU (média ≥ 15 dB). */
    private static void approve(Activity a, String result) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(-?[0-9]+[.][0-9]) dB").matcher(result);
        double sum = 0;
        int n = 0;
        while (m.find()) { sum += Double.parseDouble(m.group(1)); n++; }
        boolean good = n == 4 && sum / n >= 15;
        try {
            if (good) //noinspection ResultOfMethodCallIgnored
                StemService.npuOk(a).createNewFile();
            else //noinspection ResultOfMethodCallIgnored
                StemService.npuOk(a).delete();
        } catch (java.io.IOException ignored) {
        }
        android.util.Log.i("GrooveAI", good ? "NPU aprovada para o uso normal" : "NPU não liberada para o uso normal");
    }

    private AiLab() {}
}
