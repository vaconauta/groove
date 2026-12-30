package com.bruno.groove;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * Projeto estilo FL Studio:
 *  - Canais (instrumento do SoundFont, ou canal de áudio para clipes de música/stems).
 *  - Padrões: cada padrão guarda as notas de TODOS os canais (como no FL).
 *  - Playlist: clipes de padrão ou de áudio em pistas, ao longo dos compassos.
 *  - Modo PAT toca o padrão atual em loop; modo SONG toca a playlist.
 * Salvo como JSON em files/projects.
 */
final class Project {
    static final int PPQ = 96;
    static final int SIXTEENTH = PPQ / 4;
    static final int MAX_TRACKS = 16;
    static final int DRUMS = 128;
    static final int LANES = 12;

    static final int[] COLORS = {0xFFF0A23B, 0xFFE4683C, 0xFF6FC2A4, 0xFF7FA7E8, 0xFFC98BE0,
            0xFFE8D06F, 0xFF9AD16B, 0xFFE07FA0, 0xFF66C8D9, 0xFFD9A066};

    static final class Track {
        String name;
        int bank, program;
        boolean audio;          // canal de áudio (clipes da playlist)
        float volume = 0.8f, pan = 0.5f;
        boolean mute, solo;
        int color;

        boolean isDrums() {
            return !audio && bank == DRUMS;
        }
    }

    static final class Pattern {
        String name;
        int bars = 4, color;
        final ArrayList<ArrayList<int[]>> notes = new ArrayList<>(); // por canal: {início, duração, tecla, vel}
    }

    /** Referência a um trecho de música (arquivo do celular ou stem salvo). */
    static final class AudioRef {
        String src;          // "uri:content://..." ou "pcm:/caminho"
        String title = "";
        long start, frames;  // na fonte
        int rate = 44100;
        float srcBpm;        // 0 = não esticar
        float semitones;
    }

    static final class Clip {
        boolean audio;
        int pattern, lane, startBar, lenBars, track = -1;
        AudioRef ref;
        transient int clipId; // id do buffer pronto no motor (0 = ainda não preparado)
    }

    String id = UUID.randomUUID().toString().substring(0, 8);
    String name = "Projeto novo";
    String style = "";
    float bpm = 100, swing = 0;
    int beatsPerBar = 4;
    boolean songMode;
    int curPattern;
    long updated = System.currentTimeMillis();
    final ArrayList<Track> tracks = new ArrayList<>();
    final ArrayList<Pattern> patterns = new ArrayList<>();
    final ArrayList<Clip> playlist = new ArrayList<>();

    Project() {
        addPattern("Padrão 1", 4);
    }

    int barTicks() {
        return beatsPerBar * PPQ;
    }

    Pattern cur() {
        if (curPattern < 0 || curPattern >= patterns.size()) curPattern = 0;
        return patterns.get(curPattern);
    }

    int bars() {
        return cur().bars;
    }

    /** Notas do canal no padrão atual. */
    ArrayList<int[]> notes(int track) {
        return notes(cur(), track);
    }

    static ArrayList<int[]> notes(Pattern pt, int track) {
        while (pt.notes.size() <= track) pt.notes.add(new ArrayList<>());
        return pt.notes.get(track);
    }

    int songBars() {
        int end = 1;
        for (Clip c : playlist) end = Math.max(end, c.startBar + c.lenBars);
        return end;
    }

    int loopTicks() {
        return (songMode ? songBars() : bars()) * barTicks();
    }

    Track addTrack(String name, int bank, int program) {
        Track t = new Track();
        t.name = name;
        t.bank = bank;
        t.program = program;
        t.color = COLORS[tracks.size() % COLORS.length];
        tracks.add(t);
        for (Pattern pt : patterns) notes(pt, tracks.size() - 1);
        return t;
    }

    void removeTrack(int i) {
        tracks.remove(i);
        for (Pattern pt : patterns) if (i < pt.notes.size()) pt.notes.remove(i);
        for (int k = playlist.size() - 1; k >= 0; k--) {
            Clip c = playlist.get(k);
            if (c.audio && c.track == i) playlist.remove(k);
            else if (c.audio && c.track > i) c.track--;
        }
    }

    Pattern addPattern(String name, int bars) {
        Pattern pt = new Pattern();
        pt.name = name;
        pt.bars = bars;
        pt.color = COLORS[(patterns.size() * 3 + 1) % COLORS.length];
        for (int i = 0; i < tracks.size(); i++) pt.notes.add(new ArrayList<>());
        patterns.add(pt);
        return pt;
    }

    Pattern clonePattern(int i, String name) {
        Pattern src = patterns.get(i);
        Pattern pt = addPattern(name, src.bars);
        for (int t = 0; t < src.notes.size(); t++) {
            ArrayList<int[]> dst = notes(pt, t);
            for (int[] n : src.notes.get(t)) dst.add(n.clone());
        }
        return pt;
    }

    void removePattern(int i) {
        if (patterns.size() <= 1) return;
        patterns.remove(i);
        for (int k = playlist.size() - 1; k >= 0; k--) {
            Clip c = playlist.get(k);
            if (c.audio) continue;
            if (c.pattern == i) playlist.remove(k);
            else if (c.pattern > i) c.pattern--;
        }
        curPattern = Math.max(0, Math.min(curPattern, patterns.size() - 1));
    }

    static void sort(List<int[]> ns) {
        Collections.sort(ns, (a, b) -> a[0] != b[0] ? Integer.compare(a[0], b[0]) : Integer.compare(a[2], b[2]));
    }

    // ───────────────────────── motor ─────────────────────────

    boolean anySolo() {
        for (Track t : tracks) if (t.solo) return true;
        return false;
    }

    boolean audible(Track t) {
        return !t.mute && (!anySolo() || t.solo);
    }

    void upload() {
        for (int i = 0; i < tracks.size() && i < MAX_TRACKS; i++) uploadTrack(i);
        uploadMix();
        uploadNotes();
        Native.setTempo(bpm, swing);
    }

    void uploadTrack(int i) {
        Track t = tracks.get(i);
        if (!t.audio) Native.trackPreset(i, t.bank, t.program);
        Native.trackVolume(i, t.volume);
        Native.trackPan(i, t.pan);
    }

    void uploadMix() {
        for (int i = 0; i < tracks.size() && i < MAX_TRACKS; i++) {
            Native.trackVolume(i, tracks.get(i).volume);
            Native.trackPan(i, tracks.get(i).pan);
            Native.trackAudible(i, audible(tracks.get(i)));
        }
    }

    /** Notas achatadas (PAT: padrão atual; SONG: playlist inteira) → [trilha, início, dur, tecla, vel]. */
    int[] flatNotes() {
        ArrayList<int[]> out = new ArrayList<>();
        int bt = barTicks();
        if (!songMode) {
            Pattern pt = cur();
            int loop = pt.bars * bt;
            for (int t = 0; t < tracks.size() && t < MAX_TRACKS; t++)
                for (int[] n : notes(pt, t)) {
                    if (n[0] >= loop) continue;
                    out.add(new int[]{t, n[0], Math.min(n[1], loop - n[0]), n[2], n[3]});
                }
        } else {
            for (Clip c : playlist) {
                if (c.audio || c.pattern < 0 || c.pattern >= patterns.size()) continue;
                Pattern pt = patterns.get(c.pattern);
                int patLen = pt.bars * bt, clipStart = c.startBar * bt, clipEnd = clipStart + c.lenBars * bt;
                for (int rep = clipStart; rep < clipEnd; rep += patLen) // clipe maior que o padrão: repete
                    for (int t = 0; t < tracks.size() && t < MAX_TRACKS; t++)
                        for (int[] n : notes(pt, t)) {
                            int s = rep + n[0];
                            if (n[0] >= patLen || s >= clipEnd) continue;
                            out.add(new int[]{t, s, Math.min(n[1], clipEnd - s), n[2], n[3]});
                        }
            }
        }
        int[] flat = new int[out.size() * 5];
        int k = 0;
        for (int[] n : out) for (int v : n) flat[k++] = v;
        return flat;
    }

    /** Clipes de áudio prontos → [trilha, início, duração, clipId, ganho‰]. Só no modo SONG. */
    int[] flatClips() {
        if (!songMode) return new int[0];
        ArrayList<int[]> out = new ArrayList<>();
        int bt = barTicks();
        for (Clip c : playlist) {
            if (!c.audio || c.clipId == 0 || c.track < 0 || c.track >= MAX_TRACKS) continue;
            out.add(new int[]{c.track, c.startBar * bt, c.lenBars * bt, c.clipId, 1000});
        }
        int[] flat = new int[out.size() * 5];
        int k = 0;
        for (int[] n : out) for (int v : n) flat[k++] = v;
        return flat;
    }

    void uploadNotes() {
        Native.setSong(PPQ, loopTicks(), beatsPerBar, flatNotes(), flatClips());
    }

    // ───────────────────────── JSON ─────────────────────────

    JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("v", 2).put("id", id).put("name", name).put("style", style).put("bpm", bpm).put("swing", swing)
                .put("beatsPerBar", beatsPerBar).put("songMode", songMode).put("curPattern", curPattern)
                .put("updated", updated);
        JSONArray ts = new JSONArray();
        for (Track t : tracks) {
            ts.put(new JSONObject().put("name", t.name).put("bank", t.bank).put("program", t.program)
                    .put("audio", t.audio).put("volume", t.volume).put("pan", t.pan).put("mute", t.mute)
                    .put("solo", t.solo).put("color", t.color));
        }
        o.put("tracks", ts);
        JSONArray ps = new JSONArray();
        for (Pattern pt : patterns) {
            JSONObject j = new JSONObject().put("name", pt.name).put("bars", pt.bars).put("color", pt.color);
            JSONArray per = new JSONArray();
            for (int t = 0; t < tracks.size(); t++) {
                JSONArray ns = new JSONArray();
                for (int[] n : notes(pt, t)) ns.put(n[0]).put(n[1]).put(n[2]).put(n[3]);
                per.put(ns);
            }
            ps.put(j.put("notes", per));
        }
        o.put("patterns", ps);
        JSONArray pl = new JSONArray();
        for (Clip c : playlist) {
            JSONObject j = new JSONObject().put("audio", c.audio).put("pattern", c.pattern).put("lane", c.lane)
                    .put("start", c.startBar).put("len", c.lenBars).put("track", c.track);
            if (c.ref != null) {
                j.put("ref", new JSONObject().put("src", c.ref.src).put("title", c.ref.title).put("start", c.ref.start)
                        .put("frames", c.ref.frames).put("rate", c.ref.rate).put("srcBpm", c.ref.srcBpm)
                        .put("semitones", c.ref.semitones));
            }
            pl.put(j);
        }
        o.put("playlist", pl);
        return o;
    }

    static Project fromJson(JSONObject o) throws JSONException {
        Project p = new Project();
        p.patterns.clear();
        p.id = o.optString("id", p.id);
        p.name = o.optString("name", p.name);
        p.style = o.optString("style", "");
        p.bpm = (float) o.optDouble("bpm", 100);
        p.swing = (float) o.optDouble("swing", 0);
        p.beatsPerBar = o.optInt("beatsPerBar", 4);
        p.songMode = o.optBoolean("songMode");
        p.curPattern = o.optInt("curPattern");
        p.updated = o.optLong("updated", 0);
        JSONArray ts = o.optJSONArray("tracks");
        ArrayList<ArrayList<int[]>> legacy = new ArrayList<>();
        if (ts != null) for (int i = 0; i < ts.length(); i++) {
            JSONObject j = ts.getJSONObject(i);
            Track t = new Track();
            t.name = j.optString("name", "Canal");
            t.bank = j.optInt("bank");
            t.program = j.optInt("program");
            t.audio = j.optBoolean("audio");
            t.volume = (float) j.optDouble("volume", 0.8);
            t.pan = (float) j.optDouble("pan", 0.5);
            t.mute = j.optBoolean("mute");
            t.solo = j.optBoolean("solo");
            t.color = j.optInt("color", COLORS[i % COLORS.length]);
            p.tracks.add(t);
            legacy.add(readNotes(j.optJSONArray("notes"))); // formato v1: notas dentro do canal
        }
        JSONArray ps = o.optJSONArray("patterns");
        if (ps != null && ps.length() > 0) {
            for (int i = 0; i < ps.length(); i++) {
                JSONObject j = ps.getJSONObject(i);
                Pattern pt = new Pattern();
                pt.name = j.optString("name", "Padrão " + (i + 1));
                pt.bars = j.optInt("bars", 4);
                pt.color = j.optInt("color", COLORS[(i * 3 + 1) % COLORS.length]);
                JSONArray per = j.optJSONArray("notes");
                for (int t = 0; t < p.tracks.size(); t++) pt.notes.add(readNotes(per != null ? per.optJSONArray(t) : null));
                p.patterns.add(pt);
            }
        } else { // v1 → v2: as notas viram o "Padrão 1"
            Pattern pt = new Pattern();
            pt.name = "Padrão 1";
            pt.bars = o.optInt("bars", 4);
            pt.color = COLORS[1];
            pt.notes.addAll(legacy);
            p.patterns.add(pt);
            if (o.optJSONArray("playlist") == null) { // já deixa o padrão na playlist (modo SONG funciona de cara)
                Clip c = new Clip();
                c.pattern = 0;
                c.lenBars = pt.bars;
                p.playlist.add(c);
            }
        }
        JSONArray pl = o.optJSONArray("playlist");
        if (pl != null) for (int i = 0; i < pl.length(); i++) {
            JSONObject j = pl.getJSONObject(i);
            Clip c = new Clip();
            c.audio = j.optBoolean("audio");
            c.pattern = j.optInt("pattern");
            c.lane = j.optInt("lane");
            c.startBar = j.optInt("start");
            c.lenBars = Math.max(1, j.optInt("len", 1));
            c.track = j.optInt("track", -1);
            JSONObject r = j.optJSONObject("ref");
            if (r != null) {
                c.ref = new AudioRef();
                c.ref.src = r.optString("src");
                c.ref.title = r.optString("title");
                c.ref.start = r.optLong("start");
                c.ref.frames = r.optLong("frames");
                c.ref.rate = r.optInt("rate", 44100);
                c.ref.srcBpm = (float) r.optDouble("srcBpm", 0);
                c.ref.semitones = (float) r.optDouble("semitones", 0);
            }
            p.playlist.add(c);
        }
        p.curPattern = Math.max(0, Math.min(p.curPattern, p.patterns.size() - 1));
        for (Pattern pt : p.patterns) for (ArrayList<int[]> ns : pt.notes) sort(ns);
        return p;
    }

    private static ArrayList<int[]> readNotes(JSONArray ns) throws JSONException {
        ArrayList<int[]> out = new ArrayList<>();
        if (ns != null) for (int k = 0; k + 3 < ns.length(); k += 4)
            out.add(new int[]{ns.getInt(k), ns.getInt(k + 1), ns.getInt(k + 2), ns.getInt(k + 3)});
        return out;
    }

    // ───────────────────────── arquivos ─────────────────────────

    static File dir(Context c) {
        File d = new File(c.getFilesDir(), "projects");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    File file(Context c) {
        return new File(dir(c), id + ".json");
    }

    void save(Context c) {
        updated = System.currentTimeMillis();
        try {
            File tmp = new File(dir(c), id + ".tmp");
            try (FileOutputStream fo = new FileOutputStream(tmp)) {
                fo.write(toJson().toString().getBytes(StandardCharsets.UTF_8));
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.renameTo(file(c)); // grava inteiro ou nada
        } catch (IOException | JSONException e) {
            android.util.Log.e("Groove", "salvar projeto", e);
        }
    }

    static Project load(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) f.length()];
            int off = 0;
            while (off < b.length) {
                int n = in.read(b, off, b.length - off);
                if (n < 0) break;
                off += n;
            }
            return fromJson(new JSONObject(new String(b, 0, off, StandardCharsets.UTF_8)));
        } catch (IOException | JSONException e) {
            return null;
        }
    }

    static Project load(Context c, String id) {
        return load(new File(dir(c), id + ".json"));
    }

    static List<Project> all(Context c) {
        List<Project> out = new ArrayList<>();
        File[] fs = dir(c).listFiles((d, n) -> n.endsWith(".json"));
        if (fs != null) for (File f : fs) {
            Project p = load(f);
            if (p != null) out.add(p);
        }
        Collections.sort(out, (a, b) -> Long.compare(b.updated, a.updated));
        return out;
    }

    Project copy() {
        try {
            Project p = fromJson(toJson());
            p.id = UUID.randomUUID().toString().substring(0, 8);
            return p;
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }
}
