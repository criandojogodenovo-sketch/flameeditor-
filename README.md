# flameeditor — M0-A (Android)

Implementação do marco M0-A da especificação 0.4: prova de desempenho do
motor de vídeo multicamada em Android (OpenGL ES + MediaCodec + Oboe),
com núcleo comum Kotlin sem dependências de Android.

> Nome "flameeditor" é provisório; o applicationId é neutro (`dev.fe.m0a`).
> Âmbito: **só M0-A (Android)**. Desktop/Skiko ficam para M0-B (§4.4/§26
> sobrepõem-se a esta decisão — o núcleo está pronto para isso).

## Estrutura

| Módulo | Conteúdo |
| --- | --- |
| `core/` | Kotlin JVM puro: modelo de timeline, relógio de composição, grafo de render, métricas, proxy, HDR/VFR, SSIM/PSNR. **Sem Android.** |
| `app/` | Android: 3 camadas MediaCodec → SurfaceTexture → GL ES; benchmark 540p30/5 min; export H.264; proxy; DSP C++20 + Oboe. |
| `app/src/main/cpp/` | C++20: `fe_dsp.h` (ganho/mistura/corte à amostra, deriva A/V), `audio_engine.cpp` (Oboe), `fe_jni.cpp`. |

## Comandos

```bash
./gradlew :core:test              # testes unitários do núcleo (19 testes)
./gradlew :app:testDebugUnitTest  # testes JVM do app
./gradlew :app:assembleDebug      # APK (arm64-v8a + x86_64)
./gradlew :app:connectedAndroidTest  # testes instrumentados (aparelho)

# Testes PCM do DSP em host (também correm na CI):
mkdir build-host && cd build-host
cmake -DFE_BUILD_TESTS=ON ../app/src/main/cpp && cmake --build . --target fe_dsp_test
ctest --output-on-failure
```

## Benchmark no aparelho (Realme C33)

1. Instalar o APK (CI: artefacto `app-debug-apk`).
2. "1. Escolher 3 vídeos (SAF)" — 3 vídeos H.264 1080p30, min. 60 s.
3. "2. Arrancar benchmark 5 min" — compõe 540p30 em ciclo, regista
   frames entregues/perdidos, descodificadores activos, memória (1/s),
   térmico e erros.
4. "3. Exportar relatório" — partilha o relatório (texto + JSON em
   `files/reports/`).
5. "4. Export H.264 + SSIM/PSNR", "5. Gerar proxy 540p",
   "6. DSP áudio + deriva A/V", "7. Sonda HDR/VFR".

Critério de referência (aparelho de referência): ≥ 99% frames entregues,
sem paragens/crash/ANR, memória estável. No C33: medir e registar; se não
aguentar 3 descodificadores, o código aplica o fallback do §11.3 e o
relatório indica qual foi aplicado.

## Dependências e licenças (M0-A)

Ver `docs/DEPENDENCIES.md`.

## Estado

M0-A implementado na sandbox **sem aparelho**: tudo o que exige aparelho
está marcado NÃO TESTADO no relatório final. APK compilado não prova
funcionamento — ver `docs/TESTING.md`.
