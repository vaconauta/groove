#pragma once

#include "media.hpp"
#include <string>

namespace groove {

/** Separa a música em 4 stems (0 bateria, 1 baixo, 2 outros, 3 voz) e grava cada um em outPaths[i]. */
bool separateStems(const std::string &modelPath, const Audio &mix, const std::string outPaths[4], int threads,
                   std::atomic<float> *progress, std::atomic<bool> *cancel, std::string &err);

/** O mesmo, com a rede neural na NPU (ONNX + QNN). ctxPath guarda o modelo já compilado para a NPU. */
bool separateStemsNpu(const std::string &onnxPath, const std::string &ctxPath, const std::string &libDir, const Audio &mix,
                      const std::string outPaths[4], std::atomic<float> *progress, std::atomic<bool> *cancel,
                      std::string &err, std::string &info);

/**
 * Stems progressivos: os 4 buffers (44,1 kHz) nascem vazios e são preenchidos região por região,
 * começando pela agulha do deck (focus). O deck toca a mistura onde a região ainda não acendeu.
 */
struct LiveStems {
    std::shared_ptr<Audio> out[4]; // graváveis (o registro entrega como AudioPtr só-leitura)
    std::shared_ptr<RegionReady> ready;
    int mixRate = 44100;
    std::atomic<double> focus{0}; // em quadros da música
};

std::shared_ptr<LiveStems> makeLiveStems(const Audio &mix);

/** Separa no ONNX Runtime (ctxPath terminado em "_cpu" = CPU; senão NPU) preenchendo live; no fim grava outPaths. */
bool separateStemsLive(const std::string &onnxPath, const std::string &ctxPath, const std::string &libDir, const Audio &mix,
                       LiveStems &live, const std::string outPaths[4], std::atomic<float> *progress,
                       std::atomic<bool> *cancel, std::string &err, std::string &info);

} // namespace groove
