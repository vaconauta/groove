// Efeitos de DJ sincronizados ao beat. Cada efeito tem liga/desliga e dois eixos (X, Y) de 0 a 1,
// que é exatamente o que o pad XY da tela controla. Vários podem estar ligados ao mesmo tempo
// (é assim que os pads de "build-up" combinam filtro + eco + ruído).
#pragma once

#include "common.hpp"

namespace groove {

enum FxType { FX_ECHO, FX_REVERB, FX_FLANGER, FX_PHASER, FX_FILTER, FX_CRUSH, FX_GATE, FX_NOISE, FX_COUNT };

/** Freeverb estéreo com tamanho e amortecimento ajustáveis. */
class Freeverb {
    struct Comb {
        std::vector<float> b;
        int p = 0;
        float store = 0;

        inline float run(float x, float fb, float damp) {
            float y = b[p];
            store = y * (1 - damp) + store * damp;
            b[p] = x + store * fb;
            if (++p == (int) b.size()) p = 0;
            return y;
        }
    };

    struct AllPass {
        std::vector<float> b;
        int p = 0;

        inline float run(float x) {
            float bo = b[p];
            b[p] = x + bo * 0.5f;
            if (++p == (int) b.size()) p = 0;
            return bo - x;
        }
    };

    Comb cl[8], cr[8];
    AllPass al[4], ar[4];

public:
    float room = 0.84f, damp = 0.3f;

    void init(int sr) {
        static const int combs[8] = {1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617};
        static const int aps[4] = {556, 441, 341, 225};
        float s = sr / 44100.f;
        for (int i = 0; i < 8; i++) {
            cl[i] = Comb();
            cr[i] = Comb();
            cl[i].b.assign((size_t) (combs[i] * s), 0.f);
            cr[i].b.assign((size_t) ((combs[i] + 23) * s), 0.f);
        }
        for (int i = 0; i < 4; i++) {
            al[i] = AllPass();
            ar[i] = AllPass();
            al[i].b.assign((size_t) (aps[i] * s), 0.f);
            ar[i].b.assign((size_t) ((aps[i] + 23) * s), 0.f);
        }
    }

    inline void run(float inL, float inR, float &oL, float &oR) {
        float in = (inL + inR) * 0.015f, l = 0, r = 0;
        for (int i = 0; i < 8; i++) {
            l += cl[i].run(in, room, damp);
            r += cr[i].run(in, room, damp);
        }
        for (int i = 0; i < 4; i++) {
            l = al[i].run(l);
            r = ar[i].run(r);
        }
        oL = l;
        oR = r;
    }
};

class FxUnit {
public:
    // controles (só o callback escreve, via comandos)
    bool on[FX_COUNT] = {};
    Smooth x[FX_COUNT], y[FX_COUNT], amt[FX_COUNT];

    void init(int sampleRate) {
        sr = sampleRate;
        for (int i = 0; i < FX_COUNT; i++) {
            x[i].init(0.5f, 30, sr);
            y[i].init(0.5f, 30, sr);
            amt[i].init(0, 12, sr);
        }
        echoBuf.assign((size_t) sr * 4 * 2, 0.f);
        echoW = 0;
        echoDelay.init(sr * 0.25f, 60, sr);
        flBuf.assign((size_t) (sr * 0.03) * 2, 0.f);
        flW = 0;
        verb.init(sr);
        for (auto &a : apL) a = 0;
        for (auto &a : apR) a = 0;
        crushHold = 0;
        crushL = crushR = 0;
        fL.reset(); fR.reset(); nf.reset();
    }

    void set(int type, bool o, float nx, float ny) {
        if (type < 0 || type >= FX_COUNT) return;
        on[type] = o;
        x[type].target = clampf(nx, 0, 1);
        y[type].target = clampf(ny, 0, 1);
        amt[type].target = o ? 1.f : 0.f;
    }

    void allOff() {
        for (int i = 0; i < FX_COUNT; i++) { on[i] = false; amt[i].target = 0; }
    }

    bool idle() const {
        for (int i = 0; i < FX_COUNT; i++) if (on[i] || amt[i].cur > 0.0005f) return false;
        return echoQuiet > sr * 4 && verbQuiet > sr * 6;
    }

    static float division(const float *divs, int n, float t) {
        int i = (int) lrintf(clampf(t, 0, 1) * (n - 1));
        return divs[i];
    }

    /**
     * beatSamples: duração de uma batida em amostras (do deck ou do master).
     * phase: posição em batidas no início do bloco (para gate/LFOs travados no beat).
     */
    void process(float *L, float *R, int n, float beatSamples, double phase) {
        if (idle()) { phaseLfo += n / std::max(1.f, beatSamples); return; }
        float beat = std::max(beatSamples, 1000.f);
        double ph = phase;
        double dph = 1.0 / beat;
        for (int i = 0; i < n; i++, ph += dph) {
            float l = L[i], r = R[i];
            float a;

            // FILTRO (X: <0,5 passa-baixas, >0,5 passa-altas; Y: ressonância)
            a = amt[FX_FILTER].next();
            float fx = x[FX_FILTER].next(), fy = y[FX_FILTER].next();
            if (a > 0.0005f) {
                float k = 2.f - 1.8f * fy, g, lp, bp, hp, l2, r2;
                if (fx < 0.5f) {
                    float t = fx / 0.5f; // 0 = fechado, 1 = aberto
                    g = Svf::gain(90.f * powf(220.f, t), sr);
                    fL.run(l, g, k, lp, bp, hp); l2 = lp;
                    fR.run(r, g, k, lp, bp, hp); r2 = lp;
                } else {
                    float t = (fx - 0.5f) / 0.5f;
                    g = Svf::gain(20.f * powf(400.f, t), sr);
                    fL.run(l, g, k, lp, bp, hp); l2 = hp;
                    fR.run(r, g, k, lp, bp, hp); r2 = hp;
                }
                l += (l2 - l) * a;
                r += (r2 - r) * a;
            }

            // BITCRUSHER (X: reduz a taxa; Y: menos bits)
            a = amt[FX_CRUSH].next();
            float cx = x[FX_CRUSH].next(), cy = y[FX_CRUSH].next();
            if (a > 0.0005f) {
                int hold = 1 + (int) (cx * cx * 40);
                if (++crushHold >= hold) {
                    crushHold = 0;
                    float bits = 16.f - cy * 13.f, q = powf(2.f, bits - 1);
                    crushL = roundf(l * q) / q;
                    crushR = roundf(r * q) / q;
                }
                l += (crushL - l) * a;
                r += (crushR - r) * a;
            }

            // GATE / TRANS (X: divisão; Y: profundidade) — corta no tempo da música
            a = amt[FX_GATE].next();
            float gx = x[FX_GATE].next(), gy = y[FX_GATE].next();
            if (a > 0.0005f) {
                static const float divs[] = {0.0625f, 0.125f, 0.25f, 0.5f, 1.f};
                float d = division(divs, 5, gx);
                double p = ph / d;
                float frac = (float) (p - floor(p));
                float open = frac < 0.5f ? 1.f : 0.f;
                gateEnv += (open - gateEnv) * 0.02f;
                float gain = 1.f - gy * (1.f - gateEnv);
                l *= 1.f + (gain - 1.f) * a;
                r *= 1.f + (gain - 1.f) * a;
            }

            // FLANGER (X: velocidade em batidas; Y: profundidade/realimentação)
            a = amt[FX_FLANGER].next();
            float flx = x[FX_FLANGER].next(), fly = y[FX_FLANGER].next();
            {
                int len = (int) flBuf.size() / 2;
                static const float divs[] = {0.5f, 1.f, 2.f, 4.f, 8.f};
                if (a > 0.0005f) {
                    float per = division(divs, 5, flx);
                    double lp = ph / per;
                    float lfo = 0.5f + 0.5f * sinf(TAU * (float) (lp - floor(lp)));
                    float dl = (0.0008f + 0.0055f * lfo * (0.3f + 0.7f * fly)) * sr;
                    float rp = flW - dl;
                    while (rp < 0) rp += len;
                    int i0 = (int) rp;
                    float t = rp - i0;
                    int i1 = (i0 + 1) % len;
                    float dL = flBuf[2 * i0] * (1 - t) + flBuf[2 * i1] * t;
                    float dR = flBuf[2 * i0 + 1] * (1 - t) + flBuf[2 * i1 + 1] * t;
                    float fb = 0.75f * fly;
                    flBuf[2 * flW] = l + dL * fb;
                    flBuf[2 * flW + 1] = r + dR * fb;
                    l += (0.5f * (l + dL) - l) * a * 1.4f;
                    r += (0.5f * (r + dR) - r) * a * 1.4f;
                } else {
                    flBuf[2 * flW] = l;
                    flBuf[2 * flW + 1] = r;
                }
                if (++flW >= len) flW = 0;
            }

            // PHASER (X: velocidade; Y: intensidade)
            a = amt[FX_PHASER].next();
            float phx = x[FX_PHASER].next(), phy = y[FX_PHASER].next();
            if (a > 0.0005f) {
                static const float divs[] = {0.5f, 1.f, 2.f, 4.f, 8.f};
                float per = division(divs, 5, phx);
                double lp = ph / per;
                float lfo = 0.5f + 0.5f * sinf(TAU * (float) (lp - floor(lp)));
                float f = 250.f * powf(14.f, lfo);
                float t = tanf(PI * f / sr), c = (t - 1) / (t + 1);
                float inL = l + phFbL * 0.7f * phy, inR = r + phFbR * 0.7f * phy;
                for (int s = 0; s < 6; s++) {
                    float yl = c * inL + apL[s]; apL[s] = inL - c * yl; inL = yl;
                    float yr = c * inR + apR[s]; apR[s] = inR - c * yr; inR = yr;
                }
                phFbL = inL;
                phFbR = inR;
                l += (0.5f * (l + inL) - l) * a * 1.3f;
                r += (0.5f * (r + inR) - r) * a * 1.3f;
            }

            // ECO (X: divisão da batida; Y: realimentação + volume). Rastro continua depois de soltar.
            a = amt[FX_ECHO].next();
            float ex = x[FX_ECHO].next(), ey = y[FX_ECHO].next();
            {
                static const float divs[] = {0.125f, 0.25f, 0.5f, 0.75f, 1.f, 2.f};
                echoDelay.target = std::min(division(divs, 6, ex) * beat, sr * 3.9f);
                float d = echoDelay.next();
                int len = (int) echoBuf.size() / 2;
                float rp = echoW - d;
                while (rp < 0) rp += len;
                int i0 = (int) rp;
                float t = rp - i0;
                int i1 = (i0 + 1) % len;
                float dL = echoBuf[2 * i0] * (1 - t) + echoBuf[2 * i1] * t;
                float dR = echoBuf[2 * i0 + 1] * (1 - t) + echoBuf[2 * i1 + 1] * t;
                float fb = 0.3f + 0.6f * ey;
                // passa-baixas no laço: cada repetição fica mais escura (som de fita)
                eLpL += (dL - eLpL) * 0.35f;
                eLpR += (dR - eLpR) * 0.35f;
                echoBuf[2 * echoW] = l * a + eLpL * fb;
                echoBuf[2 * echoW + 1] = r * a + eLpR * fb;
                if (++echoW >= len) echoW = 0;
                float wet = 0.55f + 0.45f * ey;
                l += dL * wet;
                r += dR * wet;
                echoQuiet = (fabsf(dL) + fabsf(dR) > 1e-4f || a > 0) ? 0 : echoQuiet + 1;
            }

            // REVERB (X: brilho; Y: tamanho + volume). Rastro continua depois de soltar.
            a = amt[FX_REVERB].next();
            float rx = x[FX_REVERB].next(), ry = y[FX_REVERB].next();
            {
                verb.room = 0.7f + 0.28f * ry;
                verb.damp = 0.6f - 0.5f * rx;
                float wl, wr;
                verb.run(l * a, r * a, wl, wr);
                float wet = 1.5f + 2.5f * ry;
                l += wl * wet;
                r += wr * wet;
                verbQuiet = (fabsf(wl) + fabsf(wr) > 1e-4f || a > 0) ? 0 : verbQuiet + 1;
            }

            // RUÍDO (X: frequência do filtro — suba para fazer "riser"; Y: volume)
            a = amt[FX_NOISE].next();
            float nx = x[FX_NOISE].next(), ny = y[FX_NOISE].next();
            if (a > 0.0005f) {
                float lp, bp, hp;
                nf.run(noise(), Svf::gain(200.f * powf(60.f, nx), sr), 0.8f, lp, bp, hp);
                float s = bp * ny * 0.35f * a;
                l += s;
                r += s;
            }

            L[i] = l;
            R[i] = r;
        }
    }

private:
    int sr = 48000;
    std::vector<float> echoBuf, flBuf;
    int echoW = 0, flW = 0, crushHold = 0;
    long echoQuiet = 1 << 30, verbQuiet = 1 << 30;
    Smooth echoDelay;
    float eLpL = 0, eLpR = 0, crushL = 0, crushR = 0, gateEnv = 1, phFbL = 0, phFbR = 0;
    float apL[6] = {}, apR[6] = {};
    double phaseLfo = 0;
    Svf fL, fR, nf;
    Freeverb verb;
};

} // namespace groove
