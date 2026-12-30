#include "media.hpp"
#include "fx.hpp"
#include "signalsmith-stretch.h"

#include <media/NdkMediaCodec.h>
#include <media/NdkMediaExtractor.h>
#include <media/NdkMediaFormat.h>

#include <chrono>
#include <complex>
#include <cstdio>
#include <thread>

namespace groove {

Registry registry;

std::mutex &tsfRefLock() {
    static std::mutex m;
    return m;
}

tsf *tsfCopy(tsf *base) {
    std::lock_guard<std::mutex> g(tsfRefLock());
    return tsf_copy(base);
}

void tsfClose(tsf *f) {
    std::lock_guard<std::mutex> g(tsfRefLock());
    tsf_close(f);
}

// ───────────────────────── decodificação (codec nativo do Android) ─────────────────────────

AudioPtr decodeFd(int fd, int64_t offset, int64_t length, std::atomic<float> *progress, std::string &err) {
    AMediaExtractor *ex = AMediaExtractor_new();
    if (AMediaExtractor_setDataSourceFd(ex, fd, offset, length) != AMEDIA_OK) {
        err = "não consegui abrir o arquivo";
        AMediaExtractor_delete(ex);
        return nullptr;
    }
    int track = -1;
    AMediaFormat *fmt = nullptr;
    const char *mime = nullptr;
    for (size_t i = 0; i < AMediaExtractor_getTrackCount(ex); i++) {
        AMediaFormat *f = AMediaExtractor_getTrackFormat(ex, i);
        const char *m = nullptr;
        if (AMediaFormat_getString(f, AMEDIAFORMAT_KEY_MIME, &m) && m && strncmp(m, "audio/", 6) == 0) {
            track = (int) i;
            fmt = f;
            mime = m;
            break;
        }
        AMediaFormat_delete(f);
    }
    if (track < 0) {
        err = "o arquivo não tem áudio";
        AMediaExtractor_delete(ex);
        return nullptr;
    }
    AMediaExtractor_selectTrack(ex, track);
    int32_t rate = 44100, channels = 2;
    int64_t durUs = 0;
    AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_SAMPLE_RATE, &rate);
    AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_CHANNEL_COUNT, &channels);
    AMediaFormat_getInt64(fmt, AMEDIAFORMAT_KEY_DURATION, &durUs);
    std::string mimeStr = mime;
    AMediaCodec *codec = AMediaCodec_createDecoderByType(mimeStr.c_str());
    if (!codec || AMediaCodec_configure(codec, fmt, nullptr, nullptr, 0) != AMEDIA_OK || AMediaCodec_start(codec) != AMEDIA_OK) {
        err = "formato não suportado (" + mimeStr + ")";
        if (codec) AMediaCodec_delete(codec);
        AMediaFormat_delete(fmt);
        AMediaExtractor_delete(ex);
        return nullptr;
    }
    AMediaFormat_delete(fmt);

    auto a = std::make_shared<Audio>();
    a->rate = rate;
    if (durUs > 0) a->pcm.reserve((size_t) (durUs / 1e6 * rate * 2 * 1.02));
    bool inEos = false, outEos = false;
    int outChannels = channels;
    while (!outEos) {
        if (!inEos) {
            ssize_t idx = AMediaCodec_dequeueInputBuffer(codec, 5000);
            if (idx >= 0) {
                size_t cap = 0;
                uint8_t *buf = AMediaCodec_getInputBuffer(codec, idx, &cap);
                ssize_t size = AMediaExtractor_readSampleData(ex, buf, cap);
                if (size < 0) {
                    AMediaCodec_queueInputBuffer(codec, idx, 0, 0, 0, AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM);
                    inEos = true;
                } else {
                    int64_t t = AMediaExtractor_getSampleTime(ex);
                    AMediaCodec_queueInputBuffer(codec, idx, 0, size, t, 0);
                    AMediaExtractor_advance(ex);
                    if (progress && durUs > 0) progress->store(clampf((float) (t / (double) durUs), 0, 1));
                }
            }
        }
        AMediaCodecBufferInfo info;
        ssize_t o = AMediaCodec_dequeueOutputBuffer(codec, &info, 5000);
        if (o >= 0) {
            size_t cap = 0;
            uint8_t *buf = AMediaCodec_getOutputBuffer(codec, o, &cap);
            if (buf && info.size > 0) {
                const int16_t *s = reinterpret_cast<const int16_t *>(buf + info.offset);
                size_t samples = info.size / 2;
                size_t fr = samples / std::max(1, outChannels);
                for (size_t i = 0; i < fr; i++) {
                    int16_t l = s[i * outChannels];
                    int16_t r = outChannels > 1 ? s[i * outChannels + 1] : l;
                    a->pcm.push_back(l);
                    a->pcm.push_back(r);
                }
            }
            AMediaCodec_releaseOutputBuffer(codec, o, false);
            if (info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) outEos = true;
        } else if (o == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
            AMediaFormat *of = AMediaCodec_getOutputFormat(codec);
            int32_t r2 = rate, c2 = outChannels;
            AMediaFormat_getInt32(of, AMEDIAFORMAT_KEY_SAMPLE_RATE, &r2);
            AMediaFormat_getInt32(of, AMEDIAFORMAT_KEY_CHANNEL_COUNT, &c2);
            a->rate = r2;
            outChannels = c2;
            AMediaFormat_delete(of);
        }
    }
    AMediaCodec_stop(codec);
    AMediaCodec_delete(codec);
    AMediaExtractor_delete(ex);
    a->frames = (int64_t) (a->pcm.size() / 2);
    if (a->frames == 0) {
        err = "não saiu áudio do arquivo";
        return nullptr;
    }
    if (progress) progress->store(1);
    return a;
}

// ───────────────────────── PCM em disco (stems / cache) ─────────────────────────

bool savePcm(const std::string &path, const Audio &a) {
    std::string tmp = path + ".tmp";
    FILE *f = fopen(tmp.c_str(), "wb");
    if (!f) return false;
    const char magic[4] = {'G', 'R', 'V', '1'};
    int32_t rate = a.rate;
    int64_t frames = a.frames;
    bool ok = fwrite(magic, 1, 4, f) == 4 && fwrite(&rate, 4, 1, f) == 1 && fwrite(&frames, 8, 1, f) == 1
              && fwrite(a.pcm.data(), 2, a.pcm.size(), f) == a.pcm.size();
    fclose(f);
    if (!ok) { remove(tmp.c_str()); return false; }
    return rename(tmp.c_str(), path.c_str()) == 0;
}

AudioPtr loadPcm(const std::string &path) {
    FILE *f = fopen(path.c_str(), "rb");
    if (!f) return nullptr;
    char magic[4];
    int32_t rate;
    int64_t frames;
    if (fread(magic, 1, 4, f) != 4 || memcmp(magic, "GRV1", 4) != 0 || fread(&rate, 4, 1, f) != 1
        || fread(&frames, 8, 1, f) != 1 || frames <= 0 || frames > (int64_t) 48000 * 60 * 90) {
        fclose(f);
        return nullptr;
    }
    auto a = std::make_shared<Audio>();
    a->rate = rate;
    a->frames = frames;
    a->pcm.resize((size_t) frames * 2);
    bool ok = fread(a->pcm.data(), 2, a->pcm.size(), f) == a->pcm.size();
    fclose(f);
    return ok ? a : nullptr;
}

// ───────────────────────── análise ─────────────────────────

namespace {

void fft(std::vector<std::complex<float>> &a) {
    size_t n = a.size();
    for (size_t i = 1, j = 0; i < n; i++) {
        size_t bit = n >> 1;
        for (; j & bit; bit >>= 1) j ^= bit;
        j ^= bit;
        if (i < j) std::swap(a[i], a[j]);
    }
    for (size_t len = 2; len <= n; len <<= 1) {
        float ang = -TAU / len;
        std::complex<float> wl(cosf(ang), sinf(ang));
        for (size_t i = 0; i < n; i += len) {
            std::complex<float> w(1);
            for (size_t k = 0; k < len / 2; k++) {
                auto u = a[i + k], v = a[i + k + len / 2] * w;
                a[i + k] = u + v;
                a[i + k + len / 2] = u - v;
                w *= wl;
            }
        }
    }
}

inline float interp(const std::vector<float> &v, double t) {
    if (t < 0) return 0;
    size_t i = (size_t) t;
    if (i + 1 >= v.size()) return 0;
    float f = (float) (t - i);
    return v[i] * (1 - f) + v[i + 1] * f;
}

/** Soma da envoltória nos tempos previstos para (período, fase). */
double combScore(const std::vector<float> &env, double period, double phase) {
    double s = 0;
    int n = 0;
    for (double t = phase; t < env.size() - 1; t += period, n++) s += interp(env, t);
    return n ? s / n : 0;
}

/**
 * Rastreia as batidas reais (programação dinâmica, à la Ellis 2007): cada batida cai num ataque e o
 * intervalo até a anterior é puxado para o período como um elástico. Devolve posições em quadros da
 * envoltória (com fração), da primeira à última.
 */
std::vector<double> trackBeats(const std::vector<float> &env, double period) {
    size_t T = env.size();
    std::vector<double> beats;
    if (period < 4 || T < period * 8) return beats;
    double mean = 0, sq = 0;
    for (float v : env) { mean += v; sq += (double) v * v; }
    mean /= T;
    double sd = sqrt(std::max(1e-12, sq / T - mean * mean));
    std::vector<float> o(T);
    for (size_t t = 0; t < T; t++) o[t] = (float) (env[t] / sd);

    const double tight = 100;
    int lo = std::max(1, (int) (period * 0.5)), hi = (int) (period * 2) + 1;
    std::vector<float> pen(hi + 1, 0);
    for (int dd = lo; dd <= hi; dd++) { double l = log(dd / period); pen[dd] = (float) (-tight * l * l); }
    std::vector<float> score(T);
    std::vector<int> back(T, -1);
    for (size_t t = 0; t < T; t++) {
        float best = -1e30f;
        int bi = -1;
        for (int dd = lo; dd <= hi && (int) t - dd >= 0; dd++) {
            float v = score[t - dd] + pen[dd];
            if (v > best) { best = v; bi = (int) t - dd; }
        }
        if (bi >= 0 && best > 0) { score[t] = o[t] + best; back[t] = bi; }
        else score[t] = o[t];
    }
    // última batida: o melhor placar no último período
    size_t start = T > (size_t) period ? T - (size_t) period : 0;
    size_t last = start;
    for (size_t t = start; t < T; t++) if (score[t] > score[last]) last = t;
    std::vector<int> idx;
    for (int t = (int) last; t >= 0; t = back[t]) idx.push_back(t);
    std::reverse(idx.begin(), idx.end());
    // fração do quadro pelo pico parabólico
    for (int t : idx) {
        double f = 0;
        if (t > 0 && t + 1 < (int) T) {
            double a = o[t - 1], b = o[t], c = o[t + 1], den = a - 2 * b + c;
            if (fabs(den) > 1e-9) f = std::max(-0.5, std::min(0.5, 0.5 * (a - c) / den));
        }
        beats.push_back(t + f);
    }
    return beats;
}

} // namespace

Analysis analyze(const Audio &a, std::atomic<float> *progress) {
    Analysis out;
    int sr = a.rate;
    int64_t N = a.frames;
    auto prog = [&](float p) { if (progress) progress->store(p); };

    // 1) waveform colorida (graves / médios / agudos), 150 pontos por segundo
    {
        int hop = std::max(1, sr / out.wavePerSec);
        size_t pts = (size_t) (N / hop) + 1;
        std::vector<float> lo(pts), mi(pts), hi(pts);
        // bandas separadas por filtros de verdade (subtrair um do outro vaza por causa da fase)
        Biquad l1, l2, m1, m2, m3, m4, h1, h2;
        l1.lowpass(200, 0.7071f, sr); l2.lowpass(200, 0.7071f, sr);
        m1.highpass(250, 0.7071f, sr); m2.highpass(250, 0.7071f, sr);
        m3.lowpass(2500, 0.7071f, sr); m4.lowpass(2500, 0.7071f, sr);
        h1.highpass(3000, 0.7071f, sr); h2.highpass(3000, 0.7071f, sr);
        for (size_t p = 0; p < pts; p++) {
            float pl = 0, pm = 0, ph = 0;
            int64_t s0 = (int64_t) p * hop, s1 = std::min<int64_t>(N, s0 + hop);
            for (int64_t i = s0; i < s1; i++) {
                float x = (a.pcm[2 * i] + a.pcm[2 * i + 1]) * (0.5f / 32768.f);
                pl = std::max(pl, fabsf(l2.run(l1.run(x))));
                pm = std::max(pm, fabsf(m4.run(m3.run(m2.run(m1.run(x))))));
                ph = std::max(ph, fabsf(h2.run(h1.run(x))));
            }
            lo[p] = pl; mi[p] = pm; hi[p] = ph;
        }
        // normaliza pelo percentil 99 (um estalo isolado não achata a onda inteira)
        std::vector<float> peaks(pts);
        for (size_t p = 0; p < pts; p++) peaks[p] = std::max({lo[p], mi[p], hi[p]});
        std::vector<float> sorted = peaks;
        size_t k = (size_t) (sorted.size() * 0.99);
        if (k >= sorted.size()) k = sorted.size() - 1;
        std::nth_element(sorted.begin(), sorted.begin() + k, sorted.end());
        float gm = std::max(sorted[k], 1e-4f);
        out.wave.resize(pts * 3);
        for (size_t p = 0; p < pts; p++) {
            out.wave[3 * p] = (uint8_t) std::min(255.f, powf(lo[p] / gm, 0.8f) * 245.f);
            out.wave[3 * p + 1] = (uint8_t) std::min(255.f, powf(mi[p] / gm, 0.8f) * 245.f);
            out.wave[3 * p + 2] = (uint8_t) std::min(255.f, powf(hi[p] / gm, 0.8f) * 245.f);
        }
    }
    prog(0.3f);

    // 2) mono reduzido a ~11 kHz (para ritmo e tom)
    int dec = std::max(1, (int) lrintf(sr / 11025.f));
    float dsr = sr / (float) dec;
    std::vector<float> mono((size_t) (N / dec));
    {
        Biquad aa1, aa2;
        aa1.lowpass(dsr * 0.45f, 0.7071f, sr);
        aa2.lowpass(dsr * 0.45f, 0.7071f, sr);
        for (size_t i = 0; i < mono.size(); i++) {
            float acc = 0;
            for (int k = 0; k < dec; k++) {
                int64_t s = (int64_t) i * dec + k;
                acc = aa2.run(aa1.run((a.pcm[2 * s] + a.pcm[2 * s + 1]) * (0.5f / 32768.f)));
            }
            mono[i] = acc;
        }
    }

    // 3) envoltória de ataques (fluxo de energia em 3 bandas), ~172 quadros/s
    const int hop = 64;
    float fps = dsr / hop;
    size_t T = mono.size() / hop;
    std::vector<float> env(T), lowEnv(T);
    {
        Biquad b1, b2, b3a, b3b;
        b1.lowpass(150, 0.7071f, (int) dsr);
        b2.bandpass(700, 0.8f, (int) dsr);
        b3a.highpass(3000, 0.7071f, (int) dsr);
        float p1 = 0, p2 = 0, p3 = 0;
        for (size_t t = 0; t < T; t++) {
            float e1 = 0, e2 = 0, e3 = 0;
            for (int k = 0; k < hop; k++) {
                float x = mono[t * hop + k];
                float y1 = b1.run(x), y2 = b2.run(x), y3 = b3a.run(x);
                e1 += y1 * y1; e2 += y2 * y2; e3 += y3 * y3;
            }
            e1 = logf(1 + 1000 * e1); e2 = logf(1 + 1000 * e2); e3 = logf(1 + 1000 * e3);
            env[t] = 1.5f * std::max(0.f, e1 - p1) + std::max(0.f, e2 - p2) + 0.7f * std::max(0.f, e3 - p3);
            lowEnv[t] = e1;
            p1 = e1; p2 = e2; p3 = e3;
        }
        // tira a média local (0,5 s) e retifica
        int w = (int) (fps * 0.25f);
        std::vector<float> cs(T + 1, 0);
        for (size_t t = 0; t < T; t++) cs[t + 1] = cs[t] + env[t];
        for (size_t t = 0; t < T; t++) {
            size_t a0 = t > (size_t) w ? t - w : 0, a1 = std::min(T, t + w + 1);
            float mean = (cs[a1] - cs[a0]) / (a1 - a0);
            env[t] = std::max(0.f, env[t] - mean);
        }
    }
    prog(0.5f);

    // 4) BPM: autocorrelação com preferência suave por ~120, depois refinamento fino por pente
    if (T > fps * 8) {
        int lagMin = (int) (fps * 60 / 200), lagMax = (int) (fps * 60 / 60);
        double best = -1;
        float bpm = 120;
        for (int lag = lagMin; lag <= lagMax; lag++) {
            double s = 0;
            for (size_t t = 0; t + lag < T; t++) s += env[t] * env[t + lag];
            s /= (T - lag);
            float b = 60.f * fps / lag;
            float w = expf(-0.5f * powf(log2f(b / 120.f) / 0.9f, 2));
            if (s * w > best) { best = s * w; bpm = b; }
        }
        while (bpm < 78) bpm *= 2;
        while (bpm >= 176) bpm /= 2;
        // refinamento: ±3% em passos de 0,02 BPM, melhor fase em cada
        double bestScore = -1, bestBpm = bpm, bestPhase = 0;
        for (double b = bpm * 0.97; b <= bpm * 1.03; b += 0.02) {
            double period = 60.0 * fps / b;
            for (int k = 0; k < 24; k++) {
                double ph = period * k / 24;
                double s = combScore(env, period, ph);
                if (s > bestScore) { bestScore = s; bestBpm = b; bestPhase = ph; }
            }
        }
        if (fabs(bestBpm - round(bestBpm)) < 0.06) bestBpm = round(bestBpm);
        // fase fina com o BPM final
        double period = 60.0 * fps / bestBpm;
        bestScore = -1;
        for (int k = 0; k < 200; k++) {
            double ph = period * k / 200;
            double s = combScore(env, period, ph);
            if (s > bestScore) { bestScore = s; bestPhase = ph; }
        }
        // tempo 1 do compasso: das 4 batidas, a que tem mais grave
        double bestBar = -1;
        int bestJ = 0;
        for (int j = 0; j < 4; j++) {
            double s = combScore(lowEnv, period * 4, bestPhase + j * period);
            if (s > bestBar) { bestBar = s; bestJ = j; }
        }
        double first = bestPhase + bestJ * period;
        out.bpm = (float) bestBpm;
        out.firstBeat = first / fps * sr; // em quadros da fonte

        // grade dinâmica: só quando a música "anda" (banda ao vivo); feita no computador fica na grade fixa
        std::vector<double> bt = trackBeats(env, period);
        if (bt.size() > 32) {
            // força dos ataques nas batidas rastreadas x na grade fixa
            double sDyn = 0, sFix = 0;
            for (double t : bt) sDyn += interp(env, t);
            sDyn /= bt.size();
            sFix = combScore(env, period, bestPhase);
            // desvio das batidas fortes em relação à grade fixa
            std::vector<double> strength;
            for (double t : bt) strength.push_back(interp(env, t));
            std::vector<double> sorted = strength;
            std::nth_element(sorted.begin(), sorted.begin() + sorted.size() / 2, sorted.end());
            double med = sorted[sorted.size() / 2];
            std::vector<double> dev;
            for (size_t i = 0; i < bt.size(); i++) {
                if (strength[i] < med) continue;
                double ph = (bt[i] - bestPhase) / period;
                dev.push_back(fabs(ph - floor(ph + 0.5)) * period / fps * 1000.0);
            }
            double devMed = 0, dev90 = 0;
            if (!dev.empty()) {
                std::sort(dev.begin(), dev.end());
                devMed = dev[dev.size() / 2];
                dev90 = dev[(size_t) (dev.size() * 0.9)];
            }
            if ((devMed > 15 || dev90 > 35) && sDyn > sFix * 1.15) {
                // suaviza (tira o tremido do baterista, mantém as mudanças de andamento)
                for (int pass = 0; pass < 2; pass++) {
                    std::vector<double> s = bt;
                    for (size_t i = 1; i + 1 < bt.size(); i++) s[i] = 0.25 * bt[i - 1] + 0.5 * bt[i] + 0.25 * bt[i + 1];
                    bt.swap(s);
                }
                // tempo 1: das 4 posições, a que tem mais grave
                double bb = -1;
                int bj = 0;
                for (int j = 0; j < 4; j++) {
                    double s = 0;
                    int n = 0;
                    for (size_t i = j; i < bt.size(); i += 4, n++) s += interp(lowEnv, bt[i]);
                    s = n ? s / n : 0;
                    if (s > bb) { bb = s; bj = j; }
                }
                out.beats.reserve(bt.size());
                for (double t : bt) out.beats.push_back(t / fps * sr);
                out.downIdx = bj;
                out.firstBeat = out.beats[bj];
                // BPM médio da grade dinâmica
                out.bpm = (float) (60.0 * sr * (bt.size() - 1) / (out.beats.back() - out.beats.front()));
            }
        }
    }
    prog(0.75f);

    // 5) tom: croma por FFT + perfis de Krumhansl (24 tonalidades)
    {
        const int F = 8192, H = 4096;
        std::vector<double> chroma(12, 0);
        std::vector<std::complex<float>> buf(F);
        std::vector<float> win(F);
        for (int i = 0; i < F; i++) win[i] = 0.5f - 0.5f * cosf(TAU * i / (F - 1));
        for (size_t s = 0; s + F < mono.size(); s += H) {
            for (int i = 0; i < F; i++) buf[i] = {mono[s + i] * win[i], 0};
            fft(buf);
            double frame[12] = {}, tot = 0;
            for (int k = 1; k < F / 2; k++) {
                float f = k * dsr / F;
                if (f < 65 || f > 2100) continue;
                float m = std::abs(buf[k]);
                int pc = ((int) lrintf(12 * log2f(f / 440.f) + 69)) % 12;
                if (pc < 0) pc += 12;
                frame[pc] += m;
                tot += m;
            }
            if (tot > 1e-3) for (int i = 0; i < 12; i++) chroma[i] += frame[i] / tot;
        }
        static const double maj[12] = {6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88};
        static const double mnr[12] = {6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17};
        auto corr = [&](const double *prof, int root) {
            double mx = 0, my = 0;
            for (int i = 0; i < 12; i++) { mx += chroma[(i + root) % 12]; my += prof[i]; }
            mx /= 12; my /= 12;
            double sxy = 0, sxx = 0, syy = 0;
            for (int i = 0; i < 12; i++) {
                double x = chroma[(i + root) % 12] - mx, y = prof[i] - my;
                sxy += x * y; sxx += x * x; syy += y * y;
            }
            return sxx > 0 ? sxy / sqrt(sxx * syy) : 0;
        };
        double best = -2, second = -2;
        for (int r = 0; r < 12; r++) {
            for (int m = 0; m < 2; m++) {
                double c = corr(m ? mnr : maj, r);
                if (c > best) { second = best; best = c; out.key = r + 12 * m; }
                else if (c > second) second = c;
            }
        }
        out.keyConfidence = (float) std::max(0.0, best - second);
    }
    prog(1);
    return out;
}

// ───────────────────────── gravação do set ─────────────────────────

class Recorder {
public:
    FILE *f = nullptr;
    int sr = 48000;
    std::vector<float> ring;
    std::atomic<uint64_t> w{0}, r{0};
    std::atomic<bool> running{true};
    std::thread th;
    std::atomic<int64_t> written{0};

    static void header(FILE *f, int sr, uint32_t dataBytes) {
        uint32_t riff = 36 + dataBytes, fmtLen = 16, byteRate = sr * 4;
        uint16_t pcm = 1, ch = 2, align = 4, bits = 16;
        fseek(f, 0, SEEK_SET);
        fwrite("RIFF", 1, 4, f); fwrite(&riff, 4, 1, f); fwrite("WAVE", 1, 4, f);
        fwrite("fmt ", 1, 4, f); fwrite(&fmtLen, 4, 1, f); fwrite(&pcm, 2, 1, f); fwrite(&ch, 2, 1, f);
        uint32_t srr = sr;
        fwrite(&srr, 4, 1, f); fwrite(&byteRate, 4, 1, f); fwrite(&align, 2, 1, f); fwrite(&bits, 2, 1, f);
        fwrite("data", 1, 4, f); fwrite(&dataBytes, 4, 1, f);
    }

    void loop() {
        std::vector<int16_t> out(8192);
        while (true) {
            bool alive = running.load();
            uint64_t ri = r.load(), wi = w.load(std::memory_order_acquire);
            while (ri < wi) {
                size_t n = (size_t) std::min<uint64_t>(wi - ri, out.size());
                for (size_t i = 0; i < n; i++) {
                    float v = ring[(ri + i) % ring.size()];
                    out[i] = (int16_t) lrintf(clampf(v, -1.f, 1.f) * 32767.f);
                }
                fwrite(out.data(), 2, n, f);
                ri += n;
                written += (int64_t) n / 2;
                r.store(ri, std::memory_order_release);
            }
            if (!alive) break;
            std::this_thread::sleep_for(std::chrono::milliseconds(20));
        }
        int64_t bytes = written.load() * 4;
        header(f, sr, (uint32_t) std::min<int64_t>(bytes, 0xFFFFFFF0LL));
        fclose(f);
    }
};

Recorder *recorderStart(const std::string &path, int sampleRate) {
    FILE *f = fopen(path.c_str(), "wb");
    if (!f) return nullptr;
    auto *r = new Recorder();
    r->f = f;
    r->sr = sampleRate;
    r->ring.assign((size_t) sampleRate * 2 * 8, 0.f); // 8 s de folga
    Recorder::header(f, sampleRate, 0);
    r->th = std::thread([r] { r->loop(); });
    return r;
}

void recorderFeed(Recorder *r, const float *lr, int n) {
    uint64_t wi = r->w.load(std::memory_order_relaxed);
    uint64_t room = r->ring.size() - (wi - r->r.load(std::memory_order_acquire));
    size_t cnt = std::min<uint64_t>((uint64_t) n * 2, room);
    for (size_t i = 0; i < cnt; i++) r->ring[(wi + i) % r->ring.size()] = lr[i];
    r->w.store(wi + cnt, std::memory_order_release);
}

void recorderStop(Recorder *r) {
    if (!r) return;
    r->running = false;
    r->th.join();
    delete r;
}

double recorderSeconds(Recorder *r) {
    return r ? r->written.load() / (double) r->sr : 0;
}

bool writeWav(const std::string &path, const float *lr, int64_t frames, int sampleRate) {
    FILE *f = fopen(path.c_str(), "wb");
    if (!f) return false;
    Recorder::header(f, sampleRate, (uint32_t) (frames * 4));
    std::vector<int16_t> out(8192);
    for (int64_t i = 0; i < frames * 2;) {
        size_t n = (size_t) std::min<int64_t>(frames * 2 - i, out.size());
        for (size_t k = 0; k < n; k++) out[k] = (int16_t) lrintf(clampf(lr[i + k], -1.f, 1.f) * 32767.f);
        fwrite(out.data(), 2, n, f);
        i += n;
    }
    fclose(f);
    return true;
}

// ───────────────────────── clipes (trecho esticado no BPM do projeto) ─────────────────────────

BufferPtr renderClip(const Audio &src, int64_t start, int64_t frames, double speed, float semitones, int outRate) {
    auto b = std::make_shared<Buffer>();
    double step = src.rate / (double) outRate;
    int64_t inLen = (int64_t) (frames / step);
    if (inLen <= 0) return b;
    // reamostra para a taxa do motor
    std::vector<float> inL((size_t) inLen), inR((size_t) inLen);
    for (int64_t i = 0; i < inLen; i++) src.cubic(start + i * step, inL[i], inR[i]);

    if (fabs(speed - 1.0) < 0.001 && fabsf(semitones) < 0.01f) {
        b->frames = inLen;
        b->lr.resize((size_t) inLen * 2);
        for (int64_t i = 0; i < inLen; i++) { b->lr[2 * i] = inL[i]; b->lr[2 * i + 1] = inR[i]; }
    } else {
        signalsmith::stretch::SignalsmithStretch<float> st;
        st.presetDefault(2, (float) outRate);
        st.setTransposeSemitones(semitones);
        int64_t outLen = (int64_t) (inLen / speed);
        std::vector<float> oL((size_t) outLen + 8192), oR((size_t) outLen + 8192);
        int seekLen = std::min<int64_t>(st.outputSeekLength((float) speed), inLen);
        float *si[2] = {inL.data(), inR.data()};
        st.outputSeek(si, seekLen);
        int64_t inPos = seekLen, outPos = 0;
        const int B = 1024;
        while (outPos < outLen) {
            int on = (int) std::min<int64_t>(B, outLen - outPos);
            int in = (int) std::min<int64_t>((int64_t) lrint(on * speed), inLen - inPos);
            float *ii[2] = {inL.data() + inPos, inR.data() + inPos};
            float *oo[2] = {oL.data() + outPos, oR.data() + outPos};
            if (in <= 0) { st.flush(oo, on); outPos += on; break; }
            st.process(ii, in, oo, on);
            inPos += in;
            outPos += on;
        }
        b->frames = outLen;
        b->lr.resize((size_t) outLen * 2);
        for (int64_t i = 0; i < outLen; i++) { b->lr[2 * i] = oL[i]; b->lr[2 * i + 1] = oR[i]; }
    }
    // micro-fades nas pontas: o corte do clipe nunca estala
    int fade = std::min<int64_t>(outRate / 200, b->frames / 2);
    for (int i = 0; i < fade; i++) {
        float g = i / (float) fade;
        b->lr[2 * i] *= g; b->lr[2 * i + 1] *= g;
        int64_t j = b->frames - 1 - i;
        b->lr[2 * j] *= g; b->lr[2 * j + 1] *= g;
    }
    return b;
}

// ───────────────────────── exportação ─────────────────────────

bool exportSong(tsf *base, Song *song, const std::vector<ExportTrack> &tracks, float bpm, float swing, float reverbWet,
                int sr, const std::string &path, std::atomic<float> *progress, std::atomic<bool> *cancel) {
    tsf *sf = tsfCopy(base);
    if (!sf) return false;
    tsf_set_output(sf, TSF_STEREO_INTERLEAVED, sr, -3.0f);
    tsf_set_max_voices(sf, 384);
    for (int c = TRACK_CH0 + MAX_TRACKS - 1; c >= 0; c--) tsf_channel_set_presetindex(sf, c, 0);
    Sequencer seq;
    for (size_t i = 0; i < tracks.size() && i < (size_t) MAX_TRACKS; i++) {
        const ExportTrack &t = tracks[i];
        int ch = TRACK_CH0 + (int) i;
        if (!tsf_channel_set_bank_preset(sf, ch, t.bank, t.program))
            tsf_channel_set_presetnumber(sf, ch, t.program, t.bank == 128);
        tsf_channel_set_volume(sf, ch, t.volume);
        tsf_channel_set_pan(sf, ch, t.pan);
        seq.audible[i] = t.audible;
        seq.clipVol[i] = t.volume;
    }
    seq.song = song;
    seq.pos = 0;
    seq.seekCursor();
    seq.start(0, sr, bpm);

    double spt = sr * 60.0 / (bpm * song->ppq);
    int64_t body = (int64_t) (song->loop * spt);
    int64_t total = body + sr * 3; // 3 s de cauda (reverb, notas soltas)
    std::vector<float> outBuf((size_t) total * 2, 0.f);
    Freeverb verb;
    verb.init(sr);
    float lim = 0, rel = expf(-1.f / (0.12f * sr));
    const int S = 32;
    for (int64_t off = 0; off < total; off += S) {
        if (cancel && cancel->load()) { tsfClose(sf); return false; }
        int len = (int) std::min<int64_t>(S, total - off);
        if (off < body) seq.advance(sf, len, sr, bpm, swing);
        else if (seq.playing) seq.stop(sf);
        float *o = outBuf.data() + 2 * off;
        tsf_render_float(sf, o, len, 0);
        seq.mix(o, len, sr);
        for (int i = 0; i < len; i++) {
            float l = o[2 * i], r = o[2 * i + 1], rl, rr;
            verb.run(l, r, rl, rr);
            l = (l + rl * reverbWet * 3.f) * 0.9f;
            r = (r + rr * reverbWet * 3.f) * 0.9f;
            float a = std::max(fabsf(l), fabsf(r));
            lim = a > lim ? a : lim * rel;
            float g = lim > 0.95f ? 0.95f / lim : 1.f;
            o[2 * i] = l * g;
            o[2 * i + 1] = r * g;
        }
        if (progress && (off & 0x3FFF) == 0) progress->store(0.9f * off / (float) total);
    }
    tsfClose(sf);
    // corta o silêncio do fim da cauda
    int64_t end = total;
    while (end > body && fabsf(outBuf[2 * (end - 1)]) < 1e-4f && fabsf(outBuf[2 * (end - 1) + 1]) < 1e-4f) end--;
    bool ok = writeWav(path, outBuf.data(), end, sr);
    if (progress) progress->store(1);
    return ok;
}

// ───────────────────────── sons do sampler ─────────────────────────

static Buffer *fromMono(const std::vector<float> &m) {
    auto *b = new Buffer();
    b->frames = (int64_t) m.size();
    b->lr.resize(m.size() * 2);
    for (size_t i = 0; i < m.size(); i++) b->lr[2 * i] = b->lr[2 * i + 1] = m[i];
    return b;
}

Buffer *synthSample(int type, int sr) {
    std::vector<float> m;
    auto saw = [](double ph) { return (float) (2 * (ph - floor(ph)) - 1); };
    switch (type) {
        case 0: { // AIR HORN: três toques de "corneta" (serras desafinadas, saturadas)
            const double blasts[3][2] = {{0, 0.16}, {0.2, 0.16}, {0.4, 0.75}};
            m.assign((size_t) (sr * 1.25), 0.f);
            Biquad bp1, bp2;
            bp1.bandpass(1400, 0.6f, sr);
            bp2.highpass(300, 0.7f, sr);
            double p[4] = {};
            const double fr[4] = {466.2, 470.1, 554.4, 698.5};
            for (size_t i = 0; i < m.size(); i++) {
                double t = i / (double) sr;
                float env = 0, bendF = 1;
                for (auto &b : blasts) {
                    if (t >= b[0] && t < b[0] + b[1]) {
                        double u = t - b[0];
                        env = (float) std::min(1.0, u / 0.012) * (float) std::min(1.0, (b[0] + b[1] - t) / 0.03);
                        if (b[1] > 0.5) bendF = (float) (1 - 0.06 * std::max(0.0, (u - 0.5) / 0.25));
                    }
                }
                float s = 0;
                for (int k = 0; k < 4; k++) { p[k] += fr[k] * bendF / sr; s += saw(p[k]); }
                s = tanhf(s * 1.6f) * env;
                m[i] = bp2.run(bp1.run(s) * 1.6f + s * 0.25f) * 0.7f;
            }
            break;
        }
        case 1: { // SIRENE (dub siren): quadrada com o tom subindo e descendo
            m.assign((size_t) (sr * 2.2), 0.f);
            double ph = 0;
            for (size_t i = 0; i < m.size(); i++) {
                double t = i / (double) sr;
                double lfo = 0.5 + 0.5 * sin(TAU * 3.2 * t);
                double f = 380 + 620 * lfo;
                ph += f / sr;
                float env = (float) std::min(1.0, t / 0.02) * (float) std::min(1.0, (2.2 - t) / 0.2);
                m[i] = ((ph - floor(ph)) < 0.5 ? 0.35f : -0.35f) * env;
            }
            Biquad lp;
            lp.lowpass(3500, 0.7f, sr);
            for (auto &v : m) v = lp.run(v);
            break;
        }
        case 2: { // LASER: três "pew" descendentes
            m.assign((size_t) (sr * 0.9), 0.f);
            double ph = 0;
            for (size_t i = 0; i < m.size(); i++) {
                double t = fmod(i / (double) sr, 0.3);
                double f = 200 + 2800 * exp(-t * 18);
                ph += f / sr;
                float env = (float) exp(-t * 9);
                m[i] = sinf(TAU * (float) (ph - floor(ph))) * env * 0.6f;
            }
            break;
        }
        case 3: { // RISER: ruído subindo de frequência por 4 s (prepara a "virada")
            m.assign((size_t) (sr * 4.0), 0.f);
            Svf f;
            double ph = 0;
            for (size_t i = 0; i < m.size(); i++) {
                float t = i / (float) m.size();
                float lp, bp, hp;
                f.run(noise(), Svf::gain(300.f * powf(40.f, t), sr), 0.7f, lp, bp, hp);
                ph += (150 + 1400 * t * t) / sr;
                float tone = sinf(TAU * (float) (ph - floor(ph))) * 0.25f * t;
                float env = t * t * std::min(1.f, (1 - t) * 40);
                m[i] = (bp * 0.6f + tone) * env;
            }
            break;
        }
        case 4: { // IMPACTO: queda de grave + estouro
            m.assign((size_t) (sr * 1.6), 0.f);
            double ph = 0;
            Biquad lp;
            lp.lowpass(1200, 0.7f, sr);
            for (size_t i = 0; i < m.size(); i++) {
                double t = i / (double) sr;
                double f = 35 + 110 * exp(-t * 6);
                ph += f / sr;
                float sub = sinf(TAU * (float) (ph - floor(ph))) * (float) exp(-t * 2.2);
                float nz = lp.run(noise()) * (float) exp(-t * 7) * 0.8f;
                m[i] = tanhf((sub * 1.1f + nz) * 1.4f) * 0.8f;
            }
            break;
        }
        default:
            m.assign(100, 0.f);
    }
    return fromMono(m);
}

Buffer *sf2Sample(tsf *base, int bank, int program, int key, float seconds, int sr) {
    tsf *sf = tsfCopy(base);
    if (!sf) return nullptr;
    tsf_set_output(sf, TSF_STEREO_INTERLEAVED, sr, 0);
    tsf_set_max_voices(sf, 32);
    if (!tsf_channel_set_bank_preset(sf, 0, bank, program)) tsf_channel_set_presetnumber(sf, 0, program, bank == 128);
    auto *b = new Buffer();
    b->frames = (int64_t) (seconds * sr);
    b->lr.assign((size_t) b->frames * 2, 0.f);
    tsf_channel_note_on(sf, 0, key, 1.0f);
    int64_t offAt = b->frames / 2;
    for (int64_t off = 0; off < b->frames; off += 256) {
        int len = (int) std::min<int64_t>(256, b->frames - off);
        if (off >= offAt && off < offAt + 256) tsf_channel_note_off(sf, 0, key);
        tsf_render_float(sf, b->lr.data() + 2 * off, len, 0);
    }
    tsfClose(sf);
    return b;
}

Buffer *audioSample(const Audio &a, int64_t start, int64_t frames, int sr) {
    BufferPtr p = renderClip(a, start, frames, 1.0, 0, sr);
    auto *b = new Buffer(*p);
    return b;
}

// ───────────────────────── cromagrama (tom real das notas de cada trecho) ─────────────────────────

std::vector<float> rangeChroma(const Audio &a, const std::vector<double> &rg) {
    const int N = 8192;
    size_t n = rg.size() / 2;
    std::vector<float> out(n * 12, 0.f);
    std::vector<float> win(N);
    for (int i = 0; i < N; i++) win[i] = 0.5f - 0.5f * cosf(TAU * i / (N - 1));
    // bin → classe de nota (só de 55 Hz a 2,1 kHz: graves/médios onde moram baixo, acordes e voz)
    std::vector<int> pc(N / 2, -1);
    for (int k = 1; k < N / 2; k++) {
        double f = k * (double) a.rate / N;
        if (f < 55 || f > 2100) continue;
        double midi = 69 + 12 * log2(f / 440.0);
        double frac = midi - floor(midi + 0.5);
        if (fabs(frac) > 0.35) continue; // entre duas notas: não conta
        pc[k] = ((int) floor(midi + 0.5) % 12 + 12) % 12;
    }
    std::vector<std::complex<float>> buf(N);
    for (size_t i = 0; i < n; i++) {
        int64_t s0 = std::max<int64_t>(0, (int64_t) rg[2 * i]), s1 = std::min<int64_t>(a.frames, (int64_t) rg[2 * i + 1]);
        if (s1 - s0 < N / 2) continue;
        int frames = (int) std::max<int64_t>(1, std::min<int64_t>(12, (s1 - s0) / 4096));
        float *c = &out[i * 12];
        for (int fi = 0; fi < frames; fi++) {
            int64_t st = s0 + (s1 - s0 - N) * (fi + 0.5) / frames;
            for (int j = 0; j < N; j++) {
                int64_t f = st + j;
                float v = 0;
                if (f >= 0 && f < a.frames) v = (a.pcm[2 * f] + a.pcm[2 * f + 1]) * (0.5f / 32768.f);
                buf[j] = {v * win[j], 0.f};
            }
            fft(buf);
            for (int k = 1; k < N / 2; k++) if (pc[k] >= 0) c[pc[k]] += sqrtf(std::abs(buf[k]));
        }
        float sum = 0;
        for (int k = 0; k < 12; k++) sum += c[k];
        if (sum > 0) for (int k = 0; k < 12; k++) c[k] /= sum;
    }
    return out;
}

} // namespace groove
