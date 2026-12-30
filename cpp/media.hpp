// Mídia: decodificar músicas, analisar (BPM/grade/tom/waveform), gravar o set, esticar clipes,
// exportar o projeto e fabricar os sons do sampler. Tudo fora da thread de áudio.
#pragma once

#include "common.hpp"
#include "seq.hpp"
#include <mutex>
#include <string>
#include <unordered_map>

namespace groove {

/** Guarda os áudios decodificados e os clipes prontos, por número (o Java só conhece o número). */
class Registry {
public:
    int add(AudioPtr a) {
        std::lock_guard<std::mutex> g(m);
        int id = next++;
        audio[id] = std::move(a);
        return id;
    }

    AudioPtr get(int id) {
        std::lock_guard<std::mutex> g(m);
        auto it = audio.find(id);
        return it == audio.end() ? nullptr : it->second;
    }

    void release(int id) {
        std::lock_guard<std::mutex> g(m);
        audio.erase(id);
    }

    void setClip(int id, BufferPtr b) {
        std::lock_guard<std::mutex> g(m);
        clips[id] = std::move(b);
    }

    BufferPtr clip(int id) {
        std::lock_guard<std::mutex> g(m);
        auto it = clips.find(id);
        return it == clips.end() ? nullptr : it->second;
    }

    void dropClip(int id) {
        std::lock_guard<std::mutex> g(m);
        clips.erase(id);
    }

private:
    std::mutex m;
    std::unordered_map<int, AudioPtr> audio;
    std::unordered_map<int, BufferPtr> clips;
    int next = 1;
};

extern Registry registry;

struct Analysis {
    float bpm = 0;
    double firstBeat = 0;  // em quadros da fonte
    int key = -1;          // 0..11 maior (C..B), 12..23 menor
    float keyConfidence = 0;
    std::vector<uint8_t> wave; // 3 bytes por ponto: graves, médios, agudos
    int wavePerSec = 150;
    std::vector<double> beats; // grade dinâmica (quadros da fonte); vazia = grade fixa (bpm + firstBeat)
    int downIdx = 0;           // índice em beats de um tempo 1
};

AudioPtr decodeFd(int fd, int64_t offset, int64_t length, std::atomic<float> *progress, std::string &err);
bool savePcm(const std::string &path, const Audio &a);
AudioPtr loadPcm(const std::string &path);
Analysis analyze(const Audio &a, std::atomic<float> *progress);

class Recorder;
Recorder *recorderStart(const std::string &path, int sampleRate);
void recorderStop(Recorder *r);
void recorderFeed(Recorder *r, const float *lr, int n);
double recorderSeconds(Recorder *r);

/** Estica (sem mudar o tom) e reamostra um trecho para a taxa do motor. speed > 1 = mais rápido. */
BufferPtr renderClip(const Audio &src, int64_t start, int64_t frames, double speed, float semitones, int outRate);

struct ExportTrack {
    int bank, program;
    float volume, pan;
    bool audible;
};

/** Renderiza a música inteira (offline, cópia do tsf) num WAV 16 bits. */
bool exportSong(tsf *base, Song *song, const std::vector<ExportTrack> &tracks, float bpm, float swing, float reverbWet,
                int sampleRate, const std::string &path, std::atomic<float> *progress, std::atomic<bool> *cancel);

/** Sons do sampler. */
Buffer *synthSample(int type, int sampleRate);
Buffer *sf2Sample(tsf *base, int bank, int program, int key, float seconds, int sampleRate);
Buffer *audioSample(const Audio &a, int64_t start, int64_t frames, int sampleRate);

bool writeWav(const std::string &path, const float *lr, int64_t frames, int sampleRate);

/** tsf_copy/tsf_close mexem num contador de referências não atômico: sempre sob esta trava. */
/** Cromagrama (12 classes de nota, C=0, soma 1) de cada trecho [rg[2i], rg[2i+1]) em quadros do áudio. */
std::vector<float> rangeChroma(const Audio &a, const std::vector<double> &rg);

std::mutex &tsfRefLock();
tsf *tsfCopy(tsf *base);
void tsfClose(tsf *f);

} // namespace groove
