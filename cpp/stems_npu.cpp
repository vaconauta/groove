// Stems na NPU: o mesmo HT-Demucs, com a rede neural (encoders, cross-transformer, decoders) exportada
// para ONNX e rodando na NPU Hexagon via ONNX Runtime + Qualcomm QNN. STFT, normalização, fatiamento com
// sobreposição e iSTFT continuam aqui na CPU, copiados do demucs.cpp (MIT) para dar o mesmo resultado.
#include "stems.hpp"
#include "ai.hpp"

#include "model.hpp"
#include "dsp.hpp"
#include "layers.hpp"

#include <android/log.h>
#include <sys/stat.h>
#include <chrono>
#include <cstdlib>
#include <fstream>
#include <map>
#include <thread>
#include <atomic>
#include <unistd.h>

namespace groove {

namespace {

constexpr int NSRC = 4;

bool fileExists(const std::string &p) {
    struct stat st{};
    return stat(p.c_str(), &st) == 0 && st.st_size > 0;
}

void reflectPad(Eigen::MatrixXf &out, const Eigen::MatrixXf &mix, int left, int right) {
    int N = (int) mix.cols();
    out.block(0, left, 2, N) = mix;
    for (int i = 0; i < left; ++i) out.block(0, left - 1 - i, 2, 1) = mix.block(0, i, 2, 1);
    for (int i = 0; i < right; ++i) out.block(0, N + left + i, 2, 1) = mix.block(0, N - 1 - i, 2, 1);
}

/** Threads da CPU para o ORT: tudo menos os núcleos mais lentos (no SM8650: 6 de 8). Variável GROOVE_ORT_THREADS manda. */
int cpuThreads() {
    if (const char *e = getenv("GROOVE_ORT_THREADS")) { int n = atoi(e); if (n > 0) return n; }
    int n = (int) sysconf(_SC_NPROCESSORS_CONF);
    long slow = 0;
    int nslow = 0;
    for (int i = 0; i < n; i++) {
        char p[96];
        snprintf(p, sizeof p, "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", i);
        long f = 0;
        if (FILE *fp = fopen(p, "r")) { if (fscanf(fp, "%ld", &f) != 1) f = 0; fclose(fp); }
        if (f <= 0) continue;
        if (slow == 0 || f < slow) { slow = f; nslow = 1; } else if (f == slow) nslow++;
    }
    return std::max(2, n - (nslow < n ? nslow : 0) - 1); // 1 núcleo livre p/ o áudio dos decks
}

long rssMb() {
    long total = 0, rss = 0;
    if (FILE *f = fopen("/proc/self/statm", "r")) {
        if (fscanf(f, "%ld %ld", &total, &rss) != 2) rss = 0;
        fclose(f);
    }
    return rss * sysconf(_SC_PAGESIZE) / (1024 * 1024);
}

/** Trava: preparar um pedaço não pode crescer sem fim (já chegou a 8 GB e o celular fechou outros apps). */
struct MemGuard {
    std::atomic<bool> done{false};
    std::thread t;
    explicit MemGuard(std::string what) {
        t = std::thread([this, what] {
            while (!done.load()) {
                long mb = rssMb();
                if (mb > 4000) {
                    __android_log_print(ANDROID_LOG_ERROR, "GrooveAI", "ERRO NPU: %s passou de %ld MB preparando; encerrando", what.c_str(), mb);
                    _exit(3);
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(200));
            }
        });
    }
    ~MemGuard() { done = true; t.join(); }
};

/**
 * A rede na NPU em pedaços (tools/export_htdemucs_parts.py): o celular não consegue preparar o grafo inteiro.
 * <dir>/htdemucs_parts.txt lista os modelos na ordem; os tensores passam de um para o outro pelo nome.
 * Cada pedaço é compilado sozinho na 1ª vez e o resultado fica em <ctxDir>.
 */
struct NpuNet {
    struct Part {
        std::string name;
        OrtSession *sess = nullptr;
        std::vector<std::string> in, out;
    };
    struct Tensor {
        std::vector<float> data;
        std::vector<int64_t> shape;
    };
    const OrtApi *api = nullptr;
    OrtMemoryInfo *mi = nullptr;
    std::vector<Part> parts;
    std::string err;
    bool gpu = false; // teste na GPU Adreno (pasta de cache terminada em "_gpu")
    bool cpu = false; // mesmos pedaços no ONNX Runtime da CPU (MLAS, otimizado p/ ARM): pasta terminada em "_cpu"

    bool ok(OrtStatus *s) {
        if (!s) return true;
        err = api->GetErrorMessage(s);
        api->ReleaseStatus(s);
        return false;
    }

    OrtSession *create(const std::string &onnx, const std::string &ctx, const std::string &libDir, bool compile) {
        OrtSessionOptions *so = nullptr;
        if (!ok(api->CreateSessionOptions(&so))) return nullptr;
        ok(api->SetSessionGraphOptimizationLevel(so, ORT_ENABLE_ALL));
        if (cpu) { // sem os 2 núcleos pequenos e com 1 livre p/ o áudio; sem spinning p/ não roubar CPU dos decks
            ok(api->SetIntraOpNumThreads(so, cpuThreads()));
            ok(api->SetInterOpNumThreads(so, 1));
            ok(api->AddSessionConfigEntry(so, "session.intra_op.allow_spinning", "0"));
            // cada sessão guardava a própria arena no tamanho do pico: 9 pedaços somaram ~5 GB
            ok(api->DisableCpuMemArena(so));
            ok(api->DisableMemPattern(so));
            OrtSession *cs = nullptr;
            ok(api->CreateSession(ortEnv(), onnx.c_str(), so, &cs));
            api->ReleaseSessionOptions(so);
            return cs;
        }
        if (gpu) { // o que a GPU não aceitar fica na CPU
            ok(api->SetIntraOpNumThreads(so, 4));
            std::string gb = libDir + "/libQnnGpu.so";
            const char *gk[] = {"backend_path"};
            const char *gv[] = {gb.c_str()};
            OrtSession *gs = nullptr;
            if (ok(api->SessionOptionsAppendExecutionProvider(so, "QNN", gk, gv, 1)))
                ok(api->CreateSession(ortEnv(), onnx.c_str(), so, &gs));
            api->ReleaseSessionOptions(so);
            return gs;
        }
        ok(api->AddSessionConfigEntry(so, "session.disable_cpu_ep_fallback", "1"));
        if (compile) {
            ok(api->AddSessionConfigEntry(so, "ep.context_enable", "1"));
            ok(api->AddSessionConfigEntry(so, "ep.context_file_path", ctx.c_str()));
            ok(api->AddSessionConfigEntry(so, "ep.context_embed_mode", "1"));
        }
        std::string be = libDir + "/libQnnHtp.so";
        const char *k[] = {"backend_path", "htp_performance_mode", "enable_htp_fp16_precision", "htp_arch",
                           "htp_graph_finalization_optimization_mode"};
        const char *v[] = {be.c_str(), "burst", "1", "75", "3"};
        OrtSession *sess = nullptr;
        if (ok(api->SessionOptionsAppendExecutionProvider(so, "QNN", k, v, 5)))
            ok(api->CreateSession(ortEnv(), compile ? onnx.c_str() : ctx.c_str(), so, &sess));
        api->ReleaseSessionOptions(so);
        return sess;
    }

    bool open(const std::string &dir, const std::string &ctxDir, const std::string &libDir) {
        api = ortApi(err);
        if (!api) return false;
        std::vector<std::string> files;
        {
            std::ifstream f(dir + "/htdemucs_parts.txt");
            std::string line;
            while (f >> line) files.push_back(line);
        }
        if (files.empty()) { err = "modelo em pedaços não encontrado em " + dir; return false; }
        auto ends = [&](const char *suf) { return ctxDir.size() > 4 && ctxDir.compare(ctxDir.size() - 4, 4, suf) == 0; };
        gpu = ends("_gpu");
        cpu = ends("_cpu");
        if (!cpu) mkdir(ctxDir.c_str(), 0700);
        // 1ª fase: compila o que faltar, um de cada vez (solta a memória antes do próximo)
        for (auto &file : files) {
            std::string ctx = ctxDir + "/" + file;
            if (gpu || cpu || fileExists(ctx)) continue;
            auto t0 = std::chrono::steady_clock::now();
            __android_log_print(ANDROID_LOG_INFO, "GrooveAI", "preparando %s (app usando %ld MB)", file.c_str(), rssMb());
            MemGuard guard(file);
            OrtSession *s = create(dir + "/" + file, ctx, libDir, true);
            if (!s) { remove(ctx.c_str()); err = file + ": " + err; return false; }
            api->ReleaseSession(s);
            __android_log_print(ANDROID_LOG_INFO, "GrooveAI", "pronto %s em %.1f s (app usando %ld MB)", file.c_str(),
                                std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count(), rssMb());
        }
        // 2ª fase: abre todos já compilados
        OrtAllocator *al = nullptr;
        if (!ok(api->GetAllocatorWithDefaultOptions(&al))) return false;
        for (auto &file : files) {
            std::string ctx = ctxDir + "/" + file;
            Part p;
            p.name = file;
            {
                MemGuard guard(file);
                auto t0 = std::chrono::steady_clock::now();
                if (gpu) __android_log_print(ANDROID_LOG_INFO, "GrooveAI", "GPU: abrindo %s (app usando %ld MB)", file.c_str(), rssMb());
                p.sess = create(dir + "/" + file, ctx, libDir, false);
                if (gpu) __android_log_print(ANDROID_LOG_INFO, "GrooveAI", "GPU: %s %s em %.1f s", file.c_str(), p.sess ? "aberto" : "FALHOU",
                                             std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count());
            }
            if (!p.sess) { remove(ctx.c_str()); err = file + " (compilado): " + err; return false; }
            for (int io = 0; io < 2; io++) {
                size_t n = 0;
                ok(io == 0 ? api->SessionGetInputCount(p.sess, &n) : api->SessionGetOutputCount(p.sess, &n));
                for (size_t i = 0; i < n; i++) {
                    char *name = nullptr;
                    ok(io == 0 ? api->SessionGetInputName(p.sess, i, al, &name) : api->SessionGetOutputName(p.sess, i, al, &name));
                    if (!name) { api->ReleaseSession(p.sess); err = file + ": sem nome de entrada/saída"; return false; }
                    (io == 0 ? p.in : p.out).push_back(name);
                    al->Free(al, name);
                }
            }
            parts.push_back(p);
        }
        __android_log_print(ANDROID_LOG_INFO, "GrooveAI", "%d pedaços abertos na %s (app usando %ld MB)", (int) parts.size(),
                            cpu ? "CPU (ORT)" : gpu ? "GPU" : "NPU", rssMb());
        return ok(api->CreateCpuMemoryInfo(cpu ? OrtDeviceAllocator : OrtArenaAllocator, OrtMemTypeDefault, &mi));
    }

    bool runPart(Part &p, std::map<std::string, Tensor> &st) {
        std::vector<OrtValue *> in(p.in.size(), nullptr), out(p.out.size(), nullptr);
        std::vector<const char *> inN, outN;
        bool r = true;
        for (size_t i = 0; r && i < p.in.size(); i++) {
            auto it = st.find(p.in[i]);
            if (it == st.end()) { err = p.name + ": falta o tensor " + p.in[i]; r = false; break; }
            Tensor &t = it->second;
            r = ok(api->CreateTensorWithDataAsOrtValue(mi, t.data.data(), t.data.size() * 4, t.shape.data(), t.shape.size(),
                                                       ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, &in[i]));
            inN.push_back(p.in[i].c_str());
        }
        for (auto &n : p.out) outN.push_back(n.c_str());
        if (r) r = ok(api->Run(p.sess, nullptr, inN.data(), in.data(), in.size(), outN.data(), outN.size(), out.data()));
        for (size_t i = 0; r && i < out.size(); i++) {
            OrtTensorTypeAndShapeInfo *ti = nullptr;
            float *d = nullptr;
            size_t nd = 0, n = 0;
            r = ok(api->GetTensorTypeAndShape(out[i], &ti));
            if (!r) break;
            ok(api->GetDimensionsCount(ti, &nd));
            Tensor &t = st[p.out[i]];
            t.shape.resize(nd);
            ok(api->GetDimensions(ti, t.shape.data(), nd));
            ok(api->GetTensorShapeElementCount(ti, &n));
            api->ReleaseTensorTypeAndShapeInfo(ti);
            r = ok(api->GetTensorMutableData(out[i], reinterpret_cast<void **>(&d)));
            if (r) t.data.assign(d, d + n);
        }
        for (auto *v : in) if (v) api->ReleaseValue(v);
        for (auto *v : out) if (v) api->ReleaseValue(v);
        return r;
    }

    /** x: [1,4,F,T] e xt: [1,2,N] → xo: [1,16,F,T] e xto: [1,8,N] (tudo NCHW contíguo). */
    bool run(std::vector<float> &x, int F, int T, std::vector<float> &xt, int N, std::vector<float> &xo, std::vector<float> &xto) {
        std::map<std::string, Tensor> st;
        st["x0"] = {x, {1, 4, F, T}};
        st["xt0"] = {xt, {1, 2, N}};
        for (size_t pi = 0; pi < parts.size(); pi++) {
            auto &p = parts[pi];
            auto t0 = std::chrono::steady_clock::now();
            if (!runPart(p, st)) { err = p.name + ": " + err; return false; }
            for (auto &n : p.in) { // solta o que nenhum pedaço seguinte usa
                bool later = false;
                for (size_t q = pi + 1; q < parts.size() && !later; q++)
                    for (auto &m : parts[q].in) if (m == n) { later = true; break; }
                if (!later) st.erase(n);
            }
            __android_log_print(ANDROID_LOG_INFO, "GrooveAI", "rodou %s em %.0f ms (app usando %ld MB)", p.name.c_str(),
                                std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count(), rssMb());
        }
        xo.swap(st["x_out"].data);
        xto.swap(st["xt_out"].data);
        if (xo.size() != (size_t) 16 * F * T || xto.size() != (size_t) 8 * N) { err = "saída da rede com tamanho errado"; return false; }
        return true;
    }

    ~NpuNet() {
        for (auto &p : parts) if (p.sess) api->ReleaseSession(p.sess);
        if (mi) api->ReleaseMemoryInfo(mi);
    }
};

/** Um pedaço de 7,8 s: STFT → rede → iSTFT + ramo do tempo. Mesmo caminho do demucscpp::model_inference. */
struct Segmenter {
    int seg, le, pad, padEnd, padded, F = 2048;
    Eigen::MatrixXf mix, paddedMix;
    demucscpp::stft_buffers stft;
    std::vector<float> x, xt, xo, xto;

    explicit Segmenter(int segmentSamples)
        : seg(segmentSamples),
          le((int) std::ceil((float) segmentSamples / (float) demucscpp::FFT_HOP_SIZE)),
          pad((int) std::floor((float) demucscpp::FFT_HOP_SIZE / 2.0f) * 3),
          padEnd(pad + le * demucscpp::FFT_HOP_SIZE - segmentSamples),
          padded(segmentSamples + pad + padEnd),
          mix(2, segmentSamples), paddedMix(2, padded), stft(padded) {}

    /** chunk (2×len, len ≤ seg) → out (4 fontes × 2 canais × len). */
    bool apply(NpuNet &net, const Eigen::MatrixXf &chunk, Eigen::Tensor3dXf &out) {
        int len = (int) chunk.cols();
        int lp = (seg - len) / 2;
        mix.setZero();
        mix.block(0, lp, 2, len) = chunk;
        reflectPad(paddedMix, mix, pad, padEnd);
        stft.waveform = paddedMix;
        demucscpp::stft(stft);
        int T = le;
        // espectrograma complexo como canais: x[c*2+re/im][f][t]
        x.assign((size_t) 4 * F * T, 0.f);
        for (int c = 0; c < 2; c++)
            for (int f = 0; f < F; f++)
                for (int t = 0; t < T; t++) {
                    std::complex<float> z = stft.spec(c, f, t + 2);
                    x[((size_t) (2 * c) * F + f) * T + t] = z.real();
                    x[((size_t) (2 * c + 1) * F + f) * T + t] = z.imag();
                }
        double m = 0, v = 0;
        for (float a : x) m += a;
        m /= x.size();
        for (float a : x) v += (a - m) * (a - m);
        float mean = (float) m, sd = (float) std::sqrt(v / (x.size() - 1));
        for (float &a : x) a = (a - mean) / (sd + 1e-5f);

        xt.resize((size_t) 2 * seg);
        double mt = 0, vt = 0;
        for (int c = 0; c < 2; c++) for (int i = 0; i < seg; i++) { xt[(size_t) c * seg + i] = mix(c, i); mt += mix(c, i); }
        mt /= xt.size();
        for (float a : xt) vt += (a - mt) * (a - mt);
        float meant = (float) mt, sdt = (float) std::sqrt(vt / (xt.size() - 1));
        for (float &a : xt) a = (a - meant) / (sdt + 1e-5f);

        if (!net.run(x, F, T, xt, seg, xo, xto)) return false;

        out = Eigen::Tensor3dXf(NSRC, 2, len);
        for (int s = 0; s < NSRC; s++) {
            Eigen::Tensor3dXcf spec(2, F + 1, T + 4);
            spec.setZero();
            for (int c = 0; c < 2; c++)
                for (int f = 0; f < F; f++)
                    for (int t = 0; t < T; t++) {
                        float re = sd * xo[((size_t) (s * 4 + 2 * c) * F + f) * T + t] + mean;
                        float im = sd * xo[((size_t) (s * 4 + 2 * c + 1) * F + f) * T + t] + mean;
                        spec(c, f, t + 2) = std::complex<float>(re, im);
                    }
            stft.spec = spec;
            demucscpp::istft(stft);
            for (int c = 0; c < 2; c++)
                for (int k = 0; k < len; k++)
                    out(s, c, k) = stft.waveform(c, pad + lp + k) + sdt * xto[(size_t) (s * 2 + c) * seg + lp + k] + meant;
        }
        return true;
    }
};

} // namespace

bool separateStemsNpu(const std::string &onnxPath, const std::string &ctxPath, const std::string &libDir, const Audio &a,
                      const std::string outPaths[4], std::atomic<float> *progress, std::atomic<bool> *cancel,
                      std::string &err, std::string &info) {
    auto t0 = std::chrono::steady_clock::now();
    NpuNet net;
    if (!net.open(onnxPath, ctxPath, libDir)) { err = (net.cpu ? "CPU-ORT: " : "NPU: ") + net.err; return false; }
    auto t1 = std::chrono::steady_clock::now();

    // 44,1 kHz, normalizado como o demucs (média/desvio da mistura mono)
    const int R = demucscpp::SUPPORTED_SAMPLE_RATE;
    double step = a.rate / (double) R;
    int total = (int) (a.frames / step);
    Eigen::MatrixXf audio(2, total);
    for (int i = 0; i < total; i++) {
        float l, r;
        if (a.rate == R) a.at(i, l, r); else a.cubic(i * step, l, r);
        audio(0, i) = l;
        audio(1, i) = r;
    }
    Eigen::VectorXf mono = audio.colwise().mean();
    float refMean = mono.mean();
    float refStd = std::sqrt((mono.array() - refMean).square().sum() / std::max(1, (int) mono.size() - 1));
    if (refStd < 1e-8f) refStd = 1;
    audio = (audio.array() - refMean) / refStd;

    // fatias de 7,8 s com 25% de sobreposição e peso triangular (split_inference do demucs)
    int segN = (int) (demucscpp::SEGMENT_LEN_SECS * R);
    int stride = (int) ((1 - demucscpp::OVERLAP) * segN);
    Eigen::VectorXf weight(segN);
    weight.setZero();
    weight.head(segN / 2) = Eigen::VectorXf::LinSpaced(segN / 2, 1, segN / 2);
    weight.tail(segN / 2) = weight.head(segN / 2).reverse();
    weight /= weight.maxCoeff();
    std::vector<float> acc((size_t) NSRC * 2 * total, 0.f), wsum((size_t) total, 0.f);
    Segmenter sg(segN);
    int chunks = (total + stride - 1) / stride, done = 0;
    double netMs = 0;
    for (int off = 0; off < total; off += stride) {
        if (cancel && cancel->load()) { err = "cancelado"; return false; }
        int len = std::min(segN, total - off);
        Eigen::Tensor3dXf o;
        auto a0 = std::chrono::steady_clock::now();
        if (!sg.apply(net, audio.block(0, off, 2, len), o)) { err = "NPU: " + net.err; return false; }
        netMs += std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - a0).count();
        for (int k = 0; k < len; k++) {
            float w = weight(k);
            wsum[off + k] += w;
            for (int s = 0; s < NSRC; s++)
                for (int c = 0; c < 2; c++) acc[((size_t) s * 2 + c) * total + off + k] += w * o(s, c, k);
        }
        done++;
        if (progress) progress->store(0.05f + 0.88f * done / chunks);
    }
    for (int s = 0; s < NSRC; s++) {
        Audio out;
        out.rate = R;
        out.frames = total;
        out.pcm.resize((size_t) total * 2);
        for (int g = 0; g < total; g++) {
            float w = wsum[g] > 0 ? 1.f / wsum[g] : 0.f;
            for (int c = 0; c < 2; c++) {
                float y = acc[((size_t) s * 2 + c) * total + g] * w * refStd + refMean;
                out.pcm[(size_t) g * 2 + c] = (int16_t) lrintf(clampf(y, -1.f, 1.f) * 32767.f);
            }
        }
        if (!savePcm(outPaths[s], out)) { err = "não consegui salvar os stems"; return false; }
    }
    if (progress) progress->store(1);
    auto t2 = std::chrono::steady_clock::now();
    char buf[200];
    snprintf(buf, sizeof buf, "%s: preparar %.1f s · separar %.1f s (%d pedaços, %.0f ms cada)",
             net.cpu ? "CPU-ORT" : net.gpu ? "GPU" : "NPU", std::chrono::duration<double>(t1 - t0).count(), std::chrono::duration<double>(t2 - t1).count(), chunks,
             netMs / std::max(1, chunks));
    info = buf;
    __android_log_print(ANDROID_LOG_INFO, "GrooveAI", "%s", buf);
    return true;
}

// ───────────────────────── stems progressivos ─────────────────────────

namespace {
struct LiveGeom {
    int total, segN, stride, chunks;
    explicit LiveGeom(const Audio &a) {
        const int R = demucscpp::SUPPORTED_SAMPLE_RATE;
        total = (int) (a.frames / (a.rate / (double) R));
        segN = (int) (demucscpp::SEGMENT_LEN_SECS * R);
        stride = (int) ((1 - demucscpp::OVERLAP) * segN);
        chunks = std::max(1, (total + stride - 1) / stride);
    }
};
} // namespace

std::shared_ptr<LiveStems> makeLiveStems(const Audio &mix) {
    LiveGeom g(mix);
    auto L = std::make_shared<LiveStems>();
    L->mixRate = mix.rate;
    L->ready = std::make_shared<RegionReady>(g.stride, g.chunks);
    for (auto &o : L->out) {
        o = std::make_shared<Audio>();
        o->rate = demucscpp::SUPPORTED_SAMPLE_RATE;
        o->frames = g.total;
        o->pcm.assign((size_t) g.total * 2, 0);
        o->ready = L->ready;
    }
    return L;
}

bool separateStemsLive(const std::string &onnxPath, const std::string &ctxPath, const std::string &libDir, const Audio &a,
                       LiveStems &live, const std::string outPaths[4], std::atomic<float> *progress,
                       std::atomic<bool> *cancel, std::string &err, std::string &info) {
    auto t0 = std::chrono::steady_clock::now();
    NpuNet net;
    if (!net.open(onnxPath, ctxPath, libDir)) { err = (net.cpu ? "CPU-ORT: " : "NPU: ") + net.err; return false; }
    auto t1 = std::chrono::steady_clock::now();
    const int R = demucscpp::SUPPORTED_SAMPLE_RATE;
    LiveGeom G(a);
    const int total = G.total, segN = G.segN, stride = G.stride, chunks = G.chunks;
    double step = a.rate / (double) R;
    Eigen::MatrixXf audio(2, total);
    for (int i = 0; i < total; i++) {
        float l, r;
        if (a.rate == R) a.at(i, l, r); else a.cubic(i * step, l, r);
        audio(0, i) = l;
        audio(1, i) = r;
    }
    Eigen::VectorXf mono = audio.colwise().mean();
    float refMean = mono.mean();
    float refStd = std::sqrt((mono.array() - refMean).square().sum() / std::max(1, (int) mono.size() - 1));
    if (refStd < 1e-8f) refStd = 1;
    audio = (audio.array() - refMean) / refStd;

    Eigen::VectorXf weight(segN);
    weight.setZero();
    weight.head(segN / 2) = Eigen::VectorXf::LinSpaced(segN / 2, 1, segN / 2);
    weight.tail(segN / 2) = weight.head(segN / 2).reverse();
    weight /= weight.maxCoeff();
    Segmenter sg(segN);
    auto lenOf = [&](int k) { return std::min(segN, total - k * stride); };
    auto compute = [&](int k, Eigen::Tensor3dXf &o) { return sg.apply(net, audio.block(0, (int64_t) k * stride, 2, lenOf(k)), o); };

    // a região r = [r*stride, (r+1)*stride) só depende das fatias r-1 e r (sobreposição de 25%)
    RegionReady &rd = *live.ready;
    Eigen::Tensor3dXf cache;
    int cacheIdx = -1, computed = 0;
    while (!rd.all()) {
        if (cancel && cancel->load()) { err = "cancelado"; return false; }
        int fr = (int) (live.focus.load() * (R / (double) std::max(1, live.mixRate)) / stride);
        fr = std::max(0, std::min(chunks - 1, fr));
        int r = -1;
        for (int j = 0; j < chunks; j++) {
            int c = (fr + j) % chunks;
            if (!rd.flags[c].load(std::memory_order_acquire)) { r = c; break; }
        }
        if (r < 0) break;
        Eigen::Tensor3dXf prev, cur;
        if (r > 0) {
            if (cacheIdx == r - 1) prev = std::move(cache);
            else { if (!compute(r - 1, prev)) { err = net.err; return false; } computed++; }
        }
        if (!compute(r, cur)) { err = net.err; return false; }
        computed++;
        int g0 = r * stride, g1 = std::min(total, (r + 1) * stride);
        int prevLen = r > 0 ? lenOf(r - 1) : 0;
        for (int s = 0; s < NSRC; s++) {
            int16_t *pcm = live.out[s]->pcm.data();
            for (int g = g0; g < g1; g++) {
                int lc = g - g0;
                float w1 = weight(lc), ws = w1;
                float v0 = w1 * cur(s, 0, lc), v1 = w1 * cur(s, 1, lc);
                if (r > 0) {
                    int lp = g - (r - 1) * stride;
                    if (lp < prevLen) {
                        float w0 = weight(lp);
                        v0 += w0 * prev(s, 0, lp);
                        v1 += w0 * prev(s, 1, lp);
                        ws += w0;
                    }
                }
                pcm[(size_t) g * 2] = (int16_t) lrintf(clampf(v0 / ws * refStd + refMean, -1.f, 1.f) * 32767.f);
                pcm[(size_t) g * 2 + 1] = (int16_t) lrintf(clampf(v1 / ws * refStd + refMean, -1.f, 1.f) * 32767.f);
            }
        }
        rd.set(r);
        cache = std::move(cur);
        cacheIdx = r;
        if (progress) progress->store(0.03f + 0.93f * rd.count.load() / chunks);
    }
    for (int s = 0; s < NSRC; s++)
        if (!savePcm(outPaths[s], *live.out[s])) { err = "não consegui salvar os stems"; return false; }
    if (progress) progress->store(1);
    auto t2 = std::chrono::steady_clock::now();
    char buf[200];
    snprintf(buf, sizeof buf, "%s progressivo: preparar %.1f s · separar %.1f s (%d regiões, %d fatias)",
             net.cpu ? "CPU-ORT" : "NPU", std::chrono::duration<double>(t1 - t0).count(),
             std::chrono::duration<double>(t2 - t1).count(), chunks, computed);
    info = buf;
    __android_log_print(ANDROID_LOG_INFO, "GrooveAI", "%s", buf);
    return true;
}

} // namespace groove
