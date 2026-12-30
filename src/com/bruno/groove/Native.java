package com.bruno.groove;

/** Ponte para o núcleo C++ (Oboe + TinySoundFont + sequenciador + DJ + mídia). */
final class Native {
    static {
        System.loadLibrary("groove");
    }

    static volatile boolean loaded;

    // ── núcleo ──
    static native boolean load(byte[] sf2);
    static native void start();
    static native void stop();
    static native void panic();
    static native void setVolume(float v);
    static native void setReverb(float v);
    static native float peak();
    static native double latencyMs();
    static native int sampleRate();
    static native String status();
    static native String lastError();

    // ── instrumento: finger = id do ponteiro; cada dedo ganha um canal próprio ──
    static native void noteOn(int finger, int key, float vel);
    static native void noteOff(int finger);
    static native void bend(int finger, float semitones);
    static native void vibrato(int finger, float depthSemitones);
    static native void yuvToRgba(java.nio.ByteBuffer y, java.nio.ByteBuffer u, java.nio.ByteBuffer v, int w, int h, int yRow,
                                 int uvRow, int uvPix, int rot, boolean mirror, java.nio.ByteBuffer out); // câmera → RGBA em pé
    static native void fingerGain(int finger, float gain); // volume da voz que já está tocando (0..1), suavizado
    static native void setPreset(int presetIndex);
    static native void setSustain(boolean on);
    static native int presetCount();
    static native String presetName(int i);
    static native int findPreset(int bank, int num);

    // ── estúdio (até 16 trilhas) ──
    static native void trackPreset(int track, int bank, int program);
    static native void trackVolume(int track, float v);
    static native void trackPan(int track, float pan);
    static native void trackAudible(int track, boolean on);
    static native void trackNoteOn(int track, int key, float vel);
    static native void trackNoteOff(int track, int key);
    /** notes = [trilha, início, duração, tecla, vel] × n; clips = [trilha, início, duração, clipId, ganho‰] × n. */
    static native void setSong(int ppq, int loopTicks, int beatsPerBar, int[] notes, int[] clips);
    static native void setTempo(float bpm, float swing);
    static native void play(int countInTicks);
    static native void stopSong();
    static native void seek(double tick);
    static native double playhead();
    static native boolean isPlaying();
    static native boolean isCounting();
    static native void setMetronome(boolean on);
    static native void studioVolume(float v);
    /** trackInts = [banco, programa, audível] × n; trackFloats = [volume, pan] × n. */
    static native boolean exportSong(String path, int ppq, int loopTicks, int beatsPerBar, int[] notes, int[] clips,
                                     int[] trackInts, float[] trackFloats, float bpm, float swing, float reverb);
    static native float exportProgress();
    static native void cancelExport();

    // ── mídia ──
    static native int decode(int fd, long offset, long length);
    static native float decodeProgress();
    static native long[] audioInfo(int handle); // {quadros, taxa}
    static native void release(int handle);
    static native boolean savePcm(int handle, String path);
    static native int loadPcm(String path);
    static native float[] analyze(int handle);  // {bpm, primeira batida, tom, confiança, pontos/s}
    static native float analyzeProgress();
    static native byte[] waveform(int handle);
    static native double[] beats(int handle);   // depois de analyze: [tempo 1, batida0, batida1...] ou vazio (grade fixa)
    static native float[] rangeEnergy(int handle, double[] ranges); // RMS de cada [início, fim) em quadros
    static native boolean clipRender(int clipId, int handle, long start, long frames, double speed, float semitones);
    static native void clipDrop(int clipId);

    // ── DJ ──
    static native void dj(int type, int a, int b, float v, float w, double d);
    static native void djLoad(int deck, int mixHandle, int[] stemHandles, boolean keepState, double startPos);
    static native void djState(double[] out);
    static native void djGrid(int deck, double bpm, double first, double[] beats, int downIdx);
    static native void samplerSynth(int slot, int type);
    static native void samplerSf2(int slot, int bank, int program, int key, float seconds);
    static native void samplerAudio(int slot, int handle, long start, long frames);

    // ── gravação do set ──
    static native boolean recStart(String path);
    static native void recStop();
    static native double recSeconds();

    // ── Lab de IA (ONNX Runtime + Qualcomm QNN) ──
    static native String aiBench(byte[] onnxModel, String backend, String nativeLibDir, int runs); // "OK|criar|1ª|média|melhor" ms

    // ── stems ──
    static native boolean stems(String modelPath, int handle, String[] outPaths, int threads);
    static native String stemsNpu(String onnxPath, String ctxPath, String nativeLibDir, int handle, String[] outPaths); // resumo ou null
    // stems progressivos: stemsLive bloqueia; enquanto roda, stemsLiveHandles dá os 4 buffers parciais (o deck toca a mistura onde falta)
    static native String stemsLive(String onnxPath, String ctxPath, String nativeLibDir, int handle, String[] outPaths); // resumo ou null
    static native int[] stemsLiveHandles();
    static native void stemsLiveFocus(double mixFrames);
    static native float stemsLiveReady(); // fração pronta, -1 sem separação
    static native float[] rangeChroma(int handle, double[] ranges); // 12 por trecho (C=0, soma 1)

    // batida própria do DJ (canais 32..39 do SoundFont, presa à fase de um deck)
    static native void beatPattern(double[] evs7, double loopBeats, double mult); // {beat, len, ch, key, vel, kind, 0}
    static native void beat(int type, int a, int b, float v);
    static native double[] beatState(); // {fase, bpm, tocando}
    static final int BEAT_PLAY = 0, BEAT_FOLLOW = 1, BEAT_BPM = 2, BEAT_PRESET = 3, BEAT_VOL = 4, BEAT_ON = 5, BEAT_OFF = 6;
    static native String aiStemsTest(int handle, float seconds, String cpuModel, String onnx, String ctx, String libDir, String outDir);
    static native float stemsProgress();
    static native void cancelStems();

    // códigos de comando do DJ (espelham cpp/dj.hpp)
    static final int D_PLAY = 100, D_CUE = 101, D_SEEK = 102, D_JUMP = 103, D_TEMPO = 104, D_KEYLOCK = 105,
            D_KEYSHIFT = 106, D_NUDGE = 107, D_SCRATCH = 108, D_SYNC = 109, D_GRID = 110, D_LOOP_BEATS = 111,
            D_LOOP_IN = 112, D_LOOP_OUT = 113, D_LOOP_EXIT = 114, D_RELOOP = 115, D_LOOP_SCALE = 116,
            D_LOOP_SET = 117, D_ROLL = 118, D_BEATJUMP = 119, D_SLIP = 120, D_BRAKE = 121, D_SPINBACK = 122,
            D_STEM = 123, D_QUANTIZE = 124, D_CUEPOINT = 125, D_EJECT = 126, D_BEATMAP = 127, D_ARM = 128;
    static final int M_TRIM = 150, M_EQ = 151, M_FILTER = 152, M_FADER = 153, M_XFADER = 154, M_XFCURVE = 155,
            M_CUE = 156, M_CUEMIX = 157, M_SPLIT = 158, M_FX = 159, M_FX_OFF = 160;
    static final int S_TRIGGER = 180, S_STOP = 181, S_VOLUME = 182;

    // efeitos (espelham cpp/fx.hpp)
    static final int FX_ECHO = 0, FX_REVERB = 1, FX_FLANGER = 2, FX_PHASER = 3, FX_FILTER = 4, FX_CRUSH = 5,
            FX_GATE = 6, FX_NOISE = 7;

    // flags de djState
    static final int F_PLAYING = 1, F_LOOP = 2, F_ROLL = 4, F_SLIP_ACTIVE = 8, F_SYNC = 16, F_KEYLOCK = 32,
            F_CUE_PREVIEW = 64, F_ENDED = 128, F_SLIP = 256, F_LOADED = 512, F_SPECIAL = 1024, F_STEMS = 2048, F_ARMED = 4096;

    static void dj(int type, int deck) { dj(type, deck, 0, 0, 0, 0); }
    static void dj(int type, int deck, int b) { dj(type, deck, b, 0, 0, 0); }
    static void djf(int type, int deck, float v) { dj(type, deck, 0, v, 0, 0); }
    static void djd(int type, int deck, double d) { dj(type, deck, 0, 0, 0, d); }

    private Native() {}
}
