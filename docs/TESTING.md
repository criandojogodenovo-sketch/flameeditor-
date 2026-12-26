# Plano de testes M0-A e estado de verificação

Sandbox sem aparelho: **nada que dependa de aparelho é PASS sem o relatório
do utilizador**. APK compilado não prova funcionamento.

## O que foi verificado na sandbox (PASS local)

| Item | Verificação |
| --- | --- |
| `:core` (Kotlin puro) | `./gradlew :core:test` — 19 testes PASS |
| DSP C++20 (PCM) | ctest em host — ver secção abaixo |
| Compilação APK | `./gradlew :app:assembleDebug` — APK produzido |
| CI | workflow `.github/workflows/android.yml` (corre no push) |

## O que NÃO FOI TESTADO (exige aparelho)

Tudo o que precisa de MediaCodec/GL/Oboe reais:

1. Benchmark 3×1080p30 → preview 540p30 em ciclo de 5 min (frames
   entregues/perdidos ≥ 99%, memória, térmico).
2. Export H.264 com o mesmo grafo + SSIM/PSNR preview/export.
3. Geração/leitura de proxy no aparelho.
4. Oboe a tocar áudio + medição de deriva A/V real.
5. Sonda HDR/VFR sobre ficheiros reais.
6. Fallback §11.3 no C33 (se não aguentar 3 descodificadores).

## Passos para testar no Realme C33

1. Retirar o APK: artefacto `app-debug-apk` da GitHub Actions (ou
   `./gradlew :app:assembleDebug` e `app/build/outputs/apk/debug/app-debug.apk`).
2. `adb install app-debug.apk`
3. Abrir "FE M0-A Benchmark".
4. Botão 1 — escolher 3 vídeos H.264 1080p30 (≥ 60 s; gravados na câmara
   do próprio telemóvel servem).
5. Botão 2 — arranca o benchmark de 5 minutos: observar que o preview
   compõe as 3 camadas (opacidades 1.0/0.7/0.5) sem paragens.
6. Botão 3 — partilhar o relatório: enviar por email/WhatsApp ao
   utilizador; o ficheiro tem frames entregues/perdidos, memória por
   segundo, térmico e erros.
7. Botão 4 — export H.264 (gera MP4 e escreve SSIM/PSNR no ecrã).
8. Botão 5 — gerar proxy 540p do primeiro vídeo.
9. Botão 6 — demo do DSP (deve mostrar valores esperados: gain 0.250,
   mix 0.500, cut 48000→36000, drift 40 ms).
10. Botão 7 — sonda HDR/VFR: confirma resolução/fps/HDR/VFR de cada vídeo.

Se o C33 não aguentar 3 descodificadores, o relatório deve dizer qual o
fallback §11.3 aplicado (3→2→1 descodificadores) — o código tenta 3 e
regista o falhanço.

## Testes instrumentados (opcional, para desenvolvedor)

`./gradlew :app:connectedAndroidTest` com o C33 ligado corre
`NativeDspInstrumentedTest` (DSP C++ + Oboe no aparelho).
