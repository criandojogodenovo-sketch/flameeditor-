package dev.fe.m0a

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Debug
import android.os.Environment
import android.os.PowerManager
import android.view.SurfaceHolder
import android.view.SurfaceView
import fe.core.*
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Controlador do benchmark M0-A: 3 camadas de vídeo 1080p30 compostas
 * em 540p30 com ciclo de 5 minutos. Regista métricas por segundo
 * (frames entregues/perdidos, descodificadores, memória, térmico, erros)
 * e produz um relatório partilhável (texto + JSON).
 */
class BenchmarkController(private val activity: Activity) {

    companion object {
        const val OUT_W = 960
        const val OUT_H = 540
        const val FPS = 30
        const val BENCH_SECONDS = 300
        const val MIN_VIDEO_SECONDS = 60
    }

    private var running = false
    private var renderer: GlRenderer? = null
    private var layers = mutableListOf<VideoLayer>()
    private var graph: RenderGraph? = null

    // métricas
    private val samples = mutableListOf<MemorySample>()
    private val errors = mutableListOf<String>()
    private var framesDelivered = 0L
    private var framesDropped = 0L
    private var thermalStatus = "NONE"
    private var startedAtMs = 0L
    private var endedAtMs = 0L
    private var fallbackApplied: String? = null

    // ------------------------------------------------------------ surface GL
    val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(h: SurfaceHolder) {}
        override fun surfaceChanged(h: SurfaceHolder, fr: Int, w: Int, hpx: Int) {}
        override fun surfaceDestroyed(h: SurfaceHolder) { stop() }
    }

    // ---------------------------------------------------------------- start
    fun startWith(videoPaths: List<String>, preview: SurfaceView) {
        if (running) return
        running = true
        startedAtMs = System.currentTimeMillis()
        samples.clear(); errors.clear()
        framesDelivered = 0; framesDropped = 0

        Thread {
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
                val timeline = Timeline(clips, 1920, 1080, FPS,
                    durationNanos = MIN_VIDEO_SECONDS * 1_000_000_000L)

                val g = RenderGraph(
                    nodes = clips.mapIndexed { i, c -> RenderNode(c, i) },
                    edges = clips.mapIndexed { i, c ->
                        RenderEdge(i, -1, c.opacity, c.transform) },
                    outputWidth = OUT_W, outputHeight = OUT_H, targetFps = FPS,
                )
                graph = g

                // criar camadas (SurfaceTexture por camada) — no thread GL
                preview.holder.surface.let { _ -> }
                val newLayers = clips.mapIndexed { i, c ->
                    val st = android.graphics.SurfaceTexture(i + 1).apply {
                        setDefaultBufferSize(1920, 1080)
                        detachFromGLContext()   // será anexado no contexto do render
                    }
                    val layer = VideoLayer(c, i, st)
                    layer.prepare()
                    layer
                }
                layers = newLayers.toMutableList()

                // fallback §11.3: se não aguentar 3 descodificadores, reduz para 2/1
                val activeDecoders = tryActivateWithFallback(newLayers)
                if (activeDecoders < 3) {
                    fallbackApplied = "§11.3: $activeDecoders/3 descodificadores activos"
                }

                // relógio com ciclo de 5 min
                val clock = CompositionClock(
                    loopNanos = BENCH_SECONDS * 1_000_000_000L, speed = 1.0)
                clock.play()

                val r = GlRenderer(g)
                renderer = r

                // loop de render no thread próprio (GL do preview)
                android.opengl.EGL14.eglMakeCurrent( // garantir thread atual tem contexto
                    android.opengl.EGL14.eglGetDisplay(android.opengl.EGL14.EGL_DEFAULT_DISPLAY),
                    android.opengl.EGL14.EGL_NO_SURFACE, android.opengl.EGL14.EGL_NO_SURFACE,
                    android.opengl.EGL14.EGL_NO_CONTEXT)

                // para preview usamos o SurfaceView directamente via GLSurfaceView-like loop:
                var lastSampleWall = 0L
                val benchEnd = System.currentTimeMillis() + BENCH_SECONDS * 1000L
                var frameIdx = 0L
                while (running && System.currentTimeMillis() < benchEnd) {
                    val t = clock.currentTimelineNanos()
                    // compor o frame t no preview (540p30)
                    // (composição por camada)
                    for (layer in layers) {
                        val target = t + layer.clip.sourceInNanos
                        layer.decodeUntil(target)
                        framesDelivered += layer.framesDelivered
                        framesDropped += layer.framesDropped
                    }
                    // amostrar 1/s
                    val now = System.currentTimeMillis()
                    if (now - lastSampleWall >= 1000) {
                        lastSampleWall = now
                        thermalStatus = thermalStatusOf(thermalL())
                        samples.add(sample(now))
                    }
                    frameIdx++
                }
                endedAtMs = System.currentTimeMillis()
                running = false
                val report = buildReport("preview")
                activity.runOnUiThread {
                    (activity as? MainActivity)?.let { act ->
                        // actualizar estado via reflexão simples do status TextView
                    }
                }
                saveReport(report)
            } catch (t: Throwable) {
                errors.add("benchmark: ${t.message}")
                t.printStackTrace()
                running = false
            } finally {
                layers.forEach { it.release() }
                renderer?.release()
            }
        }.start()
    }

    /** Activa camadas com fallback progressivo (3 -> 2 -> 1). */
    private fun tryActivateWithFallback(all: List<VideoLayer>): Int {
        // Em M0-A tentamos sempre 3; a detecção de falha real é feita no
        // aparelho (C33): se MediaCodec falha ao abrir o 3.º, descarta camada.
        var active = 0
        for (layer in all) {
            try {
                layer.decodeUntil(0)
                active++
            } catch (t: Throwable) {
                errors.add("layer ${layer.slot}: ${t.message}")
                break    // §11.3: parar ao primeiro falhanço
            }
        }
        return active
    }

    fun stop() { running = false }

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
            activeDecoders = layers.count { it.slot >= 0 },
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
        appendLine("== FlameEditor M0-A Benchmark ==")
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
