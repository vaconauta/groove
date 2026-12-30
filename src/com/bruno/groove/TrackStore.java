package com.bruno.groove;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;

/**
 * Cache por música: análise (BPM, grade, tom), waveform, cue/hot cues/loops salvos e stems.
 * Fica em files/tracks/<chave>/ — analisa uma vez, abre instantâneo depois.
 */
final class TrackStore {
    static final String[] KEYS = {"C", "C#", "D", "Eb", "E", "F", "F#", "G", "Ab", "A", "Bb", "B"};
    /** Roda de Camelot: tom maior/menor → código (8B = C maior, 8A = A menor). */
    private static final int[] CAMELOT_MAJOR = {8, 3, 10, 5, 12, 7, 2, 9, 4, 11, 6, 1};
    private static final int[] CAMELOT_MINOR = {5, 12, 7, 2, 9, 4, 11, 6, 1, 8, 3, 10};
    static final String[] STEM_NAMES = {"Bateria", "Baixo", "Outros", "Voz"};
    /** Versão da análise: subir quando o algoritmo mudar (o cache antigo é refeito ao abrir). */
    static final int VERSION = 3; // 3: grade dinâmica (beats.bin)

    static final class Info {
        String key;
        float bpm;
        double firstBeat;          // quadros da fonte (um tempo 1)
        double[] beats;            // grade dinâmica (quadros da fonte); null = grade fixa
        int downIdx;               // índice de um tempo 1 em beats
        int musicalKey = -1;       // 0..11 maior, 12..23 menor
        float keyConf;
        int rate;
        long frames;
        int wavePerSec = 150;
        double cue;
        final double[] hot = new double[8];
        final int[] hotColor = new int[8];
        boolean stems;
        int plays, version;
        long lastPlayed;

        Info() {
            java.util.Arrays.fill(hot, -1);
        }

        String camelot() {
            if (musicalKey < 0) return "";
            return musicalKey < 12 ? CAMELOT_MAJOR[musicalKey] + "B" : CAMELOT_MINOR[musicalKey - 12] + "A";
        }

        int camelotNum() {
            if (musicalKey < 0) return 0;
            return musicalKey < 12 ? CAMELOT_MAJOR[musicalKey] : CAMELOT_MINOR[musicalKey - 12];
        }

        boolean minor() {
            return musicalKey >= 12;
        }

        String keyName() {
            if (musicalKey < 0) return "";
            return KEYS[musicalKey % 12] + (musicalKey >= 12 ? "m" : "");
        }

        /** Combina na roda de Camelot? (mesmo número, ±1, ou relativa maior/menor). */
        boolean compatible(Info o) {
            if (musicalKey < 0 || o.musicalKey < 0) return false;
            int a = camelotNum(), b = o.camelotNum();
            if (minor() == o.minor()) return a == b || (a % 12) + 1 == b || (b % 12) + 1 == a;
            return a == b;
        }
    }

    private static final HashMap<String, Info> mem = new HashMap<>();

    static File dir(Context c, String key) {
        File d = new File(new File(c.getFilesDir(), "tracks"), key);
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    static File stemFile(Context c, String key, int i) {
        return new File(dir(c, key), "stem" + i + ".pcm");
    }

    static boolean hasStems(Context c, String key) {
        for (int i = 0; i < 4; i++) if (!stemFile(c, key, i).exists()) return false;
        return true;
    }

    static synchronized Info get(Context c, String key) {
        Info i = mem.get(key);
        if (i != null) return i;
        File f = new File(dir(c, key), "meta.json");
        if (!f.exists()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) f.length()];
            int off = 0;
            while (off < b.length) { int n = in.read(b, off, b.length - off); if (n < 0) break; off += n; }
            JSONObject o = new JSONObject(new String(b, StandardCharsets.UTF_8));
            i = new Info();
            i.key = key;
            i.bpm = (float) o.optDouble("bpm", 0);
            i.firstBeat = o.optDouble("firstBeat", 0);
            i.musicalKey = o.optInt("key", -1);
            i.keyConf = (float) o.optDouble("keyConf", 0);
            i.rate = o.optInt("rate", 44100);
            i.frames = o.optLong("frames", 0);
            i.wavePerSec = o.optInt("wavePerSec", 150);
            i.cue = o.optDouble("cue", 0);
            i.plays = o.optInt("plays");
            i.lastPlayed = o.optLong("lastPlayed");
            i.version = o.optInt("v", 1);
            i.downIdx = o.optInt("down", 0);
            i.beats = loadBeats(c, key);
            JSONArray h = o.optJSONArray("hot"), hc = o.optJSONArray("hotColor");
            for (int k = 0; k < 8; k++) {
                if (h != null) i.hot[k] = h.optDouble(k, -1);
                if (hc != null) i.hotColor[k] = hc.optInt(k, 0);
            }
            i.stems = hasStems(c, key);
            mem.put(key, i);
            return i;
        } catch (Exception e) {
            return null;
        }
    }

    static synchronized void save(Context c, Info i) {
        mem.put(i.key, i);
        try {
            JSONArray h = new JSONArray(), hc = new JSONArray();
            for (int k = 0; k < 8; k++) { h.put(i.hot[k]); hc.put(i.hotColor[k]); }
            JSONObject o = new JSONObject().put("bpm", i.bpm).put("firstBeat", i.firstBeat).put("key", i.musicalKey)
                    .put("keyConf", i.keyConf).put("rate", i.rate).put("frames", i.frames)
                    .put("wavePerSec", i.wavePerSec).put("cue", i.cue).put("hot", h).put("hotColor", hc)
                    .put("plays", i.plays).put("lastPlayed", i.lastPlayed).put("v", i.version).put("down", i.downIdx);
            File f = new File(dir(c, i.key), "meta.json");
            File tmp = new File(f.getPath() + ".tmp");
            try (FileOutputStream fo = new FileOutputStream(tmp)) { fo.write(o.toString().getBytes(StandardCharsets.UTF_8)); }
            //noinspection ResultOfMethodCallIgnored
            tmp.renameTo(f);
        } catch (Exception ignored) {
        }
    }

    private static double[] loadBeats(Context c, String key) {
        File f = new File(dir(c, key), "beats.bin");
        if (!f.exists() || f.length() < 64) return null;
        try (java.io.DataInputStream in = new java.io.DataInputStream(new java.io.BufferedInputStream(new FileInputStream(f)))) {
            double[] b = new double[(int) (f.length() / 8)];
            for (int k = 0; k < b.length; k++) b[k] = in.readDouble();
            return b;
        } catch (Exception e) {
            return null;
        }
    }

    /** Grava (ou apaga, se fixa) a grade dinâmica. */
    static void saveBeats(Context c, Info i) {
        File f = new File(dir(c, i.key), "beats.bin");
        if (i.beats == null) { //noinspection ResultOfMethodCallIgnored
            f.delete(); return; }
        try (java.io.DataOutputStream o = new java.io.DataOutputStream(new java.io.BufferedOutputStream(new FileOutputStream(f)))) {
            for (double v : i.beats) o.writeDouble(v);
        } catch (Exception ignored) {
        }
    }

    static byte[] wave(Context c, String key) {
        File f = new File(dir(c, key), "wave.bin");
        if (!f.exists()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) f.length()];
            int off = 0;
            while (off < b.length) { int n = in.read(b, off, b.length - off); if (n < 0) break; off += n; }
            return b;
        } catch (Exception e) {
            return null;
        }
    }

    static void saveWave(Context c, String key, byte[] w) {
        try (FileOutputStream fo = new FileOutputStream(new File(dir(c, key), "wave.bin"))) {
            fo.write(w);
        } catch (Exception ignored) {
        }
    }

    /** Analisa um áudio já decodificado e grava no cache (bloqueia: fora da UI). */
    static Info analyze(Context c, String key, int handle) {
        float[] a = Native.analyze(handle);
        byte[] w = Native.waveform(handle);
        double[] bt = Native.beats(handle);
        long[] inf = Native.audioInfo(handle);
        Info i = get(c, key);
        if (i == null) { i = new Info(); i.key = key; }
        i.bpm = a[0];
        i.firstBeat = a[1];
        if (bt.length > 9) {
            i.downIdx = (int) bt[0];
            i.beats = java.util.Arrays.copyOfRange(bt, 1, bt.length);
            i.firstBeat = i.beats[Math.min(i.downIdx, i.beats.length - 1)];
        } else { i.beats = null; i.downIdx = 0; }
        i.musicalKey = (int) a[2];
        i.keyConf = a[3];
        i.wavePerSec = (int) a[4];
        i.frames = inf[0];
        i.rate = (int) inf[1];
        i.stems = hasStems(c, key);
        i.version = VERSION;
        saveWave(c, key, w);
        saveBeats(c, i);
        save(c, i);
        return i;
    }

    private TrackStore() {}
}
