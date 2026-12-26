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
            assertEquals(5, paths.size)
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

    /** Média (r,g,b) no CENTRO da banda central (onde está a cor do índice). */
    private fun rgbaBandBCenter(rgba: IntArray, w: Int, h: Int): IntArray {
        val cx = w / 2; val cy = h / 2
        var r = 0; var g = 0; var b = 0; var n = 0
        for (dy in -6..6 step 3) for (dx in -6..6 step 3) {
            val x = cx + dx; val y = cy + dy
            if (x < 0 || y < 0 || x >= w || y >= h) continue
            val k = (y * w + x) * 4
            r += rgba[k]; g += rgba[k + 1]; b += rgba[k + 2]; n++
        }
        return intArrayOf(r / n, g / n, b / n)
    }

    /** Índice de frame codificado na cor de um RGBA (banda central). -1 se ilegível. */
    private fun frameIndexFromRgba(rgba: IntArray, w: Int, h: Int): Int {
        val c = rgbaBandBCenter(rgba, w, h)
        return TestMedia.decodeFrameIndex(c[0], c[1], c[2])
    }

    /** Média (r,g,b) no centro de um bitmap (banda central). */
    private fun bitmapBandBCenter(bm: Bitmap): IntArray {
        val cx = bm.width / 2; val cy = bm.height / 2
        var r = 0; var g = 0; var b = 0; var n = 0
        for (dy in -6..6 step 3) for (dx in -6..6 step 3) {
            val x = cx + dx; val y = cy + dy
            if (x < 0 || y < 0 || x >= bm.width || y >= bm.height) continue
            val p = bm.getPixel(x, y)
            r += (p shr 16) and 0xFF; g += (p shr 8) and 0xFF; b += p and 0xFF; n++
        }
        return intArrayOf(r / n, g / n, b / n)
    }

    /** Índice de frame codificado na cor de um bitmap (banda central). -1 se ilegível. */
    private fun frameIndexFromBitmap(bm: Bitmap): Int {
        val c = bitmapBandBCenter(bm)
        return TestMedia.decodeFrameIndex(c[0], c[1], c[2])
    }

    /** Grafo de UMA camada com transform identidade (fps do timeline 30). */
    private fun singleLayerGraph(path: String, seconds: Int): RenderGraph {
        val clip = Clip(
            id = "solo", mediaPath = path, kind = ClipKind.VIDEO,
            sourceInNanos = 0, sourceOutNanos = seconds * 1_000_000_000L,
            timelineInNanos = 0, opacity = 1f, transform = Transform2D(),
            trackIndex = 0, zOrder = 0)
        return RenderGraph(
            nodes = listOf(RenderNode(clip, 0)),
            edges = listOf(RenderEdge(0, -1, 1f, Transform2D())),
            outputWidth = 960, outputHeight = 540, targetFps = 30)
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

            // frames continuam a fluir (janela ~6 s: decode SW de 1080p no
            // emulador CI não sustenta 3×30 fps em tempo real — o invariant
            // verificado é o ANTI-CONGELAMENTO, não o tempo real)
            val startTotal = layers.sumOf { it.framesDelivered }
            val startPerLayer = layers.map { it.framesDelivered }
            var target = 0L
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < 6_000L) {
                for (l in layers) if (l.isActive) l.decodeUntilLooped(target)
                target += 33_333_333L
                Thread.sleep(33)
            }
            val flowTotal = layers.sumOf { it.framesDelivered } - startTotal
            android.util.Log.i("M0A1Test", "prova1 fluxo 6s: total=+$flowTotal " +
                layers.joinToString { "L${it.slot}(del=${it.framesDelivered}," +
                    "lastPtsMs=${it.lastPtsNanos / 1_000_000},eos=${it.isAtEos}," +
                    "held=${it.hasHeldFrame})" })
            assertTrue("frames deixaram de fluir (+$flowTotal em 6 s)",
                flowTotal > 30)
            layers.forEachIndexed { i, l ->
                assertTrue("camada ${l.slot} congelou (+${l.framesDelivered - startPerLayer[i]})",
                    l.framesDelivered - startPerLayer[i] >= 4)
            }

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

    // ---------------------------------------------- prova 6: instante no PREVIEW
    /**
     * O preview tem de mostrar o frame correspondente ao instante. O clock
     * do preview é de parede (o instante absoluto de play() não é observável
     * pelo teste), logo verifica-se o AVANÇO: duas capturas PixelCopy
     * separadas por Δ medido têm de avançar ~Δ*fps frames. Usa o material
     * de 12,5 fps (frame de 80 ms) para que a incerteza da captura (~200 ms)
     * seja < 3 frames.
     */
    @Test
    fun prova6_previewFrameCorrespondeAoInstante() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            val deadline = System.currentTimeMillis() + 20_000L
            var sv: SurfaceView? = null
            while (System.currentTimeMillis() < deadline) {
                val s = previewRefForBenchmark
                if (s != null && s.holder.surface.isValid && s.width > 0) { sv = s; break }
                Thread.sleep(100)
            }
            assertNotNull("SurfaceView do preview nunca ficou válido", sv)
            val surfaceView = sv!!

            // benchmark de UMA camada com o vídeo de 12,5 fps
            scenario.onActivity { act ->
                act.benchmarkCtl.startWith(listOf(paths[4]), surfaceView, seconds = 25)
            }
            // esperar RUNNING (posição do material ainda na 1ª passagem)
            val runDeadline = System.currentTimeMillis() + 30_000L
            var running = false
            while (System.currentTimeMillis() < runDeadline) {
                scenario.onActivity { act ->
                    running = act.benchmarkCtl.live.value.state == RunState.RUNNING
                }
                if (running) break
                Thread.sleep(200)
            }
            assertTrue("benchmark nunca entrou em RUNNING", running)
            Thread.sleep(700)   // posição ~1-2 s do material (10 s)

            val bm1 = pixelCopy(surfaceView)
            assertNotNull("PixelCopy #1 falhou", bm1)
            val c1 = bitmapBandBCenter(bm1!!)
            val i1 = frameIndexFromBitmap(bm1)
            assertTrue("frame #1 do preview ilegível (i=$i1 cor=(${c1[0]},${c1[1]},${c1[2]}))",
                i1 >= 0)

            Thread.sleep(4_000)
            val bm2 = pixelCopy(surfaceView)
            assertNotNull("PixelCopy #2 falhou", bm2)
            val c2 = bitmapBandBCenter(bm2!!)
            val i2 = frameIndexFromBitmap(bm2)
            assertTrue("frame #2 do preview ilegível (i=$i2 cor=(${c2[0]},${c2[1]},${c2[2]}))",
                i2 >= 0)

            // avanço observado vs esperado para Δ≈4 s @12,5 fps (~50 frames).
            // A verificação EXACTA de instante é feita no EXPORT (prova7,
            // determinístico/off-line); no preview, conduzido por relógio de
            // parede, o invariant é: avanço MONOTÓNICO a uma fracção
            // plausível do ritmo do material — o render loop do emulador CI
            // (decode SW 1080p) não sustenta 30 ticks/s em tempo real
            // (observado ~72%; run 52022612944: avanço 36). Num aparelho real
            // com decoder HW o avanço é ~1,0x.
            val advance = i2 - i1
            assertTrue("preview não avança (i1=$i1 i2=$i2)", advance > 0)
            val minExpected = 22   // 0,45x — abaixo disto é congelamento/quase-congelado
            val maxExpected = 83   // 1,65x — acima disto corre adiantado
            assertTrue("avanço do preview $advance fora de [$minExpected,$maxExpected] " +
                "para Δ=4s @12,5fps (i1=$i1 i2=$i2) — o frame mostrado não " +
                "corresponde ao instante", advance in minExpected..maxExpected)

            scenario.onActivity { it.benchmarkCtl.stop() }
        } finally {
            scenario.close()
        }
    }

    // ---------------------------------------------- prova 7: instante no EXPORT
    /**
     * O export (30 fps de timeline) tem de mostrar, em cada instante t, o
     * frame do material com PTS <= t (regra estrita):
     *  - material 30 fps: frame floor(t*30) mod 300;
     *  - material 12,5 fps: frame floor(t*12,5) mod 125 (repetição de frame
     *    durante 80 ms — verifica fps < timeline);
     *  - composição de 15 s com material de 10 s: UMA passagem do ciclo ->
     *    exactamente 1 seek+flush por camada (sem seeks repetidos).
     */
    @Test
    fun prova7_exportFrameCorrespondeAoInstante_30e12_5fps() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val exporter = VideoExporter(ctx)
        // instantes sobre a grelha de 30 fps (k/30 s exactos)
        val instants = longArrayOf(15L, 150L, 360L, 448L)   // 0,5 s / 5 s / 12 s / 14,93 s

        // ---- material 30 fps (v0): frame esperado = k mod 300
        val out30 = File(ctx.cacheDir, "test_export_acc30.mp4")
        if (out30.exists()) out30.delete()
        val res30 = exporter.export(singleLayerGraph(paths[0], 15), out30)
        assertEquals("frames codificados (15s@30)", 450L, res30.framesEncoded)
        assertEquals("seeks por ciclo (esperado exactamente 1 — mais = " +
            "seek/flush repetidos no decodeUntilLooped)", 1L, res30.seekCount)
        for (k in instants) {
            val t = k * 1_000_000_000L / 30
            val f = exporter.decodeFrameAt(out30, t)
            assertNotNull("frame @k=$k não descodificado", f)
            val i = frameIndexFromRgba(f!!.first, f.second, f.third)
            assertTrue("frame @k=$k ilegível (cor fora da grelha)", i >= 0)
            assertEquals("frame mostrado @k=$k não corresponde ao instante",
                k % 300L, i.toLong())
        }

        // ---- material 12,5 fps (v4): frame esperado = floor(k*5/12) mod 125
        val out125 = File(ctx.cacheDir, "test_export_acc125.mp4")
        if (out125.exists()) out125.delete()
        val res125 = exporter.export(singleLayerGraph(paths[4], 15), out125)
        assertEquals("frames codificados 12,5fps (15s@30)", 450L, res125.framesEncoded)
        assertEquals("seeks por ciclo (esperado exactamente 1)", 1L, res125.seekCount)
        for (k in instants) {
            val t = k * 1_000_000_000L / 30
            val f = exporter.decodeFrameAt(out125, t)
            assertNotNull("frame 12,5fps @k=$k não descodificado", f)
            val i = frameIndexFromRgba(f!!.first, f.second, f.third)
            assertTrue("frame 12,5fps @k=$k ilegível", i >= 0)
            val expected = (k * 5L / 12L) % 125L
            assertEquals("frame 12,5fps mostrado @k=$k não corresponde ao instante",
                expected, i.toLong())
        }
    }
}
