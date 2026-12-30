// Acesso compartilhado ao ONNX Runtime (carregado sob demanda por dlopen).
#pragma once
#include <string>
#include "onnxruntime_c_api.h"

namespace groove {
/** Carrega o ONNX Runtime na 1ª chamada. Devolve nullptr e preenche err se não deu. */
const OrtApi *ortApi(std::string &err);
OrtEnv *ortEnv();
}
