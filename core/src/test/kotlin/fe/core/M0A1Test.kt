package fe.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertNotNull

/**
 * Testes M0-A.1 — correcções específicas desta fase:
 *  - índice de proxies persistente (toJson/fromJson round-trip);
 *  - classificação HDR (UNSPECIFIED ≠ SDR);
 *  - classificação VFR por evidência de PTS;
 *  - SSIM 2D correcto;
 *  - LiveMetrics de progresso;
 */
class ProxyIndexM0A1Test {

    private fun rec(source: String, proxy: String) = ProxyRecord(
        ProxySpec(source, proxy),
        generatedAtMs = 1234567L,
        durationNanos = 60_000_000_000L,
        checksumSha256 = "deadbeefcafe",
        frames = 1800L,
    )

    @Test
    fun `index round-trip toJson fromJson preserva registos`() {
        val idx = ProxyIndex()
        idx.put(rec("/orig/a.mp4", "/proxy/a_p.mp4"))
        idx.put(rec("/orig/b.mp4", "/proxy/b_p.mp4"))
        val json = ProxyIndex.toJson(idx)
        val parsed = ProxyIndex.fromJson(json)
        assertNotNull(parsed)
        assertEquals(2, parsed.size())
        assertEquals("/proxy/a_p.mp4", parsed.find("/orig/a.mp4")?.spec?.proxyPath)
        assertEquals(1800L, parsed.find("/orig/a.mp4")?.frames)
        assertEquals("deadbeefcafe", parsed.find("/orig/b.mp4")?.checksumSha256)
    }

    @Test
    fun `fromJson devolve index vazio para json vazio legitimo`() {
        val parsed = ProxyIndex.fromJson("{}")
        assertNotNull(parsed)
        assertEquals(0, parsed.size())
    }

    @Test
    fun `fromJson devolve null para texto corrompido`() {
        // M0-A.1: nunca um índice silenciosamente vazio quando há dados
        assertNull(ProxyIndex.fromJson("Isto não é JSON nenhum"))
        assertNull(ProxyIndex.fromJson("{\"a\": 1, \"b\": não parseável}"))
    }

    @Test
    fun `registos substituidos por sourcePath no re-save`() {
        val idx = ProxyIndex()
        idx.put(rec("/orig/a.mp4", "/proxy/a_v1.mp4"))
        idx.put(rec("/orig/a.mp4", "/proxy/a_v2.mp4"))
        assertEquals(1, idx.size())
        assertEquals("/proxy/a_v2.mp4", idx.find("/orig/a.mp4")?.spec?.proxyPath)
    }
}

class HdrVfrM0A1Test {

    @Test
    fun `UNSPECIFIED não é SDR confirmado`() {
        // a regra: transfer desconhecido => classificação UNKNOWN, não SDR
        val info = HdrInfo.fromMediaValues(null, null, null)
        assertEquals(HdrClassification.UNKNOWN, info.classification)
        assertFalse(info.isHdr)

        val sdr = HdrInfo.fromMediaValues(transfer = 3, range = null, standard = null)
        assertEquals(HdrClassification.SDR_CONFIRMED, sdr.classification)
    }

    @Test
    fun `PQ e HLG são HDR confirmado`() {
        assertEquals(HdrClassification.HDR_CONFIRMED,
            HdrInfo.fromMediaValues(7, 1, 6).classification)
        assertEquals(HdrClassification.HDR_CONFIRMED,
            HdrInfo.fromMediaValues(6, 1, 6).classification)
    }

    @Test
    fun `constantes Android de transfer mapeiam os rótulos certos`() {
        // M0-A.1 fix: COLOR_TRANSFER_ST2084=6 (PQ), COLOR_TRANSFER_HLG=7,
        // COLOR_TRANSFER_SDR_VIDEO=3 — antes 6/7 estavam trocados.
        assertEquals("PQ", HdrInfo.fromMediaValues(6, null, null).colorTransfer)
        assertEquals("HLG", HdrInfo.fromMediaValues(7, null, null).colorTransfer)
        assertEquals("SDR", HdrInfo.fromMediaValues(3, null, null).colorTransfer)
        assertEquals("UNSPECIFIED", HdrInfo.fromMediaValues(null, null, null).colorTransfer)
        // só PQ/HLG são HDR
        assertTrue(HdrInfo.fromMediaValues(6, null, null).isHdr)
        assertTrue(HdrInfo.fromMediaValues(7, null, null).isHdr)
        assertFalse(HdrInfo.fromMediaValues(3, null, null).isHdr)
    }

    @Test
    fun `constantes Android de color range mapeiam os rótulos certos`() {
        // M0-A.1 fix: COLOR_RANGE_FULL=1, COLOR_RANGE_LIMITED=2 — antes
        // estavam trocados (1 dava LIMITED).
        assertEquals("FULL", HdrInfo.fromMediaValues(null, 1, null).colorRange)
        assertEquals("LIMITED", HdrInfo.fromMediaValues(null, 2, null).colorRange)
        assertEquals("EXTENDED", HdrInfo.fromMediaValues(null, 3, null).colorRange)
        assertEquals("UNSPECIFIED", HdrInfo.fromMediaValues(null, null, null).colorRange)
    }

    @Test
    fun `VFR exige evidencia de PTS com deltas irregulares`() {
        // CFR: 30 fps exacto (>=10 amostras)
        val cfrPts = (0L until 30L).map { it * 33_333_333L }
        assertEquals(VfrClassification.CFR_CONFIRMED, FrameTimestamps(cfrPts).classify())

        // VFR: >=10 amostras com deltas alternados 33ms/66ms
        val vfrPts = mutableListOf<Long>()
        var t = 0L
        repeat(12) { i ->
            vfrPts.add(t)
            t += if (i % 2 == 0) 33_333_333L else 66_666_666L
        }
        assertEquals(VfrClassification.VFR_CONFIRMED, FrameTimestamps(vfrPts).classify())

        // poucas amostras: sem evidência suficiente
        val few = listOf(0L, 33_333_333L)
        assertEquals(VfrClassification.INSUFFICIENT, FrameTimestamps(few).classify())
    }

    @Test
    fun `PTS fora de ordem de apresentação são ordenados antes dos deltas`() {
        // M0-A.1 fix: o extractor devolve ordem de descodificação (B-frames
        // reordenados); a mesma sequência CFR em ordem trocada tem de
        // classificar CFR, não VFR.
        val presentationOrder = (0L until 30L).map { it * 33_333_333L }
        // ordem de descodificação típica: 0, 2, 1, 4, 3, 6, 5, ... (trocas locais)
        val decodeOrder = presentationOrder.toMutableList()
        var i = 1
        while (i + 1 < decodeOrder.size) {
            val tmp = decodeOrder[i]; decodeOrder[i] = decodeOrder[i + 1]; decodeOrder[i + 1] = tmp
            i += 2
        }
        val ts = FrameTimestamps(decodeOrder)
        assertEquals(presentationOrder, ts.presentationOrder)
        assertEquals(VfrClassification.CFR_CONFIRMED, ts.classify())
        assertTrue(ts.jitterNanos() <= 1_000_000L)
        // fps medido continua 30 (e não estourado por deltas negativos/curtos)
        assertTrue(Math.abs(ts.fpsEstimated() - 30.0) < 0.5)
    }

    @Test
    fun `jitter medido sobre deltas reais`() {
        val vfr = FrameTimestamps(listOf(0L, 33_333_333L, 50_000_000L, 83_333_333L))
        assertTrue(vfr.jitterNanos() > 16_000_000L)   // deltas desviam >1 frame
        val cfr = FrameTimestamps((0L until 10L).map { it * 33_333_333L })
        assertTrue(cfr.jitterNanos() <= 1_000_000L)    // sub-tolerância
    }

    @Test
    fun `mediaHeader labels mostram origem e confianca`() {
        val h = MediaHeader("/x.mp4", width = 1920, height = 1080,
            vfrClassification = VfrClassification.VFR_CONFIRMED,
            vfrSamples = 240, vfrJitterNanos = 40_000_000L)
        assertTrue(h.vfrLabel.contains("VFR") && h.vfrLabel.contains("240"))
        assertTrue(h.hdrLabel.contains("desconhecido"))
    }
}

class QualityM0A1Test {

    @Test
    fun `ssim2d detecta degradacao espacial real`() {
        // imagem com estrutura (rampas horizontais)
        val w = 64; val h = 64
        val a = IntArray(w * h) { ((it % w) * 4) % 256 }
        val noisy = a.copyOf().also { for (i in it.indices) it[i] = (it[i] + 30) % 256 }
        val identical = a.copyOf()
        assertTrue(Quality.ssim2d(a, identical, w, h) > 0.99)
        assertTrue(Quality.ssim2d(a, noisy, w, h) < Quality.ssim2d(a, identical, w, h))
    }

    @Test
    fun `rgbToLuma BT601 conhecido`() {
        // branco -> 255; preto -> 0; verde puro -> ~150
        val white = Quality.rgbToLuma(intArrayOf(255, 255, 255, 255))
        assertEquals(255, white[0])
        val black = Quality.rgbToLuma(intArrayOf(0, 0, 0, 255))
        assertEquals(0, black[0])
        val green = Quality.rgbToLuma(intArrayOf(0, 255, 0, 255))
        assertTrue(green[0] in 149..151)   // 0.587*255 = 149.7
        val red = Quality.rgbToLuma(intArrayOf(255, 0, 0, 255))
        assertTrue(red[0] in 75..77)        // 0.299*255 = 76.2
    }

    @Test
    fun `psnr entre fontes independentes nao e infinito`() {
        // comparar fonte A com fonte B DIFERENTES (não A consigo mesma)
        val a = IntArray(256) { it }
        val b = IntArray(256) { (it + 3) and 0xFF }
        val r = Quality.compare(a, b)
        // wrap-around em 4 amostras baixa o PSNR (finito, plausível)
        assertTrue(r.psnrDb.isFinite())
        assertTrue(r.psnrDb > 10 && r.psnrDb < 40)
    }
}

class LiveMetricsM0A1Test {

    @Test
    fun `progresso e fps observados calculam-se do tempo real`() {
        val m = LiveMetrics(state = RunState.RUNNING, elapsedMs = 60_000,
            totalMs = 300_000, framesDelivered = 1_800)
        assertEquals(0.2f, m.progress, 1e-6f)
        assertEquals(30.0, m.fpsObserved, 1e-6)
    }

    @Test
    fun `progresso com total zero fica em 0 sem NaN`() {
        val m = LiveMetrics(elapsedMs = 5_000, totalMs = 0)
        assertEquals(0f, m.progress)
    }
}
