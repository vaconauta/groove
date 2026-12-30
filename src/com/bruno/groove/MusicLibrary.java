package com.bruno.groove;

import android.Manifest;
import android.app.Activity;
import android.content.ContentUris;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Músicas do celular (MediaStore) + abrir/decodificar no motor. */
final class MusicLibrary {
    static final int REQ_AUDIO = 41;

    static final class Song {
        long id, size, durationMs;
        String title, artist, album, path;
        Uri uri;
        String customKey;   // músicas/sons online: chave própria (não estão no MediaStore)
        float hintBpm;      // BPM informado pelo serviço/nome do arquivo (para loops curtos)

        /** Chave estável para o cache de análise (id + tamanho: se o arquivo mudar, analisa de novo). */
        String key() {
            return customKey != null ? customKey : id + "_" + size;
        }

        String display() {
            return artist == null || artist.isEmpty() || "<unknown>".equals(artist) ? title : artist + " — " + title;
        }
    }

    private static List<Song> cache;

    static String permission() {
        return Build.VERSION.SDK_INT >= 33 ? Manifest.permission.READ_MEDIA_AUDIO : Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    static boolean hasPermission(Context c) {
        return c.checkSelfPermission(permission()) == PackageManager.PERMISSION_GRANTED;
    }

    static void requestPermission(Activity a) {
        a.requestPermissions(new String[]{permission()}, REQ_AUDIO);
    }

    static synchronized List<Song> all(Context c, boolean refresh) {
        if (cache != null && !refresh) return cache;
        List<Song> out = new ArrayList<>();
        if (!hasPermission(c)) return out;
        Uri col = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
        String[] proj = {MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.ALBUM, MediaStore.Audio.Media.DURATION, MediaStore.Audio.Media.SIZE,
                MediaStore.Audio.Media.DATA};
        String sel = MediaStore.Audio.Media.DURATION + " >= 20000";
        try (Cursor cur = c.getContentResolver().query(col, proj, sel, null, MediaStore.Audio.Media.TITLE + " COLLATE NOCASE")) {
            if (cur != null) while (cur.moveToNext()) {
                Song s = new Song();
                s.id = cur.getLong(0);
                s.title = cur.getString(1);
                s.artist = cur.getString(2);
                s.album = cur.getString(3);
                s.durationMs = cur.getLong(4);
                s.size = cur.getLong(5);
                s.path = cur.getString(6);
                if (s.path != null) {
                    String lp = s.path.toLowerCase(Locale.ROOT);
                    // áudios de WhatsApp, gravações e toques não são músicas
                    if (lp.contains("/whatsapp/") || lp.contains("/android/media/") || lp.contains("/ringtones/")
                            || lp.contains("/notifications/") || lp.contains("/recordings/") || lp.contains("/call/")) continue;
                }
                if (s.title == null) s.title = "Sem título";
                s.uri = ContentUris.withAppendedId(col, s.id);
                out.add(s);
            }
        }
        addAudius(c, out);
        cache = out;
        return out;
    }

    static synchronized void invalidate() { cache = null; }

    private static boolean fixingAudius;

    /** Músicas baixadas do Audius (files/online/audius): ficam na biblioteca com análise e stems já prontos. */
    private static void addAudius(Context c, List<Song> out) {
        java.io.File dir = new java.io.File(c.getFilesDir(), "online/audius");
        java.io.File[] fs = dir.listFiles((d, n) -> n.endsWith(".mp3"));
        if (fs == null || fs.length == 0) return;
        boolean missing = false;
        for (java.io.File f : fs) {
            if (f.length() < 10000) continue;
            String id = f.getName().substring(0, f.getName().length() - 4);
            Song s = new Song();
            s.customKey = "au_" + id;
            s.title = "Audius " + id;
            s.artist = "Audius";
            s.size = f.length();
            s.uri = android.net.Uri.fromFile(f);
            java.io.File meta = new java.io.File(dir, id + ".json");
            if (meta.exists()) {
                try {
                    org.json.JSONObject o = new org.json.JSONObject(new String(java.nio.file.Files.readAllBytes(meta.toPath()), "UTF-8"));
                    s.title = o.optString("title", s.title);
                    s.artist = o.optString("artist", "") + " · Audius";
                    s.durationMs = o.optInt("seconds") * 1000L;
                } catch (Exception ignored) {
                }
            } else missing = true;
            if (s.durationMs <= 0) {
                TrackStore.Info inf = TrackStore.get(c, s.customKey);
                s.durationMs = inf != null && inf.rate > 0 ? inf.frames * 1000L / inf.rate : 180_000L;
            }
            out.add(s);
        }
        out.sort((x, y) -> x.title.compareToIgnoreCase(y.title));
        if (missing && !fixingAudius) { // nomes das baixadas antigas: busca uma vez em segundo plano
            fixingAudius = true;
            Context app = c.getApplicationContext();
            new Thread(() -> { if (Online.fixAudiusMeta(app) > 0) invalidate(); }, "audiusmeta").start();
        }
    }

    static Song byKey(Context c, String key) {
        for (Song s : all(c, false)) if (s.key().equals(key)) return s;
        return null;
    }

    /** Decodifica no motor (bloqueia: chame fora da thread de UI). Devolve o handle ou 0. */
    static int decode(Context c, Uri uri) {
        try (ParcelFileDescriptor pfd = c.getContentResolver().openFileDescriptor(uri, "r")) {
            if (pfd == null) return 0;
            return Native.decode(pfd.getFd(), 0, pfd.getStatSize());
        } catch (Exception e) {
            return 0;
        }
    }

    static String time(long ms) {
        long s = ms / 1000;
        return String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
    }

    private MusicLibrary() {}
}
