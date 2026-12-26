package dev.fe.m0a

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.core.content.FileProvider
import fe.core.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Controlador do benchmark M0-A: 3 camadas de vídeo 1080p30 compostas
 * em 540p30 com ciclo de 5 minutos. Regista métricas por segundo
 * (frames entregues/perdidos, descodificadores, memória, térmico, erros)
 * e produz um relatório partilhável (texto + JSON).
 *
 * Correcções da auditoria M0-A.1 (ronda 2):
 *  - ACTIVAÇÃO: decodeFirstFrame() com timeout por camada (o decoder
 *    precisa de várias iterações antes do 1º frame — antes 0/3 activos);
 *  - CICLO: no EOS do material, seek+flush e continuar (vídeos < 5 min
 *    REPETEM); vídeos <60 s ou não-1080p30 geram AVISO de teste inválido
 *    (continuam a correr em ciclo);
 *  - VIEWPORT REAL: o viewport do preview é o da Surface do SurfaceView
 *    (não 960×540 fixo) e a projecção faz aspect-fit do canvas;
 *  - CANCELADO vs TERMINADO: stop() (botão/superfície destruída) dá
 *    CANCELLED; só o fim natural do ciclo dá FINISHED;
 *  - EXPORT INDEPENDENTE: runExport() cria o PRÓPRIO grafo/camadas/EGL
 *    (as camadas do benchmark são libertadas no fim da sessão) e falha
 *    se 0 camadas activas.
 */
class BenchmarkController(private val activity: Activity) {

    companion object {
        const val OUT_W = 960
        const val OUT_H = 540
        const val FPS = 30
        const val BENCH_SECONDS = 300
        const val MIN_VIDEO_SECONDS = 60
        const val ACTIVATE_TIMEOUT_MS = 3_000L
        private const val FRAME_NS = NANO_PER_SEC / FPS   // 33,3ms
    }

    private val running = AtomicBoolean(false)
    private var renderer: GlRenderer? = null
    private val layers = java.util.concurrent.CopyOnWriteArrayList<VideoLayer>()
    private var graph: RenderGraph? = null
    private var previewSurfaceRef: SurfaceView? = null
    private var lastVideoPaths: List<String> = emptyList()
    @Volatile private var cancelRequested = false

    // métricas
    private val samples = mutableListOf<MemorySample>()
    private val errors = mutableListOf<String>()
    private val warnings = mutableListOf<String>()
    private var framesDelivered = 0L
    private var framesDropped = 0L
    private var lastLayerDelivered = 0L
    private var lastLayerDropped = 0L
    private var thermalStatus = "NONE"
    private var startedAtMs = 0L
    private var endedAtMs = 0L
    private var fallbackApplied: String? = null

    /** Estado ao vivo para a UI de diagnóstico (M0-A.1). */
    val live = MutableStateFlow(LiveMetrics())

    // ------------------------------------------------------------ surface GL
    val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(h: SurfaceHolder) {}
        override fun surfaceChanged(h: SurfaceHolder, fr: Int, w: Int, hpx: Int) {}
        override fun surfaceDestroyed(h: SurfaceHolder) { stop() }
    }

    /** Grafo de 3 camadas a partir dos caminhos (partilhado por preview/export). */
    fun buildGraphFor(videoPaths: List<String>): RenderGraph {
        val clips = videoPaths.take(3).mapIndexed { i, p ->
            Clip(
                id = "v$i", mediaPath = p, kind = ClipKind.VIDEO,
                sourceInNanos = 0, sourceOutNanos = MIN_VIDEO_SECONDS * 1_000_000_000L,
                timelineInNanos = 0L,
                opacity = floatArrayOf(1.0f, 0.7f, 0.5f)[i],
                transform = Transform2D(
                    translateX = 0.02f * (i - 1), translateY = 0.02f * (i - 1),
                    scale = 1f - 0.05f * i, rotationDegrees = 0f),
                trackIndex = i, zOrder = i,
            )
        }
        return RenderGraph(
            nodes = clips.mapIndexed { i, c -> RenderNode(c, i) },
            edges = clips.mapIndexed { i, c ->
                RenderEdge(i, -1, c.opacity, c.transform) },
            outputWidth = OUT_W, outputHeight = OUT_H, targetFps = FPS,
        )
    }

    /** Cria uma camada com SurfaceTexture desanexada (o renderer anexa ao EGL actual). */
    private fun newLayer(clip: Clip, slot: Int): VideoLayer {
        val st = android.graphics.SurfaceTexture(0)
        st.setDefaultBufferSize(1920, 1080)
        st.detachFromGLContext()   // fica desanexada; GlRenderer faz attachToGLContext
        val layer = VideoLayer(clip, slot, st)
        layer.prepare()
        return layer
    }

    /**
     * Activa camadas com fallback progressivo (3 -> 2 -> 1): só conta como
     * activa uma camada cujo decoder ENTREGOU um frame (decodeFirstFrame
     * repete até sair frame ou EoS/timeout). Um decoder que falha não
     * impede tentar as restantes camadas.
     */
    fun tryActivateWithFallback(all: List<VideoLayer>): Int {
        var active = 0
        for (layer in all) {
            try {
                val status = layer.decodeFirstFrame(ACTIVATE_TIMEOUT_MS)
                if (status is VideoLayer.DecodeStatus.Delivered ||
                    status is VideoLayer.DecodeStatus.Dropped) {
                    layer.markActive()
                    active++
                } else {
                    errors.add("layer ${layer.slot}: decoder sem frames (EoS/timeout " +
                        "em ${ACTIVATE_TIMEOUT_MS}ms) — ${layer.codecName}")
                }
            } catch (t: Throwable) {
                errors.add("layer ${layer.slot}: decoder falhou ao abrir/produzir: ${t.message}")
            }
        }
        return active
    }

    // ---------------------------------------------------------------- start
    fun startWith(videoPaths: List<String>, preview: SurfaceView,
                  seconds: Int = BENCH_SECONDS) {
        if (!running.compareAndSet(false, true)) return   // impede duplicação
        startedAtMs = System.currentTimeMillis()
        samples.clear(); errors.clear(); warnings.clear()
        framesDelivered = 0; framesDropped = 0
        lastLayerDelivered = 0; lastLayerDropped = 0
        cancelRequested = false
        previewSurfaceRef = preview
        lastVideoPaths = videoPaths

        Thread {
            var egl: EglCore? = null
            var eglSurface: android.opengl.EGLSurface? = null
            try {
                val pm = activity.getSystemService(Activity.POWER_SERVICE) as PowerManager
                val thermalL = pm::getCurrentThermalStatus
                thermalStatus = thermalStatusOf(thermalL())

                // ---- AVISOS de validade do material (vídeo curto / não 1080p30)
                for (p in videoPaths.take(3)) {
                    try {
                        val h = VideoLayer.probeHeader(p)
                        if (h.durationNanos in 1 until MIN_VIDEO_SECONDS * 1_000_000_000L) {
                            warnings.add("TESTE NÃO VÁLIDO: ${File(p).name} tem " +
                                "${h.durationNanos / 1_000_000_000L}s (<${MIN_VIDEO_SECONDS}s) — " +
                                "repete em ciclo")
                        }
                        if (h.width != 1920 || h.height != 1080 ||
                            h.fps.value < 29.0 || h.fps.value > 31.0) {
                            warnings.add("TESTE NÃO VÁLIDO: ${File(p).name} é " +
                                "${h.width}×${h.height}@${"%.1f".format(h.fps.value)}fps " +
                                "(esperado 1080p30)")
                        }
                    } catch (t: Throwable) {
                        warnings.add("sonda de ${File(p).name} falhou: ${t.message}")
                    }
                }

                // timeline comum (3 clips, opacidades/transf diferentes)
                val g = buildGraphFor(videoPaths)
                graph = g

                // ---- EGL REAL sobre a Surface do preview
                egl = EglCore()
                eglSurface = egl!!.createWindowSurface(preview.holder.surface)
                egl!!.makeCurrent(eglSurface!!)

                // criar camadas com SurfaceTexture anexadas a ESTE contexto GL
                val newLayers = g.nodes.mapIndexed { i, n -> newLayer(n.clip, i) }
                layers.clear()
                layers.addAll(newLayers)

                // renderer (anexa texturas OES ao contexto actual — o do preview)
                val r = GlRenderer(g)
                r.setup()
                renderer = r

                // validar decoders activos com decode REAL (repetir até frame)
                val activeDecoders = tryActivateWithFallback(newLayers)
                if (activeDecoders < newLayers.size) {
                    fallbackApplied = "§11.3: $activeDecoders/${newLayers.size} descodificadores activos"
                    errors.add("fallback aplicado: $fallbackApplied")
                }
                if (activeDecoders == 0) {
                    throw IllegalStateException("nenhum decoder activo — benchmark sem utilidade")
                }

                // relógio com ciclo
                val clock = CompositionClock(
                    loopNanos = seconds * 1_000_000_000L, speed = 1.0)
                clock.play()

                // loop de render conduzido pelo relógio a 30fps
                var lastSampleWall = 0L
                var lastFrameIdx = -1L
                val benchStartWall = System.nanoTime()
                val benchEndWallMs = System.currentTimeMillis() + seconds * 1000L
                while (running.get() && System.currentTimeMillis() < benchEndWallMs) {
                    val t = clock.currentTimelineNanos()
                    val frameIdx = t / FRAME_NS
                    if (frameIdx != lastFrameIdx) {
                        lastFrameIdx = frameIdx
                        // compor o frame t no preview; viewport REAL da Surface
                        egl!!.makeCurrent(eglSurface!!)
                        r.viewport(egl!!.surfaceWidth(eglSurface!!),
                                   egl!!.surfaceHeight(eglSurface!!))
                        r.clear()
                        r.enableBlending()
                        for (layer in layers) {
                            if (!layer.isActive) continue
                            val target = t + layer.clip.sourceInNanos
                            // M0-A.1 ronda 2.1: esperar que o(s) frame(s)
                            // entregue(s) CHEGUE(M) à BufferQueue antes do
                            // updateTexImage/desenhar (senão o draw mostra o
                            // frame anterior ainda em trânsito).
                            val arrBase = layer.frameSurface.framesArrived
                            val delivered = layer.framesDelivered
                            layer.decodeUntilLooped(target)
                            if (layer.framesDelivered > delivered) {
                                layer.frameSurface.awaitArrivals(
                                    arrBase + (layer.framesDelivered - delivered), 500L)
                            }
                            r.drawLayer(layer, layer.clip.opacity, layer.clip.transform)
                        }
                        egl!!.swapBuffers(eglSurface!!)
                    }

                    // métricas por diferença (não acumular frames já contados)
                    val curDel = layers.sumOf { it.framesDelivered }
                    val curDrop = layers.sumOf { it.framesDropped }
                    framesDelivered += curDel - lastLayerDelivered
                    framesDropped += curDrop - lastLayerDropped
                    lastLayerDelivered = curDel
                    lastLayerDropped = curDrop

                    // amostrar 1/s e publicar estado ao vivo
                    val now = System.currentTimeMillis()
                    if (now - lastSampleWall >= 1000) {
                        lastSampleWall = now
                        thermalStatus = thermalStatusOf(thermalL())
                        samples.add(sample(now))
                        live.value = LiveMetrics(
                            state = RunState.RUNNING,
                            elapsedMs = now - startedAtMs,
                            totalMs = seconds * 1000L,
                            framesDelivered = framesDelivered,
                            framesDropped = framesDropped,
                            activeDecoders = layers.count { it.isActive },
                            configuredDecoders = layers.size,
                            androidHeapKb = samples.last().androidHeapKb,
                            nativeHeapKb = samples.last().nativeHeapKb,
                            thermalStatus = thermalStatus,
                            lastError = errors.lastOrNull(),
                        )
                    }
                    // ritmo de 30fps sem ocupar a CPU em spin
                    val targetWall = benchStartWall + (lastFrameIdx + 1) * FRAME_NS
                    val sleepNs = targetWall - System.nanoTime()
                    if (sleepNs > 1_000_000L) Thread.sleep(sleepNs / 1_000_000L)
                }
                endedAtMs = System.currentTimeMillis()
                // cancelado (botão/surface) vs fim natural do ciclo
                live.value = live.value.copy(
                    state = if (cancelRequested) RunState.CANCELLED else RunState.FINISHED)
                val report = buildReport("preview")
                saveReport(report)
            } catch (t: Throwable) {
                errors.add("benchmark: ${t.message ?: t.javaClass.simpleName}")
                android.util.Log.e("BenchCtl", "benchmark falhou", t)
                live.value = live.value.copy(
                    state = if (cancelRequested) RunState.CANCELLED else RunState.FAILED,
                    lastError = t.message)
            } finally {
                running.set(false)
                layers.forEach { it.release() }
                layers.clear()
                try { renderer?.release() } catch (_: Exception) {}
                renderer = null
                try { eglSurface?.let { egl?.releaseSurface(it) } } catch (_: Exception) {}
                try { egl?.release() } catch (_: Exception) {}
            }
        }.start()
    }

    fun stop() {
        cancelRequested = true
        running.set(false)
    }
    val isRunning: Boolean get() = running.get()

    /** Avisos de validade do material (vídeo curto/não-1080p30) p/ UI/testes. */
    val lastWarnings: List<String> get() = warnings.toList()

    // ------------------------------------------------------------- métricas
    private fun thermalStatusOf(status: Int): String = when (status) {
        PowerManager.THERMAL_STATUS_NONE -> "NONE"
        PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
        PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
        PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
        PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
        else -> "NONE"
    }

    private fun sample(wallMs: Long): MemorySample {
        val memInfo = Debug.MemoryInfo()
        Debug.getMemoryInfo(memInfo)
        return MemorySample(
            wallMs = wallMs - startedAtMs,
            androidHeapKb = memInfo.totalPss.toLong(),
            nativeHeapKb = if (Build.VERSION.SDK_INT >= 28) memInfo.nativePss.toLong() else 0L,
            thermalStatus = thermalStatus,
        )
    }

    // -------------------------------------------------------------- export
    /**
     * M0-A.1 ronda 2: EXPORT INDEPENDENTE do benchmark — as camadas do
     * benchmark são LIBERTADAS no fim da sessão; aqui criam-se camadas
     * próprias (dentro do VideoExporter, no EGL do encoder) e FALHA se 0
     * activas. Usa os vídeos indicados ou os da última sessão.
     */
    fun runExport(videoPaths: List<String>? = null): VideoExporter.ExportResult {
        val paths = (videoPaths ?: lastVideoPaths).filter { File(it).exists() }
        if (paths.isEmpty()) {
            throw IllegalStateException("sem vídeos para exportar (importa/arranca primeiro)")
        }
        val g = buildGraphFor(paths)
        graph = g
        val outDir = File(activity.filesDir, "exports").apply { mkdirs() }
        val out = File(outDir, "export_${ts()}.mp4")
        val exporter = VideoExporter(activity)
        return exporter.export(g, out)
    }

    // --------------------------------------------------------------- proxy
    fun runProxy(source: String): ProxyRecord {
        return ProxyGenerator(activity).generate(source)
    }

    // -------------------------------------------------------------- report
    private fun ts() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    fun buildReport(phase: String): BenchmarkReport {
        val session = SessionMetrics(
            sessionStartWallMs = startedAtMs,
            framesDelivered = framesDelivered,
            framesDropped = framesDropped,
            activeDecoders = layers.count { it.isActive },
            peakAndroidHeapKb = samples.maxOfOrNull { it.androidHeapKb } ?: 0L,
            peakNativeHeapKb = samples.maxOfOrNull { it.nativeHeapKb } ?: 0L,
            thermalStatus = thermalStatus,
            errors = errors.toList(),
            durationMs = (endedAtMs - startedAtMs),
        )
        val perLayer = layers.map {
            LayerStats(nodeId = it.slot,
                framesDelivered = it.framesDelivered,
                framesDropped = it.framesDropped)
        }
        return BenchmarkReport(
            deviceModel = Build.MODEL ?: "?",
            androidVersion = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            soc = Build.HARDWARE ?: "?",
            session = session,
            memorySamples = samples.toList(),
            perLayer = perLayer,
            fallbackApplied = fallbackApplied,
            notes = warnings + listOfNotNull(
                "aparelho de referência não disponível — métricas de aparelho NÃO TESTADAS",
            ),
        )
    }

    fun saveReport(r: BenchmarkReport): File {
        val dir = File(activity.filesDir, "reports").apply { mkdirs() }
        val base = "bench_${ts()}"
        val txt = File(dir, "$base.txt")
        val json = File(dir, "$base.json")
        txt.writeText(renderText(r))
        json.writeText(renderJson(r))
        lastReport = txt
        return txt
    }

    private var lastReport: File? = null

    fun shareReport() {
        val f = lastReport ?: File(File(activity.filesDir, "reports"), "bench_${ts()}.txt").also {
            it.writeText(renderText(buildReport("share")))
        }
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", f)
        val i = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        activity.startActivity(Intent.createChooser(i, "Partilhar relatório"))
    }

    // ----------------------------------------------------------- formatação
    private fun renderText(r: BenchmarkReport): String = buildString {
        appendLine("== FlameEditor M0-A.1 Benchmark ==")
        appendLine("aparelho: ${r.deviceModel} / ${r.androidVersion} / SOC ${r.soc}")
        appendLine("fase: preview 540p30, ciclo 5 min")
        appendLine("frames entregues: ${r.session.framesDelivered}")
        appendLine("frames perdidos: ${r.session.framesDropped}")
        appendLine("ratio entregues: %.3f".format(r.session.deliveredRatio()))
        appendLine("descodificadores activos: ${r.session.activeDecoders}")
        appendLine("pico heap android: ${r.session.peakAndroidHeapKb} kB")
        appendLine("pico heap nativo: ${r.session.peakNativeHeapKb} kB")
        appendLine("térmico: ${r.session.thermalStatus}")
        r.fallbackApplied?.let { appendLine("fallback: $it") }
        appendLine("erro(s): ${r.session.errors.size}")
        r.session.errors.take(5).forEach { appendLine("  - $it") }
        appendLine("memória (1/s):")
        r.memorySamples.forEach { s ->
            appendLine("  t=%5dms android=%6dkB native=%6dkB thermal=%s".format(
                s.wallMs, s.androidHeapKb, s.nativeHeapKb, s.thermalStatus))
        }
        r.notes.forEach { appendLine("nota: $it") }
    }

    private fun renderJson(r: BenchmarkReport): String = buildString {
        appendLine("{")
        appendLine("  \"device\": \"${r.deviceModel}\", \"android\": \"${r.androidVersion}\", \"soc\": \"${r.soc}\",")
        appendLine("  \"framesDelivered\": ${r.session.framesDelivered}, \"framesDropped\": ${r.session.framesDropped},")
        appendLine("  \"activeDecoders\": ${r.session.activeDecoders},")
        appendLine("  \"peakAndroidHeapKb\": ${r.session.peakAndroidHeapKb}, \"peakNativeHeapKb\": ${r.session.peakNativeHeapKb},")
        appendLine("  \"thermalStatus\": \"${r.session.thermalStatus}\",")
        appendLine("  \"errors\": [${r.session.errors.joinToString(",") { "\"$it\"" }}],")
        appendLine("  \"warnings\": [${r.notes.joinToString(",") { "\"$it\"" }}],")
        appendLine("  \"fallbackApplied\": ${r.fallbackApplied?.let { "\"$it\"" } ?: "null"},")
        appendLine("  \"memorySamples\": [")
        appendLine(r.memorySamples.joinToString(",\n") { s ->
            "    {\"tMs\":${s.wallMs},\"androidKb\":${s.androidHeapKb},\"nativeKb\":${s.nativeHeapKb},\"thermal\":\"${s.thermalStatus}\"}"
        })
        appendLine("  ]")
        appendLine("}")
    }
}
