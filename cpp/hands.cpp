// Instrumentos por mão: converte o quadro da câmera (YUV_420_888) em RGBA já girado para ficar em pé e
// espelhado (como um espelho), que é o que o MediaPipe Hand Landmarker recebe e o que a tela mostra.
#include <jni.h>
#include <cstdint>

#define JNI(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_bruno_groove_Native_##name

static inline uint8_t clamp8(int v) { return (uint8_t) (v < 0 ? 0 : (v > 255 ? 255 : v)); }

/**
 * y/u/v: planos do Image (diretos). w×h: tamanho do sensor. rot: graus no sentido horário para ficar em pé.
 * out (direto, RGBA): (rot 90/270 ? h×w : w×h) pixels. mirror: espelha na horizontal depois de girar.
 */
JNI(void, yuvToRgba)(JNIEnv *env, jclass, jobject yb, jobject ub, jobject vb, jint w, jint h, jint yRow, jint uvRow,
                     jint uvPix, jint rot, jboolean mirror, jobject outb) {
    auto *Y = (const uint8_t *) env->GetDirectBufferAddress(yb);
    auto *U = (const uint8_t *) env->GetDirectBufferAddress(ub);
    auto *V = (const uint8_t *) env->GetDirectBufferAddress(vb);
    auto *O = (uint8_t *) env->GetDirectBufferAddress(outb);
    if (!Y || !U || !V || !O) return;
    bool swap = rot == 90 || rot == 270;
    int ow = swap ? h : w, oh = swap ? w : h;
    for (int oy = 0; oy < oh; oy++) {
        uint8_t *row = O + (size_t) oy * ow * 4;
        for (int ox = 0; ox < ow; ox++) {
            int ux = mirror ? ow - 1 - ox : ox, uy = oy;
            int sx, sy;
            switch (rot) {
                case 90: sx = uy; sy = h - 1 - ux; break;
                case 180: sx = w - 1 - ux; sy = h - 1 - uy; break;
                case 270: sx = w - 1 - uy; sy = ux; break;
                default: sx = ux; sy = uy; break;
            }
            int yy = Y[(size_t) sy * yRow + sx];
            size_t ci = (size_t) (sy >> 1) * uvRow + (size_t) (sx >> 1) * uvPix;
            int u = U[ci] - 128, v = V[ci] - 128;
            int c = yy * 256 + 128; // BT.601 faixa cheia (a câmera do Android entrega 0..255)
            uint8_t *p = row + ox * 4;
            p[0] = clamp8((c + 359 * v) >> 8);
            p[1] = clamp8((c - 88 * u - 183 * v) >> 8);
            p[2] = clamp8((c + 454 * u) >> 8);
            p[3] = 255;
        }
    }
}
