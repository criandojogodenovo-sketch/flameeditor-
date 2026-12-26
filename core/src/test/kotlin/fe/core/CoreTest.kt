package fe.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ClockTest {

    private class FakeWall(var now: Long = 0L) : () -> Long {
        override fun invoke(): Long = now
    }

    @Test
    fun `clock avança quando playing e congela em pause`() {
        val w = FakeWall()
        val c = CompositionClock(wallClock = w)
        c.play()
        w.now = 1_000_000_000L        // 1s
        assertEquals(1_000_000_000L, c.currentTimelineNanos())
        c.pause()
        w.now = 5_000_000_000L
        assertEquals(1_000_000_000L, c.currentTimelineNanos()) // congelado
        c.play()
        w.now = 6_000_000_000L
        assertEquals(2_000_000_000L, c.currentTimelineNanos())
    }

    @Test
    fun `loop de 5 minutos recomeça ao fim`() {
        val w = FakeWall()
        val fiveMin = 300_000_000_000L
        val c = CompositionClock(wallClock = w, loopNanos = fiveMin)
        c.play()
        w.now = fiveMin + 42_000_000_000L   // 5min42s
        assertEquals(42_000_000_000L, c.currentTimelineNanos())
    }

    @Test
    fun `director planeia 5 min a 30fps`() {
        val fiveMin = 300_000_000_000L
        val d = BenchmarkDirector(fiveMin, fps = 30)
        val frames = d.planFrames()
        assertEquals(9_000, frames.size)   // 300s * 30fps
        assertEquals(0L, frames.first().timelineNanos)
        assertEquals(9_000 - 1, frames.last().frameIndex)
    }

    @Test
    fun `director frame index a wall clock`() {
        val d = BenchmarkDirector(1_000_000_000_000L, fps = 30)
        // 1s de wall -> frame 30
        assertEquals(30L, d.frameAtWall(1_000_000_000L))
    }
}

class QualityTest {

    @Test
    fun `psnr infinito para imagens iguais`() {
        val a = intArrayOf(1, 2, 3, 4)
        val r = Quality.compare(a, a.copyOf())
        assertTrue(r.psnrDb.isInfinite())
        assertEquals(1.0, r.ssim, 1e-9)
    }

    @Test
    fun `psnr e ssim degradam com diferença crescente`() {
        val a = IntArray(64 * 4) { (it * 3) % 256 }
        val b1 = a.copyOf().also { it[10] = (it[10] + 5) % 256 }
        val b2 = a.copyOf().also { for (i in it.indices) it[i] = (it[i] + 40) % 256 }
        val r1 = Quality.compare(a, b1)
        val r2 = Quality.compare(a, b2)
        assertTrue(r1.psnrDb > r2.psnrDb)
        assertTrue(r1.ssim > r2.ssim)
    }

    @Test
    fun `resample nearest preserva tamanho e valores`() {
        val src = IntArray(4 * 4) { it }          // 4x4
        val out = Quality.resampleNearest(src, 4, 4, 8, 8)  // duplica
        assertEquals(64, out.size)
        assertEquals(src[0], out[0])
        assertEquals(src[15], out[63])
    }

    @Test
    fun `mse e clamp`() {
        assertEquals(0.0, Quality.mse(intArrayOf(5), intArrayOf(5)))
        assertEquals(255, Quality.clamp(300))
        assertEquals(0, Quality.clamp(-3))
    }
}

class ProxyTest {

    @Test
    fun `proxy index guarda e serializa determinísticamente`() {
        val rec = ProxyRecord(
            ProxySpec("/orig/a.mp4", "/proxy/a.mp4"),
            generatedAtMs = 1000L, durationNanos = 60_000_000_000L,
            checksumSha256 = "deadbeef", frames = 1800L,
        )
        val idx = ProxyIndex()
        idx.put(rec)
        assertEquals(rec, idx.find("/orig/a.mp4"))
        val json1 = ProxyIndex.toJson(idx)
        val json2 = ProxyIndex.toJson(ProxyIndex().also { it.put(rec) })
        assertEquals(json1, json2)
        assertTrue(json1.contains("\"/orig/a.mp4\""))
        idx.remove("/orig/a.mp4")
        assertEquals(null, idx.find("/orig/a.mp4"))
    }

    @Test
    fun `proxy spec escala 540p de 1080p`() {
        val s = ProxySpec("/x.mp4", "/y.mp4")
        assertEquals(0.5, s.scale, 1e-9)
        assertEquals(540, s.targetHeight)
    }
}

class MetricsTest {

    @Test
    fun `ratios de frames`() {
        val m = SessionMetrics(framesDelivered = 9_900, framesDropped = 100)
        assertEquals(10_000L, m.totalFrames)
        assertEquals(0.99, m.deliveredRatio(), 1e-9)
    }

    @Test
    fun `layer stats delivered ratio vazio`() {
        val l = LayerStats(nodeId = 0)
        assertEquals(0.0, l.deliveredRatio())
        assertEquals(0L, l.total)
    }
}
