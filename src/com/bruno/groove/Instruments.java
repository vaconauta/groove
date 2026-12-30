package com.bruno.groove;

/** Curadoria dos instrumentos General MIDI (banco 0) com nome em português, por família. */
final class Instruments {
    static final class Item {
        final String name;
        final int program;

        Item(String name, int program) {
            this.name = name;
            this.program = program;
        }
    }

    static final class Family {
        final String name;
        final Item[] items;

        Family(String name, Item... items) {
            this.name = name;
            this.items = items;
        }
    }

    private static Item i(String n, int p) {
        return new Item(n, p);
    }

    static final Family[] ALL = {
        new Family("Pianos e teclas",
            i("Piano de cauda", 0), i("Piano brilhante", 1), i("Piano elétrico", 4), i("Piano FM", 5),
            i("Cravo", 6), i("Clavinet", 7), i("Celesta", 8), i("Caixinha de música", 10)),
        new Family("Violões e cordas dedilhadas",
            i("Violão nylon", 24), i("Violão aço", 25), i("Guitarra jazz", 26), i("Guitarra limpa", 27),
            i("Guitarra abafada", 28), i("Guitarra drive", 29), i("Guitarra distorcida", 30),
            i("Banjo", 105), i("Sitar", 104), i("Harpa", 46)),
        new Family("Baixos",
            i("Baixo acústico", 32), i("Baixo de dedo", 33), i("Baixo palheta", 34), i("Fretless", 35),
            i("Slap", 36), i("Synth bass", 38)),
        new Family("Órgãos, sanfona e gaita",
            i("Órgão Hammond", 16), i("Órgão percussivo", 17), i("Órgão rock", 18), i("Órgão de igreja", 19),
            i("Sanfona", 21), i("Gaita", 22), i("Bandoneon", 23)),
        new Family("Cordas e coro",
            i("Violino", 40), i("Viola", 41), i("Violoncelo", 42), i("Orquestra de cordas", 48),
            i("Cordas lentas", 49), i("Pizzicato", 45), i("Coral \"Aah\"", 52), i("Voz \"Ooh\"", 53)),
        new Family("Sopros e metais",
            i("Trompete", 56), i("Trombone", 57), i("Naipe de metais", 61), i("Sax soprano", 64),
            i("Sax alto", 65), i("Sax tenor", 66), i("Clarinete", 71), i("Flauta", 73),
            i("Flauta pan", 75), i("Ocarina", 79)),
        new Family("Percussão melódica",
            i("Vibrafone", 11), i("Marimba", 12), i("Xilofone", 13), i("Kalimba", 108),
            i("Steel drum", 114), i("Sinos tubulares", 14)),
        new Family("Synth",
            i("Lead quadrada", 80), i("Lead serra", 81), i("Lead calíope", 82), i("Pad quente", 89),
            i("Pad polysynth", 90), i("Pad coral", 91), i("Pad halo", 94), i("Pad sweep", 95),
            i("Atmosfera", 99), i("Brilho", 100)),
    };

    /** Kits de bateria (banco 128) do General MIDI / GS. */
    static final Item[] KITS = {
        i("Bateria padrão", 0), i("Bateria de sala", 8), i("Bateria pesada", 16), i("Eletrônica", 24),
        i("TR-808", 25), i("Jazz", 32), i("Vassourinha", 40), i("Orquestra", 48),
    };

    /** Peças do kit na ordem do piano roll de bateria (as mais usadas em cima). */
    static final int[] DRUM_ROWS = {
        36, 35, 38, 40, 37, 39, 42, 44, 46, 49, 57, 51, 59, 53, 55, 52,
        50, 48, 47, 45, 43, 41, 54, 56, 82, 70, 69, 80, 81, 65, 66, 67, 68,
        60, 61, 62, 63, 64, 75, 76, 77, 78, 79, 73, 74, 71, 72, 58,
    };

    static String drumName(int key) {
        switch (key) {
            case 35: return "Bumbo 2";
            case 36: return "Bumbo";
            case 37: return "Aro";
            case 38: return "Caixa";
            case 39: return "Palma";
            case 40: return "Caixa 2";
            case 41: return "Surdo grave";
            case 42: return "Chimbal fechado";
            case 43: return "Surdo";
            case 44: return "Chimbal pedal";
            case 45: return "Tom grave";
            case 46: return "Chimbal aberto";
            case 47: return "Tom médio";
            case 48: return "Tom médio-agudo";
            case 49: return "Prato ataque";
            case 50: return "Tom agudo";
            case 51: return "Prato condução";
            case 52: return "Prato china";
            case 53: return "Cúpula";
            case 54: return "Pandeirola";
            case 55: return "Splash";
            case 56: return "Cowbell";
            case 57: return "Prato ataque 2";
            case 58: return "Vibraslap";
            case 59: return "Condução 2";
            case 60: return "Bongô agudo";
            case 61: return "Bongô grave";
            case 62: return "Conga abafada";
            case 63: return "Conga aguda";
            case 64: return "Conga grave";
            case 65: return "Tamborim";
            case 66: return "Timbal grave";
            case 67: return "Agogô agudo";
            case 68: return "Agogô grave";
            case 69: return "Cabasa";
            case 70: return "Maracas";
            case 71: return "Apito curto";
            case 72: return "Apito longo";
            case 73: return "Reco-reco curto";
            case 74: return "Reco-reco longo";
            case 75: return "Claves";
            case 76: return "Bloco agudo";
            case 77: return "Bloco grave";
            case 78: return "Cuíca abafada";
            case 79: return "Cuíca aberta";
            case 80: return "Triâng. abafado";
            case 81: return "Triâng. aberto";
            case 82: return "Ganzá";
            default: return "Peça " + key;
        }
    }

    /** Nome amigável de um instrumento de trilha. */
    static String name(int bank, int program) {
        Item[] list = bank == 128 ? KITS : null;
        if (list != null) {
            for (Item it : list) if (it.program == program) return it.name;
            return "Kit " + program;
        }
        for (Family f : ALL) for (Item it : f.items) if (it.program == program) return it.name;
        if (Native.loaded) {
            int idx = Native.findPreset(bank, program);
            if (idx >= 0) return Native.presetName(idx).trim();
        }
        return "Programa " + program;
    }

    private Instruments() {}
}
