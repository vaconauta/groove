// Ponte Java ↔ C++ (classe com.bruno.groove.Native).
#include "engine.hpp"
#include "media.hpp"
#include "stems.hpp"

#include <jni.h>
#include <unistd.h>
#include <chrono>

using namespace groove;

#define JNI(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_bruno_groove_Native_##name

namespace {

std::mutex errLock;
std::string lastErr;
std::atomic<float> decodeProg{0}, exportProg{0}, stemsProg{0}, analyzeProg{0};
std::atomic<bool> exportCancel{false}, stemsCancel{false};
std::mutex waveLock;
std::unordered_map<int, std::vector<uint8_t>> waves;
std::unordered_map<int, std::vector<double>> beatsStash;
Recorder *rec = nullptr;

void setErr(const std::string &e) {
    std::lock_guard<std::mutex> g(errLock);
    lastErr = e;
}

void push(int type, int a = 0, int b = 0, float v = 0, float w = 0, double d = 0) {
    Cmd c;
    c.type = type; c.a = a; c.b = b; c.v = v; c.w = w; c.d = d;
    engine.ring.push(c);
}

std::string str(JNIEnv *env, jstring s) {
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string r(c);
    env->ReleaseStringUTFChars(s, c);
    return r;
}

/** notes = [trilha, início, duração, tecla, vel] × n; clips = [trilha, início, duração, clipId, ganho‰] × n. */
Song *buildSong(JNIEnv *env, jint ppq, jint loopTicks, jint beatsPerBar, jintArray notes, jintArray clips) {
    auto *s = new Song();
    s->ppq = ppq;
    s->loop = loopTicks > 0 ? loopTicks : ppq * 4;
    s->beatsPerBar = std::max(1, (int) beatsPerBar);
    jsize n = env->GetArrayLength(notes);
    jint *p = env->GetIntArrayElements(notes, nullptr);
    s->evs.reserve(n / 5);
    for (jsize i = 0; i + 4 < n; i += 5) {
        if (p[i + 1] >= s->loop || p[i + 1] < 0) continue;
        int len = std::max(1, std::min(p[i + 2], s->loop - p[i + 1]));
        s->evs.push_back({p[i + 1], len, p[i + 3], p[i], p[i + 4] / 127.f});
    }
    env->ReleaseIntArrayElements(notes, p, JNI_ABORT);
    std::stable_sort(s->evs.begin(), s->evs.end(), [](const Song::Ev &a, const Song::Ev &b) { return a.start < b.start; });
    if (clips) {
        jsize m = env->GetArrayLength(clips);
        jint *q = env->GetIntArrayElements(clips, nullptr);
        for (jsize i = 0; i + 4 < m; i += 5) {
            if (q[i + 1] >= s->loop) continue;
            BufferPtr b = registry.clip(q[i + 3]);
            if (!b) continue;
            s->clips.push_back({q[i + 1], q[i + 2], q[i], b, q[i + 4] / 1000.f});
        }
        env->ReleaseIntArrayElements(clips, q, JNI_ABORT);
        std::stable_sort(s->clips.begin(), s->clips.end(),
                         [](const Song::Clip &a, const Song::Clip &b) { return a.start < b.start; });
    }
    return s;
}

} // namespace

// ───────────────────────── núcleo ─────────────────────────

JNI(jboolean, load)(JNIEnv *env, jclass, jbyteArray data) {
    jsize n = env->GetArrayLength(data);
    jbyte *p = env->GetByteArrayElements(data, nullptr);
    bool ok = engine.load(p, n);
    env->ReleaseByteArrayElements(data, p, JNI_ABORT);
    return ok;
}

JNI(void, start)(JNIEnv *, jclass) { engine.start(); }
JNI(void, stop)(JNIEnv *, jclass) { engine.stop(); }
JNI(void, panic)(JNIEnv *, jclass) { push(C_PANIC); }
JNI(void, setVolume)(JNIEnv *, jclass, jfloat v) { engine.volume = v; }
JNI(void, setReverb)(JNIEnv *, jclass, jfloat v) { engine.wet = v; }
JNI(jfloat, peak)(JNIEnv *, jclass) { return engine.peak.load(); }
JNI(jdouble, latencyMs)(JNIEnv *, jclass) { return engine.latencyMs(); }
JNI(jint, sampleRate)(JNIEnv *, jclass) { return engine.sampleRate.load(); }

JNI(jstring, status)(JNIEnv *env, jclass) {
    char buf[128] = "";
    std::lock_guard<std::mutex> g(engine.lock);
    auto s = engine.stream;
    if (s) {
        auto lat = s->calculateLatencyMillis();
        double ms = lat ? lat.value() : (s->getBufferSizeInFrames() * 1000.0 / s->getSampleRate());
        auto xr = s->getXRunCount();
        std::string tail = xr && xr.value() > 0 ? " · " + std::to_string(xr.value()) + " falhas" : "";
        snprintf(buf, sizeof buf, "%.0f ms · %d kHz · %s%s", ms, s->getSampleRate() / 1000,
                 s->getSharingMode() == oboe::SharingMode::Exclusive ? "exclusivo" : "compartilhado", tail.c_str());
    }
    return env->NewStringUTF(buf);
}

JNI(jstring, lastError)(JNIEnv *env, jclass) {
    std::lock_guard<std::mutex> g(errLock);
    return env->NewStringUTF(lastErr.c_str());
}

// ───────────────────────── instrumento ─────────────────────────

JNI(void, noteOn)(JNIEnv *, jclass, jint finger, jint key, jfloat vel) { engine.noteOn(finger, key, vel); }
JNI(void, noteOff)(JNIEnv *, jclass, jint finger) { engine.noteOff(finger); }
JNI(void, bend)(JNIEnv *, jclass, jint finger, jfloat semis) { engine.control(C_BEND, finger, semis); }
JNI(void, vibrato)(JNIEnv *, jclass, jint finger, jfloat depth) { engine.control(C_VIB, finger, depth); }
JNI(void, fingerGain)(JNIEnv *, jclass, jint finger, jfloat g) { engine.control(C_GAIN, finger, g); }
JNI(void, setPreset)(JNIEnv *, jclass, jint idx) { push(C_PRESET, 0, idx); }
JNI(void, setSustain)(JNIEnv *, jclass, jboolean on) { push(C_SUSTAIN, 0, on ? 1 : 0); }

JNI(jint, presetCount)(JNIEnv *, jclass) { return engine.sf ? tsf_get_presetcount(engine.sf) : 0; }

JNI(jstring, presetName)(JNIEnv *env, jclass, jint i) {
    const char *n = engine.sf ? tsf_get_presetname(engine.sf, i) : nullptr;
    return env->NewStringUTF(n ? n : "");
}

JNI(jint, findPreset)(JNIEnv *, jclass, jint bank, jint num) {
    return engine.sf ? tsf_get_presetindex(engine.sf, bank, num) : -1;
}

// ───────────────────────── estúdio ─────────────────────────

JNI(void, trackPreset)(JNIEnv *, jclass, jint t, jint bank, jint prog) { push(C_TRACK_PRESET, t, (bank << 8) | (prog & 0xFF)); }
JNI(void, trackVolume)(JNIEnv *, jclass, jint t, jfloat v) { push(C_TRACK_VOL, t, 0, v); }
JNI(void, trackPan)(JNIEnv *, jclass, jint t, jfloat v) { push(C_TRACK_PAN, t, 0, v); }
JNI(void, trackAudible)(JNIEnv *, jclass, jint t, jboolean on) { push(C_TRACK_AUDIBLE, t, on ? 1 : 0); }
JNI(void, trackNoteOn)(JNIEnv *, jclass, jint t, jint key, jfloat vel) { push(C_TRACK_ON, t, key, vel); }
JNI(void, trackNoteOff)(JNIEnv *, jclass, jint t, jint key) { push(C_TRACK_OFF, t, key); }

JNI(void, setSong)(JNIEnv *env, jclass, jint ppq, jint loopTicks, jint beatsPerBar, jintArray notes, jintArray clips) {
    engine.publish(buildSong(env, ppq, loopTicks, beatsPerBar, notes, clips));
}

JNI(void, setTempo)(JNIEnv *, jclass, jfloat bpm, jfloat swing) {
    engine.bpm = std::max(20.f, bpm);
    engine.swing = swing;
}

JNI(void, play)(JNIEnv *, jclass, jint countInTicks) { push(C_PLAY, 0, countInTicks); }
JNI(void, stopSong)(JNIEnv *, jclass) { push(C_STOP); }
JNI(void, seek)(JNIEnv *, jclass, jdouble tick) { push(C_SEEK, 0, 0, 0, 0, tick); }
JNI(jdouble, playhead)(JNIEnv *, jclass) { return engine.playhead.load(); }
JNI(jboolean, isPlaying)(JNIEnv *, jclass) { return engine.isPlaying.load(); }
JNI(jboolean, isCounting)(JNIEnv *, jclass) { return engine.counting.load(); }
JNI(void, setMetronome)(JNIEnv *, jclass, jboolean on) { push(C_METRONOME, 0, on ? 1 : 0); }
JNI(void, studioVolume)(JNIEnv *, jclass, jfloat v) { push(C_STUDIO_VOL, 0, 0, v); }

JNI(jboolean, exportSong)(JNIEnv *env, jclass, jstring path, jint ppq, jint loopTicks, jint beatsPerBar, jintArray notes,
                          jintArray clips, jintArray trackInts, jfloatArray trackFloats, jfloat bpm, jfloat swing,
                          jfloat reverb) {
    if (!engine.sf) return false;
    exportCancel = false;
    exportProg = 0;
    std::unique_ptr<Song> song(buildSong(env, ppq, loopTicks, beatsPerBar, notes, clips));
    std::vector<ExportTrack> tracks;
    jsize nt = env->GetArrayLength(trackInts) / 3;
    jint *ti = env->GetIntArrayElements(trackInts, nullptr);
    jfloat *tf = env->GetFloatArrayElements(trackFloats, nullptr);
    for (jsize i = 0; i < nt; i++) tracks.push_back({ti[3 * i], ti[3 * i + 1], tf[2 * i], tf[2 * i + 1], ti[3 * i + 2] != 0});
    env->ReleaseIntArrayElements(trackInts, ti, JNI_ABORT);
    env->ReleaseFloatArrayElements(trackFloats, tf, JNI_ABORT);
    return exportSong(engine.sf, song.get(), tracks, bpm, swing, reverb, 48000, str(env, path), &exportProg, &exportCancel);
}

JNI(jfloat, exportProgress)(JNIEnv *, jclass) { return exportProg.load(); }
JNI(void, cancelExport)(JNIEnv *, jclass) { exportCancel = true; }

// ───────────────────────── mídia ─────────────────────────

JNI(jint, decode)(JNIEnv *, jclass, jint fd, jlong offset, jlong length) {
    decodeProg = 0;
    std::string err;
    AudioPtr a = decodeFd(fd, offset, length, &decodeProg, err);
    if (!a) { setErr(err); return 0; }
    return registry.add(a);
}

JNI(jfloat, decodeProgress)(JNIEnv *, jclass) { return decodeProg.load(); }

JNI(jlongArray, audioInfo)(JNIEnv *env, jclass, jint h) {
    AudioPtr a = registry.get(h);
    jlong v[2] = {a ? a->frames : 0, a ? a->rate : 0};
    jlongArray r = env->NewLongArray(2);
    env->SetLongArrayRegion(r, 0, 2, v);
    return r;
}

JNI(void, release)(JNIEnv *, jclass, jint h) { registry.release(h); }

JNI(jboolean, savePcm)(JNIEnv *env, jclass, jint h, jstring path) {
    AudioPtr a = registry.get(h);
    return a && savePcm(str(env, path), *a);
}

JNI(jint, loadPcm)(JNIEnv *env, jclass, jstring path) {
    AudioPtr a = loadPcm(str(env, path));
    return a ? registry.add(a) : 0;
}

/** {bpm, primeira batida (quadros), tom 0..23 (-1), confiança, pontos/s}; a waveform sai por waveform(h). */
JNI(jfloatArray, analyze)(JNIEnv *env, jclass, jint h) {
    AudioPtr a = registry.get(h);
    jfloatArray r = env->NewFloatArray(5);
    if (!a) return r;
    analyzeProg = 0;
    Analysis an = analyze(*a, &analyzeProg);
    float v[5] = {an.bpm, (float) an.firstBeat, (float) an.key, an.keyConfidence, (float) an.wavePerSec};
    env->SetFloatArrayRegion(r, 0, 5, v);
    std::lock_guard<std::mutex> g(waveLock);
    waves[h] = std::move(an.wave);
    // grade dinâmica: [downIdx, batida0, batida1, ...] (vazio = grade fixa); sai por beats(h)
    std::vector<double> b;
    if (!an.beats.empty()) {
        b.reserve(an.beats.size() + 1);
        b.push_back(an.downIdx);
        b.insert(b.end(), an.beats.begin(), an.beats.end());
    }
    beatsStash[h] = std::move(b);
    return r;
}

/** Energia RMS de cada trecho [início, fim) em quadros (pares em ranges); amostra 1 a cada 16 quadros. */
JNI(jfloatArray, rangeEnergy)(JNIEnv *env, jclass, jint h, jdoubleArray ranges) {
    AudioPtr a = registry.get(h);
    jsize n = env->GetArrayLength(ranges) / 2;
    jfloatArray r = env->NewFloatArray(n);
    if (!a || n <= 0) return r;
    std::vector<double> rg(n * 2);
    env->GetDoubleArrayRegion(ranges, 0, n * 2, rg.data());
    std::vector<float> out(n, 0.f);
    for (jsize i = 0; i < n; i++) {
        int64_t s0 = std::max<int64_t>(0, (int64_t) rg[2 * i]), s1 = std::min<int64_t>(a->frames, (int64_t) rg[2 * i + 1]);
        double acc = 0;
        int64_t cnt = 0;
        for (int64_t f = s0; f < s1; f += 16, cnt++) {
            float l = a->pcm[2 * f] * (1.f / 32768.f), rr = a->pcm[2 * f + 1] * (1.f / 32768.f);
            acc += 0.5 * (l * l + rr * rr);
        }
        out[i] = cnt ? (float) sqrt(acc / cnt) : 0.f;
    }
    env->SetFloatArrayRegion(r, 0, n, out.data());
    return r;
}

JNI(jdoubleArray, beats)(JNIEnv *env, jclass, jint h) {
    std::lock_guard<std::mutex> g(waveLock);
    auto it = beatsStash.find(h);
    if (it == beatsStash.end()) return env->NewDoubleArray(0);
    jdoubleArray r = env->NewDoubleArray((jsize) it->second.size());
    env->SetDoubleArrayRegion(r, 0, (jsize) it->second.size(), it->second.data());
    beatsStash.erase(it);
    return r;
}

JNI(jfloat, analyzeProgress)(JNIEnv *, jclass) { return analyzeProg.load(); }

JNI(jbyteArray, waveform)(JNIEnv *env, jclass, jint h) {
    std::lock_guard<std::mutex> g(waveLock);
    auto it = waves.find(h);
    if (it == waves.end()) return env->NewByteArray(0);
    jbyteArray r = env->NewByteArray((jsize) it->second.size());
    env->SetByteArrayRegion(r, 0, (jsize) it->second.size(), reinterpret_cast<const jbyte *>(it->second.data()));
    waves.erase(it);
    return r;
}

JNI(jboolean, clipRender)(JNIEnv *, jclass, jint clipId, jint h, jlong start, jlong frames, jdouble speed, jfloat semis) {
    AudioPtr a = registry.get(h);
    if (!a) return false;
    registry.setClip(clipId, renderClip(*a, start, frames, speed, semis, engine.sampleRate.load()));
    return true;
}

JNI(void, clipDrop)(JNIEnv *, jclass, jint clipId) { registry.dropClip(clipId); }

// ───────────────────────── DJ ─────────────────────────

JNI(void, dj)(JNIEnv *, jclass, jint type, jint a, jint b, jfloat v, jfloat w, jdouble d) { push(type, a, b, v, w, d); }

/** Grade do deck: BPM médio, tempo 1 e, se dinâmica, todas as batidas (quadros da fonte). */
JNI(void, djGrid)(JNIEnv *env, jclass, jint deck, jdouble bpm, jdouble first, jdoubleArray beats, jint downIdx) {
    auto *m = new BeatMap();
    m->bpm = bpm;
    m->first = first;
    if (beats && env->GetArrayLength(beats) >= 8) {
        m->beats.resize(env->GetArrayLength(beats));
        env->GetDoubleArrayRegion(beats, 0, (jsize) m->beats.size(), m->beats.data());
        m->down = std::max(0, std::min((int) downIdx, (int) m->beats.size() - 1));
    }
    engine.garbage.collect();
    push(D_BEATMAP, deck & 1, 0, 0, 0, ptrToD(m));
}

JNI(void, djLoad)(JNIEnv *env, jclass, jint deck, jint mix, jintArray stems, jboolean keepState, jdouble startPos) {
    auto *t = new TrackData();
    t->mix = registry.get(mix);
    t->keepState = keepState;
    t->startPos = startPos;
    if (stems && env->GetArrayLength(stems) == STEMS) {
        jint s[STEMS];
        env->GetIntArrayRegion(stems, 0, STEMS, s);
        t->hasStems = true;
        for (int i = 0; i < STEMS; i++) {
            t->stems[i] = registry.get(s[i]);
            if (!t->stems[i]) t->hasStems = false;
        }
        if (t->hasStems && t->mix) {
            t->stemRatio = t->stems[0]->rate / (double) std::max(1, t->mix->rate);
            t->live = t->stems[0]->ready;
        }
    }
    if (!t->mix) { delete t; return; }
    engine.garbage.collect();
    TrackData *old = engine.dj.deck[deck & 1].pending.exchange(t);
    delete old;
}

/**
 * Estado para a UI, 11 valores por deck:
 * pos, loopIn, loopOut, slipPos, cuePoint, rate, vuL, vuR, flags, bpm do deck (efetivo), tempo
 * + no fim: vu do master, máscara do sampler.
 */
JNI(void, djState)(JNIEnv *env, jclass, jdoubleArray out) {
    engine.garbage.collect();
    double v[24];
    for (int d = 0; d < 2; d++) {
        DeckView &dv = engine.dj.view[d];
        Deck &k = engine.dj.deck[d];
        double *o = v + d * 11;
        o[0] = dv.pos.load(); o[1] = dv.loopIn.load(); o[2] = dv.loopOut.load(); o[3] = dv.slipPos.load();
        o[4] = dv.cuePoint.load(); o[5] = dv.rate.load(); o[6] = dv.vuL.load(); o[7] = dv.vuR.load();
        o[8] = dv.flags.load(); o[9] = k.effBpm(); o[10] = k.tempo;
    }
    v[22] = engine.dj.masterVuL.load();
    v[23] = engine.dj.samplerMask.load();
    env->SetDoubleArrayRegion(out, 0, std::min<jsize>(24, env->GetArrayLength(out)), v);
}

JNI(void, samplerSynth)(JNIEnv *, jclass, jint slot, jint type) {
    Buffer *b = synthSample(type, engine.sampleRate.load());
    push(S_SET, 0, slot, 0, 0, ptrToD(b));
}

JNI(void, samplerSf2)(JNIEnv *, jclass, jint slot, jint bank, jint prog, jint key, jfloat seconds) {
    if (!engine.sf) return;
    Buffer *b = sf2Sample(engine.sf, bank, prog, key, seconds, engine.sampleRate.load());
    if (b) push(S_SET, 0, slot, 0, 0, ptrToD(b));
}

JNI(void, samplerAudio)(JNIEnv *, jclass, jint slot, jint h, jlong start, jlong frames) {
    AudioPtr a = registry.get(h);
    if (!a) return;
    push(S_SET, 0, slot, 0, 0, ptrToD(audioSample(*a, start, frames, engine.sampleRate.load())));
}

// ───────────────────────── gravação do set ─────────────────────────

JNI(jboolean, recStart)(JNIEnv *env, jclass, jstring path) {
    if (rec) return false;
    rec = recorderStart(str(env, path), engine.sampleRate.load());
    if (!rec) return false;
    engine.recorder.store(rec, std::memory_order_release);
    return true;
}

JNI(void, recStop)(JNIEnv *, jclass) {
    if (!rec) return;
    engine.recorder.store(nullptr, std::memory_order_release);
    usleep(80 * 1000); // garante que nenhum callback ainda está escrevendo
    recorderStop(rec);
    rec = nullptr;
}

JNI(jdouble, recSeconds)(JNIEnv *, jclass) { return recorderSeconds(rec); }

// ───────────────────────── stems ─────────────────────────

JNI(jboolean, stems)(JNIEnv *env, jclass, jstring model, jint h, jobjectArray outPaths, jint threads) {
    AudioPtr a = registry.get(h);
    if (!a) { setErr("música não carregada"); return false; }
    std::string outs[4];
    for (int i = 0; i < 4; i++) outs[i] = str(env, (jstring) env->GetObjectArrayElement(outPaths, i));
    stemsCancel = false;
    stemsProg = 0;
    std::string err;
    bool ok = separateStems(str(env, model), *a, outs, threads, &stemsProg, &stemsCancel, err);
    if (!ok) setErr(err);
    return ok;
}

/** Stems na NPU. Devolve o resumo de tempo, ou null (erro em lastError). */
JNI(jstring, stemsNpu)(JNIEnv *env, jclass, jstring onnx, jstring ctx, jstring libDir, jint h, jobjectArray outPaths) {
    AudioPtr a = registry.get(h);
    if (!a) { setErr("música não carregada"); return nullptr; }
    std::string outs[4];
    for (int i = 0; i < 4; i++) outs[i] = str(env, (jstring) env->GetObjectArrayElement(outPaths, i));
    stemsCancel = false;
    stemsProg = 0;
    std::string err, info;
    bool ok = separateStemsNpu(str(env, onnx), str(env, ctx), str(env, libDir), *a, outs, &stemsProg, &stemsCancel, err, info);
    if (!ok) { setErr(err); return nullptr; }
    return env->NewStringUTF(info.c_str());
}

/**
 * Lab: separa os primeiros `seconds` na NPU e (se o modelo existir) na CPU, e compara.
 * Devolve um texto com tempos e a diferença por stem (dB: quanto maior, mais parecido com a CPU).
 */
JNI(jstring, aiStemsTest)(JNIEnv *env, jclass, jint h, jfloat seconds, jstring cpuModel, jstring onnx, jstring ctx,
                          jstring libDir, jstring outDir) {
    AudioPtr a = registry.get(h);
    if (!a) return env->NewStringUTF("ERRO: música não carregada");
    Audio cut;
    cut.rate = a->rate;
    cut.frames = std::min<int64_t>(a->frames, (int64_t) (seconds * a->rate));
    cut.pcm.assign(a->pcm.begin(), a->pcm.begin() + cut.frames * 2);
    std::string dir = str(env, outDir), cm = str(env, cpuModel);
    std::string npuOut[4], cpuOut[4];
    for (int i = 0; i < 4; i++) {
        npuOut[i] = dir + "/npu" + std::to_string(i) + ".pcm";
        cpuOut[i] = dir + "/cpu" + std::to_string(i) + ".pcm";
    }
    stemsCancel = false;
    std::string err, info, res;
    auto t0 = std::chrono::steady_clock::now();
    if (!separateStemsNpu(str(env, onnx), str(env, ctx), str(env, libDir), cut, npuOut, &stemsProg, &stemsCancel, err, info))
        return env->NewStringUTF(("ERRO NPU: " + err).c_str());
    double tn = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
    char buf[512];
    snprintf(buf, sizeof buf, "NPU: %.1f s para %.0f s de música\n  (%s)\n", tn, cut.frames / (double) cut.rate, info.c_str());
    res = buf;
    if (access(cm.c_str(), R_OK) != 0) return env->NewStringUTF((res + "CPU: modelo da CPU não baixado, sem comparação").c_str());
    auto t1 = std::chrono::steady_clock::now();
    if (!separateStems(cm, cut, cpuOut, 4, &stemsProg, &stemsCancel, err))
        return env->NewStringUTF((res + "ERRO CPU: " + err).c_str());
    double tc = std::chrono::duration<double>(std::chrono::steady_clock::now() - t1).count();
    snprintf(buf, sizeof buf, "CPU: %.1f s  →  NPU %.1f× mais rápida\n", tc, tc / std::max(0.01, tn));
    res += buf;
    const char *names[4] = {"bateria", "baixo", "outros", "voz"};
    res += "Parecido com a CPU (dB, >20 = igual de ouvido):\n";
    for (int i = 0; i < 4; i++) {
        AudioPtr c = loadPcm(cpuOut[i]), n = loadPcm(npuOut[i]);
        if (!c || !n) continue;
        double se = 0, sr = 0;
        int64_t m = std::min(c->frames, n->frames) * 2;
        for (int64_t k = 0; k < m; k++) {
            double r = c->pcm[k], d = r - n->pcm[k];
            sr += r * r;
            se += d * d;
        }
        snprintf(buf, sizeof buf, "  %s: %.1f dB\n", names[i], 10 * log10((sr + 1) / (se + 1)));
        res += buf;
    }
    return env->NewStringUTF(res.c_str());
}

JNI(jfloat, stemsProgress)(JNIEnv *, jclass) { return stemsProg.load(); }
JNI(void, cancelStems)(JNIEnv *, jclass) { stemsCancel = true; }

// ───────────────────────── stems progressivos + cromagrama ─────────────────────────

namespace {
std::mutex liveLock;
std::shared_ptr<groove::LiveStems> gLive;
}

/** Stems progressivos (bloqueia até o fim). Enquanto roda, stemsLiveHandles() entrega os buffers parciais. */
JNI(jstring, stemsLive)(JNIEnv *env, jclass, jstring onnx, jstring ctx, jstring libDir, jint h, jobjectArray outPaths) {
    AudioPtr a = registry.get(h);
    if (!a) { setErr("música não carregada"); return nullptr; }
    std::string outs[4];
    for (int i = 0; i < 4; i++) outs[i] = str(env, (jstring) env->GetObjectArrayElement(outPaths, i));
    auto L = makeLiveStems(*a);
    { std::lock_guard<std::mutex> g(liveLock); gLive = L; }
    stemsCancel = false;
    stemsProg = 0;
    std::string err, info;
    bool ok = separateStemsLive(str(env, onnx), str(env, ctx), str(env, libDir), *a, *L, outs, &stemsProg, &stemsCancel, err, info);
    { std::lock_guard<std::mutex> g(liveLock); gLive.reset(); }
    if (!ok) { setErr(err); return nullptr; }
    return env->NewStringUTF(info.c_str());
}

/** Números novos para os 4 stems parciais da separação em andamento (null se nenhuma). */
JNI(jintArray, stemsLiveHandles)(JNIEnv *env, jclass) {
    std::lock_guard<std::mutex> g(liveLock);
    if (!gLive) return nullptr;
    jint hs[4];
    for (int i = 0; i < 4; i++) hs[i] = registry.add(gLive->out[i]);
    jintArray r = env->NewIntArray(4);
    env->SetIntArrayRegion(r, 0, 4, hs);
    return r;
}

/** Onde a agulha está (quadros da música): a separação prioriza dali para frente. */
JNI(void, stemsLiveFocus)(JNIEnv *, jclass, jdouble frames) {
    std::lock_guard<std::mutex> g(liveLock);
    if (gLive) gLive->focus.store(frames);
}

/** Fração pronta da separação progressiva (-1 se nenhuma). */
JNI(jfloat, stemsLiveReady)(JNIEnv *, jclass) {
    std::lock_guard<std::mutex> g(liveLock);
    if (!gLive) return -1.f;
    return gLive->ready->count.load() / (float) gLive->ready->n;
}

/** Cromagrama de cada trecho (quadros do próprio áudio): 12 valores por trecho, C=0, soma 1. */
JNI(jfloatArray, rangeChroma)(JNIEnv *env, jclass, jint h, jdoubleArray ranges) {
    AudioPtr a = registry.get(h);
    jsize n = env->GetArrayLength(ranges) / 2;
    jfloatArray r = env->NewFloatArray(n * 12);
    if (!a || n <= 0) return r;
    std::vector<double> rg(n * 2);
    env->GetDoubleArrayRegion(ranges, 0, n * 2, rg.data());
    std::vector<float> c = rangeChroma(*a, rg);
    env->SetFloatArrayRegion(r, 0, n * 12, c.data());
    return r;
}

// ───────────────────────── batida própria do DJ ─────────────────────────

/** Padrão: 7 valores por evento {beat, len, ch, key, vel(0..1), kind, 0}; loopBeats; mult (meio-tempo/dobro). */
JNI(void, beatPattern)(JNIEnv *env, jclass, jdoubleArray evs, jdouble loopBeats, jdouble mult) {
    auto *p = new BeatPattern();
    p->loopBeats = loopBeats > 0 ? loopBeats : 16;
    p->mult = mult > 0 ? mult : 1;
    jsize n = env->GetArrayLength(evs);
    std::vector<double> v(n);
    env->GetDoubleArrayRegion(evs, 0, n, v.data());
    for (jsize i = 0; i + 6 < n; i += 7) {
        BeatPattern::Ev e{v[i], v[i + 1], (int) v[i + 2], (int) v[i + 3], (float) v[i + 4], (int) v[i + 5]};
        if (e.key < 0 || e.key > 127) continue;
        if (e.kind == 2) p->absEvs.push_back(e);
        else {
            e.beat = fmod(fmod(e.beat, p->loopBeats) + p->loopBeats, p->loopBeats);
            p->loopEvs.push_back(e);
        }
    }
    auto by = [](const BeatPattern::Ev &x, const BeatPattern::Ev &y) { return x.beat < y.beat; };
    std::stable_sort(p->loopEvs.begin(), p->loopEvs.end(), by);
    std::stable_sort(p->absEvs.begin(), p->absEvs.end(), by);
    engine.garbage.collect();
    push(C_BEAT_PAT, 0, 0, 0, 0, ptrToD(p));
}

/** type: 0 play(b, v = fase inicial do relógio ou -1), 1 seguir deck (b = 0/1, -1 relógio), 2 bpm do relógio (v),
 *  3 instrumento (a = canal 0..7, b = banco<<8 | programa), 4 volume (a, v), 5 nota on (a, b = tecla, v), 6 nota off (a, b). */
JNI(void, beat)(JNIEnv *, jclass, jint type, jint a, jint b, jfloat v) {
    static const int map[] = {C_BEAT_PLAY, C_BEAT_FOLLOW, C_BEAT_BPM, C_BEAT_PRESET, C_BEAT_VOL, C_BEAT_ON, C_BEAT_OFF};
    if (type < 0 || type > 6) return;
    push(map[type], a, b, v);
}

/** {fase atual em batidas, bpm atual, tocando 0/1}. */
JNI(jdoubleArray, beatState)(JNIEnv *env, jclass) {
    jdouble v[3] = {engine.beat.phaseOut.load(), engine.beat.bpmOut.load(), engine.beat.playing ? 1.0 : 0.0};
    jdoubleArray r = env->NewDoubleArray(3);
    env->SetDoubleArrayRegion(r, 0, 3, v);
    return r;
}
