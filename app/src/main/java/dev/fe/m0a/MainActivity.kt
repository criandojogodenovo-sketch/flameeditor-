package dev.fe.m0a

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import fe.core.BenchmarkReport
import fe.core.BenchmarkDirector
import fe.core.Clip
import fe.core.CompositionClock
import fe.core.LayerStats
import fe.core.MemorySample
import fe.core.RenderGraph
import fe.core.RenderNode
import fe.core.SessionMetrics
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Ecrã de benchmark M0-A:
 *  1. escolher 3 vídeos H.264 1080p30 (SAF, min 60s);
 *  2. preview composto 540p30 em ciclo durante 5 min;
 *  3. regista frames entregues/perdidos, descodificadores activos,
 *     memória, térmico e erros;
 *  4. exporta relatório partilhável (JSON + texto) via FileProvider.
 *
 * Botões extra: export H.264 (item 4), proxy (item 5), DSP demo + deriva
 * A/V (item 6), sonda HDR/VFR (item 7).
 */
class MainActivity : Activity() {

    private val PICK_VIDEOS = 1001

    private val picked = mutableListOf<String>()
    private lateinit var status: TextView
    private lateinit var preview: SurfaceView

    private val benchmark = BenchmarkController(this)

    // ------------------------------------------------------------------- UI
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        status = TextView(this).apply {
            text = "Escolhe 3 vídeos H.264 1080p30 (min. 60 s) para o benchmark."
            setPadding(16, 24, 16, 8)
        }
        root.addView(status)

        preview = SurfaceView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        root.addView(preview)

        val btns = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun btn(label: String, cb: () -> Unit): Button {
            val b = Button(this@MainActivity)
            b.text = label
            b.setOnClickListener { cb() }
            btns.addView(b)
            return b
        }

        btn("1. Escolher 3 vídeos (SAF)") { pickVideos() }
        btn("2. Arrancar benchmark 5 min") { startBenchmark() }
        btn("3. Exportar relatório") { benchmark.shareReport() }
        btn("4. Export H.264 + SSIM/PSNR") { runExport() }
        btn("5. Gerar proxy 540p") { runProxy() }
        btn("6. DSP áudio + deriva A/V") { runDspDemo() }
        btn("7. Sonda HDR/VFR dos vídeos") { probeHdrVfr() }

        val scroll = ScrollView(this).apply { addView(btns) }
        root.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT))

        setContentView(root)

        // surface pronta -> preparar GL do preview
        preview.holder.addCallback(benchmark.surfaceCallback)
    }

    // -------------------------------------------------------------- escolha
    private fun pickVideos() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = "video/*"
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        startActivityForResult(i, PICK_VIDEOS)
    }

    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req == PICK_VIDEOS && res == RESULT_OK && data != null) {
            picked.clear()
            val uris = mutableListOf<Uri>()
            data.data?.let { uris.add(it) }
            data.clipData?.let { cd ->
                for (i in 0 until cd.itemCount) uris.add(cd.getItemAt(i).uri)
            }
            for (u in uris) {
                // copiar para cacheDir: MediaExtractor precisa de path seekable
                val dst = File(cacheDir, "src_${picked.size}.mp4")
                contentResolver.openInputStream(u)?.use { ins ->
                    dst.outputStream().use { ins.copyTo(it) }
                }
                picked.add(dst.absolutePath)
            }
            status.text = "Escolhidos ${picked.size}/3 vídeos. " +
                if (picked.size >= 3) "Pronto para o benchmark." else "Faltam ${3 - picked.size}."
        }
    }

    // ------------------------------------------------------------ benchmark
    private fun startBenchmark() {
        if (picked.size < 3) {
            status.text = "Preciso de 3 vídeos (escolhe primeiro)."
            return
        }
        benchmark.startWith(picked, preview)
    }

    // ------------------------------------------------------------- export
    private fun runExport() {
        if (picked.size < 3) { status.text = "Escolhe 3 vídeos primeiro."; return }
        Thread {
            try {
                val res = benchmark.runExport()
                runOnUiThread {
                    status.text = "Export: ${res.framesEncoded} frames em ${res.durationMs} ms. " +
                        "Qualidade preview/export: ${res.quality ?: "n/d"}\n" +
                        "Ficheiro: ${res.outputPath}"
                }
            } catch (t: Throwable) {
                runOnUiThread { status.text = "Export FALHOU: ${t.message}" }
            }
        }.start()
    }

    // -------------------------------------------------------------- proxy
    private fun runProxy() {
        if (picked.isEmpty()) { status.text = "Escolhe vídeos primeiro."; return }
        Thread {
            try {
                val rec = benchmark.runProxy(picked.first())
                runOnUiThread {
                    status.text = "Proxy gerado: ${rec.spec.proxyPath}\n" +
                        "frames=${rec.frames} dur=${rec.durationNanos}ns sha256=${rec.checksumSha256.take(16)}…"
                }
            } catch (t: Throwable) {
                runOnUiThread { status.text = "Proxy FALHOU: ${t.message}" }
            }
        }.start()
    }

    // ----------------------------------------------------------- DSP + A/V
    private fun runDspDemo() {
        Thread {
            try {
                val out = StringBuilder()
                NativeLib.audioStart(48_000)
                Thread.sleep(200)   // aquecer stream
                NativeLib.audioSetGain(0.5f)

                // PCM de teste: 1 kHz, 48000 amostras (1s)
                val pcm = FloatArray(48_000) { i ->
                    0.5f * kotlin.math.sin(2.0 * Math.PI * 1000.0 * i / 48_000.0).toFloat()
                }
                val gained = NativeLib.dspApplyGain(pcm, 0.5f)
                val mixed = NativeLib.dspMix(gained, gained)
                val cut = NativeLib.dspCut(pcm, 12_000, 24_000) // corta 0.25s exactos
                val drift = NativeLib.dspAvDriftMs(
                    audioPtsNs = 1_000_000_000L,
                    videoPtsNs = 1_040_000_000L,   // 40 ms à frente
                )
                NativeLib.audioStop()

                out.append("DSP (C++20):\n")
                out.append("  gain: ${String.format(Locale.US, "%.3f", gained[12000])} (esperado ~0.250)\n")
                out.append("  mix:  ${String.format(Locale.US, "%.3f", mixed[12000])} (esperado ~0.500)\n")
                out.append("  cut:  ${pcm.size} -> ${cut.size} amostras (esperado 36000)\n")
                out.append("  drift A/V: ${String.format(Locale.US, "%.1f", drift)} ms (esperado 40.0)\n")
                out.append("  Oboe frames escritos: ${NativeLib.audioFramesWritten()}\n")
                runOnUiThread { status.text = out.toString() }
            } catch (t: Throwable) {
                runOnUiThread { status.text = "DSP FALHOU: ${t.message}" }
            }
        }.start()
    }

    // ---------------------------------------------------------- HDR / VFR
    private fun probeHdrVfr() {
        if (picked.isEmpty()) { status.text = "Escolhe vídeos primeiro."; return }
        Thread {
            val sb = StringBuilder("Sonda HDR/VFR:\n")
            for (p in picked) {
                val h = VideoLayer.probeHeader(p)
                sb.append("  ${File(p).name}: ${h.width}x${h.height} @${h.fps} " +
                    "HDR=${h.isHdr}(${h.colorTransfer}) VFR=${h.vfr}\n")
            }
            runOnUiThread { status.text = sb.toString() }
        }.start()
    }
}
