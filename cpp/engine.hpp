// Motor central: um único stream Oboe que mistura instrumento + estúdio + DJ + sampler,
// passa pelo master (efeitos, volume, limitador), grava se pedido e roteia para o fone dividido.
#pragma once

#include "common.hpp"
#include "dj.hpp"
#include "seq.hpp"
#include "beat.hpp"
#include <oboe/Oboe.h>
#include <mutex>

namespace groove {

constexpr int FINGERS_CH = 16;
constexpr int NCH_ALL = BEAT_CH0 + BEAT_NCH; // dedos 0..15, trilhas 16..31, batida do DJ 32..39
static_assert(BEAT_CH0 == TRACK_CH0 + MAX_TRACKS, "canais da batida logo depois das trilhas");
constexpr float BEND_RANGE = 24;
constexpr int MAX_FINGERS = 64;
constexpr int SUB = 32;
constexpr int CHUNK = 2048;

enum CoreCmd {
    C_ON = 1, C_OFF, C_BEND, C_VIB, C_PRESET, C_SUSTAIN, C_PANIC,
    C_TRACK_PRESET, C_TRACK_VOL, C_TRACK_PAN, C_TRACK_AUDIBLE, C_TRACK_ON, C_TRACK_OFF,
    C_PLAY, C_STOP, C_SEEK, C_METRONOME, C_STUDIO_VOL, C_GAIN,
    C_BEAT_PAT, C_BEAT_PLAY, C_BEAT_FOLLOW, C_BEAT_BPM, C_BEAT_PRESET, C_BEAT_VOL, C_BEAT_ON, C_BEAT_OFF
};

class Recorder; // media.cpp

class Engine : public oboe::AudioStreamDataCallback, public oboe::AudioStreamErrorCallback {
public:
    tsf *sf = nullptr;
    Sequencer seq;
    BeatPlayer beat;
    Dj dj;
    Ring ring;
    Garbage garbage;
    std::atomic<Song *> pending{nullptr};
    std::atomic<Recorder *> recorder{nullptr};

    std::atomic<float> volume{0.9f}, wet{0.22f}, peak{0.f}, bpm{100.f}, swing{0.f}, studioVol{1.f};
    std::atomic<double> playhead{0};
    std::atomic<bool> isPlaying{false}, counting{false};
    std::atomic<int> sampleRate{48000};
    std::mutex lock;
    std::shared_ptr<oboe::AudioStream> stream;
    bool wantRunning = false;

    // dedos do instrumento (só a thread de UI)
    int fingerCh[MAX_FINGERS], fingerKey[MAX_FINGERS];
    bool chBusy[FINGERS_CH] = {};
    long chStamp[FINGERS_CH] = {};
    long counter = 0;

    Engine();

    bool openLocked();
    void closeLocked();
    void start();
    void stop();
    bool load(const void *data, int size);
    void publish(Song *s);

    void noteOn(int finger, int key, float vel);
    void noteOff(int finger);
    void control(int type, int finger, float v);

    oboe::DataCallbackResult onAudioReady(oboe::AudioStream *, void *data, int32_t n) override;
    void onErrorAfterClose(oboe::AudioStream *, oboe::Result err) override;

    double latencyMs();

private:
    float bend[FINGERS_CH] = {}, vib[FINGERS_CH] = {}, phase[FINGERS_CH] = {};
    int wheel[FINGERS_CH] = {};
    float gainT[FINGERS_CH], gainC[FINGERS_CH]; // volume por dedo (teremim): alvo e atual, suavizado no render
    Freeverb reverb;
    float limEnv = 0;
    int tuneTick = 0;
    int32_t lastXrun = 0;
    std::vector<float> st, mix, cue, pl, pr;

    int allocChannel();
    void apply(const Cmd &c);
    void renderChunk(float *out, int n);
};

extern Engine engine;

} // namespace groove
