"""Exporta a rede do HT-Demucs em PEDAÇOS ONNX (a NPU do celular não consegue preparar o grafo inteiro de uma vez).

Cada pedaço é um modelo ONNX com entradas/saídas nomeadas; o app roda a cadeia na ordem do manifesto e passa
os tensores pelo nome (stems_npu.cpp). Nomes:
  x0, xt0              entradas da rede (já normalizadas, ver export_htdemucs.py)
  x<i>, xt<i>          estado entre os pedaços
  (as skip connections do decoder da camada k são x<k+1> e xt<k+1>, as saídas do encoder k)
  x_out, xt_out        saídas finais
Pedaços: e0..e3 (encoder freq + tempo de cada camada), tr (cross-transformer), d0..d3 (decoders).

Uso: python -I -X utf8 export_htdemucs_parts.py pasta_saida
Gera pasta/htdemucs_<pedaço>.onnx e pasta/htdemucs_parts.txt (um arquivo por linha, na ordem).
"""
import os
import sys
import time

import onnx
import torch
from einops import rearrange
from demucs.pretrained import get_model
from demucs.transformer import MyGroupNorm

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import export_htdemucs as base  # manual_sdpa e gelu_tanh (NPU sem Erf)


class Part(torch.nn.Module):
    def __init__(self, m, ins, outs, fn):
        super().__init__()
        self.m, self.ins, self.outs, self.fn = m, ins, outs, fn

    def forward(self, *args):
        st = dict(zip(self.ins, args))
        self.fn(self.m, st)
        return tuple(st[k] for k in self.outs)


def enc_fn(idx, i):
    def fn(m, st):
        xt = m.tencoder[idx](st["xt%d" % i])
        x = m.encoder[idx](st["x%d" % i], None)
        if idx == 0 and m.freq_emb is not None:
            frs = torch.arange(x.shape[-2], device=x.device)
            emb = m.freq_emb(frs).t()[None, :, :, None].expand_as(x)
            x = x + m.freq_emb_scale * emb
        st["x%d" % (i + 1)] = x
        st["xt%d" % (i + 1)] = xt
    return fn


def tr_fn(i):
    def fn(m, st):
        x, xt = st["x%d" % i], st["xt%d" % i]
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
        st["x%d" % (i + 1)] = x
        st["xt%d" % (i + 1)] = xt
    return fn


def dec_fn(d, i, length, length_t, last):
    def fn(m, st):
        k = m.depth - 1 - d
        x, _pre = m.decoder[d](st["x%d" % i], st["x%d" % (k + 1)], length)
        xt, _ = m.tdecoder[d](st["xt%d" % i], st["xt%d" % (k + 1)], length_t)
        st["x_out" if last else "x%d" % (i + 1)] = x
        st["xt_out" if last else "xt%d" % (i + 1)] = xt
    return fn


def shapes_of(path):
    g = onnx.load(path, load_external_data=False).graph
    return {o.name: [d.dim_value for d in o.type.tensor_type.shape.dim] for o in g.output}


def main(outdir):
    torch.nn.GroupNorm.forward = base.group_norm_1
    MyGroupNorm.forward = lambda self, x: base.group_norm_1(self, x.transpose(1, 2)).transpose(1, 2)
    torch.nn.functional.scaled_dot_product_attention = base.manual_sdpa
    torch.nn.functional.gelu = base.gelu_tanh
    torch.nn.GELU.forward = lambda self, x: base.gelu_tanh(x)
    torch.backends.mha.set_fastpath_enabled(False)
    m = get_model("htdemucs").models[0].eval()
    assert all(not t.empty for t in m.tencoder) and len(m.tencoder) == m.depth == len(m.tdecoder)
    N = int(float(m.segment) * m.samplerate)
    shapes = {"x0": [1, 4, 2048, 336], "xt0": [1, 2, N]}

    plan = []  # (nome, entradas, saídas, fn)
    i = 0
    for idx in range(m.depth):
        plan.append(("e%d" % idx, ["x%d" % i, "xt%d" % i],
                     ["x%d" % (i + 1), "xt%d" % (i + 1)], None))
        i += 1
    plan.append(("tr", ["x%d" % i, "xt%d" % i], ["x%d" % (i + 1), "xt%d" % (i + 1)], tr_fn(i)))
    i += 1
    for d in range(m.depth):
        k = m.depth - 1 - d
        last = d == m.depth - 1
        outs = ["x_out", "xt_out"] if last else ["x%d" % (i + 1), "xt%d" % (i + 1)]
        plan.append(("d%d" % d, ["x%d" % i, "xt%d" % i, "x%d" % (k + 1), "xt%d" % (k + 1)], outs, (d, i, k, last)))
        i += 1

    os.makedirs(outdir, exist_ok=True)
    files = []
    g = torch.Generator().manual_seed(0)
    for n, (name, ins, outs, fn) in enumerate(plan):
        if name.startswith("e"):
            idx = int(name[1:])
            fn = enc_fn(idx, n)
        elif name.startswith("d"):
            d, i_, k, last = fn
            # comprimentos originais = entrada do encoder da mesma camada
            fn = dec_fn(d, i_, shapes["x%d" % k][-1], shapes["xt%d" % k][-1], last)
        args = tuple(torch.randn(*shapes[k], generator=g) for k in ins)
        path = os.path.join(outdir, "htdemucs_%s.onnx" % name)
        t0 = time.time()
        with torch.no_grad():
            prog = torch.onnx.export(Part(m, ins, outs, fn).eval(), args, input_names=ins, output_names=outs,
                                     opset_version=18, dynamo=True, external_data=False, optimize=True)
        prog.save(path)
        sh = shapes_of(path)
        shapes.update(sh)
        files.append(os.path.basename(path))
        print("%s: %s -> %s  %.0f MB  (%.0fs)" % (name, ins, {k: sh[k] for k in outs},
                                                  os.path.getsize(path) / 1e6, time.time() - t0), flush=True)
    with open(os.path.join(outdir, "htdemucs_parts.txt"), "w") as f:
        f.write("\n".join(files) + "\n")
    print("ok:", len(files), "pedaços")


if __name__ == "__main__":
    main(sys.argv[1])
