// Separação em stems (bateria, baixo, outros, voz) com o HT-Demucs via demucs.cpp (MIT).
// Roda em várias threads, cada uma num pedaço da música, e junta com crossfade nas emendas.
#include "stems.hpp"

#include "model.hpp"
#include "dsp.hpp"

#include <thread>

namespace groove {

namespace {

struct Cancelled {};

/** Reamostra para 44,1 kHz (taxa do Demucs) num Eigen 2×N. */
Eigen::MatrixXf toModelRate(const Audio &a) {
    const int R = demucscpp::SUPPORTED_SAMPLE_RATE;
    double step = a.rate / (double) R;
    int64_t n = (int64_t) (a.frames / step);
    Eigen::MatrixXf m(2, n);
    for (int64_t i = 0; i < n; i++) {
        float l, r;
        if (a.rate == R) a.at(i, l, r);
        else a.cubic(i * step, l, r);
        m(0, i) = l;
        m(1, i) = r;
    }
    return m;
}

} // namespace

bool separateStems(const std::string &modelPath, const Audio &mix, const std::string outPaths[4], int threads,
                   std::atomic<float> *progress, std::atomic<bool> *cancel, std::string &err) {
    demucscpp::demucs_model model{};
    if (!demucscpp::load_demucs_model(modelPath, &model)) {
        err = "não consegui carregar o modelo de stems";
        return false;
    }
    if (!model.is_4sources) {
        err = "o modelo precisa ser o de 4 stems";
        return false;
    }
    Eigen::MatrixXf audio = toModelRate(mix);
    const int total = (int) audio.cols();
    threads = std::max(1, std::min(threads, 8));
    const int OV = (int) (demucscpp::SUPPORTED_SAMPLE_RATE * 0.75f); // sobreposição entre pedaços
    int segLen = (int) ceilf(total / (float) threads);

    std::vector<Eigen::MatrixXf> segs;
    std::vector<int> starts;
    for (int i = 0; i < threads; i++) {
        int s = i * segLen, e = std::min(total, s + segLen);
        if (s >= e) break;
        int a0 = std::max(0, s - OV), a1 = std::min(total, e + OV);
        segs.push_back(audio.block(0, a0, 2, a1 - a0));
        starts.push_back(a0);
    }
    int n = (int) segs.size();
    std::vector<Eigen::Tensor3dXf> outs(n);
    std::vector<float> prog(n, 0.f);
    std::vector<std::thread> th;
    std::atomic<bool> failed{false};
    for (int i = 0; i < n; i++) {
        th.emplace_back([&, i] {
            demucscpp::ProgressCallback cb = [&, i](float p, const std::string &) {
                prog[i] = p;
                float sum = 0;
                for (float v : prog) sum += v;
                if (progress) progress->store(0.05f + 0.85f * sum / n);
                if (cancel && cancel->load()) throw Cancelled();
            };
            try {
                outs[i] = demucscpp::demucs_inference(model, segs[i], cb);
            } catch (...) {
                failed = true;
            }
        });
    }
    for (auto &t : th) t.join();
    if (failed) {
        err = cancel && cancel->load() ? "cancelado" : "falhou durante a separação";
        return false;
    }

    // junta os pedaços com pesos triangulares (crossfade nas emendas), um stem por vez (memória)
    std::vector<float> wsum((size_t) total, 0.f), acc((size_t) total * 2);
    for (int i = 0; i < n; i++) {
        int len = (int) outs[i].dimension(2);
        for (int k = 0; k < len && starts[i] + k < total; k++) wsum[starts[i] + k] += (float) std::min(k + 1, len - k);
    }
    if (progress) progress->store(0.93f);
    for (int s = 0; s < 4; s++) {
        std::fill(acc.begin(), acc.end(), 0.f);
        for (int i = 0; i < n; i++) {
            int len = (int) outs[i].dimension(2);
            for (int k = 0; k < len; k++) {
                int g = starts[i] + k;
                if (g >= total) break;
                float w = (float) std::min(k + 1, len - k);
                acc[(size_t) g * 2] += outs[i](s, 0, k) * w;
                acc[(size_t) g * 2 + 1] += outs[i](s, 1, k) * w;
            }
        }
        Audio a;
        a.rate = demucscpp::SUPPORTED_SAMPLE_RATE;
        a.frames = total;
        a.pcm.resize((size_t) total * 2);
        for (int g = 0; g < total; g++) {
            float w = wsum[g] > 0 ? 1.f / wsum[g] : 0.f;
            a.pcm[(size_t) g * 2] = (int16_t) lrintf(clampf(acc[(size_t) g * 2] * w, -1.f, 1.f) * 32767.f);
            a.pcm[(size_t) g * 2 + 1] = (int16_t) lrintf(clampf(acc[(size_t) g * 2 + 1] * w, -1.f, 1.f) * 32767.f);
        }
        if (!savePcm(outPaths[s], a)) {
            err = "não consegui salvar os stems";
            return false;
        }
    }
    if (progress) progress->store(1);
    return true;
}

} // namespace groove
