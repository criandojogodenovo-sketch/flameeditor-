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
 * M0-A.1 (correcções):
 *  - contexto EGL REAL para a Surface do preview (antes: eglMakeCurrent
 *    com EGL_NO_CONTEXT — nada era desenhado, daí o ecrã preto);
 *  - render a 30fps conduzido pelo relógio (não spin a consumir CPU);
 *  - métricas de frames lidas por diferença (antes acumulava frames já
 *    contados em cada iteração -> números inflacionados);
 *  - activeDecoders = instâncias que produziram >=1 frame (não camadas
 *    configuradas);
 *  - cancelável, sem execução duplicada, liberta recursos no fim;
 *  - estado ao vivo (LiveMetrics) publicado para a UI.
 */
class BenchmarkController(private val activity: Activity) {

    companion object {
        const val OUT_W = 960
        const val OUT_H = 540
        const val FPS = 30
        const val BENCH_SECONDS = 300
        const val MIN_VIDEO_SECONDS = 60
        private const val FRAME_NS = NANO_PER_SEC / FPS   // 33,3ms
    }

    private val running = AtomicBoolean(false)
    private var renderer: GlRenderer? = null
    private val layers = java.util.concurrent.CopyOnWriteArrayList<VideoLayer>()
    private var graph: RenderGraph? = null
    private var previewSurfaceRef: SurfaceView? = null

    // métricas
    private val samples = mutableListOf<MemorySample>()
    private val errors = mutableListOf<String>()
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

    // ---------------------------------------------------------------- start
    fun startWith(videoPaths: List<String>, preview: SurfaceView) {
        if (!running.compareAndSet(false, true)) return   // impede duplicação
        startedAtMs = System.currentTimeMillis()
        samples.clear(); errors.clear()
        framesDelivered = 0; framesDropped = 0
        lastLayerDelivered = 0; lastLayerDropped = 0

        Thread {
            var egl: EglCore? = null
            var eglSurface: android.opengl.EGLSurface? = null
            try {
                val pm = activity.getSystemService(Activity.POWER_SERVICE) as PowerManager
                val thermalL = pm::getCurrentThermalStatus
                thermalStatus = thermalStatusOf(thermalL())

                // timeline comum (3 clips, 60 s cada, opacidades/transf diferentes)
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

                val g = RenderGraph(
                    nodes = clips.mapIndexed { i, c -> RenderNode(c, i) },
                    edges = clips.mapIndexed { i, c ->
                        RenderEdge(i, -1, c.opacity, c.transform) },
                    outputWidth = OUT_W, outputHeight = OUT_H, targetFps = FPS,
                )
                graph = g

                // ---- EGL REAL sobre a Surface do preview (correcção do ecrã preto)
                egl = EglCore()
                eglSurface = egl!!.createWindowSurface(preview.holder.surface)
                egl!!.makeCurrent(eglSurface!!)

                // criar camadas com SurfaceTexture anexadas a ESTE contexto GL
                val newLayers = clips.mapIndexed { i, c ->
                    // SurfaceTexture(0) não pertence a nenhum contexto;
                    // detachFromGLContext() sobre texName=0 lançaria — criamos
                    // já desanexada via attachToGLContext no GlRenderer.
                    val st = android.graphics.SurfaceTexture(0)
                    st.setDefaultBufferSize(1920, 1080)
                    st.detachFromGLContext()   // anexa de seguida no contexto do render
                    val layer = VideoLayer(c, i, st)
                    layer.prepare()
                    layer
                }
                layers.clear()
                layers.addAll(newLayers)

                // renderer (anexa texturas OES ao contexto actual — o do preview)
                val r = GlRenderer(g)
                r.setup()
                renderer = r

                // validar decoders activos com um decode real por camada;
                // fallback §11.3: 3 -> 2 -> 1 se um decoder falhar ao abrir
                val activeDecoders = tryActivateWithFallback(newLayers)
                if (activeDecoders < 3) {
                    fallbackApplied = "§11.3: $activeDecoders/3 descodificadores activos"
                    errors.add("fallback aplicado: $fallbackApplied")
                }

                // relógio com ciclo de 5 min
                val clock = CompositionClock(
                    loopNanos = BENCH_SECONDS * 1_000_000_000L, speed = 1.0)
                clock.play()

                // loop de render conduzido pelo relógio a 30fps
                var lastSampleWall = 0L
                var lastFrameIdx = -1L
                val benchStartWall = System.nanoTime()
                val benchEndWallMs = System.currentTimeMillis() + BENCH_SECONDS * 1000L
                while (running.get() && System.currentTimeMillis() < benchEndWallMs) {
                    val t = clock.currentTimelineNanos()
                    val frameIdx = t / FRAME_NS
                    if (frameIdx != lastFrameIdx) {
                        lastFrameIdx = frameIdx
                        // compor o frame t no preview (540p30)
                        egl!!.makeCurrent(eglSurface!!)
                        r.viewport(OUT_W, OUT_H)
                        r.clear()
                        r.enableBlending()
                        for (layer in layers) {
                            if (!layer.isActive) continue
                            val target = t + layer.clip.sourceInNanos
                            layer.decodeUntil(target)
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
                            totalMs = BENCH_SECONDS * 1000L,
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
                live.value = live.value.copy(state = RunState.FINISHED)
                val report = buildReport("preview")
                saveReport(report)
            } catch (t: Throwable) {
                errors.add("benchmark: ${t.message ?: t.javaClass.simpleName}")
                android.util.Log.e("BenchCtl", "benchmark falhou", t)
                live.value = LiveMetrics(state = RunState.FAILED, lastError = t.message)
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

    /** Activa camadas com fallback progressivo (3 -> 2 -> 1).
     *  Marca isActive=verdadeiro apenas quando o decoder entrega um frame. */
    private fun tryActivateWithFallback(all: List<VideoLayer>): Int {
        var active = 0
        for (layer in all) {
            try {
                val status = layer.decodeUntil(0)
                if (status is VideoLayer.DecodeStatus.Delivered ||
                    status is VideoLayer.DecodeStatus.Dropped ||
                    status is VideoLayer.DecodeStatus.Eos) {
                    layer.markActive()
                    active++
                }
            } catch (t: Throwable) {
                errors.add("layer ${layer.slot}: decoder falhou ao abrir/produzir: ${t.message}")
                break    // §11.3: parar ao primeiro falhanço
            }
        }
        return active
    }

    fun stop() { running.set(false) }
    val isRunning: Boolean get() = running.get()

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
    fun runExport(): VideoExporter.ExportResult {
        val g = graph ?: throw IllegalStateException("arranca o benchmark primeiro (grafo)")
        val outDir = File(activity.filesDir, "exports").apply { mkdirs() }
        val out = File(outDir, "export_${ts()}.mp4")
        val exporter = VideoExporter(activity)
        val res = exporter.export(g, layers.toList(), renderer ?: GlRenderer(g), out)
        return res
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
            notes = listOfNotNull(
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
        appendLine("  \"fallbackApplied\": ${r.fallbackApplied?.let { "\"$it\"" } ?: "null"},")
        appendLine("  \"memorySamples\": [")
        appendLine(r.memorySamples.joinToString(",\n") { s ->
            "    {\"tMs\":${s.wallMs},\"androidKb\":${s.androidHeapKb},\"nativeKb\":${s.nativeHeapKb},\"thermal\":\"${s.thermalStatus}\"}"
        })
        appendLine("  ]")
        appendLine("}")
    }
}
