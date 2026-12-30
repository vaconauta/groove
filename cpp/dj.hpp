// DJ: dois decks estilo CDJ, mixer de 2 canais, efeitos e sampler.
// Tudo aqui roda no callback de áudio; a UI fala por comandos (Dj::apply) e lê o estado por atômicos.
#pragma once

#include "common.hpp"
#include "fx.hpp"
#include "signalsmith-stretch.h"

namespace groove {

constexpr int DJ_BLOCK = 512;   // o callback é fatiado em pedaços deste tamanho
constexpr int STEMS = 4;        // bateria, baixo, outros, voz (ordem do Demucs)

/** O que um deck toca: a música e, se já separados, os 4 stems. */
struct TrackData {
    AudioPtr mix;
    AudioPtr stems[STEMS];
    bool hasStems = false;
    bool keepState = false;  // true: só troca o áudio (ex.: stems chegaram) e mantém posição/play
    double stemRatio = 1;    // quadros do stem por quadro da música (stems saem a 44,1 kHz)
    std::shared_ptr<RegionReady> live; // stems progressivos: onde ainda não ficou pronto, toca a mistura
    double startPos = 0;
};

/** Grade de um deck: BPM médio + tempo 1; com beats preenchido, a grade segue batida por batida (banda ao vivo). */
struct BeatMap {
    double bpm = 0, first = 0;
    std::vector<double> beats; // quadros da fonte, crescente
    int down = 0;              // índice de um tempo 1 em beats
};

enum DjCmd {
    D_PLAY = 100, D_CUE, D_SEEK, D_JUMP, D_TEMPO, D_KEYLOCK, D_KEYSHIFT, D_NUDGE, D_SCRATCH, D_SYNC, D_GRID,
    D_LOOP_BEATS, D_LOOP_IN, D_LOOP_OUT, D_LOOP_EXIT, D_RELOOP, D_LOOP_SCALE, D_LOOP_SET, D_ROLL, D_BEATJUMP,
    D_SLIP, D_BRAKE, D_SPINBACK, D_STEM, D_QUANTIZE, D_CUEPOINT, D_EJECT, D_BEATMAP, D_ARM,
    M_TRIM = 150, M_EQ, M_FILTER, M_FADER, M_XFADER, M_XFCURVE, M_CUE, M_CUEMIX, M_SPLIT, M_FX, M_FX_OFF,
    S_TRIGGER = 180, S_STOP, S_VOLUME, S_SET
};

class Deck {
public:
    int sr = 48000;
    TrackData *track = nullptr;
    std::atomic<TrackData *> pending{nullptr};

    // transporte
    bool playing = false, cuePreview = false, ended = false;
    double pos = 0, cuePoint = 0;
    double tempo = 1.0;        // fader de pitch (1 = original)
    float nudge = 0;           // empurrão temporário (jog / botões de bend)
    bool keylock = false;
    float keyShift = 0;        // semitons (mixagem harmônica)

    // grade
    double bpm = 0, firstBeat = 0;
    BeatMap *map = nullptr;    // grade dinâmica (nullptr ou sem batidas = grade fixa)

    // loop / roll / slip
    bool loopOn = false, rolling = false, slip = false, slipActive = false;
    double loopIn = 0, loopOut = 0, rollIn = 0, rollOut = 0, slipPos = 0;

    // scratch / freio / spinback
    bool touching = false;
    double scratchRate = 0;
    int special = 0;           // 0 nada, 1 freio, 2 spinback
    double specialRate = 0, specialStep = 0;

    // sync
    bool sync = false;
    double syncCorr = 0;
    uint32_t syncSeq = 0;      // ordem em que o sync foi ligado (com os dois em sync, o último segue o primeiro)

    // armado: começa a tocar sozinho quando o outro deck chegar à fase armPhase (entrada na frase certa)
    bool armed = false;
    double armPos = 0, armPhase = 0;

    float stemGain[STEMS] = {1, 1, 1, 1};
    Smooth stemSm[STEMS];
    double curRate = 0;        // taxa efetiva suavizada (1 = velocidade normal)

    void init(int sampleRate) {
        sr = sampleRate;
        for (auto &s : stemSm) s.init(1, 15, sr);
        // splitComputation: espalha as FFTs pelos callbacks (sem isso o key lock estourava o callback: 8 falhas/min
        // medidas no S24 contra 0 sem key lock); custa ~30 ms a mais de atraso interno, já compensado nas buscas
        stretch.presetDefault(2, (float) sr, true);
        inL.assign(DJ_BLOCK * 4 + 64, 0.f);
        inR.assign(DJ_BLOCK * 4 + 64, 0.f);
        seekL.assign(stretch.seekLength() + 64, 0.f);
        seekR.assign(stretch.seekLength() + 64, 0.f);
        int osl = stretch.outputSeekLength(4.0f) + 64;
        if ((int) seekL.size() < osl) { seekL.assign(osl, 0.f); seekR.assign(osl, 0.f); }
        stretchActive = false;
    }

    bool loaded() const { return track && track->mix; }
    double srcRate() const { return loaded() ? track->mix->rate : sr; }
    int64_t frames() const { return loaded() ? track->mix->frames : 0; }
    double ratio() const { return srcRate() / sr; }       // passo na fonte por amostra de saída, a 1x
    double beatLen() const { return bpm > 0 ? 60.0 / bpm * srcRate() : 0; }
    bool dyn() const { return map && map->beats.size() >= 8; }

    /** Índice fracionário da batida em p (grade dinâmica; extrapola antes da primeira e depois da última). */
    double beatIndex(double p) const {
        const std::vector<double> &b = map->beats;
        size_t n = b.size();
        if (p <= b[0]) return (p - b[0]) / (b[1] - b[0]);
        if (p >= b[n - 1]) return (n - 1) + (p - b[n - 1]) / (b[n - 1] - b[n - 2]);
        size_t i = (size_t) (std::upper_bound(b.begin(), b.end(), p) - b.begin()) - 1;
        return i + (p - b[i]) / (b[i + 1] - b[i]);
    }

    double indexPos(double x) const {
        const std::vector<double> &b = map->beats;
        size_t n = b.size();
        if (x <= 0) return b[0] + x * (b[1] - b[0]);
        if (x >= n - 1) return b[n - 1] + (x - (n - 1)) * (b[n - 1] - b[n - 2]);
        size_t i = (size_t) x;
        return b[i] + (x - i) * (b[i + 1] - b[i]);
    }

    /** Fase em batidas (0 = um tempo 1; inteiro = em cima da batida). */
    double phase(double p) const {
        if (bpm <= 0) return 0;
        return dyn() ? beatIndex(p) - map->down : (p - firstBeat) / beatLen();
    }

    /** Inverso de phase: onde cai a fase ph. */
    double posAt(double ph) const {
        if (bpm <= 0) return 0;
        return dyn() ? indexPos(ph + map->down) : firstBeat + ph * beatLen();
    }

    /** Duração da batida em p (na grade dinâmica, média de ±4 batidas para não tremer). */
    double beatLenAt(double p) const {
        if (!dyn()) return beatLen();
        const std::vector<double> &b = map->beats;
        int n = (int) b.size();
        int i = std::max(0, std::min(n - 1, (int) floor(beatIndex(p))));
        int a = std::max(0, i - 4), z = std::min(n - 1, i + 4);
        return (b[z] - b[a]) / std::max(1, z - a);
    }

    double localBpm(double p) const { return bpm > 0 ? 60.0 * srcRate() / beatLenAt(p) : 0; }
    double effBpm() const { return localBpm(pos) * tempo; }

    /** Posição alinhada à grade: arredonda para a batida (ou divisão) mais próxima. */
    double quantize(double p, double beats = 1.0) const {
        if (bpm <= 0) return p;
        return posAt(round(phase(p) / beats) * beats);
    }

    double floorGrid(double p, double beats) const {
        if (bpm <= 0) return p;
        return posAt(floor(phase(p) / beats + 1e-6) * beats);
    }

    /** Posição n batidas adiante (ou atrás) de p, seguindo a grade. */
    double beatsFrom(double p, double n) const {
        if (bpm <= 0) return p + srcRate() * 0.5 * n;
        return posAt(phase(p) + n);
    }

    /** Pula para p. Com key lock ativo, avisa o esticador para não estalar. */
    void jumpTo(double p) {
        pos = std::max(0.0, std::min(p, (double) frames() - 1));
        ended = false;
        needReseek = true;
    }

    void swapIn() {
        TrackData *nt = pending.exchange(nullptr);
        if (!nt) return;
        TrackData *old = track;
        track = nt;
        if (old) garbage->push(old);
        if (!nt->keepState) {
            playing = cuePreview = ended = false;
            pos = cuePoint = nt->startPos;
            loopOn = rolling = slipActive = false;
            special = 0;
            touching = false;
            curRate = 0;
            stretchActive = false;
            for (int i = 0; i < STEMS; i++) stemGain[i] = 1;
        } else needReseek = true;
    }

    // ───────────── leitura da fonte (mix ou stems com ganho) ─────────────

    inline void read(double p, float &l, float &r) {
        double q = p * track->stemRatio;
        if (track->hasStems && (!track->live || track->live->at(q))) {
            l = r = 0;
            for (int s = 0; s < STEMS; s++) {
                float g = stemSm[s].cur;
                if (g < 0.0005f || !track->stems[s]) continue;
                float sl, sr2;
                track->stems[s]->cubic(q, sl, sr2);
                l += sl * g;
                r += sr2 * g;
            }
        } else track->mix->cubic(p, l, r);
    }

    inline double wrapLoop(double p, double step) const {
        if (step > 0) {
            if (rolling && p >= rollOut) p -= (rollOut - rollIn);
            else if (loopOn && p >= loopOut && p - step < loopOut + 1) p -= (loopOut - loopIn);
        }
        return p;
    }

    // ───────────── render ─────────────

    void render(float *L, float *R, int n, Garbage *g) {
        garbage = g;
        swapIn();
        if (!loaded()) {
            memset(L, 0, sizeof(float) * n);
            memset(R, 0, sizeof(float) * n);
            curRate = 0;
            return;
        }
        for (int s = 0; s < STEMS; s++) stemSm[s].target = stemGain[s];

        // alvo da taxa
        double target;
        if (touching) target = scratchRate;
        else if (special) target = specialRate;
        else if (playing) target = tempo * (1.0 + nudge) + syncCorr;
        else target = 0;

        bool stretchPath = (keylock || fabsf(keyShift) > 0.01f) && !touching && !special && playing && !cuePreview
                           && target > 0.3 && target < 2.5;
        if (stretchPath) renderStretch(L, R, n, target);
        else {
            stretchActive = false;
            renderDirect(L, R, n, target);
        }

        // slip: a "posição fantasma" anda como se nada tivesse acontecido
        if (slipActive && playing) slipPos += tempo * ratio() * n;

        // freio e spinback
        if (special == 1) {
            specialRate -= specialStep * n;
            if (specialRate <= 0) endSpecial(false);
        } else if (special == 2) {
            specialRate += specialStep * n;
            if (specialRate >= 0) endSpecial(true);
        }

        if (pos >= frames() - 1) {
            pos = frames() - 1;
            playing = false;
            ended = true;
        }
    }

    void endSpecial(bool resume) {
        special = 0;
        specialRate = 0;
        if (slipActive || resume) {
            jumpTo(slipActive ? slipPos : pos);
            slipActive = false;
            playing = true;
        } else playing = false;
    }

private:
    Garbage *garbage = nullptr;
    signalsmith::stretch::SignalsmithStretch<float> stretch;
    bool stretchActive = false, needReseek = false;
    double feedPos = 0, inAcc = 0;
    float lastShift = 0;
    std::vector<float> inL, inR, seekL, seekR;

    void renderDirect(float *L, float *R, int n, double target) {
        double k = touching ? 0.02 : (special ? 1.0 : 0.012);
        double ra = ratio();
        for (int i = 0; i < n; i++) {
            for (int s = 0; s < STEMS; s++) stemSm[s].next();
            curRate += (target - curRate) * k;
            double step = curRate * ra;
            float l, r;
            read(pos, l, r);
            // prato parado = silêncio (senão a mesma amostra repetida vira um "DC" constante)
            float mg = clampf((float) fabs(curRate) * 40.f, 0.f, 1.f);
            L[i] = l * mg;
            R[i] = r * mg;
            pos = wrapLoop(pos + step, step);
            if (pos < 0) pos = 0;
        }
        needReseek = true;
    }

    /** Lê count amostras "na taxa do motor" a partir de fp (com loop), avançando fp. */
    void feed(float *l, float *r, int count, double &fp) {
        double ra = ratio();
        for (int i = 0; i < count; i++) {
            read(fp, l[i], r[i]);
            fp = wrapLoop(fp + ra, ra);
        }
    }

    void renderStretch(float *L, float *R, int n, double target) {
        double ra = ratio();
        curRate = target; // no key lock a taxa já chega suave pelo fader
        if (fabsf(keyShift - lastShift) > 0.001f || !stretchActive) {
            stretch.setTransposeSemitones(keyShift);
            lastShift = keyShift;
        }
        if (!stretchActive) {
            // começa alinhado: o próximo áudio que sai é exatamente `pos`
            int len = stretch.outputSeekLength((float) curRate);
            len = std::min<int>(len, (int) seekL.size());
            double fp = pos;
            feed(seekL.data(), seekR.data(), len, fp);
            float *ins[2] = {seekL.data(), seekR.data()};
            stretch.outputSeek(ins, len);
            feedPos = fp;
            inAcc = 0;
            stretchActive = true;
            needReseek = false;
        } else if (needReseek) {
            // pulo (hot cue, beat jump...): pré-carrega a nova posição sem cortar a saída
            int len = std::min<int>(stretch.seekLength(), (int) seekL.size());
            double lead = (stretch.inputLatency() + stretch.outputLatency() * curRate) * ra;
            double fp = pos + lead - len * ra;
            feed(seekL.data(), seekR.data(), len, fp);
            float *ins[2] = {seekL.data(), seekR.data()};
            stretch.seek(ins, len, curRate);
            feedPos = fp;
            needReseek = false;
        }
        inAcc += n * curRate;
        int count = (int) inAcc;
        inAcc -= count;
        count = std::min<int>(count, (int) inL.size());
        feed(inL.data(), inR.data(), count, feedPos);
        float *ins[2] = {inL.data(), inR.data()};
        float *outs[2] = {L, R};
        stretch.process(ins, count, outs, n);
        for (int s = 0; s < STEMS; s++) for (int i = 0; i < n; i++) stemSm[s].next();
        double adv = n * curRate * ra;
        pos = wrapLoop(pos + adv, adv);
    }
};

/** Canal do mixer: trim, EQ isolador de 3 bandas (Linkwitz-Riley), filtro de um botão, fader, VU. */
class Channel {
public:
    Smooth trim, eq[3], fader, filt;
    bool cue = false;
    Peak vuL, vuR;

    void init(int sampleRate) {
        sr = sampleRate;
        trim.init(1, 20, sr);
        for (auto &e : eq) e.init(1, 20, sr);
        fader.init(1, 15, sr);
        filt.init(0, 25, sr);
        for (int c = 0; c < 2; c++) {
            for (int k = 0; k < 2; k++) {
                lo1[c][k].lowpass(250, 0.7071f, sr);
                hi1[c][k].highpass(250, 0.7071f, sr);
                lo2[c][k].lowpass(2500, 0.7071f, sr);
                hi2[c][k].highpass(2500, 0.7071f, sr);
            }
        }
    }

    /** Knob de EQ 0..1: 0 = corta (kill), 0,5 = neutro, 1 = +6 dB. */
    static float eqGain(float v) {
        if (v < 0.5f) { float t = v / 0.5f; return t * t; }
        return dbToGain((v - 0.5f) / 0.5f * 6.f);
    }

    /** Processa no lugar; devolve o sinal pré-fader em preL/preR (para o fone). */
    void process(float *L, float *R, float *preL, float *preR, int n) {
        for (int i = 0; i < n; i++) {
            float t = trim.next(), gl = eq[0].next(), gm = eq[1].next(), gh = eq[2].next();
            float f = filt.next(), fd = fader.next();
            float x[2] = {L[i] * t, R[i] * t};
            for (int c = 0; c < 2; c++) {
                float low = lo1[c][1].run(lo1[c][0].run(x[c]));
                float rest = hi1[c][1].run(hi1[c][0].run(x[c]));
                float mid = lo2[c][1].run(lo2[c][0].run(rest));
                float high = hi2[c][1].run(hi2[c][0].run(rest));
                float y = low * gl + mid * gm + high * gh;
                // filtro: centro desligado; esquerda passa-baixas, direita passa-altas
                float af = fabsf(f);
                if (af > 0.02f) {
                    float lp, bp, hp, g;
                    if (f < 0) {
                        g = Svf::gain(20000.f * powf(0.0045f, af), sr);
                        flt[c].run(y, g, 1.1f, lp, bp, hp);
                        y = lp;
                    } else {
                        g = Svf::gain(20.f * powf(300.f, af), sr);
                        flt[c].run(y, g, 1.1f, lp, bp, hp);
                        y = hp;
                    }
                } else flt[c].reset();
                x[c] = y;
            }
            preL[i] = x[0];
            preR[i] = x[1];
            float curve = fd * fd * (3 - 2 * fd);
            L[i] = x[0] * curve;
            R[i] = x[1] * curve;
            vuL.feed(L[i]);
            vuR.feed(R[i]);
        }
    }

private:
    int sr = 48000;
    Biquad lo1[2][2], hi1[2][2], lo2[2][2], hi2[2][2];
    Svf flt[2];
};

/** Sampler: 8 pads de disparo único (air horn, sirene, bateria do SoundFont, trechos de música...). */
class Sampler {
public:
    static constexpr int PADS = 8;
    Buffer *pads[PADS] = {};
    float volume = 0.8f;

    void trigger(int i) {
        if (i < 0 || i >= PADS || !pads[i]) return;
        pos[i] = 0;
        active[i] = true;
    }

    void stop(int i) {
        if (i >= 0 && i < PADS) active[i] = false;
    }

    void set(int i, Buffer *b, Garbage *g) {
        if (i < 0 || i >= PADS) { g->push(b); return; }
        g->push(pads[i]);
        pads[i] = b;
        active[i] = false;
    }

    bool playing(int i) const { return i >= 0 && i < PADS && active[i]; }

    void mix(float *L, float *R, int n) {
        for (int p = 0; p < PADS; p++) {
            if (!active[p] || !pads[p]) continue;
            const Buffer *b = pads[p];
            for (int i = 0; i < n; i++, pos[p]++) {
                if (pos[p] >= b->frames) { active[p] = false; break; }
                L[i] += b->lr[2 * pos[p]] * volume;
                R[i] += b->lr[2 * pos[p] + 1] * volume;
            }
        }
    }

private:
    int64_t pos[PADS] = {};
    bool active[PADS] = {};
};

/** Estado lido pela UI a ~60 fps (atômicos: sem trava, sem rasgar valores). */
struct DeckView {
    std::atomic<double> pos{0}, loopIn{0}, loopOut{0}, slipPos{0}, cuePoint{0};
    std::atomic<float> rate{0}, vuL{0}, vuR{0};
    std::atomic<int> flags{0};
};

class Dj {
public:
    Deck deck[2];
    Channel ch[2];
    FxUnit fx[3];          // deck A, deck B, master
    Sampler sampler;
    float xf = 0.5f, cueMix = 0.5f;
    int xfCurve = 0;       // 0 suave, 1 corte (scratch), 2 potência constante
    bool split = false, quantizeOn = true;
    Smooth xfs;
    DeckView view[2];
    std::atomic<float> masterVuL{0}, masterVuR{0};
    std::atomic<int> samplerMask{0};
    std::atomic<bool> active{false};   // tem algo carregado? (economiza CPU quando o DJ não está em uso)

    void init(int sr) {
        this->sr = sr;
        for (auto &d : deck) d.init(sr);
        for (auto &c : ch) c.init(sr);
        for (auto &f : fx) f.init(sr);
        xfs.init(xf, 10, sr);
        bufL.assign(DJ_BLOCK, 0); bufR.assign(DJ_BLOCK, 0);
        preL.assign(DJ_BLOCK, 0); preR.assign(DJ_BLOCK, 0);
    }

    static double wrapU(double e, double u) { return e - u * floor(e / u + 0.5); }

    /** Quem este deck segue: o outro, se tiver grade (tocando ou não). Com os dois em sync, o último segue o primeiro. */
    int masterOf(int d) const {
        int o = 1 - d;
        const Deck &k = deck[o];
        if (!k.loaded() || k.bpm <= 0) return -1;
        if (k.sync && deck[d].sync && k.syncSeq > deck[d].syncSeq) return -1;
        return o;
    }

    /** Multiplicador meio-tempo/tempo-dobrado: meu BPM × m ≈ BPM do mestre (85 casa com 170 sem dobrar a velocidade). */
    static double syncMult(double mine, double master) {
        double r = master / mine;
        if (r > 1.41421356) return 2;
        if (r < 0.70710678) return 0.5;
        return 1;
    }

    double multOf(int d, int m) const { return syncMult(deck[d].bpm, deck[m].bpm * deck[m].tempo); }

    /**
     * Erro de fase em batidas DESTE deck até casar com o mestre, dobrado na unidade (1 = batida, 4 = compasso).
     * No meio-tempo a unidade conta na batida mais longa, para o tempo 1 de um cair no tempo 1 do outro.
     */
    double phaseErr(int d, int m, double unitBeats) const {
        const Deck &me = deck[d], &ms = deck[m];
        double mult = multOf(d, m);
        double target = ms.phase(ms.pos) / mult;
        return wrapU(target - me.phase(me.pos), unitBeats * std::max(1.0, 1.0 / mult));
    }

    /** O canal está saindo no master? (fader e crossfader) */
    bool audible(int d) const { return ch[d].fader.target * xfGain(d, xfs.target) > 0.15f; }

    /** Sync: casa o andamento (mesmo com o mestre parado) e, com os dois tocando, alinha a fase. */
    void syncNow(int d, bool barAlign) {
        int m = masterOf(d);
        Deck &me = deck[d];
        if (m < 0 || me.bpm <= 0) return;
        Deck &ms = deck[m];
        me.tempo = std::max(0.05, ms.effBpm() / (me.localBpm(me.pos) * multOf(d, m)));
        if (ms.playing && me.loaded()) {
            double e = phaseErr(d, m, barAlign ? 4 : 1);
            me.jumpTo(me.posAt(me.phase(me.pos) + e));
        }
    }

    void apply(const Cmd &c, Garbage *g) {
        int d = c.a & 1;
        Deck &k = deck[d];
        switch (c.type) {
            case D_PLAY:
                if (!k.loaded()) break;
                k.cuePreview = false;
                if (c.b) {
                    if (k.ended) { k.jumpTo(k.cuePoint); }
                    k.playing = true;
                    if (k.sync) syncNow(d, false);
                } else k.playing = false;
                break;
            case D_CUE: // comportamento CDJ
                if (!k.loaded()) break;
                if (c.b) { // apertou
                    if (k.playing && !k.cuePreview) { k.playing = false; k.jumpTo(k.cuePoint); }
                    else if (fabs(k.pos - k.cuePoint) > k.srcRate() * 0.02) {
                        k.cuePoint = quantizeOn && k.bpm > 0 ? k.quantize(k.pos) : k.pos;
                        k.jumpTo(k.cuePoint);
                    } else { k.cuePreview = true; k.playing = true; }
                } else if (k.cuePreview) { // soltou durante a prévia
                    k.cuePreview = false;
                    k.playing = false;
                    k.jumpTo(k.cuePoint);
                }
                break;
            case D_CUEPOINT: k.cuePoint = c.d; break;
            case D_SEEK: k.jumpTo(c.d); break;
            case D_JUMP: { // hot cue: com quantize, preserva a fase (cai no tempo certo)
                double t = c.d;
                if (quantizeOn && k.bpm > 0 && k.playing) {
                    double ph = k.phase(k.pos);
                    t = k.posAt(k.phase(t) + (ph - floor(ph)));
                }
                k.jumpTo(t);
                if (c.b) { k.playing = true; k.cuePreview = false; }
                break;
            }
            case D_TEMPO: k.tempo = std::max(0.05, c.d); break;
            case D_KEYLOCK: k.keylock = c.b != 0; break;
            case D_KEYSHIFT: k.keyShift = c.v; break;
            case D_NUDGE: k.nudge = c.v; break;
            case D_SCRATCH:
                if (c.b && !k.touching) { // encostou no prato
                    k.touching = true;
                    if (k.slip && k.playing) { k.slipActive = true; k.slipPos = k.pos; }
                } else if (!c.b && k.touching) {
                    k.touching = false;
                    if (k.slipActive) { k.jumpTo(k.slipPos); k.slipActive = false; }
                }
                k.scratchRate = c.v;
                break;
            case D_SYNC:
                k.sync = c.b != 0;
                if (k.sync) {
                    k.syncSeq = ++syncCounter;
                    // no fone (canal fechado) dá para pular até 2 batidas: alinha o compasso inteiro
                    syncNow(d, k.playing && !audible(d));
                } else k.syncCorr = 0;
                break;
            case D_GRID:
                k.bpm = c.v; k.firstBeat = c.d;
                g->push(k.map);
                k.map = nullptr;
                break;
            case D_BEATMAP: {
                auto *m = dToPtr<BeatMap>(c.d);
                if (!m) break;
                k.bpm = m->bpm;
                k.firstBeat = m->first;
                g->push(k.map);
                k.map = m;
                break;
            }
            case D_LOOP_BEATS: {
                if (!k.loaded()) break;
                double start = k.bpm > 0 ? (quantizeOn ? k.floorGrid(k.pos, std::min(1.0, (double) c.v)) : k.pos) : k.pos;
                k.loopIn = start;
                k.loopOut = k.beatsFrom(start, c.v);
                k.loopOn = true;
                break;
            }
            case D_LOOP_IN: k.loopIn = quantizeOn ? k.quantize(k.pos, 0.25) : k.pos; k.loopOn = false; break;
            case D_LOOP_OUT: {
                double o = quantizeOn ? k.quantize(k.pos, 0.25) : k.pos;
                if (o > k.loopIn + k.srcRate() * 0.01) { k.loopOut = o; k.loopOn = true; k.jumpTo(k.loopIn + (k.pos - o)); }
                break;
            }
            case D_LOOP_EXIT: k.loopOn = false; break;
            case D_RELOOP:
                if (k.loopOut > k.loopIn) { k.loopOn = true; k.jumpTo(k.loopIn); }
                break;
            case D_LOOP_SCALE: // ×2 ou ÷2
                if (k.loopOut > k.loopIn) {
                    double len = (k.loopOut - k.loopIn) * c.v;
                    if (len > k.srcRate() * 0.005) {
                        k.loopOut = k.loopIn + len;
                        if (k.pos >= k.loopOut) k.jumpTo(k.loopIn + fmod(k.pos - k.loopIn, len));
                    }
                }
                break;
            case D_LOOP_SET: k.loopIn = c.d; k.loopOut = c.w; k.loopOn = c.b != 0; if (k.loopOn) k.jumpTo(c.d); break;
            case D_ROLL:
                if (c.v > 0) {
                    if (!k.loaded() || !k.playing) break;
                    if (!k.rolling) { k.slipActive = true; k.slipPos = k.pos; }
                    k.rollIn = k.bpm > 0 ? k.floorGrid(k.pos, c.v) : k.pos;
                    k.rollOut = k.beatsFrom(k.rollIn, c.v);
                    k.rolling = true;
                } else if (k.rolling) {
                    k.rolling = false;
                    if (k.slipActive) { k.jumpTo(k.slipPos); k.slipActive = false; }
                }
                break;
            case D_BEATJUMP: {
                if (!k.loaded()) break;
                if (k.loopOn) { k.loopIn = k.beatsFrom(k.loopIn, c.v); k.loopOut = k.beatsFrom(k.loopOut, c.v); }
                k.jumpTo(k.beatsFrom(k.pos, c.v));
                break;
            }
            case D_SLIP:
                k.slip = c.b != 0;
                if (!k.slip && k.slipActive) { k.jumpTo(k.slipPos); k.slipActive = false; }
                break;
            case D_BRAKE: { // vinil desligando: para em c.v batidas
                if (!k.playing || k.special) break;
                double secs = std::max(0.15, (k.bpm > 0 ? 60.0 / k.effBpm() : 0.5) * c.v);
                k.special = 1;
                k.specialRate = k.curRate > 0 ? k.curRate : k.tempo;
                k.specialStep = k.specialRate / (secs * sr);
                if (k.slip) { k.slipActive = true; k.slipPos = k.pos; }
                break;
            }
            case D_SPINBACK: { // puxa o vinil para trás e volta no tempo certo
                if (!k.playing || k.special) break;
                k.special = 2;
                k.specialRate = -3.5;
                k.specialStep = 3.5 / (std::max(0.3, (double) c.v) * sr);
                k.slipActive = true;
                k.slipPos = k.pos;
                break;
            }
            case D_STEM: if (c.b >= 0 && c.b < STEMS) k.stemGain[c.b] = c.v; break;
            case D_QUANTIZE: quantizeOn = c.b != 0; break;
            case D_ARM: // b=1 arma (d = posição de entrada, v = fase do outro deck), b=0 desarma
                k.armed = c.b != 0 && k.loaded();
                k.armPos = c.d;
                k.armPhase = c.v;
                break;
            case D_EJECT:
                k.armed = false;
                garbageLater(g, k.track);
                k.track = nullptr;
                k.playing = k.cuePreview = false;
                break;

            case M_TRIM: ch[d].trim.target = dbToGain(c.v); break;
            case M_EQ: if (c.b >= 0 && c.b < 3) ch[d].eq[c.b].target = Channel::eqGain(c.v); break;
            case M_FILTER: ch[d].filt.target = clampf(c.v, -1, 1); break;
            case M_FADER: ch[d].fader.target = clampf(c.v, 0, 1); break;
            case M_XFADER: xfs.target = clampf(c.v, 0, 1); break;
            case M_XFCURVE: xfCurve = c.b; break;
            case M_CUE: ch[d].cue = c.b != 0; break;
            case M_CUEMIX: cueMix = clampf(c.v, 0, 1); break;
            case M_SPLIT: split = c.b != 0; break;
            case M_FX: { // a = alvo (0 A, 1 B, 2 master), b = tipo
                int t = c.a < 0 || c.a > 2 ? 2 : c.a;
                fx[t].set(c.b, c.d > 0.5, c.v, c.w);
                break;
            }
            case M_FX_OFF: { int t = c.a < 0 || c.a > 2 ? 2 : c.a; fx[t].allOff(); break; }

            case S_TRIGGER: sampler.trigger(c.b); break;
            case S_STOP: sampler.stop(c.b); break;
            case S_VOLUME: sampler.volume = c.v; break;
            case S_SET: sampler.set(c.b, dToPtr<Buffer>(c.d), g); break;
        }
    }

    float xfGain(int side, float x) const {
        float t = side == 0 ? 1 - x : x; // quanto o fader está do lado deste canal
        switch (xfCurve) {
            case 1: return t > 0.03f ? 1.f : 0.f;                  // corte rápido (scratch)
            case 2: return sinf(t * PI * 0.5f);                    // potência constante
            default: return clampf(t * 2.f, 0.f, 1.f);             // suave, sem "buraco" no meio
        }
    }

    /** Soma o DJ em master (estéreo intercalado) e o que está no fone em cue. */
    void render(float *master, float *cue, int n, Garbage *g, double studioBeatSamples) {
        bool any = deck[0].loaded() || deck[1].loaded() || deck[0].pending.load() || deck[1].pending.load();
        for (int off = 0; off < n; off += DJ_BLOCK) {
            int len = std::min(DJ_BLOCK, n - off);
            // entradas armadas: dispara no bloco em que o outro passa da fase, já compensando o atraso
            for (int d = 0; d < 2; d++) {
                Deck &k = deck[d];
                Deck &o = deck[1 - d];
                if (!k.armed || !k.loaded()) continue;
                if (!o.loaded() || !o.playing || o.bpm <= 0) continue;
                double po = o.phase(o.pos);
                if (po < k.armPhase) continue;
                double late = (po - k.armPhase) / syncMult(k.bpm > 0 ? k.bpm : 1, o.bpm * o.tempo);
                if (late > 2) { k.armed = false; continue; } // passou longe (pulo/busca): não entra fora do tempo
                k.armed = false;
                k.jumpTo(k.bpm > 0 ? k.posAt(k.phase(k.armPos) + late) : k.armPos);
                k.cuePreview = false;
                k.playing = true;
                if (k.sync) syncNow(d, false);
            }
            for (int d = 0; d < 2; d++) {
                Deck &k = deck[d];
                if (!any) break;
                // sync contínuo: segue o andamento do outro (mesmo parado) e corrige a fase devagar
                if (k.sync && k.loaded() && !k.touching && !k.special && k.bpm > 0) {
                    int m = masterOf(d);
                    if (m >= 0) {
                        Deck &ms = deck[m];
                        k.tempo = std::max(0.05, ms.effBpm() / (k.localBpm(k.pos) * multOf(d, m)));
                        if (k.playing && ms.playing) {
                            double e = phaseErr(d, m, 1);
                            k.syncCorr = clampf((float) (e * 0.25), -0.03f, 0.03f) * k.tempo;
                        } else k.syncCorr = 0;
                    } else k.syncCorr = 0;
                }
                k.render(bufL.data(), bufR.data(), len, g);
                // beat FX do deck (travado na grade do deck)
                double beatS = k.bpm > 0 ? 60.0 / k.effBpm() * sr : studioBeatSamples;
                fx[d].process(bufL.data(), bufR.data(), len, (float) beatS, k.phase(k.pos));
                ch[d].process(bufL.data(), bufR.data(), preL.data(), preR.data(), len);
                float xg = 0;
                for (int i = 0; i < len; i++) {
                    if (d == 0) xfs.next();
                    xg = xfGain(d, xfs.cur);
                    master[2 * (off + i)] += bufL[i] * xg;
                    master[2 * (off + i) + 1] += bufR[i] * xg;
                    if (ch[d].cue) {
                        cue[2 * (off + i)] += preL[i];
                        cue[2 * (off + i) + 1] += preR[i];
                    }
                }
            }
            // sampler entra no master depois do crossfader
            float *sl = bufL.data(), *sr2 = bufR.data();
            memset(sl, 0, sizeof(float) * len);
            memset(sr2, 0, sizeof(float) * len);
            sampler.mix(sl, sr2, len);
            for (int i = 0; i < len; i++) {
                master[2 * (off + i)] += sl[i];
                master[2 * (off + i) + 1] += sr2[i];
            }
        }
        publish();
    }

    void publish() {
        for (int d = 0; d < 2; d++) {
            Deck &k = deck[d];
            DeckView &v = view[d];
            v.pos.store(k.pos, std::memory_order_relaxed);
            v.loopIn.store(k.rolling ? k.rollIn : k.loopIn, std::memory_order_relaxed);
            v.loopOut.store(k.rolling ? k.rollOut : k.loopOut, std::memory_order_relaxed);
            v.slipPos.store(k.slipPos, std::memory_order_relaxed);
            v.cuePoint.store(k.cuePoint, std::memory_order_relaxed);
            v.rate.store((float) (k.playing || k.touching || k.special ? k.curRate : 0), std::memory_order_relaxed);
            int f = (k.playing ? 1 : 0) | (k.loopOn ? 2 : 0) | (k.rolling ? 4 : 0) | (k.slipActive ? 8 : 0)
                    | (k.sync ? 16 : 0) | (k.keylock ? 32 : 0) | (k.cuePreview ? 64 : 0) | (k.ended ? 128 : 0)
                    | (k.slip ? 256 : 0) | (k.loaded() ? 512 : 0) | (k.special ? 1024 : 0)
                    | (k.track && k.track->hasStems ? 2048 : 0) | (k.armed ? 4096 : 0);
            v.flags.store(f, std::memory_order_relaxed);
            v.vuL.store(ch[d].vuL.take(0.86f), std::memory_order_relaxed);
            v.vuR.store(ch[d].vuR.take(0.86f), std::memory_order_relaxed);
        }
        int m = 0;
        for (int i = 0; i < Sampler::PADS; i++) if (sampler.playing(i)) m |= 1 << i;
        samplerMask.store(m, std::memory_order_relaxed);
    }

private:
    int sr = 48000;
    uint32_t syncCounter = 0;
    std::vector<float> bufL, bufR, preL, preR;

    static void garbageLater(Garbage *g, TrackData *t) { if (t) g->push(t); }
};

} // namespace groove
