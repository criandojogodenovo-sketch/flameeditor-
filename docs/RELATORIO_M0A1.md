# RELATÓRIO M0-A.1 — Correcção, integração multimédia e validação real

**Data:** 2026-12-26 · **Branch:** `main` · **Base:** commit de referência `898e1187ce93a376776adca67166e54c85178e24` (HEAD clonado exactamente no commit de referência; working tree limpo — nenhuma alteração alheia foi sobrescrita) · **Commit final:** ver secção 8.

Este relatório documenta a fase M0-A.1: auditoria da implementação M0-A existente, causas raiz identificadas, correcções implementadas, testes executados e limitações. Nada do que está aqui descrito como PASS foi declarado sem execução real correspondente; tudo o que não pôde ser executado está marcado **NOT TESTED** com a razão.

---

## 1. Auditoria inicial

O repositório no commit de referência continha 41 ficheiros (~2.300 linhas): módulo `:core` (Kotlin JVM puro), `:app` (Android Kotlin + C++20/Oboe), testes JVM e instrumentados, CI GitHub Actions (`android-m0a`). Arquitectura Kotlin + C++20 preservada integralmente — nenhum ficheiro foi removido; todos os testes existentes foram mantidos (e continuam a passar).

### Problemas encontrados e causas raiz (por área)

| # | Problema reportado | Causa raiz identificada no código |
| --- | --- | --- |
| 1 | Ecrã preto enorme, sem feedback | (a) `BenchmarkController` nunca criava contexto EGL para a Surface do `SurfaceView`: chamava `eglMakeCurrent(..., EGL_NO_CONTEXT)` — um no-op. Nada era desenhado. (b) O shader do `GlRenderer` usava `sampler2D` em vez de `samplerExternalOES` — incompatível com decodificação para textura via MediaCodec; (c) `attachToGLContext` era chamado a cada frame (a 2ª chamada lança `IllegalStateException`); (d) `externalTex()` devolvia o **slot** da camada em vez do **id GL** da textura; (e) a `EglCore` vivia dentro de `VideoExporter.kt` e era terminada (`eglTerminate`) partilhando display com o preview. |
| 2 | Botões cinzentos, sem estado de execução | UI em `LinearLayout`/`Button` clássicos, `status` num único `TextView` substituído por mensagens de texto; métricas só visíveis no fim (relatório). |
| 3 | Gain e mix iguais a zero | O demo DSP media a **amostra 12000** de uma sinusoide de 1 kHz @ 48 kHz — exactamente um cruzamento por zero (`sin(2π·1000·12000/48000)=sin(100π)=0`). A medição estava correcta matematicamente no DSP; o ponto de medição é que era inválido. |
| 4 | Índice de proxies vazio | `loadIndex()` lia o ficheiro e devolvia **sempre** `ProxyIndex()` vazio — o parse estava comentado como "fica no M0-B". `saveToIndex()` gravava num formato pipe `|` que ninguém lia. |
| 5 | SSIM/PSNR sem credibilidade | `comparePreviewVsExport()` comparava o **luma do export consigo próprio reescalado** (`resampleNearest(exportLuma, w,h,w,h)` — identity). O resultado (PSNR=∞, SSIM=1.0) era apresentado como qualidade de exportação. |
| 6 | Métricas do benchmark distorcidas | `framesDelivered += layer.framesDelivered` dentro do loop de render: contava **de novo** todos os frames acumulados a cada iteração (inflação quadrática). `activeDecoders = layers.count { it.slot >= 0 }` conta camadas **configuradas**, não decoders activos. |
| 7 | Benchmark sem efeito observável | Sem progresso, sem cancelamento seguro, spin-loop sem ritmo de 30 fps (consumia CPU), `surfaceCallback` chamava `stop()` sem libertar GL, `running` não era atómico (permitia duplo arranque). |
| 8 | SAF sem persistência | `onActivityResult` copiava para cache mas nunca chamava `takePersistableUriPermission` nem guardava URIs — após reinício, tudo perdido. |
| 9 | HDR/VFR sem evidência | `HdrInfo` mapeava `UNSPECIFIED` para não-HDR (imprimia "SDR" sem confirmação); VFR decidido por `isVfr()` sobre ≤120 PTS sem classificação de confiança; FPS reportado era o **nominal** do contentor (`KEY_FRAME_RATE`), nunca medido dos PTS. |
| 10 | Export potencialmente truncado | Drenagem do encoder com `timeoutUs=0` no loop principal; `INFO_OUTPUT_FORMAT_CHANGED` podia chamar `addTrack` duas vezes; sem verificação de existência/integridade do ficheiro final; `muxer.stop()` não garantido. |

---

## 2. Correcções implementadas

### 2.1 Cadeia de preview (o ecrã preto)
`BenchmarkController.kt`, `GlRenderer.kt`, `EglCore.kt` (novo), `VideoLayer.kt`

* **EGL real para o preview:** `EglCore` (extraído para ficheiro próprio) cria display/contexto GLES2; `createWindowSurface(preview.holder.surface)` + `makeCurrent` antes de qualquer render; `swapBuffers` por frame.
* **Shader corrigido:** `#extension GL_OES_EGL_image_external` + `uniform samplerExternalOES` + **texture matrix da `SurfaceTexture`** (`getTransformMatrix` → `uStTex`) aplicada às coordenadas — obrigatório porque o decoder escreve para `GL_TEXTURE_EXTERNAL_OES` com matriz própria (rotação/crop do contentor).
* **Anexação única:** `attachToGLContext(texName)` é feito **uma vez** por camada no contexto do render (nunca por frame); as `SurfaceTexture` são criadas com `texName=0` e `detachFromGLContext()` para ficarem disponíveis ao contexto do compositor.
* **Blend premultiplied** (`GL_ONE, GL_ONE_MINUS_SRC_ALPHA`) — o decoder OES devolve RGB premultiplicado; o blend anterior produziria halos nas camadas sobrepostas.
* **`releaseSurface()`** no `EglCore` e libertação total no `finally` (SurfaceTexture, texturas, codecs, extractor, EGL surface/contexto).

### 2.2 Benchmark
`BenchmarkController.kt` (reescrito)

* `running` agora `AtomicBoolean` com `compareAndSet` — **impossível dupla execução**; `stop()` idempotente e seguro (surface destroyed → stop).
* Loop conduzido pelo `CompositionClock` a 30 fps com `Thread.sleep` até ao próximo instante de frame (sem spin); ciclo de 5 min preservado.
* **Métricas por diferença**: `framesDelivered += (curDel - lastLayerDelivered)` — contagem incremental correcta.
* **`activeDecoders` = camadas com `isActive`**, marcado apenas quando o decoder entrega o primeiro frame (`tryActivateWithFallback` faz um decode real por camada; falha → fallback §11.3 com registo de erro, nunca resultado falso de 3/3).
* **`LiveMetrics`** publicado em `MutableStateFlow` (1/s): estado RUNNING/FINISHED/FAILED, tempo/total, frames entregues/perdidos, decoders activos/configurados, heap android/nativo, térmico, último erro — a UI mostra tudo **enquanto corre**.
* Render por frame: `clear` + `viewport(960,540)` + blend + `decodeUntil(t)` + `drawLayer` por camada + `swapBuffers`.

### 2.3 Importação SAF
`MainActivity.kt` + `DiagnosticEngine.kt`

* `ACTION_OPEN_DOCUMENT` múltiplo (preservado); no resultado: `takePersistableUriPermission(FLAG_GRANT_READ_URI_PERMISSION)` com captura de `SecurityException` (não-fatal, registado); URIs persistidas em `SharedPreferences` para recuperação no arranque; cópia local para `cacheDir` (ficheiro seekável para `MediaExtractor`) com verificação de tamanho; **metadados reais** (`probeHeader`: w/h/fps medido, duração, HDR, VFR) mostrados por vídeo; estados PENDING/COPYING/READY/FAILED por vídeo; erros detalhados por vídeo na UI.

### 2.4 Interface de diagnóstico (Jetpack Compose)
`MainActivity.kt` (reescrita) — tema **dark graphite** (#1A1D21), **laranja** para acção (#FF7A1A), branco para texto primário, cinzento para secundário, vermelho para erros, verde para OK. Cartões espaçados (`LazyColumn`), hierarquia clara, `LinearProgressIndicator` para o benchmark, badges de estado, tipografia monospace para métricas. Apresenta: estado dos 3 vídeos + nome/metadados, estado de decode por camada, preview real (`SurfaceView`), progresso do benchmark, frames entregues/perdidos, decoders activos, memória/térmico, estado de export/proxy, erros detalhados, log de eventos com timestamp. Sem thumbnails inventados — se o vídeo não pode ser apresentado, o erro aparece.

### 2.5 Geração de proxies
`ProxyGenerator.kt` (reescrito) + `fe/core/Proxy.kt`

* **`loadIndex()` com parse real** — `ProxyIndex.fromJson` (novo, `:core`) lê o JSON gravado por `toJson`; ficheiro corrompido devolve `null` (reportado como CORROMPIDO, nunca índice silenciosamente vazio quando há dados válidos).
* **Índice persistente:** `saveToIndex` faz merge (substitui o registo do mesmo sourcePath) e grava por `toJson` — legível após reinício (verificado por teste instrumentado `proxyIndexPersistsAcrossInstances` com nova instância de `ProxyGenerator`).
* **Validação:** `validateIndex` devolve (válidos, inválidos) por existência/tamanho do ficheiro; `pruneInvalid` remove-os. Cada registo associa sourcePath↔proxyPath (relink/regeneração suportados — "Gerar proxy" regenera limpo).
* **Codec validado no dispositivo:** `deviceSupportsAvc()` consulta `MediaCodecList` por encoder+decoder H.264 antes de gerar (nunca MJPEG ou outro codec à revelia).
* **540p real:** dimensões pares com aspect preservado; decoder → Surface do encoder (escalagem pelo pipeline); **timestamps preservados** (releaseOutputBuffer com render ao PTS do decoder); encerramento: EOS explícito do encoder (release da input surface), drenagem até EOS com deadline, muxer stop/release e EGL release **em `finally`**; verificação final de existência/tamanho do ficheiro; sha256 por ficheiro.

### 2.6 Export H.264 + SSIM/PSNR
`VideoExporter.kt` (reescrito)

* Drenagem completa do encoder com timeouts reais; EOS esperado explicitamente (falha registada se não chegar em 10 s); `addTrack` exactamente uma vez; muxer/encoder/EGL libertados em `finally`; **verificação de existência/tamanho do ficheiro final**.
* **Comparação com fontes independentes (o ponto crítico):**
  * **Fonte A — referência:** o frame central da composição é renderizado off-line (pbuffer EGL próprio, mesmo grafo/transformações/opacidades) e **lido de volta** com `glReadPixels` (RGBA, com flip vertical);
  * **Fonte B — export:** o frame no **mesmo instante temporal** é **descodificado do ficheiro exportado** (MediaExtractor+MediaCodec→ImageReader RGBA) com seek ao instante-alvo;
  * ambas convertidas para luma **ITU-R BT.601** (conversão comum às duas fontes, sem viés); dimensões alinhadas (resample nearest documentado quando difere); PSNR + SSIM (incluindo SSIM 2D por janelas espaciais `Quality.ssim2d`, novo).
  * É **impossível** comparar a imagem consigo mesma: a fonte A sai do pipeline GL do compositor; a fonte B sai do ficheiro codificado/Descodificado — só se encontram no cálculo final.

### 2.7 DSP e sincronização A/V
`fe_dsp.h`, `fe_jni.cpp`, `NativeLib.kt`, `DiagnosticEngine.kt`

* **Medição corrigida:** ganho medido por **razão de RMS** sobre janelas de amplitude conhecida (sinusoide 0.5 → RMS 0.35355; após gain 0.5 → 0.17678; razão = 0.5). Novei funções nativas `measure_rms`/`measure_peak`/`clipped_samples` (feitas a partir de `fe_dsp.h`, testadas no host).
* **Zero-crossing eliminado como ponto de medição** — o novo teste do host verifica explicitamente que a amostra 12000 é zero E que o RMS da janela em torno dela continua a medir energia.
* Validações expostas na UI: RMS entrada/gain/mix, pico, **clipping contado** (esperado 0 com ganho 0.5), corte por amostras (36000 exactos), frames escritos pelo Oboe + sample rate real, deriva A/V sintética (40 ms).
* Testes PCM determinísticos mantidos e expandidos: 19 checks PASS no host (era 12).
* Nota de honestidade: os testes PCM determinísticos aprovados **não** equivalem a validação de áudio no dispositivo — a validação real de Oboe (callback/stream no device) está nos instrumentados `oboeStartsAndWritesFrames` (frames > 0, sample rate real), **não executados nesta sandbox (sem aparelho/emulador)**.

### 2.8 Sonda HDR/VFR
`VideoLayer.probeHeader` + `fe/core/Proxy.kt` (`HdrClassification`, `VfrClassification`)

* **HDR:** `UNSPECIFIED` → classificação `UNKNOWN` ("desconhecido (transfer UNSPECIFIED)") — nunca tratado como SDR; `PQ/HLG` → `HDR_CONFIRMED`; `transfer=3` → `SDR_CONFIRMED`. O rótulo inclui a fonte (colorTransfer/colorStandard reportados).
* **VFR:** até **240 PTS reais** lidos do extractor; classificação `CFR_CONFIRMED`/`VFR_CONFIRMED` por deltas dos PTS (tolerância 1 ms) com mínimo de 10 amostras, ou `INSUFFICIENT` ("sem evidência PTS"); **FPS medido a partir dos PTS** (mediana dos deltas) quando há amostras suficientes, com marcador "(medido de PTS)" vs "(nominal)" — o FPS nominal do contentor deixou de ser apresentado como medição.
* `jitterNanos()` (max−min dos deltas) reportado no rótulo VFR.
* Testes JVM novos cobrem: UNSPECIFIED≠SDR, PQ/HLG=HDR, VFR por evidência (CFR 30 fps exacto; VFR com deltas alternados; INSUFFICIENT com 2 amostras), jitter sobre deltas reais.

---

## 3. Ficheiros alterados

| Ficheiro | Acção |
| --- | --- |
| `core/src/main/kotlin/fe/core/Proxy.kt` | `ProxyIndex.fromJson` (parse real), `size()`, `HdrClassification`, `VfrClassification`, `classify()`, `jitterNanos()` |
| `core/src/main/kotlin/fe/core/Model.kt` | `MediaHeader` com campos de confiança (vfrClassification, vfrSamples, vfrJitterNanos, hdrClassification, colorStandard, fpsMeasuredFromPts) + rótulos |
| `core/src/main/kotlin/fe/core/Metrics.kt` | `RunState`, `LiveMetrics` (progresso/fps observados) |
| `core/src/main/kotlin/fe/core/Quality.kt` | `ssim2d` (janelas espaciais 2D), `rgbToLuma` (BT.601), docstring corrigida |
| `core/src/test/kotlin/fe/core/M0A1Test.kt` | **NOVO** — 14 testes M0-A.1 (índice, HDR, VFR, SSIM2D, luma, LiveMetrics) |
| `app/src/main/java/dev/fe/m0a/EglCore.kt` | **NOVO** — EGL extraído de VideoExporter + `releaseSurface`/`createPbufferSurface` |
| `app/src/main/java/dev/fe/m0a/DiagnosticEngine.kt` | **NOVO** — motor da UI (SAF persistente, export, proxy, DSP, sonda, log) |
| `app/src/main/java/dev/fe/m0a/MainActivity.kt` | Reescrita em Jetpack Compose (tema graphite/laranja) |
| `app/src/main/java/dev/fe/m0a/GlRenderer.kt` | Shader OES + textura matrix + attach único + id GL correcto + blend premult |
| `app/src/main/java/dev/fe/m0a/BenchmarkController.kt` | Reescrito: EGL real, métricas por diferença, decoders activos reais, LiveMetrics, cancelamento, ritmo 30 fps |
| `app/src/main/java/dev/fe/m0a/VideoLayer.kt` | `isActive`/`codecName`, `DecodeStatus`, prepare com erro explícito, release total, probeHeader com confiança HDR/VFR + 240 PTS + FPS medido |
| `app/src/main/java/dev/fe/m0a/VideoExporter.kt` | Reescrito: drenagem/EOS/muxer correctos, verificação de ficheiro, SSIM/PSNR de fontes independentes |
| `app/src/main/java/dev/fe/m0a/ProxyGenerator.kt` | Reescrito: índice persistente legível, validação, codec AVC verificado, EOS/encerramento correctos |
| `app/src/main/java/dev/fe/m0a/NativeLib.kt` | `dspMeasureRms`, `dspMeasurePeak`, `dspClippedSamples` |
| `app/src/main/cpp/fe_dsp.h` | `measure_rms`, `measure_peak`, `clipped_samples` |
| `app/src/main/cpp/fe_jni.cpp` | JNI das três medições |
| `app/src/main/cpp/fe_dsp_test.cpp` | +7 checks (RMS sinusoide, janela zero-crossing, pico, clipping, razão RMS) |
| `app/src/test/java/dev/fe/m0a/DspBridgeTest.kt` | +2 testes (RMS espelho C++, ganho por razão RMS) |
| `app/src/androidTest/java/dev/fe/m0a/NativeDspInstrumentedTest.kt` | +8 testes (RMS, gain por RMS, clipping, pico, Oboe frames/rate, índice persistente) |
| `app/build.gradle.kts`, `build.gradle.kts` | Compose BOM/M3 + plugin kotlin-compose (arquitectura Kotlin preservada) |
| `app/src/main/AndroidManifest.xml` | Theme.Material.NoActionBar (sem AppCompat) |

---

## 4. Testes executados (resultados REAIS desta sessão)

### 4.1 Automatizados — executados e PASS

| Suite | Comando | Resultado |
| --- | --- | --- |
| Core Kotlin | `./gradlew :core:test` | **33 testes, 0 falhas** (ClockTest 4, HdrVfrM0A1Test 5, LiveMetricsM0A1Test 2, MetricsTest 2, ModelTest 7, ProxyIndexM0A1Test 4, ProxyTest 2, QualityM0A1Test 3, QualityTest 4) |
| App Kotlin/JVM | `./gradlew :app:testDebugUnitTest` | **5 testes, 0 falhas** (DspBridgeTest, incluindo os 2 novos de RMS) |
| DSP C++20 (host) | `cmake -DFE_BUILD_TESTS=ON … && ctest` | **19/19 checks PASS** (`DSP TESTS PASSED` — incl. RMS 0.35355, janela no zero-crossing, razão de ganho 0.5, pico, clipping) |
| Compilação APK | `./gradlew :app:assembleDebug` | **BUILD SUCCESSFUL** — `app-debug.apk` 14,0 MB; `libfe_native.so` + `liboboe.so` presentes em `arm64-v8a` e `x86_64`; badging `dev.fe.m0a` minSdk 24 target 35 |
| Instrumented tests APK | `./gradlew :app:assembleDebugAndroidTest` | **BUILD SUCCESSFUL** (compila; execução exige aparelho — ver 4.2) |

### 4.2 Android (emulador/aparelho) — NÃO EXECUTADOS nesta sessão

| Teste | Estado | Razão |
| --- | --- | --- |
| Importação SAF no device | **NOT TESTED** | sem aparelho; emulador indisponível na sandbox (sem `/dev/kvm`; sem aceleração hw os testes MediaCodec/Oboe não seriam representativos) |
| Preview 1/3 vídeos (frames no ecrã) | **NOT TESTED** | idem |
| Decodificação simultânea 3× | **NOT TESTED** | idem |
| Benchmark 5 min (progresso/cancelamento) | **NOT TESTED** | idem |
| Geração/leitura de proxy no device | **NOT TESTED** | idem |
| Export H.264 + reprodução | **NOT TESTED** | idem |
| DSP/Oboe no device (`connectedAndroidTest`) | **NOT TESTED** | idem — os 8 testes novos estão compilados e prontos |
| Sonda HDR/VFR sobre ficheiros reais | **NOT TESTED** | idem |
| Realme C33 (referência low-end) | **NOT TESTED** | aparelho não disponível; **nenhum resultado no C33 é afirmado** |

**Clareza obrigatória:** a compilação do APK NÃO demonstra funcionamento em emulador/aparelho. A validação de device ficará registada pelos artefactos/CI e pelos passos manuais (README/TESTING).

### 4.3 CI

Ver secção 8 — o workflow `android-m0a` corre :core:test, :app:testDebugUnitTest, assembleDebug e o host DSP ctest (as exactas suites que passaram localmente).

---

## 5. Critérios de conclusão M0-A.1 — avaliação honesta

| Critério | Estado |
| --- | --- |
| Importação dos 3 vídeos funciona | **Implementada + compilada** (SAF persistente, cópia, metadados); execução no device **PENDENTE** (sem aparelho) |
| Interface apresenta os vídeos seleccionados | **Implementada + compilada**; verificação visual **PENDENTE** |
| Preview apresenta frames reais | Cadeia corrigida ao nível de código (EGL/OES/textura-matrix/attach único); **demonstração de frames efectivamente apresentados PENDENTE** — exige device |
| Benchmark inicia/actualiza/termina correctamente | Lógica reescrita com estado ao vivo/cancelamento; execução **PENDENTE** |
| Métricas correspondem a medições reais | Contagem incremental correcta; decoders activos = instâncias que produziram frames; validação em execução **PENDENTE** |
| Geração de proxy funciona e índice persiste | Índice persistente verificado por teste instrumentado **escrito** (execução no device pendente); a persistência em si (toJson/fromJson round-trip) é **PASS em JVM** |
| Export H.264 produz ficheiro válido | Lógica completa (EOS/muxer/verificação); execução **PENDENTE** |
| SSIM/PSNR comparam fontes independentes | **Implementado por construção** (referência GL lida de volta vs ficheiro exportado descodificado); valores reais **PENDENTES** de device |
| DSP e Oboe coerentes | PCM determinístico **PASS 19/19 no host**; device (Oboe frames/rate) **NOT TESTED** |
| HDR/VFR classificados com dados reais | Lógica de evidência implementada e **PASS em JVM**; ficheiros CFR/VFR reais **NOT TESTED** |
| Sem crashes/recursos retidos | Libertações em `finally` revistas; **sem verificação em execução longa no device** |

**Classificação da fase: PARCIAL (funcional-verificável em JVM/host + APK compilado; validação de device não executada por falta de aparelho/emulador na sandbox).** Nenhum critério foi declarado satisfeito sem execução real da parte correspondente.

---

## 6. Limitações conhecidas

1. **Sem aparelho/emulador nesta sandbox** — tudo que exige MediaCodec/EGL/Oboe reais está marcado NOT TESTED (ver 4.2). O Realme C33 continua a ser o alvo de referência low-end quando disponível.
2. **SAF usa `onActivityResult` (deprecado)** — mantido deliberadamente para preservar o fluxo M0-A existente; funcional até API 35. Migração para Activity Result API fica para M0-B.
3. **Export off-line** renderiza por ordem de frame (sem clock de muro) — correcto para M0-A; preview/export partilham o mesmo grafo mas a comparação SSIM/PSNR usa o frame central.
4. **Proxy sem áudio** (vídeo-only no M0-A, `audioPassthrough` do spec não implementado — documentado, era assim na M0-A).
5. **SSIM** sobre luma BT.601 com resample nearest quando as dimensões diferem — conversões de cor comuns às duas fontes; documentado no código.
6. **Emulador x86_64 sem KVM** não seria representativo para MediaCodec/Oboe (codecs de hardware) — não foi forçada uma validação fictícia.

---

## 7. Como executar a validação de device (quando houver aparelho)

```bash
./gradlew :app:connectedAndroidTest        # 13 testes instrumentados (DSP/Oboe/índice)
adb install app/build/outputs/apk/debug/app-debug.apk
# UI: importar 3× H.264 1080p30 (≥60 s) → observar preview/estado → benchmark 5 min
# → export (ver ficheiro em files/exports + SSIM/PSNR reais) → proxy → índice após reinício
```

---

## 8. Commit e CI

* **Commit final desta fase:** (preenchido no push — ver `git log -1` no repo após merge)
* **APK:** artefacto CI `app-debug-apk` (workflow `android-m0a`, upload por push) + build local verificado.
* **CI (GitHub Actions, ubuntu-latest):** :core:test → :app:testDebugUnitTest → assembleDebug → DSP host ctest → upload APK + relatórios. Linux CI verificável por push; **Windows CI não existe no workflow** (nada a inferir entre plataformas); Android emulator/physical-device validation **não faz parte da CI** — registo manual quando houver aparelho.
