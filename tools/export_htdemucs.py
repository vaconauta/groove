"""Exporta a parte neural do HT-Demucs (4 stems) para ONNX, sem STFT/iSTFT (que ficam no app, em C++).

Entradas (já normalizadas, como em demucs.cpp model_inference):
  x  [1, 4, 2048, 336]   espectrograma complexo como canais (L re, L im, R re, R im)
  xt [1, 2, 343980]      onda (7,8 s a 44,1 kHz)
Saídas:
  x_out  [1, 16, 2048, 336]  4 fontes × 4 canais (antes de desnormalizar)
  xt_out [1, 8, 343980]      4 fontes × 2 canais do ramo do tempo

Uso: python -I export_htdemucs.py saida.onnx
"""
import math
import sys
import time

import numpy as np
import torch
from einops import rearrange
from demucs.pretrained import get_model


class Core(torch.nn.Module):
    """Mesmo corpo de HTDemucs.forward entre a normalização e o _mask (demucs/htdemucs.py)."""

    def __init__(self, m):
        super().__init__()
        self.m = m

    def forward(self, x, xt):
        m = self.m
        saved, saved_t, lengths, lengths_t = [], [], [], []
        for idx, encode in enumerate(m.encoder):
            lengths.append(x.shape[-1])
            inject = None
            if idx < len(m.tencoder):
                lengths_t.append(xt.shape[-1])
                tenc = m.tencoder[idx]
                xt = tenc(xt)
                if not tenc.empty:
                    saved_t.append(xt)
                else:
                    inject = xt
            x = encode(x, inject)
            if idx == 0 and m.freq_emb is not None:
                frs = torch.arange(x.shape[-2], device=x.device)
                emb = m.freq_emb(frs).t()[None, :, :, None].expand_as(x)
                x = x + m.freq_emb_scale * emb
            saved.append(x)
        if m.crosstransformer:
            if m.bottom_channels:
                b, c, f, t = x.shape
                x = rearrange(x, "b c f t-> b c (f t)")
                x = m.channel_upsampler(x)
                x = rearrange(x, "b c (f t)-> b c f t", f=f)
                xt = m.channel_upsampler_t(xt)
            x, xt = m.crosstransformer(x, xt)
            if m.bottom_channels:
                x = rearrange(x, "b c f t-> b c (f t)")
                x = m.channel_downsampler(x)
                x = rearrange(x, "b c (f t)-> b c f t", f=f)
                xt = m.channel_downsampler_t(xt)
        for idx, decode in enumerate(m.decoder):
            skip = saved.pop(-1)
            x, pre = decode(x, skip, lengths.pop(-1))
            offset = m.depth - len(m.tdecoder)
            if idx >= offset:
                tdec = m.tdecoder[idx - offset]
                length_t = lengths_t.pop(-1)
                if tdec.empty:
                    pre = pre[:, :, 0]
                    xt, _ = tdec(pre, None, length_t)
                else:
                    skip = saved_t.pop(-1)
                    xt, _ = tdec(xt, skip, length_t)
        return x, xt


def manual_sdpa(q, k, v, attn_mask=None, dropout_p=0.0, is_causal=False, scale=None, **kw):
    """Atenção em MatMul + Softmax: igual à do PyTorch, mas vira operações que a NPU (QNN) aceita bem."""
    s = scale if scale is not None else 1.0 / math.sqrt(q.shape[-1])
    a = torch.matmul(q * s, k.transpose(-2, -1))
    if attn_mask is not None:
        a = a + attn_mask
    return torch.matmul(torch.softmax(a, -1), v)


_K = math.sqrt(2.0 / math.pi)


def gelu_tanh(x, approximate="none"):
    """GELU pela tangente (diferença ~0,1% da exata): a NPU não tem Erf, tem Tanh."""
    return 0.5 * x * (1.0 + torch.tanh(_K * (x + 0.044715 * x * x * x)))


def group_norm_1(self, x):
    """GroupNorm de 1 grupo em reduções separadas. O exportador transforma o original em InstanceNorm sobre
    [N, 1, milhões], e a NPU estoura a memória preparando isso. Aqui a média é por eixo, em passos."""
    assert self.num_groups == 1
    dims = list(range(x.dim() - 1, 0, -1))
    mean = x
    for d in dims:
        mean = mean.mean(d, keepdim=True)
    y = x - mean
    var = y * y
    for d in dims:
        var = var.mean(d, keepdim=True)
    y = y / torch.sqrt(var + self.eps)
    shape = [1, -1] + [1] * (x.dim() - 2)
    return y * self.weight.reshape(shape) + self.bias.reshape(shape)


def main(out, check):
    torch.nn.GroupNorm.forward = group_norm_1
    from demucs.transformer import MyGroupNorm
    plain = group_norm_1
    MyGroupNorm.forward = lambda self, x: plain(self, x.transpose(1, 2)).transpose(1, 2)
    torch.nn.functional.scaled_dot_product_attention = manual_sdpa
    torch.nn.functional.gelu = gelu_tanh
    torch.nn.GELU.forward = lambda self, x: gelu_tanh(x)
    import demucs.transformer as dt
    if hasattr(dt, "F"):
        dt.F.gelu = gelu_tanh
    torch.backends.mha.set_fastpath_enabled(False)
    bag = get_model("htdemucs")
    m = bag.models[0] if hasattr(bag, "models") else bag
    m.eval()
    print("fontes:", m.sources, "segmento:", float(m.segment), "s", "taxa:", m.samplerate)
    N = int(float(m.segment) * m.samplerate)
    core = Core(m).eval()
    g = torch.Generator().manual_seed(0)
    x = torch.randn(1, 4, 2048, 336, generator=g)
    xt = torch.randn(1, 2, N, generator=g)
    t0 = time.time()
    # torch.export rastreia com tensores "falsos": não roda a rede (o PC está sem memória livre para isso)
    with torch.no_grad():
        prog = torch.onnx.export(core, (x, xt), input_names=["x", "xt"], output_names=["x_out", "xt_out"],
                                 opset_version=18, dynamo=True, external_data=False, optimize=True)
    prog.save(out)
    print("exportado: %s (%.0fs)" % (out, time.time() - t0))
    if not check:
        return
    import onnxruntime as ort
    s = ort.InferenceSession(out, providers=["CPUExecutionProvider"])
    ox, oxt = s.run(None, {"x": x.numpy(), "xt": xt.numpy()})
    with torch.no_grad():
        rx, rxt = core(x, xt)
    for name, a, b in (("x_out", rx.numpy(), ox), ("xt_out", rxt.numpy(), oxt)):
        rel = np.linalg.norm(a - b) / (np.linalg.norm(a) + 1e-9)
        print(f"{name}: erro relativo {rel:.2e}")


if __name__ == "__main__":
    main(sys.argv[1], "--check" in sys.argv)
