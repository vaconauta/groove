// Lab de IA: roda um modelo ONNX na CPU, na NPU (Hexagon, via Qualcomm QNN HTP) e na GPU (Adreno, via QNN GPU)
// e mede o tempo. O ONNX Runtime é carregado só quando usado (dlopen), para não pesar no resto do app.
#include <jni.h>
#include <dlfcn.h>
#include <android/log.h>

#include <chrono>
#include <cstdlib>
#include <random>
#include <string>
#include <vector>

#include "ai.hpp"

#define JNI(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_bruno_groove_Native_##name

namespace {

const OrtApi *api = nullptr;
OrtEnv *env = nullptr;
std::string loadErr;

bool ensureOrt() {
    if (api) return true;
    void *h = dlopen("libonnxruntime.so", RTLD_NOW | RTLD_LOCAL);
    if (!h) { loadErr = std::string("não carregou o ONNX Runtime: ") + dlerror(); return false; }
    using GetBase = const OrtApiBase *(*)();
    auto gb = (GetBase) dlsym(h, "OrtGetApiBase");
    if (!gb) { loadErr = "OrtGetApiBase ausente"; return false; }
    api = gb()->GetApi(ORT_API_VERSION);
    if (!api) { loadErr = "versão da API do ONNX Runtime incompatível"; return false; }
    if (OrtStatus *s = api->CreateEnv(ORT_LOGGING_LEVEL_WARNING, "groove", &env)) {
        loadErr = api->GetErrorMessage(s);
        api->ReleaseStatus(s);
        api = nullptr;
        return false;
    }
    return true;
}

double nowMs() {
    using namespace std::chrono;
    return duration<double, std::milli>(steady_clock::now().time_since_epoch()).count();
}

/** Ignora (e libera) um status de chamada opcional. */
void ign(OrtStatus *s) { if (s) api->ReleaseStatus(s); }

/** Converte OrtStatus em texto (e libera). */
bool fail(OrtStatus *s, std::string &err) {
    if (!s) return false;
    err = api->GetErrorMessage(s);
    api->ReleaseStatus(s);
    return true;
}

std::string bench(const std::vector<uint8_t> &model, const std::string &backend, const std::string &libDir, int runs) {
    if (!ensureOrt()) return "ERRO: " + loadErr;
    std::string err;
    OrtSessionOptions *so = nullptr;
    OrtSession *sess = nullptr;
    OrtMemoryInfo *mi = nullptr;
    OrtValue *in = nullptr;
    char *inName = nullptr, *outName = nullptr;
    OrtAllocator *alloc = nullptr;
    std::string res;
    double t0, tCreate, tFirst = 0, tSum = 0, tMin = 1e9;

    if (fail(api->CreateSessionOptions(&so), err)) goto done;
    ign(api->SetSessionGraphOptimizationLevel(so, ORT_ENABLE_ALL));
    if (backend == "cpu") {
        ign(api->SetIntraOpNumThreads(so, 4));
    } else {
        // NPU/GPU de verdade: proíbe cair para a CPU sem avisar
        ign(api->AddSessionConfigEntry(so, "session.disable_cpu_ep_fallback", "1"));
        std::vector<const char *> k, v;
        std::string be = libDir + (backend == "npu" ? "/libQnnHtp.so" : "/libQnnGpu.so");
        k.push_back("backend_path"); v.push_back(be.c_str());
        if (backend == "npu") {
            k.push_back("htp_performance_mode"); v.push_back("burst");
            k.push_back("enable_htp_fp16_precision"); v.push_back("1");
            k.push_back("htp_graph_finalization_optimization_mode"); v.push_back("3");
            k.push_back("htp_arch"); v.push_back("75");
        }
        if (fail(api->SessionOptionsAppendExecutionProvider(so, "QNN", k.data(), v.data(), k.size()), err)) goto done;
    }
    t0 = nowMs();
    if (fail(api->CreateSessionFromArray(env, model.data(), model.size(), so, &sess), err)) goto done;
    tCreate = nowMs() - t0;

    if (fail(api->GetAllocatorWithDefaultOptions(&alloc), err)) goto done;
    if (fail(api->SessionGetInputName(sess, 0, alloc, &inName), err)) goto done;
    if (fail(api->SessionGetOutputName(sess, 0, alloc, &outName), err)) goto done;
    {
        OrtTypeInfo *ti = nullptr;
        const OrtTensorTypeAndShapeInfo *tsi = nullptr;
        if (fail(api->SessionGetInputTypeInfo(sess, 0, &ti), err)) goto done;
        ign(api->CastTypeInfoToTensorInfo(ti, &tsi));
        size_t nd = 0;
        ign(api->GetDimensionsCount(tsi, &nd));
        std::vector<int64_t> shape(nd);
        ign(api->GetDimensions(tsi, shape.data(), nd));
        api->ReleaseTypeInfo(ti);
        size_t n = 1;
        for (auto &d : shape) { if (d <= 0) d = 1; n *= (size_t) d; }
        std::vector<float> data(n);
        std::mt19937 rng(7);
        std::normal_distribution<float> nd01(0.f, 1.f);
        for (auto &x : data) x = nd01(rng);
        if (fail(api->CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault, &mi), err)) goto done;
        if (fail(api->CreateTensorWithDataAsOrtValue(mi, data.data(), n * sizeof(float), shape.data(), shape.size(),
                                                    ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, &in), err)) goto done;
        for (int r = 0; r <= runs; r++) {
            OrtValue *out = nullptr;
            double a = nowMs();
            if (fail(api->Run(sess, nullptr, &inName, &in, 1, &outName, 1, &out), err)) goto done;
            double dt = nowMs() - a;
            api->ReleaseValue(out);
            if (r == 0) tFirst = dt;
            else { tSum += dt; if (dt < tMin) tMin = dt; }
        }
    }
    {
        char buf[256];
        snprintf(buf, sizeof buf, "OK|%.1f|%.1f|%.2f|%.2f", tCreate, tFirst, tSum / runs, tMin);
        res = buf;
    }
done:
    if (in) api->ReleaseValue(in);
    if (mi) api->ReleaseMemoryInfo(mi);
    if (alloc && inName) alloc->Free(alloc, inName);
    if (alloc && outName) alloc->Free(alloc, outName);
    if (sess) api->ReleaseSession(sess);
    if (so) api->ReleaseSessionOptions(so);
    if (res.empty()) res = "ERRO: " + err;
    __android_log_print(ANDROID_LOG_INFO, "GrooveAI", "%s: %s", backend.c_str(), res.c_str());
    return res;
}

} // namespace

namespace groove {
const OrtApi *ortApi(std::string &err) {
    if (!ensureOrt()) { err = loadErr; return nullptr; }
    return api;
}
OrtEnv *ortEnv() { return env; }
}

/** Mede o modelo (bytes ONNX) no backend "cpu", "npu" ou "gpu". "OK|criar ms|1ª ms|média ms|melhor ms" ou "ERRO: ...". */
JNI(jstring, aiBench)(JNIEnv *e, jclass, jbyteArray model, jstring backend, jstring libDir, jint runs) {
    std::vector<uint8_t> m(e->GetArrayLength(model));
    e->GetByteArrayRegion(model, 0, (jsize) m.size(), reinterpret_cast<jbyte *>(m.data()));
    const char *b = e->GetStringUTFChars(backend, nullptr), *l = e->GetStringUTFChars(libDir, nullptr);
    std::string r = bench(m, b, l, std::max(1, (int) runs));
    e->ReleaseStringUTFChars(backend, b);
    e->ReleaseStringUTFChars(libDir, l);
    return e->NewStringUTF(r.c_str());
}
