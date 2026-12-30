"""Remix: voz (e violão) de uma música ao vivo sobre os stems de uma base eletrônica.
Roda na pasta com a_stem0..3.flac, beats.bin, meta.json, b_stem0..3.flac e b_grid.json. Saída: remix.wav
"""
import json
import numpy as np
import pylibrb
from scipy.signal import butter, sosfilt, fftconvolve, lfilter
from scipy.ndimage import maximum_filter1d, uniform_filter1d
from common import SR, load, save, a_beats, db

BPM = 122.0
SPB = SR * 60 / BPM          # amostras por batida
SPBAR = 4 * SPB
B_SHIFT = 3                  # base sobe 3 semitons: Dó menor -> Ré# menor (relativa do Fá# da voz)
rng = np.random.default_rng(3)


def S(beats):
    return int(round(beats * SPB))


def gain(d):
    return 10 ** (d / 20)


# ───────────── esticar para a grade ─────────────
def stretch(x, ratio, pitch=0.0, drums=False):
    O = pylibrb.Option
    if drums:
        opt = O.PROCESS_OFFLINE | O.ENGINE_FASTER | O.TRANSIENTS_CRISP | O.CHANNELS_TOGETHER
    else:
        opt = O.PROCESS_OFFLINE | O.ENGINE_FINER | O.CHANNELS_TOGETHER
    st = pylibrb.RubberBandStretcher(SR, 2, opt, ratio, 2 ** (pitch / 12))
    x = np.ascontiguousarray(x, np.float32)
    n = x.shape[1]
    block = 4096
    st.set_expected_input_duration(n)
    st.set_max_process_size(block)
    for i in range(0, n, block):
        st.study(x[:, i:i + block], i + block >= n)
    out = []
    for i in range(0, n, block):
        st.process(x[:, i:i + block], i + block >= n)
        while st.available() > 0:
            out.append(st.retrieve_available())
    while st.available() > 0:
        out.append(st.retrieve_available())
    return np.concatenate(out, axis=1)


def warp_a():
    """Cada compasso da gravação ao vivo vai para a grade exata: estica um compasso por vez (com uma batida de
    contexto de cada lado) e emenda com 30 ms de cruzamento. Amostra (1 + k) * SPB = batida k a partir do 1."""
    b, down = a_beats()
    assert down == 1
    st = {}
    xf = int(SR * 0.030)
    nb = len(b) - 1
    for name, i in (("other", 2), ("vox", 3)):
        x = load("a_stem%d.flac" % i)
        out = np.zeros((2, S(nb) + 2 * xf), np.float32)
        for k in range(0, nb, 4):
            e = min(k + 4, nb)
            pre = k - 1 if k else 0
            post = min(e + 1, nb)
            ratio = (e - k) * SPB / (b[e] - b[k])
            y = stretch(x[:, int(b[pre]):int(b[post])], ratio)
            off = int(round((b[k] - b[pre]) * ratio))
            lead = min(xf // 2, off, S(k) if k else 0)
            tail = xf // 2 if e < nb else 0
            n = S(e) - S(k)
            seg = y[:, off - lead:off + n + tail].copy()
            if lead:
                seg[:, :2 * lead] *= np.linspace(0, 1, 2 * lead)[:seg[:, :2 * lead].shape[1]]
            if tail and seg.shape[1] >= 2 * tail:
                seg[:, -2 * tail:] *= np.linspace(1, 0, 2 * tail)
            at = S(k) - lead
            out[:, at:at + seg.shape[1]] += seg[:, :out.shape[1] - at]
        st[name] = out
        print("voz/violao", name, "ok", flush=True)
    return st


def warp_b():
    g = json.load(open("b_grid.json"))
    spb_in = SR * 60 / g["bpm"]
    start = int(round(g["down"] - spb_in))          # uma batida antes do 1, igual na voz
    ratio = SPB / spb_in
    return {n: stretch(load("b_stem%d.flac" % i)[:, start:], ratio, 0 if n == "drums" else B_SHIFT, drums=n == "drums")
            for n, i in (("drums", 0), ("bass", 1), ("music", 2))}


# ───────────── filtros e efeitos ─────────────
def filt(x, kind, f, order=2):
    return sosfilt(butter(order, f, kind, fs=SR, output="sos"), x, axis=-1).astype(np.float32)


def peaking(x, f0, dbg, q=1.0):
    a = 10 ** (dbg / 40)
    w = 2 * np.pi * f0 / SR
    al = np.sin(w) / (2 * q)
    b = [1 + al * a, -2 * np.cos(w), 1 - al * a]
    den = [1 + al / a, -2 * np.cos(w), 1 - al / a]
    return lfilter(b, den, x, axis=-1).astype(np.float32)


def sweep(x, kind, f0, f1, q=0.9, block=128):
    """Filtro ressonante com corte variando (exponencial) do começo ao fim do trecho."""
    out = np.empty_like(x)
    z = np.zeros((x.shape[0], 2))
    n = x.shape[1]
    for i in range(0, n, block):
        f = f0 * (f1 / f0) ** (min(1.0, (i + block / 2) / n))
        w = 2 * np.pi * min(f, SR * 0.45) / SR
        c, al = np.cos(w), np.sin(w) / (2 * q)
        if kind == "low":
            b = np.array([(1 - c) / 2, 1 - c, (1 - c) / 2])
        else:
            b = np.array([(1 + c) / 2, -(1 + c), (1 + c) / 2])
        a = np.array([1 + al, -2 * c, 1 - al])
        seg = x[:, i:i + block]
        y, z = lfilter(b / a[0], a / a[0], seg, axis=-1, zi=z)
        out[:, i:i + block] = y
    return out


def compress(x, thresh, ratio, att_ms=8, rel_ms=120, makeup=0.0):
    lvl = np.sqrt(uniform_filter1d(np.mean(x ** 2, axis=0), int(SR * 0.01)) + 1e-12)
    over = np.maximum(20 * np.log10(lvl + 1e-9) - thresh, 0)
    gr = -over * (1 - 1 / ratio)
    step = 32
    g = gr[::step]
    ka, kr = np.exp(-step / (SR * att_ms / 1000)), np.exp(-step / (SR * rel_ms / 1000))
    y, prev = np.empty_like(g), 0.0
    for i, v in enumerate(g):
        k = ka if v < prev else kr
        prev = k * prev + (1 - k) * v
        y[i] = prev
    full = np.interp(np.arange(x.shape[1]), np.arange(len(y)) * step, y)
    return (x * 10 ** ((full + makeup) / 20)).astype(np.float32)


def reverb_ir(t=2.0, pre=0.035):
    n = int(SR * t)
    ir = rng.standard_normal((2, n)) * np.exp(-6.9 * np.arange(n) / n)
    ir = filt(filt(ir, "high", 280), "low", 7500)
    ir = np.concatenate([np.zeros((2, int(SR * pre))), ir], axis=1)
    return (ir / np.sqrt(np.sum(ir ** 2, axis=1, keepdims=True))).astype(np.float32)


def reverb(x, ir):
    return np.stack([fftconvolve(x[c], ir[c])[:x.shape[1]] for c in range(2)]).astype(np.float32)


def pingpong(x, beats=0.75, fb=0.5, taps=7):
    d = S(beats)
    out = np.zeros_like(x)
    cur = filt(filt(x, "high", 350), "low", 5000)
    for k in range(1, taps + 1):
        if k * d >= x.shape[1]:
            break
        side = k % 2
        mono = cur.mean(axis=0)[:x.shape[1] - k * d] * fb ** (k - 1)
        out[side, k * d:] += mono
        out[1 - side, k * d:] += 0.25 * mono
    return out


def fade(c, in_ms=4, out_ms=8):
    c = c.copy()
    i, o = min(c.shape[1], int(SR * in_ms / 1000)), min(c.shape[1], int(SR * out_ms / 1000))
    if i:
        c[:, :i] *= np.linspace(0, 1, i)
    if o:
        c[:, -o:] *= np.linspace(1, 0, o)
    return c


# ───────────── sons de transição ─────────────
def noise_riser(beats):
    n = S(beats)
    x = rng.standard_normal((2, n)).astype(np.float32)
    x = sweep(x, "high", 300, 7000, q=1.6)
    x = filt(x, "low", 12000)
    return x * (np.linspace(0, 1, n) ** 2.2).astype(np.float32) * 0.13


def impact():
    n = int(SR * 2.2)
    t = np.arange(n) / SR
    f = 38 + 55 * np.exp(-t * 9)
    boom = np.sin(2 * np.pi * np.cumsum(f) / SR) * np.exp(-t * 2.6) * 0.5
    crash = filt(rng.standard_normal((2, n)), "high", 4500) * np.exp(-t * 2.4) * 0.12
    return fade((crash + boom[None, :]).astype(np.float32), 1, 100)


def reverse_swell(beats):
    n = S(beats)
    t = np.arange(n) / SR
    c = filt(rng.standard_normal((2, n)), "high", 3500) * np.exp(-t * 3.0) * 0.16
    return fade(c[:, ::-1].astype(np.float32), 20, 6)


# ───────────── montagem ─────────────
SECTIONS = [("intro", 8), ("verso", 16), ("subida", 8), ("drop", 16), ("ponte", 8), ("subida2", 4), ("drop2", 16), ("final", 10)]
START, bar = {}, 0
for name, ln in SECTIONS:
    START[name] = bar
    bar += ln
TOTAL_BARS = bar
N = S(TOTAL_BARS * 4) + SR * 3


def main():
    A, Bt = warp_a(), warp_b()
    print("esticado ok", {k: v.shape[1] for k, v in {**A, **Bt}.items()}, flush=True)
    tr = {k: np.zeros((2, N), np.float32) for k in ("drums", "bass", "music", "guitar", "vox", "throw", "fx")}

    def clip(src, bar0, beats, pre=0.0):
        """Trecho do compasso bar0 (a partir do 1), com 'pre' batidas antes (puxada da voz)."""
        s = S(1 + bar0 * 4 - pre)
        c = src[:, max(0, s):s + S(beats + pre)]
        return np.pad(c, ((0, 0), (0, max(0, S(beats + pre) - c.shape[1]))))

    def put(track, c, beat, db_=0.0):
        s = S(beat)
        if s < 0:
            c, s = c[:, -s:], 0
        c = c[:, :N - s]
        tr[track][:, s:s + c.shape[1]] += c * gain(db_)

    def lay(track, src, section, off, srcbar, bars, db_=0.0, pre=0.0, fin=6, fout=12):
        at = (START[section] + off) * 4 - pre
        put(track, fade(clip(src, srcbar, bars * 4, pre), fin if pre == 0 else 90, fout), at, db_)

    def at(section, off=0, beat=0.0):
        return (START[section] + off) * 4 + beat

    V, G = A["vox"], A["other"]
    D, Bs, M = Bt["drums"], Bt["bass"], Bt["music"]

    # ── intro: pads da pausa da base abrindo o filtro, um gostinho do refrão com eco
    put("music", sweep(fade(clip(M, 43, 32), 400, 10), "low", 350, 11000), at("intro"), -1)
    put("drums", sweep(fade(clip(D, 43, 16), 20, 10), "high", 2500, 400), at("intro", 4), -5)
    put("guitar", fade(clip(G, 0, 16), 600, 200), at("intro"), -8)
    teaser = fade(clip(V, 44, 4, 0.5), 60, 200)
    put("throw", teaser, at("intro", 4, -0.5), -4)
    put("vox", filt(teaser, "high", 500), at("intro", 4, -0.5), -9)
    put("fx", noise_riser(8), at("intro", 6), -5)
    put("fx", reverse_swell(4), at("verso", -1), -2)

    # ── verso: groove leve da base + voz + violão
    lay("drums", D, "verso", 0, 11, 16, -1.5)
    lay("bass", Bs, "verso", 0, 11, 16, -1)
    lay("music", M, "verso", 0, 11, 16, -4)
    lay("guitar", G, "verso", 0, 2, 16, -7)
    lay("vox", V, "verso", 0, 2, 16, 0, pre=0.5, fout=60)
    put("fx", impact(), at("verso"), -9)
    put("throw", fade(clip(V, 17, 2), 20, 60), at("verso", 15, 2), -5)

    # ── subida: usa a própria preparação da base, filtro tirando o peso e rufo no fim
    bd = fade(clip(D, 51, 32), 6, 10)
    bd[:, S(16):] = sweep(bd[:, S(16):], "high", 40, 700)
    put("drums", bd[:, :S(31)], at("subida"), -2)
    put("bass", sweep(fade(clip(Bs, 51, 28), 6, 60), "high", 30, 400), at("subida"), -3)
    put("music", sweep(fade(clip(M, 51, 31), 6, 30), "high", 60, 900), at("subida"), -1)
    lay("guitar", G, "subida", 0, 18, 4, -8)
    sv = fade(clip(V, 18, 31, 0.5), 90, 30)
    put("vox", sv, at("subida", 0, -0.5), 0)
    put("fx", noise_riser(31), at("subida"), 0)

    # amostra de caixa/palma da base (2º tempo de um compasso do drop), sem o bumbo
    snare = fade(filt(clip(D, 63, 4)[:, S(1):S(1.5)], "high", 220), 1, 40)
    snare = snare / (np.max(np.abs(snare)) + 1e-9)

    def roll(section, off, total_beats, plan):
        t = 0.0
        for dur, step in plan:
            end = t + dur
            while t < end - 1e-6:
                p = t / total_beats
                s = filt(snare, "high", 220 + 1400 * p)
                put("fx", fade(s[:, :S(max(step, 0.25))], 1, 15), at(section, off, t), -17 + 11 * p)
                t += step
        return t

    roll("subida", 4, 16, [(8, 1.0), (4, 0.5), (3, 0.25)])

    def impact_at(section):
        put("fx", impact(), at(section), -3)
        put("fx", reverse_swell(3), at(section) - 3, -3)

    # ── drop 1: base cheia + refrão
    impact_at("drop")
    lay("drums", D, "drop", 0, 59, 16, 0)
    lay("bass", Bs, "drop", 0, 59, 16, -1)
    lay("music", M, "drop", 0, 59, 16, 0)
    lay("vox", V, "drop", 0, 44, 8, 0.5, pre=0.5, fout=40)
    lay("vox", V, "drop", 8, 44, 7, 0.5, pre=0.5, fout=40)
    lay("guitar", G, "drop", 0, 44, 8, -11)
    lay("guitar", G, "drop", 8, 44, 7, -11)
    chop = fade(clip(V, 44, 1.0), 4, 25)
    for k, t in enumerate((0, 1, 2, 2.5, 3, 3.5)):
        put("vox", chop[:, :S(1.0 if t < 2 else 0.5)], at("drop", 15, t), -1 - 0.3 * k)
    put("throw", fade(clip(V, 51, 2), 10, 80), at("drop", 7, 2), -6)

    # ── ponte: o momento acústico — voz, violão e pads, sem bateria
    lay("guitar", G, "ponte", 0, 53, 8, -1, fin=30)
    lay("vox", V, "ponte", 0, 53, 8, 0, pre=0.5, fout=40)
    put("music", sweep(fade(clip(M, 91, 32), 60, 200), "low", 1400, 6000), at("ponte"), -3)
    put("fx", impact(), at("ponte"), -7)
    put("throw", fade(clip(V, 60, 2), 10, 80), at("ponte", 7, 2), -5)

    # ── subida 2: voz repetindo cada vez mais rápido
    put("music", sweep(fade(clip(M, 139, 15), 20, 30), "high", 80, 1200), at("subida2"), 0)
    put("drums", fade(clip(D, 139, 15), 20, 20), at("subida2"), -3)
    t = 0.0
    k = 0
    for dur, step in ((8, 2.0), (4, 1.0), (2, 0.5), (1, 0.25)):
        end = t + dur
        while t < end - 1e-6:
            c = fade(filt(chop, "high", 150 + 60 * k)[:, :S(min(step, 1.0))], 3, 20)
            put("vox", c, at("subida2", 0, t), -4 + 0.12 * k)
            if t == 0:
                put("throw", c, at("subida2", 0, t), -6)
            t += step
            k += 1
    roll("subida2", 0, 16, [(8, 1.0), (4, 0.5), (3, 0.25)])
    put("fx", noise_riser(15), at("subida2"), 1)

    # ── drop 2: o segundo drop da base + refrão final
    impact_at("drop2")
    lay("drums", D, "drop2", 0, 143, 16, 0)
    lay("bass", Bs, "drop2", 0, 143, 16, -1)
    lay("music", M, "drop2", 0, 143, 16, 0.5)
    lay("vox", V, "drop2", 0, 78, 16, 0.5, pre=0.5, fout=60)
    lay("guitar", G, "drop2", 0, 78, 16, -11)
    put("fx", impact(), at("drop2", 8), -8)
    put("throw", fade(clip(V, 85, 2), 10, 80), at("drop2", 7, 2), -7)

    # ── final: a base esvazia, o filtro fecha e a voz some no eco
    put("drums", sweep(fade(clip(D, 175, 32), 6, 300), "low", 16000, 500), at("final"), -2)
    put("bass", sweep(fade(clip(Bs, 175, 32), 6, 300), "low", 6000, 90), at("final"), -2)
    put("music", sweep(fade(clip(M, 175, 40), 6, 2500), "low", 12000, 600), at("final"), 0)
    lay("guitar", G, "final", 0, 94, 6, -6, fout=2000)
    tail = fade(clip(V, 94, 8, 0.5), 90, 100)
    put("vox", tail, at("final", 0, -0.5), -1)
    put("throw", tail[:, -S(3):], at("final", 2, -3), -2)
    put("fx", impact(), at("final"), -6)

    # ───────────── mixagem ─────────────
    print("mixando", flush=True)
    vox = filt(tr["vox"], "high", 115, 4)
    vox = peaking(vox, 320, -2.0, 1.0)
    vox = peaking(vox, 3600, 2.5, 0.9)
    vox = peaking(vox, 10500, 2.0, 0.7)
    vox = compress(vox, -24, 3.2, 6, 110, 5.0)
    ir = reverb_ir()
    throws = filt(tr["throw"], "high", 200)
    echo = pingpong(throws)
    wet = reverb(vox, ir) * gain(-13) + reverb(echo, ir) * gain(-9) + echo * gain(-2)

    guitar = peaking(filt(tr["guitar"], "high", 180), 2500, -2.0, 0.8)
    music = filt(tr["music"], "high", 110)
    music = peaking(music, 2500, -2.5, 0.7)          # abre espaço para a voz
    bass = filt(tr["bass"], "low", 7000)
    bass_low = filt(bass, "low", 140, 4)
    bass = bass - bass_low + bass_low.mean(axis=0, keepdims=True)   # grave no centro
    drums = compress(tr["drums"], -16, 2.0, 15, 90, 1.5)

    # bombeamento junto com o bumbo (só onde há bateria)
    beat_pos = (np.arange(N) / SPB) % 1.0
    shape = np.clip(beat_pos / 0.55, 0, 1) ** 1.6
    atk = np.clip(beat_pos / 0.015, 0, 1)
    shape = 1 - atk * (1 - shape)
    active = np.zeros(N)
    for sec, a_, b_ in (("verso", 0, 16), ("subida", 0, 7), ("drop", 0, 15), ("drop2", 0, 16), ("final", 0, 8)):
        active[S((START[sec] + a_) * 4):S((START[sec] + b_) * 4)] = 1
    active = uniform_filter1d(active, 400)

    def pump(x, depth):
        return (x * (1 - depth * active * (1 - shape))).astype(np.float32)

    mix = (drums * gain(0.5) + pump(bass, 0.72) * gain(-0.5) + pump(music, 0.5) + pump(guitar, 0.4)
           + pump(vox, 0.12) + pump(wet, 0.5) + tr["fx"])
    mix = filt(mix, "high", 27, 4)

    # silêncio de meio tempo antes de cada drop: dá o "soco"
    for sec in ("drop", "drop2"):
        e = S(START[sec] * 4)
        s = e - S(0.5)
        env = np.ones(e - s, np.float32) * 0.12
        env[:300] = np.linspace(1, 0.12, 300)
        mix[:, s:e] *= env

    mix[:, -SR * 2:] *= np.linspace(1, 0, SR * 2)
    mix = compress(mix, -13, 1.8, 20, 160, 0)

    report = {}
    for name, ln in SECTIONS:
        s, e = S(START[name] * 4), S((START[name] + ln) * 4)
        report[name] = [round(float(START[name] * 4 * 60 / BPM), 1)] + [round(float(db(x[:, s:e])), 1)
                       for x in (vox, drums, pump(bass, .72), pump(music, .5), guitar, mix)]
    print("secao: [inicio s, voz, bateria, baixo, harmonia, violao, total] dB")
    for k, v in report.items():
        print(" ", k, v)
    save("premaster.wav", mix)
    json.dump({"start": START, "bpm": BPM}, open("remix_map.json", "w"))
    print("fim")


def master(target_gain_db):
    x = load("premaster.wav") * gain(target_gain_db)
    ceil = gain(-1.2)
    peak = np.max(np.abs(x), axis=0)
    look = int(SR * 0.004)
    need = np.minimum(1.0, ceil / (maximum_filter1d(peak, 2 * look + 1) + 1e-9))
    smooth = uniform_filter1d(need, look)
    rel = np.exp(-16 / (SR * 0.09))
    g = smooth[::16].copy()
    for i in range(1, len(g)):
        g[i] = min(g[i], rel * g[i - 1] + (1 - rel) * 1.0)
    full = np.minimum(smooth, np.interp(np.arange(x.shape[1]), np.arange(len(g)) * 16, g))
    y = x * full
    y = np.clip(y, -ceil, ceil)
    print("reducao do limiter: p99 %.1f dB, max %.1f dB" % (-20 * np.log10(np.percentile(full, 1)), -20 * np.log10(full.min())))
    save("remix.wav", y.astype(np.float32))


if __name__ == "__main__":
    import sys
    if len(sys.argv) > 1:
        master(float(sys.argv[1]))
    else:
        main()
