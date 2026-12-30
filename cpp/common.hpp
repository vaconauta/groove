// Peças compartilhadas do núcleo: fila de comandos sem trava, buffers de áudio e filtros.
#pragma once

#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <memory>
#include <vector>

#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "GrooveNative", __VA_ARGS__)

namespace groove {

constexpr float PI = 3.14159265358979f;
constexpr float TAU = 6.28318530717959f;

inline float clampf(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }
inline float dbToGain(float db) { return powf(10.f, db / 20.f); }

/** Comando UI → áudio. Campos genéricos; o significado depende do tipo. */
struct Cmd {
    int type = 0, a = 0, b = 0;
    float v = 0, w = 0;
    double d = 0;
};

/** Ponteiro ↔ double sem perder bits (ponteiros do Android podem ter tag no byte de cima). */
inline double ptrToD(const void *p) {
    double d;
    uintptr_t u = reinterpret_cast<uintptr_t>(p);
    static_assert(sizeof(d) == sizeof(u), "64 bits");
    memcpy(&d, &u, sizeof d);
    return d;
}

template<class T>
inline T *dToPtr(double d) {
    uintptr_t u;
    memcpy(&u, &d, sizeof u);
    return reinterpret_cast<T *>(u);
}

/** Fila SPSC sem trava (um produtor: thread de UI; um consumidor: callback de áudio). */
class Ring {
    static constexpr uint32_t N = 8192;
    Cmd buf[N];
    std::atomic<uint32_t> w{0}, r{0};

public:
    bool push(const Cmd &c) {
        uint32_t wi = w.load(std::memory_order_relaxed);
        if (wi - r.load(std::memory_order_acquire) >= N) return false;
        buf[wi % N] = c;
        w.store(wi + 1, std::memory_order_release);
        return true;
    }

    bool pop(Cmd &c) {
        uint32_t ri = r.load(std::memory_order_relaxed);
        if (ri == w.load(std::memory_order_acquire)) return false;
        c = buf[ri % N];
        r.store(ri + 1, std::memory_order_release);
        return true;
    }
};

/**
 * Stems progressivos: quais regiões (de tamanho fixo, em quadros do próprio áudio) já estão prontas.
 * A separação escreve uma região e só depois acende a bandeira; a thread de áudio só lê região acesa.
 */
struct RegionReady {
    int64_t region;
    int n;
    std::unique_ptr<std::atomic<uint8_t>[]> flags;
    std::atomic<int> count{0};

    RegionReady(int64_t reg, int cnt) : region(std::max<int64_t>(1, reg)), n(std::max(1, cnt)), flags(new std::atomic<uint8_t>[std::max(1, cnt)]) {
        for (int i = 0; i < n; i++) flags[i].store(0, std::memory_order_relaxed);
    }
    inline bool flag(double q) const {
        int64_t i = (int64_t) (q / (double) region);
        if (i < 0) i = 0;
        if (i >= n) i = n - 1;
        return flags[i].load(std::memory_order_acquire) != 0;
    }
    /** Pronto em q (e nos vizinhos que a interpolação cúbica lê). */
    inline bool at(double q) const { return flag(q - 2) && flag(q + 3); }
    void set(int i) {
        if (i < 0 || i >= n || flags[i].exchange(1, std::memory_order_acq_rel)) return;
        count.fetch_add(1, std::memory_order_acq_rel);
    }
    bool all() const { return count.load(std::memory_order_acquire) >= n; }
};

/** Áudio decodificado, estéreo intercalado em 16 bits (metade da memória de float). Imutável (fora os stems progressivos). */
struct Audio {
    std::vector<int16_t> pcm;
    int rate = 44100;
    int64_t frames = 0;
    std::shared_ptr<RegionReady> ready; // só nos stems progressivos: o que já foi escrito

    inline void at(int64_t i, float &l, float &r) const {
        if (i < 0 || i >= frames) { l = r = 0; return; }
        l = pcm[2 * i] * (1.f / 32768.f);
        r = pcm[2 * i + 1] * (1.f / 32768.f);
    }

    /** Leitura com interpolação cúbica (Hermite) na posição fracionária. */
    inline void cubic(double pos, float &l, float &r) const {
        int64_t i = (int64_t) floor(pos);
        float t = (float) (pos - (double) i);
        float l0, r0, l1, r1, l2, r2, l3, r3;
        at(i - 1, l0, r0); at(i, l1, r1); at(i + 1, l2, r2); at(i + 2, l3, r3);
        l = herm(l0, l1, l2, l3, t);
        r = herm(r0, r1, r2, r3, t);
    }

    static inline float herm(float y0, float y1, float y2, float y3, float t) {
        float c1 = 0.5f * (y2 - y0);
        float c2 = y0 - 2.5f * y1 + 2.f * y2 - 0.5f * y3;
        float c3 = 0.5f * (y3 - y0) + 1.5f * (y1 - y2);
        return ((c3 * t + c2) * t + c1) * t + y1;
    }
};

using AudioPtr = std::shared_ptr<const Audio>;

/** Áudio pronto para tocar na taxa do motor (float), usado por clipes e sampler. */
struct Buffer {
    std::vector<float> lr; // intercalado
    int64_t frames = 0;
};
using BufferPtr = std::shared_ptr<const Buffer>;

/** Parâmetro suavizado (evita "zíper" ao mexer em botões). */
struct Smooth {
    float cur = 0, target = 0, coef = 0.001f;

    void init(float v, float ms, int sr) {
        cur = target = v;
        coef = 1.f - expf(-1.f / (ms * 0.001f * sr));
    }

    inline float next() {
        cur += (target - cur) * coef;
        return cur;
    }
};

/** Biquad (RBJ), forma direta transposta II. */
struct Biquad {
    float b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0, z1 = 0, z2 = 0;

    inline float run(float x) {
        float y = b0 * x + z1;
        z1 = b1 * x - a1 * y + z2;
        z2 = b2 * x - a2 * y;
        return y;
    }

    void reset() { z1 = z2 = 0; }

    void set(float nb0, float nb1, float nb2, float a0, float na1, float na2) {
        b0 = nb0 / a0; b1 = nb1 / a0; b2 = nb2 / a0; a1 = na1 / a0; a2 = na2 / a0;
    }

    void lowpass(float f, float q, int sr) {
        float w = TAU * f / sr, c = cosf(w), al = sinf(w) / (2 * q);
        set((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + al, -2 * c, 1 - al);
    }

    void highpass(float f, float q, int sr) {
        float w = TAU * f / sr, c = cosf(w), al = sinf(w) / (2 * q);
        set((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + al, -2 * c, 1 - al);
    }

    void bandpass(float f, float q, int sr) {
        float w = TAU * f / sr, c = cosf(w), al = sinf(w) / (2 * q);
        set(al, 0, -al, 1 + al, -2 * c, 1 - al);
    }
};

/** Filtro de estado variável TPT (Zavalishin): estável com cutoff mudando a cada amostra. */
struct Svf {
    float ic1 = 0, ic2 = 0;

    inline void run(float x, float g, float k, float &lp, float &bp, float &hp) {
        float a1 = 1.f / (1.f + g * (g + k));
        float v3 = x - ic2;
        float v1 = a1 * ic1 + g * a1 * v3;
        float v2 = ic2 + g * v1;
        ic1 = 2 * v1 - ic1;
        ic2 = 2 * v2 - ic2;
        lp = v2; bp = v1; hp = x - k * v1 - v2;
    }

    void reset() { ic1 = ic2 = 0; }

    static inline float gain(float hz, int sr) {
        return tanf(PI * clampf(hz, 10.f, sr * 0.45f) / sr);
    }
};

/** Medidor de pico com queda (VU). */
struct Peak {
    float v = 0;
    inline void feed(float x) { x = fabsf(x); if (x > v) v = x; }
    float take(float fall) { float r = v; v *= fall; return r; }
};

/**
 * Lixeira sem trava: a thread de áudio nunca libera memória (free pode travar por milissegundos);
 * ela entrega ponteiros velhos aqui e a thread de UI apaga quando passar por collect().
 */
class Garbage {
    struct Item {
        void *p;
        void (*del)(void *);
    };
    static constexpr uint32_t N = 1024;
    Item buf[N];
    std::atomic<uint32_t> w{0}, r{0};

public:
    template<class T>
    static void deleter(void *p) { delete static_cast<T *>(p); }

    template<class T>
    void push(T *p) {
        if (!p) return;
        uint32_t wi = w.load(std::memory_order_relaxed);
        if (wi - r.load(std::memory_order_acquire) >= N) return; // cheia: vaza (nunca acontece na prática)
        buf[wi % N] = {p, &deleter<T>};
        w.store(wi + 1, std::memory_order_release);
    }

    void collect() {
        uint32_t ri = r.load(std::memory_order_relaxed);
        while (ri != w.load(std::memory_order_acquire)) {
            Item it = buf[ri % N];
            it.del(it.p);
            r.store(++ri, std::memory_order_release);
        }
    }
};

inline uint32_t &noiseSeed() {
    static uint32_t s = 0x9E3779B9u;
    return s;
}

/** Ruído branco em [-1, 1). */
inline float noise() {
    uint32_t &s = noiseSeed();
    s = s * 1664525u + 1013904223u;
    return (int32_t) s * (1.f / 2147483648.f);
}

} // namespace groove
