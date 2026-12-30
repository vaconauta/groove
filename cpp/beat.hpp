// Batida própria do DJ: um padrão em batidas tocado no TinySoundFont, PRESO À FASE de um deck
// (segue o andamento, o sync, a grade dinâmica e pausa junto) ou a um relógio interno.
// Eventos de laço repetem a cada loopBeats; eventos absolutos (acordes harmonizados com a voz) ficam
// na fase do deck, compasso a compasso da música.
#pragma once

#include "common.hpp"
#include "tsf.h"

#include <algorithm>
#include <vector>

namespace groove {

constexpr int BEAT_CH0 = 32;  // canais 32..39 do tsf
constexpr int BEAT_NCH = 8;

/** Publicado pela UI; imutável depois de publicado. */
struct BeatPattern {
    struct Ev {
        double beat, len;  // em batidas do padrão (laço) ou da fase do deck (absoluto)
        int ch, key;
        float vel;
        int kind;          // 0 laço, 1 laço harmônico (some quando há absolutos), 2 absoluto
    };
    std::vector<Ev> loopEvs; // ordenado por beat, 0 <= beat < loopBeats
    std::vector<Ev> absEvs;  // ordenado por beat
    double loopBeats = 16;
    double mult = 1;         // o padrão anda mult× a fase do deck (0,5 = meio-tempo, 2 = dobro)
};

class BeatPlayer {
public:
    BeatPattern *pat = nullptr;
    bool playing = false;
    int follow = -1;           // deck que dá o tempo (-1 = relógio interno)
    double clockPh = 0;        // relógio interno, em batidas
    float clockBpm = 120;
    double lastPh = 0;         // última fase tocada (batidas do deck/relógio)
    bool have = false;
    std::atomic<double> phaseOut{0};
    std::atomic<float> bpmOut{0};

    void allOff(tsf *sf) {
        for (int i = 0; i < nAct; i++) tsf_channel_note_off(sf, act[i].ch, act[i].key);
        nAct = 0;
    }

    /** Toca o que cai em [ph0, ph1), fase do deck/relógio. useAbs: há deck tocando e o padrão tem absolutos. */
    void span(tsf *sf, double ph0, double ph1, bool useAbs) {
        for (int i = 0; i < nAct;) {
            if (act[i].off <= ph1) {
                tsf_channel_note_off(sf, act[i].ch, act[i].key);
                act[i] = act[--nAct];
            } else i++;
        }
        if (!pat || ph1 <= ph0) return;
        const double m = pat->mult > 0 ? pat->mult : 1, L = pat->loopBeats > 0 ? pat->loopBeats : 16;
        const bool abs = useAbs && !pat->absEvs.empty();
        double p0 = ph0 * m, p1 = ph1 * m;
        for (double k = floor(p0 / L); k * L < p1; k += 1) {
            double base = k * L, lo = std::max(p0 - base, 0.0), hi = std::min(p1 - base, L);
            auto it = std::lower_bound(pat->loopEvs.begin(), pat->loopEvs.end(), lo,
                                       [](const BeatPattern::Ev &e, double v) { return e.beat < v; });
            for (; it != pat->loopEvs.end() && it->beat < hi; ++it) {
                if (abs && it->kind == 1) continue;
                trigger(sf, *it, (base + it->beat + std::max(0.02, it->len)) / m);
            }
        }
        if (abs) {
            auto it = std::lower_bound(pat->absEvs.begin(), pat->absEvs.end(), ph0,
                                       [](const BeatPattern::Ev &e, double v) { return e.beat < v; });
            for (; it != pat->absEvs.end() && it->beat < ph1; ++it) trigger(sf, *it, it->beat + std::max(0.02, it->len));
        }
    }

private:
    struct Act {
        int ch, key;
        double off;
    };
    Act act[256];
    int nAct = 0;

    void trigger(tsf *sf, const BeatPattern::Ev &e, double off) {
        int ch = BEAT_CH0 + std::max(0, std::min(BEAT_NCH - 1, e.ch));
        if (nAct >= 256) { // cheio: solta a mais antiga
            tsf_channel_note_off(sf, act[0].ch, act[0].key);
            act[0] = act[--nAct];
        }
        tsf_channel_note_on(sf, ch, e.key, e.vel);
        act[nAct++] = {ch, e.key, off};
    }
};

} // namespace groove
