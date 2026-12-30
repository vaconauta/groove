#define TSF_IMPLEMENTATION
#include "tsf.h"

#include "engine.hpp"
#include "media.hpp"

namespace groove {

Engine engine;

Engine::Engine() {
    for (int c = 0; c < FINGERS_CH; c++) gainT[c] = gainC[c] = 1;
    for (int i = 0; i < MAX_FINGERS; i++) fingerCh[i] = -1;
    st.assign(CHUNK * 2, 0.f);
    mix.assign(CHUNK * 2, 0.f);
    cue.assign(CHUNK * 2, 0.f);
    pl.assign(CHUNK, 0.f);
    pr.assign(CHUNK, 0.f);
    reverb.init(48000);
    dj.init(48000);
}

// ───────────────────────── stream ─────────────────────────

bool Engine::openLocked() {
    oboe::AudioStreamBuilder b;
    b.setDirection(oboe::Direction::Output)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setSharingMode(oboe::SharingMode::Exclusive)
            ->setFormat(oboe::AudioFormat::Float)
            ->setChannelCount(oboe::ChannelCount::Stereo)
            ->setUsage(oboe::Usage::Media)
            ->setContentType(oboe::ContentType::Music)
            ->setDataCallback(this)
            ->setErrorCallback(this);
    oboe::Result r = b.openStream(stream);
    if (r != oboe::Result::OK) {
        LOG("openStream falhou: %s", oboe::convertToText(r));
        stream.reset();
        return false;
    }
    // 3 bursts: folga para projeto cheio + 2 decks com key lock sem estalar (~12 ms)
    stream->setBufferSizeInFrames(stream->getFramesPerBurst() * 4); // o 1º play com key lock (outputSeek) é pesado
    int sr = stream->getSampleRate();
    if (sr != sampleRate.load()) {
        sampleRate = sr;
        reverb.init(sr);
        dj.init(sr); // só muda se a saída trocar de taxa (raro): perde estado dos decks
    }
    if (sf) tsf_set_output(sf, TSF_STEREO_INTERLEAVED, sr, -3.0f);
    lastXrun = 0;
    tuneTick = 0;
    r = stream->requestStart();
    LOG("stream: %d Hz, burst %d, buffer %d, %s", sr, stream->getFramesPerBurst(), stream->getBufferSizeInFrames(),
        stream->getSharingMode() == oboe::SharingMode::Exclusive ? "exclusivo" : "compartilhado");
    return r == oboe::Result::OK;
}

void Engine::closeLocked() {
    if (stream) {
        stream->stop();
        stream->close();
        stream.reset();
    }
}

void Engine::start() {
    std::lock_guard<std::mutex> g(lock);
    wantRunning = true;
    if (!stream) openLocked();
}

void Engine::stop() {
    std::lock_guard<std::mutex> g(lock);
    wantRunning = false;
    closeLocked();
}

void Engine::onErrorAfterClose(oboe::AudioStream *, oboe::Result err) {
    LOG("stream caiu: %s", oboe::convertToText(err));
    std::unique_lock<std::mutex> g(lock, std::try_to_lock);
    if (!g.owns_lock()) return;
    stream.reset();
    if (wantRunning) openLocked();
}

double Engine::latencyMs() {
    std::lock_guard<std::mutex> g(lock);
    if (!stream) return 0;
    auto lat = stream->calculateLatencyMillis();
    return lat ? lat.value() : stream->getBufferSizeInFrames() * 1000.0 / stream->getSampleRate();
}

bool Engine::load(const void *data, int size) {
    std::lock_guard<std::mutex> g(lock);
    bool was = stream != nullptr;
    closeLocked();
    if (sf) tsfClose(sf); // cópias (exportação/sampler) seguram o banco até fecharem
    sf = tsf_load_memory(data, size);
    for (int i = 0; i < MAX_FINGERS; i++) fingerCh[i] = -1;
    for (int c = 0; c < FINGERS_CH; c++) chBusy[c] = false;
    seq.allNotesOff(sf);
    if (sf) {
        tsf_set_max_voices(sf, 384); // pré-aloca: note_on não pode dar realloc no callback
        for (int c = NCH_ALL - 1; c >= 0; c--) tsf_channel_set_presetindex(sf, c, 0);
        for (int c = 0; c < FINGERS_CH; c++) {
            tsf_channel_set_pitchrange(sf, c, BEND_RANGE);
            tsf_channel_set_pitchwheel(sf, c, 8192);
            wheel[c] = 8192;
            bend[c] = vib[c] = 0;
            gainT[c] = gainC[c] = 1;
        }
        tsf_set_output(sf, TSF_STEREO_INTERLEAVED, sampleRate, -3.0f);
        LOG("sf2 carregado: %d presets", tsf_get_presetcount(sf));
    }
    Cmd drop;
    while (ring.pop(drop)) {}
    if (was || wantRunning) openLocked();
    return sf != nullptr;
}

void Engine::publish(Song *s) {
    garbage.collect();
    Song *p = pending.exchange(s);
    delete p; // publicado e ainda não pego pelo callback: substitui
    std::lock_guard<std::mutex> g(lock);
    if (!stream) { // sem áudio rodando: aplica direto
        Song *q = pending.exchange(nullptr);
        if (q) {
            delete seq.song;
            seq.swapSong(q, sampleRate, bpm);
        }
    }
}

// ───────────────────────── dedos ─────────────────────────

int Engine::allocChannel() {
    int best = -1;
    for (int c = 0; c < FINGERS_CH; c++)
        if (!chBusy[c] && (best < 0 || chStamp[c] < chStamp[best])) best = c;
    if (best >= 0) return best;
    for (int c = 0; c < FINGERS_CH; c++)
        if (best < 0 || chStamp[c] < chStamp[best]) best = c;
    for (int f = 0; f < MAX_FINGERS; f++)
        if (fingerCh[f] == best) {
            ring.push({C_OFF, best, fingerKey[f]});
            fingerCh[f] = -1;
        }
    return best;
}

void Engine::noteOn(int finger, int key, float vel) {
    finger &= MAX_FINGERS - 1;
    if (fingerCh[finger] >= 0) noteOff(finger);
    int ch = allocChannel();
    chBusy[ch] = true;
    chStamp[ch] = ++counter;
    fingerCh[finger] = ch;
    fingerKey[finger] = key;
    Cmd c;
    c.type = C_ON; c.a = ch; c.b = key; c.v = vel;
    ring.push(c);
}

void Engine::noteOff(int finger) {
    finger &= MAX_FINGERS - 1;
    int ch = fingerCh[finger];
    if (ch < 0) return;
    ring.push({C_OFF, ch, fingerKey[finger]});
    chBusy[ch] = false;
    chStamp[ch] = ++counter;
    fingerCh[finger] = -1;
}

void Engine::control(int type, int finger, float v) {
    int ch = fingerCh[finger & (MAX_FINGERS - 1)];
    if (ch < 0) return;
    Cmd c;
    c.type = type; c.a = ch; c.v = v;
    ring.push(c);
}

// ───────────────────────── callback ─────────────────────────

void Engine::apply(const Cmd &c) {
    if (c.type >= 100) { dj.apply(c, &garbage); return; }
    switch (c.type) {
        case C_ON:
            bend[c.a] = vib[c.a] = 0;
            tsf_channel_set_pitchwheel(sf, c.a, 8192);
            wheel[c.a] = 8192;
            gainT[c.a] = gainC[c.a] = 1;
            tsf_channel_set_volume(sf, c.a, 1.f);
            tsf_channel_note_on(sf, c.a, c.b, c.v);
            break;
        case C_OFF: tsf_channel_note_off(sf, c.a, c.b); break;
        case C_BEND: bend[c.a] = c.v; break;
        case C_VIB: vib[c.a] = c.v; break;
        case C_GAIN: gainT[c.a] = c.v < 0.001f ? 0.001f : (c.v > 1.f ? 1.f : c.v); break;
        case C_PRESET: for (int ch = 0; ch < FINGERS_CH; ch++) tsf_channel_set_presetindex(sf, ch, c.b); break;
        case C_SUSTAIN: for (int ch = 0; ch < FINGERS_CH; ch++) tsf_channel_set_sustain(sf, ch, c.b); break;
        case C_PANIC:
            for (int ch = 0; ch < NCH_ALL; ch++) tsf_channel_sounds_off_all(sf, ch);
            for (int ch = 0; ch < FINGERS_CH; ch++) gainT[ch] = 1;
            seq.allNotesOff(sf);
            break;
        case C_TRACK_PRESET: {
            int ch = TRACK_CH0 + c.a, bank = c.b >> 8, prog = c.b & 0xFF;
            if (!tsf_channel_set_bank_preset(sf, ch, bank, prog))
                tsf_channel_set_presetnumber(sf, ch, prog, bank == 128);
            break;
        }
        case C_TRACK_VOL:
            tsf_channel_set_volume(sf, TRACK_CH0 + c.a, c.v);
            if (c.a < MAX_TRACKS) seq.clipVol[c.a] = c.v;
            break;
        case C_TRACK_PAN: tsf_channel_set_pan(sf, TRACK_CH0 + c.a, c.v); break;
        case C_TRACK_AUDIBLE:
            if (c.a < MAX_TRACKS) seq.audible[c.a] = c.b != 0;
            if (!c.b) tsf_channel_note_off_all(sf, TRACK_CH0 + c.a);
            break;
        case C_TRACK_ON: tsf_channel_note_on(sf, TRACK_CH0 + c.a, c.b, c.v); break;
        case C_TRACK_OFF: tsf_channel_note_off(sf, TRACK_CH0 + c.a, c.b); break;
        case C_PLAY: seq.start(c.b, sampleRate, bpm); break;
        case C_STOP: seq.stop(sf); break;
        case C_SEEK: seq.seek(sf, c.d, sampleRate, bpm); break;
        case C_METRONOME: seq.metronome = c.b != 0; break;
        case C_STUDIO_VOL: studioVol = c.v; break;
        case C_BEAT_PAT: {
            BeatPattern *old = beat.pat;
            beat.pat = dToPtr<BeatPattern>(c.d);
            garbage.push(old);
            break;
        }
        case C_BEAT_PLAY:
            if (!c.b) beat.allOff(sf);
            if (c.b && !beat.playing) { beat.have = false; if (c.v >= 0) beat.clockPh = c.v; }
            beat.playing = c.b != 0;
            break;
        case C_BEAT_FOLLOW: beat.follow = c.b; beat.have = false; beat.allOff(sf); break;
        case C_BEAT_BPM: beat.clockBpm = c.v < 30 ? 30 : (c.v > 300 ? 300 : c.v); break;
        case C_BEAT_PRESET: {
            int ch = BEAT_CH0 + (c.a & 7), bank = c.b >> 8, prog = c.b & 0xFF;
            tsf_channel_note_off_all(sf, ch);
            if (!tsf_channel_set_bank_preset(sf, ch, bank, prog))
                tsf_channel_set_presetnumber(sf, ch, prog, bank == 128);
            break;
        }
        case C_BEAT_VOL: tsf_channel_set_volume(sf, BEAT_CH0 + (c.a & 7), c.v); break;
        case C_BEAT_ON: tsf_channel_note_on(sf, BEAT_CH0 + (c.a & 7), c.b, c.v); break;
        case C_BEAT_OFF: tsf_channel_note_off(sf, BEAT_CH0 + (c.a & 7), c.b); break;
    }
}

oboe::DataCallbackResult Engine::onAudioReady(oboe::AudioStream *as, void *data, int32_t n) {
    // buffer adaptativo: falha de áudio nova (estalo) → +1 burst de folga, até 8 (só cresce quando precisa)
    if (as && ++tuneTick >= 256) {
        tuneTick = 0;
        auto xr = as->getXRunCount();
        if (xr && xr.value() > lastXrun) {
            lastXrun = xr.value();
            int burst = as->getFramesPerBurst(), cur = as->getBufferSizeInFrames();
            if (burst > 0 && cur < burst * 8) as->setBufferSizeInFrames(cur + burst);
        }
    }
    float *out = static_cast<float *>(data);
    Cmd c;
    if (!sf) {
        memset(out, 0, sizeof(float) * 2 * n);
        while (ring.pop(c)) {}
        return oboe::DataCallbackResult::Continue;
    }
    Song *ns = pending.exchange(nullptr);
    if (ns) {
        Song *old = seq.song;
        seq.swapSong(ns, sampleRate, bpm);
        garbage.push(old);
    }
    while (ring.pop(c)) apply(c);

    // bend + vibrato por canal de dedo (LFO de 5,5 Hz)
    float dt = n / (float) sampleRate.load();
    for (int ch = 0; ch < FINGERS_CH; ch++) {
        phase[ch] += 5.5f * dt;
        if (phase[ch] >= 1.f) phase[ch] -= 1.f;
        float semis = bend[ch] + vib[ch] * sinf(TAU * phase[ch]);
        int w = (int) lrintf(8192.f + semis / BEND_RANGE * 8192.f);
        w = w < 0 ? 0 : (w > 16383 ? 16383 : w);
        if (w != wheel[ch]) {
            tsf_channel_set_pitchwheel(sf, ch, w);
            wheel[ch] = w;
        }
        if (gainC[ch] != gainT[ch]) { // ~25 ms para chegar: sem estalo entre um quadro da câmera e outro
            float k = 1.f - expf(-dt / 0.025f);
            float g = gainC[ch] + (gainT[ch] - gainC[ch]) * k;
            if (fabsf(g - gainT[ch]) < 0.002f) g = gainT[ch];
            gainC[ch] = g;
            tsf_channel_set_volume(sf, ch, g);
        }
    }

    for (int off = 0; off < n; off += CHUNK) renderChunk(out + 2 * off, std::min(CHUNK, n - off));

    playhead.store(seq.pos, std::memory_order_relaxed);
    isPlaying.store(seq.playing, std::memory_order_relaxed);
    counting.store(seq.countIn > 0, std::memory_order_relaxed);
    return oboe::DataCallbackResult::Continue;
}

void Engine::renderChunk(float *out, int n) {
    int sr = sampleRate.load();
    float b = bpm.load(), sw = swing.load();

    // 0) batida própria do DJ: fase do deck seguido (ou relógio interno) para este pedaço
    bool bOn = beat.playing && beat.pat, useAbs = false;
    double bph = 0, bps = 0; // fase inicial e batidas por amostra
    if (bOn) {
        Deck *fk = beat.follow >= 0 && beat.follow < 2 ? &dj.deck[beat.follow] : nullptr;
        if (fk && fk->loaded() && fk->bpm > 0) {
            bph = fk->phase(fk->pos);
            bps = fk->playing && !fk->touching ? fk->effBpm() / 60.0 / sr : 0; // pausa junto com o deck
            useAbs = true;
        } else {
            bph = beat.clockPh;
            bps = beat.clockBpm / 60.0 / sr;
        }
        if (!beat.have || bph < beat.lastPh - 0.25 || bph > beat.lastPh + 1.0) { // pulo (busca, loop, cue): recomeça daqui
            beat.allOff(sf);
            beat.lastPh = bph;
            beat.have = true;
        } else if (bph < beat.lastPh) bph = beat.lastPh; // correção pequena da grade: não repete notas
        if (bps <= 0) beat.allOff(sf);
    }

    // 1) estúdio + instrumento (TinySoundFont) + clipes de áudio + metrônomo + batida do DJ
    for (int off = 0; off < n; off += SUB) {
        int len = std::min(SUB, n - off);
        if (bOn && bps > 0) {
            double e = bph + len * bps;
            beat.span(sf, bph, e, useAbs);
            bph = e;
        }
        seq.advance(sf, len, sr, b, sw);
        tsf_render_float(sf, st.data() + 2 * off, len, 0);
        seq.mix(st.data() + 2 * off, len, sr);
    }
    if (bOn) {
        beat.lastPh = bph;
        if (!useAbs) beat.clockPh = bph;
        beat.phaseOut.store(bph, std::memory_order_relaxed);
        beat.bpmOut.store((float) (bps * 60.0 * sr), std::memory_order_relaxed);
    }
    float wt = wet.load(), sv = studioVol.load();
    for (int i = 0; i < n; i++) {
        float l = st[2 * i], r = st[2 * i + 1], rl, rr;
        reverb.run(l, r, rl, rr);
        mix[2 * i] = (l + rl * wt * 3.f) * sv;
        mix[2 * i + 1] = (r + rr * wt * 3.f) * sv;
    }

    // 2) DJ (decks + mixer + sampler) e fone
    memset(cue.data(), 0, sizeof(float) * 2 * n);
    double studioBeat = 60.0 / std::max(20.f, b) * sr;
    dj.render(mix.data(), cue.data(), n, &garbage, studioBeat);

    // 3) efeitos do master (beat do deck que está tocando, senão do estúdio)
    double beatS = studioBeat, ph = seq.pos / 96.0;
    for (int d = 0; d < 2; d++) {
        Deck &k = dj.deck[d];
        if (k.playing && k.bpm > 0) { beatS = 60.0 / k.effBpm() * sr; ph = k.phase(k.pos); break; }
    }
    if (!dj.fx[2].idle()) {
        for (int i = 0; i < n; i++) { pl[i] = mix[2 * i]; pr[i] = mix[2 * i + 1]; }
        dj.fx[2].process(pl.data(), pr.data(), n, (float) beatS, ph);
        for (int i = 0; i < n; i++) { mix[2 * i] = pl[i]; mix[2 * i + 1] = pr[i]; }
    }

    // 4) volume + limitador (segura picos sem distorcer) + medidor
    float vol = volume.load(), pk = 0;
    float rel = expf(-1.f / (0.12f * sr));
    for (int i = 0; i < n; i++) {
        float l = mix[2 * i] * vol, r = mix[2 * i + 1] * vol;
        float a = std::max(fabsf(l), fabsf(r));
        limEnv = a > limEnv ? a : limEnv * rel;
        float g = limEnv > 0.92f ? 0.92f / limEnv : 1.f;
        l = clampf(l * g, -1.f, 1.f);
        r = clampf(r * g, -1.f, 1.f);
        mix[2 * i] = l;
        mix[2 * i + 1] = r;
        if (a * g > pk) pk = a * g;
    }
    float old = peak.load(std::memory_order_relaxed) * 0.92f;
    peak.store(pk > old ? pk : old, std::memory_order_relaxed);
    dj.masterVuL.store(pk, std::memory_order_relaxed);

    // 5) gravação do set (o que sai no master)
    if (Recorder *rec = recorder.load(std::memory_order_acquire)) recorderFeed(rec, mix.data(), n);

    // 6) saída: normal ou fone dividido (esquerdo = pré-escuta, direito = master)
    if (dj.split) {
        float cm = dj.cueMix;
        for (int i = 0; i < n; i++) {
            float m = 0.5f * (mix[2 * i] + mix[2 * i + 1]);
            float q = 0.5f * (cue[2 * i] + cue[2 * i + 1]) * vol;
            out[2 * i] = clampf(q * (1 - cm) + m * cm, -1.f, 1.f);
            out[2 * i + 1] = m;
        }
    } else memcpy(out, mix.data(), sizeof(float) * 2 * n);
}

} // namespace groove
