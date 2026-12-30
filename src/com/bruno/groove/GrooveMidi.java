package com.bruno.groove;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Groove MIDI Dataset (Google Magenta, CC BY 4.0): ~1.100 gravações de bateristas de verdade num kit
 * eletrônico Roland, em MIDI. Baixa uma vez (3,2 MB), lê o catálogo e converte para notas do nosso kit.
 */
final class GrooveMidi {
    static final String URL = "https://storage.googleapis.com/magentadata/datasets/groove/groove-v1.0.0-midionly.zip";

    static final class Groove {
        String drummer, style, file;
        int bpm;
        float seconds;

        String styleName() {
            String main = style.contains("/") ? style.substring(0, style.indexOf('/')) : style;
            String sub = style.contains("/") ? style.substring(style.indexOf('/') + 1) : "";
            String pt = pt(main);
            return sub.isEmpty() ? pt : pt + " · " + sub.replace('-', ' ');
        }

        String main() {
            return style.contains("/") ? style.substring(0, style.indexOf('/')) : style;
        }
    }

    static String pt(String s) {
        switch (s) {
            case "rock": return "Rock";
            case "funk": return "Funk";
            case "jazz": return "Jazz";
            case "latin": return "Latino";
            case "hiphop": return "Hip-hop";
            case "soul": return "Soul";
            case "pop": return "Pop";
            case "afrobeat": return "Afrobeat";
            case "reggae": return "Reggae";
            case "neworleans": return "New Orleans";
            case "gospel": return "Gospel";
            case "punk": return "Punk";
            case "country": return "Country";
            case "blues": return "Blues";
            case "dance": return "Dance";
            case "afrocuban": return "Afro-cubano";
            case "highlife": return "Highlife";
            case "middleeastern": return "Oriente Médio";
            default: return s;
        }
    }

    static File dir(Context c) {
        return new File(c.getFilesDir(), "groove-midi");
    }

    static boolean ready(Context c) {
        return new File(dir(c), "info.csv").exists();
    }

    /** Baixa e descompacta (bloqueia). */
    static void ensure(Context c, Online.Progress prog) throws IOException {
        if (ready(c)) return;
        File zip = new File(c.getCacheDir(), "groove-midi.zip");
        Online.download(URL, zip, prog);
        File out = dir(c);
        //noinspection ResultOfMethodCallIgnored
        out.mkdirs();
        try (ZipInputStream z = new ZipInputStream(new FileInputStream(zip))) {
            ZipEntry e;
            byte[] buf = new byte[1 << 15];
            while ((e = z.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                String name = e.getName();
                int cut = name.indexOf('/');
                if (cut >= 0) name = name.substring(cut + 1); // tira a pasta raiz "groove/"
                if (name.contains("..")) continue;
                File f = new File(out, name);
                //noinspection ResultOfMethodCallIgnored
                f.getParentFile().mkdirs();
                try (FileOutputStream fo = new FileOutputStream(f)) {
                    int n;
                    while ((n = z.read(buf)) > 0) fo.write(buf, 0, n);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        zip.delete();
        if (!ready(c)) throw new IOException("o pacote veio sem catálogo");
    }

    /** Só as batidas (sem viradas), em 4/4. */
    static List<Groove> catalog(Context c) throws IOException {
        List<Groove> out = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(new File(dir(c), "info.csv")), StandardCharsets.UTF_8))) {
            String header = r.readLine();
            if (header == null) return out;
            String[] h = header.split(",");
            int iDr = idx(h, "drummer"), iSt = idx(h, "style"), iBpm = idx(h, "bpm"), iType = idx(h, "beat_type"),
                    iTs = idx(h, "time_signature"), iMid = idx(h, "midi_filename"), iDur = idx(h, "duration");
            String line;
            while ((line = r.readLine()) != null) {
                String[] p = line.split(",");
                if (p.length <= Math.max(iMid, iDur)) continue;
                if (!"beat".equals(p[iType]) || !"4-4".equals(p[iTs])) continue;
                Groove g = new Groove();
                g.drummer = p[iDr];
                g.style = p[iSt];
                g.bpm = (int) Math.round(Double.parseDouble(p[iBpm]));
                g.file = p[iMid];
                g.seconds = (float) Double.parseDouble(p[iDur]);
                if (g.seconds >= 6) out.add(g);
            }
        }
        return out;
    }

    private static int idx(String[] h, String name) {
        for (int i = 0; i < h.length; i++) if (h[i].trim().equals(name)) return i;
        return 0;
    }

    /** Mapa do kit Roland TD-11 (usado na gravação) → General MIDI. */
    static int toGm(int n) {
        switch (n) {
            case 36: return 36;            // bumbo
            case 38: case 40: return 38;   // caixa (pele / aro)
            case 37: return 37;            // cross-stick
            case 48: case 50: return 50;   // tom 1
            case 45: case 47: return 47;   // tom 2
            case 43: case 58: return 43;   // surdo
            case 46: case 26: return 46;   // chimbal aberto
            case 42: case 22: return 42;   // chimbal fechado
            case 44: return 44;            // chimbal no pé
            case 49: case 55: return 49;   // prato de ataque
            case 57: case 52: return 57;   // prato de ataque 2
            case 51: case 59: return 51;   // condução
            case 53: return 53;            // cúpula
            default: return n;
        }
    }

    /** Lê o MIDI e devolve as notas {início, duração, tecla GM, vel} em ticks do projeto, a partir de startBar. */
    static List<int[]> read(Context c, Groove g, int startBar, int bars, int quantizePct) throws IOException {
        byte[] d;
        try (InputStream in = new FileInputStream(new File(dir(c), g.file))) {
            d = readAll(in);
        }
        int[] pos = {0};
        if (!tag(d, pos, "MThd")) throw new IOException("MIDI inválido");
        int hlen = u32(d, pos);
        u16(d, pos); // formato (0 ou 1: tanto faz, lemos todas as trilhas)
        int ntr = u16(d, pos), div = u16(d, pos);
        pos[0] += hlen - 6;
        if ((div & 0x8000) != 0) throw new IOException("MIDI com tempo SMPTE");
        List<int[]> notes = new ArrayList<>();
        for (int t = 0; t < ntr && pos[0] < d.length; t++) {
            if (!tag(d, pos, "MTrk")) break;
            int len = u32(d, pos), end = pos[0] + len;
            long tick = 0;
            int running = 0;
            while (pos[0] < end) {
                tick += vlq(d, pos);
                int b = d[pos[0]] & 0xFF;
                if (b >= 0x80) { running = b; pos[0]++; }
                int type = running & 0xF0;
                if (running == 0xFF) { pos[0]++; int ml = vlq(d, pos); pos[0] += ml; running = 0; continue; }
                if (running == 0xF0 || running == 0xF7) { int sl = vlq(d, pos); pos[0] += sl; running = 0; continue; }
                int d1 = d[pos[0]++] & 0x7F;
                int d2 = (type == 0xC0 || type == 0xD0) ? 0 : (d[pos[0]++] & 0x7F);
                if (type == 0x90 && d2 > 0) notes.add(new int[]{(int) tick, d1, d2});
            }
            pos[0] = end;
        }
        int ourBar = 4 * Project.PPQ;
        int theirBar = 4 * div;
        long from = (long) startBar * theirBar, to = from + (long) bars * theirBar;
        List<int[]> out = new ArrayList<>();
        int q = Project.SIXTEENTH;
        for (int[] n : notes) {
            if (n[0] < from || n[0] >= to) continue;
            int t = (int) Math.round((n[0] - from) * (double) ourBar / theirBar);
            if (quantizePct > 0) { // puxa para a grade de 1/16 sem matar o "suingue" (a não ser em 100%)
                int grid = Math.round(t / (float) q) * q;
                t = Math.round(t + (grid - t) * quantizePct / 100f);
            }
            if (t >= bars * ourBar) continue;
            out.add(new int[]{Math.max(0, t), Project.SIXTEENTH, toGm(n[1]), n[2]});
        }
        Project.sort(out);
        return out;
    }

    /** Quantos compassos a gravação tem. */
    static int barsOf(Groove g) {
        return Math.max(1, (int) Math.floor(g.seconds * g.bpm / 60.0 / 4));
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        byte[] b = new byte[8192];
        int n;
        while ((n = in.read(b)) > 0) bo.write(b, 0, n);
        return bo.toByteArray();
    }

    private static boolean tag(byte[] d, int[] p, String t) {
        if (p[0] + 4 > d.length) return false;
        for (int i = 0; i < 4; i++) if (d[p[0] + i] != t.charAt(i)) return false;
        p[0] += 4;
        return true;
    }

    private static int u32(byte[] d, int[] p) {
        int v = ((d[p[0]] & 0xFF) << 24) | ((d[p[0] + 1] & 0xFF) << 16) | ((d[p[0] + 2] & 0xFF) << 8) | (d[p[0] + 3] & 0xFF);
        p[0] += 4;
        return v;
    }

    private static int u16(byte[] d, int[] p) {
        int v = ((d[p[0]] & 0xFF) << 8) | (d[p[0] + 1] & 0xFF);
        p[0] += 2;
        return v;
    }

    private static int vlq(byte[] d, int[] p) {
        int v = 0;
        for (int i = 0; i < 4 && p[0] < d.length; i++) {
            int b = d[p[0]++] & 0xFF;
            v = (v << 7) | (b & 0x7F);
            if ((b & 0x80) == 0) break;
        }
        return v;
    }

    private GrooveMidi() {}
}
