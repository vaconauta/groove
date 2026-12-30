# Groove

App Android pessoal: estúdio estilo FL (padrões, playlist, piano roll), DJ completo (decks, pads, biblioteca Camelot, stems) e instrumento — núcleo de áudio em C++ (Oboe + TinySoundFont + Signalsmith Stretch + demucs.cpp).

## Build (sem Gradle)

```bash
JAVA_HOME="/c/Program Files/Android/Android Studio/jbr" ./build.sh          # gera Groove.apk
JAVA_HOME="/c/Program Files/Android/Android Studio/jbr" ./build.sh install  # + adb install
```

Requisitos: Android SDK (build-tools 36.1.0, platform android-36), NDK r27c (`NDK=`, padrão `/d/Android/ndk/android-ndk-r27c`), JDK 17+.

Opcionais (fora do repositório):
- `ORT=` (padrão `/d/Android/ort`): ONNX Runtime Android + Qualcomm QNN, para a IA na NPU.
- `MP=` (padrão `/d/Android/mediapipe/lib`): MediaPipe Hand Landmarker.

`native-build/` e `out/` são gerados pelo build e não vão para o Git.
