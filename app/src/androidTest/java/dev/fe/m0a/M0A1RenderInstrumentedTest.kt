package dev.fe.m0a

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.GLES20
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.core.app.ActivityScenario
import fe.core.Clip
import fe.core.ClipKind
import fe.core.Quality
import fe.core.RenderEdge
import fe.core.RenderGraph
import fe.core.RenderNode
import fe.core.RunState
import fe.core.Transform2D
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Testes instrumentados da PROVA M0-A.1 (ronda 2) — correm num emulador
 * (CI GitHub Actions com KVM) ou num aparelho real. Cada teste mapeia um
 * ponto da prova:
 *
 *  1. prova1 — 3 camadas entregam frames (fix do 0/3 decoders);
 *  2. prova2 — o preview não é preto (PixelCopy do SurfaceView) e
 *              CANCELAR dá CANCELLED, não FINISHED (+ avisos de material
 *              inválido <60s/não-1080p30);
 *  3. prova3+5 — o export não é preto (frame inicial e PÓS-ciclo via
 *              descodificação SurfaceTexture+GL) e o SSIM/PSNR devolve
 *              valores finitos; o ciclo do material é verificado por
 *              identidade de conteúdo (frame @2,5s vs @12,5s);
 *  4. prova4 — o proxy 540p é gerado (ficheiro, frames, dimensões,
 *              duração/PTS preservados, índice persistente).
 */
@RunWith(AndroidJUnit4::class)
class M0A1RenderInstrumentedTest {

    companion object {
        lateinit var paths: List<String>

        @BeforeClass @JvmStatic
        fun gerarMedia() {
            val ctx = InstrumentationRegistry.getInstrumentation().targetContext
            paths = TestMedia.videos(ctx)
            assertEquals(4, paths.size)
        }
    }

    // ------------------------------------------------------------- helpers

    /** glReadPixels RGBA do framebuffer actual (flip vertical). */
    private fun readRgba(w: Int, h: Int): IntArray {
        val px = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, px)
        val out = IntArray(w * h * 4)
        for (y in 0 until h) {
            px.position((h - 1 - y) * w * 4)
            for (x in 0 until w) {
                val k = (y * w + x) * 4
                out[k] = px.get().toInt() and 0xFF
                out[k + 1] = px.get().toInt() and 0xFF
                out[k + 2] = px.get().toInt() and 0xFF
                out[k + 3] = px.get().toInt() and 0xFF
            }
        }
        return out
    }

    private fun meanLumaOf(rgba: IntArray): Double {
        val l = Quality.rgbToLuma(rgba)
        return l.sum().toDouble() / l.size
    }

    /** Captura um SurfaceView via PixelCopy (API 24+). */
    private fun pixelCopy(sv: SurfaceView): Bitmap? {
        val bm = Bitmap.createBitmap(sv.width, sv.height, Bitmap.Config.ARGB_8888)
        val latch = CountDownLatch(1)
        var result = Int.MIN_VALUE
        PixelCopy.request(sv, bm, { r -> result = r; latch.countDown() },
            Handler(Looper.getMainLooper()))
        if (!latch.await(15, TimeUnit.SECONDS)) return null
        return if (result == PixelCopy.SUCCESS) bm else null
    }

    /** (média, desvio-padrão) da luma de um bitmap (amostragem 4px). */
    private fun bitmapLuma(bm: Bitmap): Pair<Double, Double> {
        var sum = 0.0; var sum2 = 0.0; var n = 0L
        for (y in 0 until bm.height step 4) {
            for (x in 0 until bm.width step 4) {
                val p = bm.getPixel(x, y)
                val l = 0.299 * ((p shr 16) and 0xFF) + 0.587 * ((p shr 8) and 0xFF) +
                    0.114 * (p and 0xFF)
                sum += l; sum2 += l * l; n++
            }
        }
        val mean = sum / n
        return Pair(mean, kotlin.math.sqrt((sum2 / n) - mean * mean))
    }

    private fun buildLayer(i: Int, path: String, sourceOutNanos: Long): VideoLayer {
        val st = SurfaceTexture(0)
        st.setDefaultBufferSize(1920, 1080)
        st.detachFromGLContext()
        val clip = Clip(
            id = "v$i", mediaPath = path, kind = ClipKind.VIDEO,
            sourceInNanos = 0, sourceOutNanos = sourceOutNanos, timelineInNanos = 0,
            opacity = floatArrayOf(1.0f, 0.7f, 0.5f)[i],
            transform = Transform2D(
                translateX = 0.02f * (i - 1), translateY = 0.02f * (i - 1),
                scale = 1f - 0.05f * i, rotationDegrees = 0f),
            trackIndex = i, zOrder = i)
        val layer = VideoLayer(clip, i, st)
        layer.prepare()
        return layer
    }

    // -------------------------------------------------------------- prova 1
    @Test
    fun prova1_tresCamadasEntregamFrames() {
        val egl = EglCore()
        val pbuf = egl.createPbufferSurface(960, 540)
        egl.makeCurrent(pbuf)
        val layers = mutableListOf<VideoLayer>()
        val r = GlRenderer()
        r.canvas(960, 540)
        try {
            for (i in 0 until 3) layers.add(buildLayer(i, paths[i], 60_000_000_000L))
            r.setup()

            // ACTIVAÇÃO: decodeFirstFrame repete até SAIR um frame (fix 0/3)
            var active = 0
            for (l in layers) {
                val st = l.decodeFirstFrame(5_000L)
                if (st is VideoLayer.DecodeStatus.Delivered ||
                    st is VideoLayer.DecodeStatus.Dropped) {
                    l.markActive(); active++
                }
            }
            assertEquals("decoders activos (antes do fix: 0/3)", 3, active)
            layers.forEach {
                assertTrue("layer ${it.slot} sem frames entregues", it.framesDelivered > 0)
            }

            // frames continuam a fluir durante ~2 s de targets crescentes
            val deliveredAtStart = layers.sumOf { it.framesDelivered }
            var target = 0L
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < 2_000L) {
                for (l in layers) if (l.isActive) l.decodeUntilLooped(target)
                target += 33_333_333L
                Thread.sleep(33)
            }
            assertTrue("frames deixaram de fluir",
                layers.sumOf { it.framesDelivered } > deliveredAtStart + 30)

            // composição GL das 3 camadas não é preta
            for (l in layers) l.frameSurface.awaitFrame(2_000L)
            r.viewport(960, 540)
            r.clear()
            r.enableBlending()
            for (l in layers) r.drawLayer(l, l.clip.opacity, l.clip.transform)
            val luma = meanLumaOf(readRgba(960, 540))
            assertTrue("composição é preta (luma $luma)", luma > 15.0)
        } finally {
            layers.forEach { it.release() }
            try { r.release() } catch (_: Exception) {}
            try { egl.releaseSurface(pbuf) } catch (_: Exception) {}
            try { egl.release() } catch (_: Exception) {}
        }
    }

    // -------------------------------------------------------------- prova 2
    @Test
    fun prova2_previewNaoEPreto_cancelDaCANCELLED() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            // esperar o SurfaceView do preview estar válido (fixo, fora da lista)
            val deadline = System.currentTimeMillis() + 20_000L
            var sv: SurfaceView? = null
            while (System.currentTimeMillis() < deadline) {
                val s = previewRefForBenchmark
                if (s != null && s.holder.surface.isValid && s.width > 0) { sv = s; break }
                Thread.sleep(100)
            }
            assertNotNull("SurfaceView do preview nunca ficou válido", sv)
            val surfaceView = sv!!

            // benchmark CURTO (12 s) com material misto (v2 curto/720p25 ->
            // avisos de teste não válido; material repete em ciclo)
            scenario.onActivity { act ->
                act.benchmarkCtl.startWith(listOf(paths[0], paths[1], paths[2]),
                    surfaceView, seconds = 12)
            }

            // deixar compor ~6 s
            Thread.sleep(6_000)

            val bm = pixelCopy(surfaceView)
            assertNotNull("PixelCopy do preview falhou", bm)
            val (mean, std) = bitmapLuma(bm!!)
            assertTrue("preview é preto (luma média $mean)", mean > 15.0)
            assertTrue("preview sem variação de conteúdo (std $std)", std > 5.0)

            // CANCELAR -> CANCELLED (não FINISHED)
            scenario.onActivity { it.benchmarkCtl.stop() }
            val cancelDeadline = System.currentTimeMillis() + 15_000L
            var state: RunState? = null
            while (System.currentTimeMillis() < cancelDeadline) {
                scenario.onActivity { act -> state = act.benchmarkCtl.live.value.state }
                if (state == RunState.CANCELLED || state == RunState.FINISHED) break
                Thread.sleep(250)
            }
            assertEquals("cancelar deve dar CANCELLED", RunState.CANCELLED, state)

            // avisos de material inválido presentes (v2 = 720p25, 4 s)
            var warnings: List<String> = emptyList()
            scenario.onActivity { warnings = it.benchmarkCtl.lastWarnings }
            assertTrue("sem aviso de não-1080p30: $warnings",
                warnings.any { it.contains("NÃO VÁLIDO") && it.contains("1080p30") })
            assertTrue("sem aviso de vídeo curto: $warnings",
                warnings.any { it.contains("NÃO VÁLIDO") && it.contains("<60s") })
        } finally {
            scenario.close()
        }
    }

    // ------------------------------------------------------ prova 3 + prova 5
    @Test
    fun prova3e5_exportNaoEPreto_ssimPsnrDevolveValores() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        // grafo PRÓPRIO do export (independente do benchmark): 3×1080p30 de
        // 10 s numa composição de 15 s -> o material REPETE (ciclo EOS)
        val clips = listOf(paths[0], paths[1], paths[3]).mapIndexed { i, p ->
            Clip(
                id = "v$i", mediaPath = p, kind = ClipKind.VIDEO,
                sourceInNanos = 0, sourceOutNanos = 15_000_000_000L, timelineInNanos = 0,
                opacity = floatArrayOf(1.0f, 0.7f, 0.5f)[i],
                transform = Transform2D(
                    translateX = 0.02f * (i - 1), translateY = 0.02f * (i - 1),
                    scale = 1f - 0.05f * i, rotationDegrees = 0f),
                trackIndex = i, zOrder = i)
        }
        val g = RenderGraph(
            nodes = clips.mapIndexed { i, c -> RenderNode(c, i) },
            edges = clips.mapIndexed { i, c -> RenderEdge(i, -1, c.opacity, c.transform) },
            outputWidth = 960, outputHeight = 540, targetFps = 30)
        val out = File(ctx.cacheDir, "test_export.mp4")
        if (out.exists()) out.delete()

        val res = VideoExporter(ctx).export(g, out)

        // PROVA 5: SSIM/PSNR devolve valores finitos e plausíveis
        assertNotNull("quality (SSIM/PSNR) é null — ${res.qualityDetail}", res.quality)
        val q = res.quality!!
        assertTrue("PSNR não é finito/plausível: ${q.psnrDb}",
            q.psnrDb.isFinite() && q.psnrDb > 0.0 && q.psnrDb < 100.0)
        assertTrue("SSIM fora de (0,1]: ${q.ssim}",
            q.ssim > 0.0 && q.ssim <= 1.0001)

        // composição de 15 s @30fps = 450 frames (material 10 s REPETE)
        assertEquals("frames codificados (15s@30)", 450L, res.framesEncoded)
        val dur = TestMedia.durationNanos(out.absolutePath)
        assertTrue("duração do export ${dur / 1_000_000L} ms (esperado ~15 s)",
            dur >= 13_800_000_000L)

        // PROVA 3: o export não é preto — frame inicial e frame PÓS-ciclo
        val exporter = VideoExporter(ctx)
        val f2s = exporter.decodeFrameAt(out, 2_000_000_000L)
        assertNotNull("frame @2s não descodificado", f2s)
        assertTrue("frame @2s é preto (luma ${meanLumaOf(f2s!!.first)})",
            meanLumaOf(f2s.first) > 15.0)
        val f125s = exporter.decodeFrameAt(out, 12_500_000_000L)
        assertNotNull("frame @12,5s (pós-ciclo) não descodificado", f125s)
        assertTrue("frame pós-ciclo é preto — ciclo EOS/seek falhou",
            meanLumaOf(f125s!!.first) > 15.0)

        // ciclo do material REAL: @2,5s e @12,5s mostram a MESMA posição do
        // material (12,5 % 10 = 2,5) -> conteúdo quase idêntico
        val f25 = exporter.decodeFrameAt(out, 2_500_000_000L)!!
        val ssimLoop = Quality.ssim2d(
            Quality.rgbToLuma(f25.first), Quality.rgbToLuma(f125s.first),
            f25.second, f25.third)
        assertTrue("ciclo do material não repete conteúdo (SSIM $ssimLoop)",
            ssimLoop > 0.85)
    }

    // -------------------------------------------------------------- prova 4
    @Test
    fun prova4_proxyGerado() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val src = paths[0]
        val gen = ProxyGenerator(ctx)
        val rec = gen.generate(src)

        val f = File(rec.spec.proxyPath)
        assertTrue("proxy não existe", f.exists() && f.length() > 0)
        assertTrue("proxy com ${rec.frames} frames (esperado ~300)", rec.frames >= 280)

        val h = VideoLayer.probeHeader(f.absolutePath)
        assertEquals("largura do proxy", 960, h.width)
        assertEquals("altura do proxy", 540, h.height)
        // PTS preservados: duração do proxy ≈ duração da fonte (10 s)
        assertTrue("duração do proxy ${h.durationNanos / 1_000_000L} ms",
            kotlin.math.abs(h.durationNanos - 10_000_000_000L) < 800_000_000L)

        // índice persistente com o registo
        val idx = gen.loadIndex()
        assertNotNull("índice de proxies ilegível", idx)
        assertEquals("registo ausente no índice", rec.spec.proxyPath,
            idx!!.find(src)?.spec?.proxyPath)
    }
}
