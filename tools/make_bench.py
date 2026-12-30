"""Gera assets/ai_bench.onnx: codificador convolucional no formato do ramo espectral do HTDemucs.
Pesos em padrão repetido (comprime bem no APK; para medir velocidade o valor não importa)."""
import sys
import numpy as np
import onnx
from onnx import helper, TensorProto, numpy_helper

rng = np.random.default_rng(1)
base = (rng.standard_normal(4096) * 0.02).astype(np.float32)

def w(shape):
    n = int(np.prod(shape))
    return np.resize(base, n).reshape(shape)

nodes, inits = [], []
def conv(x, cin, cout, k, s, p, name):
    wn, bn = name + "_w", name + "_b"
    inits.append(numpy_helper.from_array(w((cout, cin) + k), wn))
    inits.append(numpy_helper.from_array(np.zeros(cout, np.float32), bn))
    y = name + "_y"
    nodes.append(helper.make_node("Conv", [x, wn, bn], [y], kernel_shape=list(k), strides=list(s), pads=list(p)))
    r = name + "_r"
    nodes.append(helper.make_node("Relu", [y], [r]))
    return r

x = "spec"
h = conv(x, 4, 48, (8, 1), (4, 1), (2, 0, 2, 0), "enc1")
h = conv(h, 48, 96, (8, 1), (4, 1), (2, 0, 2, 0), "enc2")
h = conv(h, 96, 192, (8, 1), (4, 1), (2, 0, 2, 0), "enc3")
h = conv(h, 192, 384, (8, 1), (4, 1), (2, 0, 2, 0), "enc4")
for i in range(3):
    t = conv(h, 384, 384, (3, 3), (1, 1), (1, 1, 1, 1), f"res{i}")
    a = f"add{i}"
    nodes.append(helper.make_node("Add", [h, t], [a]))
    h = a
nodes.append(helper.make_node("Identity", [h], ["out"]))
g = helper.make_graph(nodes, "bench",
                      [helper.make_tensor_value_info("spec", TensorProto.FLOAT, [1, 4, 2048, 128])],
                      [helper.make_tensor_value_info("out", TensorProto.FLOAT, [1, 384, 8, 128])], inits)
m = helper.make_model(g, opset_imports=[helper.make_opsetid("", 17)], producer_name="groove")
m.ir_version = 9
onnx.checker.check_model(m)
onnx.save(m, sys.argv[1])
macs = 4*48*8*512*128 + 48*96*8*128*128 + 96*192*8*32*128 + 192*384*8*8*128 + 3*384*384*9*8*128
print("ok", sys.argv[1], "GMAC=%.2f" % (macs / 1e9))
