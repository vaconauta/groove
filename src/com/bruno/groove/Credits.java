package com.bruno.groove;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/** Créditos do que veio de fora (sons CC, faixas do Audius) + licenças do que vem no app. */
final class Credits {
    private static File file(Context c) {
        return new File(c.getFilesDir(), "credits.json");
    }

    private static synchronized JSONArray read(Context c) {
        File f = file(c);
        if (!f.exists()) return new JSONArray();
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) f.length()];
            int off = 0;
            while (off < b.length) { int n = in.read(b, off, b.length - off); if (n < 0) break; off += n; }
            return new JSONArray(new String(b, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    static synchronized void add(Context c, String source, String title, String author, String license) {
        try {
            JSONArray arr = read(c);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (o.optString("title").equals(title) && o.optString("author").equals(author)) return;
            }
            arr.put(new JSONObject().put("source", source).put("title", title).put("author", author).put("license", license));
            try (FileOutputStream fo = new FileOutputStream(file(c))) { fo.write(arr.toString().getBytes(StandardCharsets.UTF_8)); }
        } catch (Exception ignored) {
        }
    }

    static void show(Activity a) {
        StringBuilder sb = new StringBuilder();
        sb.append("NO APP\n")
                .append("• Sons: GeneralUser GS — S. Christian Collins (uso livre)\n")
                .append("• Motor de áudio: Oboe (Google, Apache 2.0)\n")
                .append("• SoundFont: TinySoundFont — Bernhard Schelling (MIT)\n")
                .append("• Key lock / esticar: Signalsmith Stretch (MIT)\n")
                .append("• Stems: demucs.cpp — Sevag Hanssian (MIT), modelo HT-Demucs (Meta, MIT); Eigen (MPL2)\n")
                .append("• Grooves de bateria: Groove MIDI Dataset — Google Magenta (CC BY 4.0)\n")
                .append("• Busca de sons: Openverse (WordPress) e Freesound; músicas: Audius\n");
        JSONArray arr = read(a);
        if (arr.length() > 0) {
            sb.append("\nO QUE VOCÊ BAIXOU\n");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                sb.append("• \"").append(o.optString("title")).append("\" — ").append(o.optString("author"))
                        .append(" (").append(o.optString("source")).append(", ").append(o.optString("license")).append(")\n");
            }
            sb.append("\nSons CC-BY: se publicar uma música feita com eles, cite o autor.");
        }
        new AlertDialog.Builder(a).setTitle("Créditos e licenças").setMessage(sb.toString()).setPositiveButton("OK", null).show();
    }

    private Credits() {}
}
