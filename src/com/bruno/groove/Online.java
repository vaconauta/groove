package com.bruno.groove;

import android.content.Context;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Serviços online grátis:
 *  - Audius: músicas inteiras em streaming (sem chave). Ficam só no cache do app.
 *  - Openverse: busca de sons CC (sem chave; 20 buscas/min, 200/dia) — traz os do Freesound.
 *  - Freesound direto (opcional, com a chave grátis do usuário): sem limite e com BPM.
 * Tudo bloqueante: chame fora da thread de UI.
 */
final class Online {
    private static final String UA = "Groove/1.0 (app pessoal Android)";
    static final String APP = "Groove";

    // ───────────────────────── HTTP ─────────────────────────

    static String get(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept", "application/json");
        c.setConnectTimeout(12000);
        c.setReadTimeout(20000);
        try {
            int code = c.getResponseCode();
            if (code == 429) throw new IOException("muitas buscas seguidas — espere um minuto");
            if (code >= 400) throw new IOException("o serviço respondeu " + code);
            try (InputStream in = c.getInputStream()) {
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                byte[] b = new byte[16384];
                int n;
                while ((n = in.read(b)) > 0) bo.write(b, 0, n);
                return bo.toString("UTF-8");
            }
        } finally {
            c.disconnect();
        }
    }

    interface Progress {
        void at(float p);
    }

    /** Baixa para dest (via .part; segue redirecionamentos). */
    static void download(String url, File dest, Progress prog) throws IOException {
        File part = new File(dest.getPath() + ".part");
        String u = url;
        for (int hop = 0; hop < 5; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
            c.setRequestProperty("User-Agent", UA);
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) { // redirecionamento (inclusive https → outro host)
                u = c.getHeaderField("Location");
                c.disconnect();
                if (u == null) throw new IOException("redirecionamento sem destino");
                continue;
            }
            if (code >= 400) { c.disconnect(); throw new IOException("download respondeu " + code); }
            long total = c.getContentLengthLong(), have = 0;
            try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(part)) {
                byte[] b = new byte[1 << 16];
                int n;
                while ((n = in.read(b)) > 0) {
                    out.write(b, 0, n);
                    have += n;
                    if (prog != null && total > 0) prog.at(have / (float) total);
                }
            } finally {
                c.disconnect();
            }
            if (!part.renameTo(dest)) throw new IOException("não consegui salvar");
            return;
        }
        throw new IOException("redirecionamentos demais");
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    // ───────────────────────── Audius ─────────────────────────

    static final class Track {
        String id, title, artist, genre, keyName;
        int seconds;
        float bpm;
        int musicalKey = -1;
    }

    static final String[] AUDIUS_GENRES = {"Electronic", "House", "Techno", "Deep House", "Tech House", "Hip-Hop/Rap",
            "Lo-Fi", "Drum & Bass", "Dubstep", "Trap", "Pop", "Latin", "R&B/Soul", "Moombahton", "Funk"};

    private static String audiusHost;

    private static String host() throws IOException {
        if (audiusHost != null) return audiusHost;
        try {
            JSONArray hosts = new JSONObject(get("https://api.audius.co")).getJSONArray("data");
            audiusHost = hosts.getString((int) (Math.random() * hosts.length()));
        } catch (Exception e) {
            audiusHost = "https://api.audius.co";
        }
        return audiusHost;
    }

    /** query vazia = em alta (opcionalmente por gênero). */
    static List<Track> audius(String query, String genre) throws IOException {
        String url = query == null || query.trim().isEmpty()
                ? host() + "/v1/tracks/trending?app_name=" + APP + "&limit=60" + (genre == null ? "" : "&genre=" + enc(genre))
                : host() + "/v1/tracks/search?app_name=" + APP + "&limit=60&query=" + enc(query.trim());
        List<Track> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONObject(get(url)).getJSONArray("data");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (!o.optBoolean("is_streamable", true)) continue;
                Track t = new Track();
                t.id = o.getString("id");
                t.title = o.optString("title");
                JSONObject u = o.optJSONObject("user");
                t.artist = u != null ? u.optString("name") : "";
                t.genre = o.optString("genre");
                t.seconds = o.optInt("duration");
                t.bpm = (float) o.optDouble("bpm", 0);
                t.keyName = o.optString("musical_key", "");
                t.musicalKey = parseKey(t.keyName);
                if (t.seconds >= 30) out.add(t);
            }
        } catch (org.json.JSONException e) {
            throw new IOException("resposta inesperada do Audius");
        }
        return out;
    }

    static String audiusStream(String id) throws IOException {
        return host() + "/v1/tracks/" + id + "/stream?app_name=" + APP;
    }

    /** "A flat minor" → 8+12; "C# major" → 1. */
    static int parseKey(String s) {
        if (s == null || s.isEmpty()) return -1;
        String t = s.trim().toLowerCase(Locale.ROOT);
        int pc;
        switch (t.charAt(0)) {
            case 'c': pc = 0; break;
            case 'd': pc = 2; break;
            case 'e': pc = 4; break;
            case 'f': pc = 5; break;
            case 'g': pc = 7; break;
            case 'a': pc = 9; break;
            case 'b': pc = 11; break;
            default: return -1;
        }
        if (t.contains("flat") || (t.length() > 1 && t.charAt(1) == 'b')) pc--;
        if (t.contains("sharp") || t.contains("#")) pc++;
        pc = Math.floorMod(pc, 12);
        return t.contains("minor") || t.matches("^[a-g][#b]?m\\b.*") ? pc + 12 : pc;
    }

    /** Arquivo da faixa no cache (baixa se preciso). Vira uma "música" que o DJ e o Estúdio já sabem usar. */
    static MusicLibrary.Song audiusSong(Context c, Track t, Progress prog) throws IOException {
        File dir = new File(c.getFilesDir(), "online/audius");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        File f = new File(dir, t.id + ".mp3");
        if (!f.exists() || f.length() < 10000) download(audiusStream(t.id), f, prog);
        MusicLibrary.Song s = new MusicLibrary.Song();
        s.customKey = "au_" + t.id;
        s.title = t.title;
        s.artist = t.artist + " · Audius";
        s.durationMs = t.seconds * 1000L;
        s.size = f.length();
        s.uri = Uri.fromFile(f);
        Credits.add(c, "Audius", t.title, t.artist, "streaming pelo Audius (uso pessoal)");
        saveMeta(new File(dir, t.id + ".json"), t.title, t.artist, t.seconds);
        MusicLibrary.invalidate(); // a baixada passa a aparecer na biblioteca (com análise e stems guardados)
        return s;
    }

    static void saveMeta(File f, String title, String artist, int seconds) {
        try (java.io.FileOutputStream o = new java.io.FileOutputStream(f)) {
            o.write(new JSONObject().put("title", title).put("artist", artist).put("seconds", seconds).toString()
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    /** Baixadas antes de existir o .json: busca título/artista pelo id no Audius. Devolve quantas resolveu. */
    static int fixAudiusMeta(Context c) {
        File[] fs = new File(c.getFilesDir(), "online/audius").listFiles((d, n) -> n.endsWith(".mp3"));
        int n = 0;
        if (fs != null) for (File f : fs) {
            String id = f.getName().substring(0, f.getName().length() - 4);
            File meta = new File(f.getParentFile(), id + ".json");
            if (meta.exists()) continue;
            try {
                JSONObject o = new JSONObject(get(host() + "/v1/tracks/" + id + "?app_name=" + APP)).getJSONObject("data");
                JSONObject u = o.optJSONObject("user");
                saveMeta(meta, o.optString("title"), u != null ? u.optString("name") : "", o.optInt("duration"));
                n++;
            } catch (Exception ignored) {
            }
        }
        return n;
    }

    // ───────────────────────── sons (Openverse / Freesound) ─────────────────────────

    static final class Sound {
        String id, title, author, license, url, source;
        float seconds, bpm;

        String licenseLabel() {
            return "cc0".equals(license) ? "CC0 (livre)" : ("by".equals(license) ? "CC-BY (cite o autor)" : license.toUpperCase(Locale.ROOT));
        }
    }

    static final String[][] SOUND_CHIPS = {
        {"Loop de bateria", "drum loop"}, {"Batida eletrônica", "electronic beat loop"}, {"House", "house loop"},
        {"Funk", "funk drum loop"}, {"Trap", "trap beat"}, {"Bumbo", "kick drum"}, {"Caixa", "snare"},
        {"Palmas", "clap"}, {"Chimbal", "hihat"}, {"Baixo", "bass loop"}, {"Synth", "synth loop"},
        {"Vocal", "vocal chop"}, {"Riser", "riser"}, {"Impacto", "impact"}, {"Vinil", "vinyl scratch"}, {"Air horn", "air horn"},
    };

    static String freesoundToken(Context c) {
        return c.getSharedPreferences("groove", Context.MODE_PRIVATE).getString("freesoundToken", "").trim();
    }

    /** Busca sons livres: Freesound direto se houver chave; senão Openverse. Só CC0 e CC-BY. */
    static List<Sound> sounds(Context c, String query) throws IOException {
        String token = freesoundToken(c);
        List<Sound> out = new ArrayList<>();
        try {
            if (!token.isEmpty()) {
                String url = "https://freesound.org/apiv2/search/text/?page_size=40&fields=id,name,username,license,duration,previews,ac_analysis"
                        + "&filter=" + enc("license:(\"Creative Commons 0\" OR \"Attribution\") duration:[0.1 TO 120]")
                        + "&query=" + enc(query) + "&token=" + enc(token);
                JSONArray arr = new JSONObject(get(url)).getJSONArray("results");
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    Sound s = new Sound();
                    s.id = "fs" + o.getLong("id");
                    s.title = o.optString("name");
                    s.author = o.optString("username");
                    String lic = o.optString("license");
                    s.license = lic.contains("publicdomain") || lic.contains("zero") ? "cc0" : "by";
                    s.seconds = (float) o.optDouble("duration");
                    JSONObject pv = o.optJSONObject("previews");
                    s.url = pv != null ? pv.optString("preview-hq-mp3") : null;
                    JSONObject ac = o.optJSONObject("ac_analysis");
                    if (ac != null) s.bpm = (float) ac.optDouble("ac_tempo", 0);
                    s.source = "Freesound";
                    if (s.url != null && !s.url.isEmpty()) out.add(s);
                }
            } else {
                String url = "https://api.openverse.org/v1/audio/?page_size=40&license=cc0,by&q=" + enc(query);
                JSONArray arr = new JSONObject(get(url)).getJSONArray("results");
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    Sound s = new Sound();
                    s.id = "ov_" + o.optString("id");
                    s.title = o.optString("title");
                    s.author = o.optString("creator");
                    s.license = o.optString("license");
                    s.seconds = o.optInt("duration") / 1000f;
                    s.url = o.optString("url");
                    s.source = o.optString("source");
                    if (s.url.isEmpty() || s.seconds > 180) continue;
                    out.add(s);
                }
            }
        } catch (org.json.JSONException e) {
            throw new IOException("resposta inesperada da busca");
        }
        for (Sound s : out) if (s.bpm <= 0) s.bpm = bpmFromName(s.title);
        return out;
    }

    private static final Pattern BPM = Pattern.compile("(\\d{2,3})\\s*-?\\s*bpm", Pattern.CASE_INSENSITIVE);

    /** Muitos loops trazem o BPM no nome ("Drum Loop 100BPM"). */
    static float bpmFromName(String name) {
        if (name == null) return 0;
        Matcher m = BPM.matcher(name);
        if (m.find()) {
            float b = Float.parseFloat(m.group(1));
            if (b >= 50 && b <= 220) return b;
        }
        return 0;
    }

    /** Baixa o som para files/samples e devolve como "música" (o Estúdio e o sampler já sabem usar). */
    static MusicLibrary.Song soundFile(Context c, Sound s, Progress prog) throws IOException {
        File dir = new File(c.getFilesDir(), "samples");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        File f = new File(dir, s.id.replaceAll("[^A-Za-z0-9_]", "_") + ".mp3");
        if (!f.exists() || f.length() < 500) download(s.url, f, prog);
        MusicLibrary.Song song = new MusicLibrary.Song();
        song.customKey = "snd_" + s.id.replaceAll("[^A-Za-z0-9_]", "_");
        song.title = s.title;
        song.artist = s.author + " · " + s.licenseLabel();
        song.durationMs = (long) (s.seconds * 1000);
        song.size = f.length();
        song.uri = Uri.fromFile(f);
        song.hintBpm = s.bpm;
        Credits.add(c, s.source, s.title, s.author, s.licenseLabel());
        return song;
    }

    private Online() {}
}
