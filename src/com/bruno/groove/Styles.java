package com.bruno.groove;

/**
 * Ritmos em grade de semicolcheias. Um caractere = uma semicolcheia; o padrão pode ter 1 ou 2 compassos.
 * Servem de MODELO: o gerador (Templates) transforma ritmo + progressão em notas de projeto editáveis.
 *
 * Bateria:  X = acento, x = normal, o = fraco, . = pausa
 * Baixo:    R tônica, 3 terça, 5 quinta, 6 sexta, 7 sétima, 8 oitava, A aproximação (meio-tom abaixo
 *           do próximo acorde), _ segura, . pausa
 * Harmonia: X/x/o = ataque do acorde (com intensidade), _ segura, . pausa
 */
final class Styles {
    // peças de bateria General MIDI (canal de kit, banco 128)
    static final int KICK = 36, KICK2 = 35, SNARE = 38, RIM = 37, CLAP = 39, HAT = 42, PEDAL_HAT = 44, OHAT = 46,
            RIDE = 51, CRASH = 49, SHAKER = 82, MARACAS = 70, TRI_M = 80, TRI_O = 81, TIMBALE_HI = 65,
            SURDO = 41, AGOGO_HI = 67, AGOGO_LO = 68, CABASA = 69, CONGA_HI = 63, CONGA_LO = 64, TAMBOURINE = 54;

    // kits (programa no banco 128)
    static final int KIT_STANDARD = 0, KIT_ROOM = 8, KIT_POWER = 16, KIT_JAZZ = 32, KIT_BRUSH = 40;

    static final class Row {
        final int key;
        final String p;

        Row(int key, String p) {
            this.key = key;
            this.p = p.replaceAll("[ |]", "");
        }
    }

    /** Uma camada de harmonia: instrumento + padrão + região + tipo de voicing. */
    static final class Layer {
        static final int CHORD = 0, POWER = 1, ARPEGGIO = 2;
        final String name;
        final int program, lo, kind, strumMs;
        final String p; // null = usa o padrão de harmonia do ritmo

        Layer(String name, int program, int lo, int kind, int strumMs, String p) {
            this.name = name; this.program = program; this.lo = lo; this.kind = kind; this.strumMs = strumMs;
            this.p = p == null ? null : p.replaceAll("[ |]", "");
        }
    }

    static final class Style {
        final String name;
        final int spb;      // semicolcheias por compasso (16 = 4/4, 12 = 3/4)
        final int bpm;      // andamento sugerido
        final float swing;  // 0 = reto, 0.33 = tercinado (shuffle)
        final int kit, bassProgram;
        final Row[] drums;
        final String bass, keys;
        final Layer[] layers;

        Style(String name, int spb, int bpm, float swing, int kit, int bassProgram, Row[] drums,
              String bass, String keys, Layer... layers) {
            this.name = name; this.spb = spb; this.bpm = bpm; this.swing = swing; this.kit = kit;
            this.bassProgram = bassProgram; this.drums = drums;
            this.bass = bass.replaceAll("[ |]", ""); this.keys = keys.replaceAll("[ |]", "");
            this.layers = layers;
        }

        int beats() {
            return spb / 4;
        }
    }

    private static Row r(int key, String p) {
        return new Row(key, p);
    }

    private static Layer chord(String name, int program, int lo, int strumMs) {
        return new Layer(name, program, lo, Layer.CHORD, strumMs, null);
    }

    static final Style[] ALL = {
        new Style("Pop", 16, 96, 0f, KIT_STANDARD, 33, new Row[]{
                r(KICK,  "X... .... X.x. ...."),
                r(SNARE, ".... X... .... X..."),
                r(HAT,   "x.o. x.o. x.o. x.o."),
                r(OHAT,  ".... .... .... ..x."),
                r(CRASH, "X... .... .... .... | .... .... .... .... | .... .... .... .... | .... .... .... ....")},
            "R_.R ..R_ R_.R 5_.A",
            "X__. x__. X__. x_._",
            chord("Piano", 0, 55, 0),
            new Layer("Violão", 25, 52, Layer.CHORD, 14, "x.x. x.xx .xx. x.x.")),

        new Style("Rock", 16, 120, 0f, KIT_POWER, 34, new Row[]{
                r(KICK,  "X.x. .... X.x. ...."),
                r(SNARE, ".... X... .... X..."),
                r(HAT,   "X.x. X.x. X.x. X.x."),
                r(CRASH, "X... .... .... .... | .... .... .... ....")},
            "R.R. R.R. R.R. R.5.",
            "X___ ____ x___ ____",
            new Layer("Guitarra", 29, 40, Layer.POWER, 6, "X.x. x.x. X.x. x.x."),
            chord("Órgão", 18, 55, 0)),

        new Style("Balada", 16, 72, 0f, KIT_ROOM, 33, new Row[]{
                r(KICK,  "X... .... X.x. ...."),
                r(RIM,   ".... x... .... x..."),
                r(SHAKER,"x.o. x.o. x.o. x.o.")},
            "R___ ____ 5___ ___A",
            "X___ ____ ____ ____",
            chord("Cordas", 48, 55, 0),
            new Layer("Piano", 0, 60, Layer.ARPEGGIO, 0, "x.o. x.o. x.o. x.o.")),

        new Style("Bossa Nova", 16, 130, 0f, KIT_BRUSH, 32, new Row[]{
                r(KICK,  "X... ..x. X... ..x."),
                r(RIM,   "x..x ..x. ..x. .x.. | ..x. .x.. .x.. x..."),
                r(HAT,   "xooo xooo xooo xooo")},
            "R___ __5_ R___ __5_",
            "x_.x _..x _.x. .x_. | ._x_ .x_. .x_. x___",
            chord("Violão nylon", 24, 52, 10),
            new Layer("Rhodes", 4, 60, Layer.CHORD, 0, "X___ ____ ____ ____ | .... .... .... ....")),

        new Style("Samba", 16, 100, 0f, KIT_STANDARD, 33, new Row[]{
                r(SURDO, "o... X... o... X..."),
                r(TIMBALE_HI, "x.xx .xx. x.xx .x.x"),
                r(SHAKER,"Xoox Xoox Xoox Xoox"),
                r(AGOGO_HI, "x... ..x. .... x... | ..x. .... x... ....")},
            "R..R 5... R..R 5..A",
            "x.xx .x.x x.x. .x.x | x.x. .x.x x.xx .x.x",
            chord("Cavaco (violão aço)", 25, 62, 8),
            new Layer("Violão nylon", 24, 48, Layer.CHORD, 12, "X... ..x. X... ..x.")),

        new Style("Baião", 16, 104, 0f, KIT_STANDARD, 33, new Row[]{
                r(KICK2, "X..X .... X..X ...."),
                r(RIM,   ".... .xx. .... .xx."),
                r(TRI_M, "xo.o xo.o xo.o xo.o"),
                r(TRI_O, "..x. ..x. ..x. ..x.")},
            "R__5 __8. R__5 __A.",
            "X__x __x. X__x __x.",
            chord("Sanfona", 21, 55, 0)),

        new Style("Xote", 16, 84, 0.22f, KIT_STANDARD, 33, new Row[]{
                r(KICK2, "X... ..x. X... ..x."),
                r(RIM,   ".... x... .... x..."),
                r(TRI_M, "x.x. x.x. x.x. x.x."),
                r(TRI_O, "..x. ..x. ..x. ..x.")},
            "R___ __5_ R___ __A_",
            "..X_ ..x_ ..X_ ..x_",
            chord("Sanfona", 21, 55, 0)),

        new Style("Reggae", 16, 76, 0.18f, KIT_STANDARD, 33, new Row[]{
                r(KICK,  ".... .... X... ...."),
                r(RIM,   ".... .... x... ...."),
                r(HAT,   "x.o. x.o. x.o. x.o.")},
            "R_.. ..R. 5_.. 3.A.",
            "..x. ..x. ..x. ..x.",
            chord("Órgão", 16, 57, 0),
            new Layer("Guitarra", 27, 60, Layer.CHORD, 4, "..x. ..x. ..x. ..x.")),

        new Style("Blues Shuffle", 16, 92, 0.33f, KIT_JAZZ, 32, new Row[]{
                r(KICK,  "X... .... X... ...."),
                r(SNARE, ".... X... .... X..."),
                r(RIDE,  "x.o. x.o. x.o. x.o."),
                r(PEDAL_HAT, ".... x... .... x...")},
            "R.3. 5.6. 7.6. 5.3.",
            "..x_ ..x_ ..x_ ..x_",
            chord("Piano", 0, 55, 0),
            new Layer("Órgão", 16, 55, Layer.CHORD, 0, "X___ ____ ____ ____")),

        new Style("Valsa", 12, 110, 0f, KIT_BRUSH, 32, new Row[]{
                r(KICK,  "X... .... ...."),
                r(RIM,   ".... x... x..."),
                r(HAT,   "x.o. x.o. x.o.")},
            "R___ .... .... 5___ .... ....",
            ".... x_.. x_..",
            chord("Piano", 0, 55, 0),
            new Layer("Cordas", 48, 60, Layer.CHORD, 0, "X___ ____ ____")),
    };

    static Style byName(String n) {
        for (Style s : ALL) if (s.name.equals(n)) return s;
        return null;
    }
}
