// Sequenciador do estúdio: notas MIDI (tocadas no TinySoundFont) + clipes de áudio + metrônomo.
// A mesma classe toca ao vivo (no callback) e renderiza a exportação (em outra thread, com cópia do tsf).
#pragma once

#include "common.hpp"
#include "tsf.h"

namespace groove {

constexpr int TRACK_CH0 = 16;  // canais 16..31 do tsf = trilhas
constexpr int MAX_TRACKS = 16;

/** Música publicada pela UI. Imutável depois de publicada. */
struct Song {
    struct Ev {
        int start, len, key, track;
        float vel;
    };
    struct Clip {
        int start, len, track;   // em ticks
        BufferPtr buf;           // já esticado no BPM do projeto, na taxa do motor
        float gain;
    };
    std::vector<Ev> evs;
    std::vector<Clip> clips;
    int loop = 384 * 4;
    int ppq = 96;
    int beatsPerBar = 4;
};

class Sequencer {
public:
    Song *song = nullptr;
    bool playing = false, metronome = false;
    double pos = 0, absPos = 0;
    double countIn = 0;        // ticks de contagem que faltam antes de começar
    double countTotal = 0;
    bool audible[MAX_TRACKS];
    float clipVol[MAX_TRACKS];

    Sequencer() {
        for (int i = 0; i < MAX_TRACKS; i++) { audible[i] = true; clipVol[i] = 0.8f; }
    }

    void allNotesOff(tsf *sf) {
        for (int i = 0; i < nActive; i++) tsf_channel_note_off(sf, active[i].ch, active[i].key);
        nActive = 0;
        nVoices = 0;
    }

    void seekCursor() {
        cursor = clipCursor = 0;
        if (!song) return;
        auto it = std::lower_bound(song->evs.begin(), song->evs.end(), pos,
                                   [](const Song::Ev &e, double p) { return e.start < p; });
        cursor = (size_t) (it - song->evs.begin());
        auto ic = std::lower_bound(song->clips.begin(), song->clips.end(), pos,
                                   [](const Song::Clip &c, double p) { return c.start < p; });
        clipCursor = (size_t) (ic - song->clips.begin());
    }

    /** Depois de seek/play: clipes que já estavam no meio começam do ponto certo. */
    void resumeClips(int sr, float bpm) {
        nVoices = 0;
        if (!song) return;
        double spt = sr * 60.0 / (bpm * song->ppq);
        for (const auto &c : song->clips) {
            if (c.start < pos && c.start + c.len > pos && c.track < MAX_TRACKS) {
                int64_t off = (int64_t) ((pos - c.start) * spt);
                startVoice(c, off, absPos + (c.start + c.len - pos));
            }
        }
    }

    void swapSong(Song *ns, int sr, float bpm) {
        song = ns;
        if (pos >= song->loop) pos = 0;
        seekCursor();
        if (playing) {
            // mantém as vozes que já tocam; só garante que nada novo comece em duplicata
        } else nVoices = 0;
        (void) sr; (void) bpm;
    }

    void seek(tsf *sf, double tick, int sr, float bpm) {
        allNotesOff(sf);
        pos = std::max(0.0, tick);
        seekCursor();
        if (playing) resumeClips(sr, bpm);
    }

    void start(int countInTicks, int sr, float bpm) {
        playing = true;
        countIn = countTotal = std::max(0, countInTicks);
        firstBeat = true;
        if (countIn == 0) resumeClips(sr, bpm);
    }

    void stop(tsf *sf) {
        playing = false;
        countIn = 0;
        allNotesOff(sf);
    }

    /** Avança `frames` amostras: dispara notas/clipes e (se ligado) agenda cliques do metrônomo. */
    void advance(tsf *sf, int frames, int sr, float bpm, float swing) {
        if (!playing || !song) return;
        double spt = sr * 60.0 / (bpm * song->ppq);
        double span = frames / spt;

        if (countIn > 0) { // contagem: só o metrônomo anda
            double e0 = countTotal - countIn, e1 = e0 + span;
            int b0 = (int) floor(e0 / song->ppq), b1 = (int) floor(e1 / song->ppq);
            if (firstBeat || b1 != b0) click((firstBeat ? b0 : b1) % song->beatsPerBar == 0);
            firstBeat = false;
            countIn -= span;
            if (countIn <= 0) {
                countIn = 0;
                firstBeat = true;
                resumeClips(sr, bpm);
            }
            return;
        }

        double absEnd = absPos + span;
        for (int i = 0; i < nActive;) {
            if (active[i].end <= absEnd) {
                tsf_channel_note_off(sf, active[i].ch, active[i].key);
                active[i] = active[--nActive];
            } else i++;
        }
        for (int i = 0; i < nVoices;) {
            if (voices[i].endAbs <= absPos) voices[i] = voices[--nVoices];
            else i++;
        }

        // metrônomo: um clique a cada batida (mais agudo no 1 do compasso)
        if (metronome) {
            double b0 = floor(pos / song->ppq), b1 = floor((pos + span) / song->ppq);
            if (firstBeat || b1 != b0) {
                double bt = firstBeat ? b0 : b1;
                int idx = (int) (fmod(bt * song->ppq, (double) song->loop) / song->ppq);
                click(idx % song->beatsPerBar == 0);
            }
        }
        firstBeat = false;

        double end = pos + span;
        if (end < song->loop) {
            fire(sf, pos, end, absPos, swing, spt);
            pos = end;
        } else {
            fire(sf, pos, song->loop, absPos, swing, spt);
            // nota não atravessa a volta do laço: corta o que ainda estiver soando
            for (int i = 0; i < nActive; i++) tsf_channel_note_off(sf, active[i].ch, active[i].key);
            nActive = 0;
            double rest = end - song->loop;
            double absAtLoop = absPos + (song->loop - pos);
            pos = 0;
            cursor = clipCursor = 0;
            fire(sf, 0, rest, absAtLoop, swing, spt);
            pos = rest;
        }
        absPos = absEnd;
    }

    /** Soma clipes de áudio e cliques do metrônomo em out (estéreo intercalado). */
    void mix(float *out, int frames, int sr) {
        for (int v = 0; v < nVoices; v++) {
            Voice &vc = voices[v];
            const Buffer *b = vc.buf.get();
            float g = vc.gain * (audible[vc.track] ? clipVol[vc.track] : 0.f);
            for (int i = 0; i < frames; i++) {
                int64_t f = vc.frame + i;
                if (f < 0 || f >= b->frames) break;
                out[2 * i] += b->lr[2 * f] * g;
                out[2 * i + 1] += b->lr[2 * f + 1] * g;
            }
            vc.frame += frames;
        }
        if (clickLeft > 0) {
            for (int i = 0; i < frames && clickLeft > 0; i++, clickLeft--) {
                clickPhase += clickFreq / sr;
                float env = clickLeft / (float) clickLen;
                float s = sinf(TAU * (float) clickPhase) * env * env * 0.5f;
                out[2 * i] += s;
                out[2 * i + 1] += s;
            }
        }
    }

private:
    size_t cursor = 0, clipCursor = 0;
    struct Active {
        int ch, key;
        double end;
    } active[512];
    int nActive = 0;
    struct Voice {
        BufferPtr buf;
        int64_t frame;
        double endAbs;
        int track;
        float gain;
    } voices[32];
    int nVoices = 0;
    bool firstBeat = true;
    int clickLeft = 0, clickLen = 2400;
    double clickPhase = 0;
    float clickFreq = 1500;

    void click(bool accent) {
        clickFreq = accent ? 2000.f : 1300.f;
        clickLen = 2400;
        clickLeft = clickLen;
        clickPhase = 0;
    }

    double swingOf(int tick, float swing) const {
        int six = song->ppq / 4;
        return (tick % (six * 2)) == six ? swing * six : 0;
    }

    void startVoice(const Song::Clip &c, int64_t frame, double endAbs) {
        if (nVoices >= 32 || !c.buf) return;
        voices[nVoices++] = {c.buf, frame, endAbs, c.track, c.gain};
    }

    void fire(tsf *sf, double from, double to, double absBase, float swing, double spt) {
        const auto &e = song->evs;
        while (cursor < e.size()) {
            const Song::Ev &ev = e[cursor];
            double t = ev.start + swingOf(ev.start, swing);
            if (t >= to) break;
            cursor++;
            if (t < from - 1 || ev.track >= MAX_TRACKS || !audible[ev.track]) continue;
            int ch = TRACK_CH0 + ev.track;
            for (int i = 0; i < nActive; i++)
                if (active[i].ch == ch && active[i].key == ev.key) {
                    tsf_channel_note_off(sf, ch, ev.key);
                    active[i] = active[--nActive];
                    break;
                }
            if (nActive < 512) {
                tsf_channel_note_on(sf, ch, ev.key, ev.vel);
                active[nActive++] = {ch, ev.key, absBase + (t - from) + ev.len};
            }
        }
        const auto &cl = song->clips;
        while (clipCursor < cl.size()) {
            const Song::Clip &c = cl[clipCursor];
            if (c.start >= to) break;
            clipCursor++;
            if (c.start < from - 1 || c.track >= MAX_TRACKS) continue;
            // atraso dentro do sub-bloco é desprezível (< 0,7 ms)
            startVoice(c, 0, absBase + (c.start - from) + c.len);
        }
        (void) spt;
    }
};

} // namespace groove
