package fe.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

class ModelTest {

    @Test
    fun `clip visibilidade e source time`() {
        val c = Clip(
            id = "v1", mediaPath = "/a.mp4",
            sourceInNanos = 1_000_000_000L, sourceOutNanos = 2_000_000_000L,
            timelineInNanos = 5_000_000_000L,
        )
        assertTrue(c.visibleAt(5_000_000_000L))
        assertFalse(c.visibleAt(4_999_999_999L))
        assertFalse(c.visibleAt(6_000_000_000L)) // out é exclusivo
        assertEquals(2_500_000_000L, c.sourceTimeFor(6_500_000_000L)) // (6.5-5)+1
        assertEquals(1_000_000_000L, c.durationNanos)
    }

    @Test
    fun `timeline ordena por track e z`() {
        val t = Timeline(
            clips = listOf(
                Clip("b", "/b.mp4", trackIndex = 1, zOrder = 0),
                Clip("a", "/a.mp4", trackIndex = 0, zOrder = 5),
                Clip("c", "/c.mp4", trackIndex = 0, zOrder = 2),
                Clip("d", "/d.mp4", trackIndex = 1, zOrder = 1),
            )
        )
        assertEquals(listOf("c", "a", "b", "d"), t.orderedByZ().map { it.id })
        // visibilidade: clips com 1s de duração a partir de t=0
        val t2 = Timeline(
            clips = listOf(
                Clip("x", "/x.mp4", sourceOutNanos = 1_000_000_000L, timelineInNanos = 0L),
                Clip("y", "/y.mp4", sourceOutNanos = 1_000_000_000L, timelineInNanos = 0L, trackIndex = 1),
            )
        )
        assertEquals(2, t2.clipsVisibleAt(0L).size)
        assertEquals(0, t2.clipsVisibleAt(5_000_000_000L).size)
    }

    @Test
    fun `render graph stats agregam`() {
        val g = RenderGraph(
            nodes = listOf(
                RenderNode(Clip("a", "/a.mp4"), 0, framesDecoded = 100, droppedBySync = 2),
                RenderNode(Clip("b", "/b.mp4"), 1, framesDecoded = 50, droppedBySync = 1),
                RenderNode(Clip("c", "/c.mp4"), 2, framesDecoded = 25, droppedBySync = 0),
            ),
            edges = emptyList(),
        )
        assertEquals(3, g.sources().size)
        assertEquals(175, g.totalFramesDecoded())
        assertEquals(3, g.totalDropped())
    }

    @Test
    fun `rational reciproco e valor`() {
        val ntsc = Rational(30000, 1001)
        assertEquals(1001, ntsc.reciprocal().num)
        assertEquals(29.97, ntsc.value, 0.01)
    }

    @Test
    fun `transform identidade tem matriz com escala 1`() {
        val m = Transform2D().toMatrix()
        assertEquals(1f, m[0])   // cos(0)*1
        assertEquals(0f, m[1])
        assertEquals(1f, m[10])
        assertEquals(1f, m[15])
    }

    @Test
    fun `hdr info detecta PQ e HLG`() {
        assertTrue(HdrInfo.fromMediaValues(transfer = 7, range = 1, standard = 6).isHdr)
        assertTrue(HdrInfo.fromMediaValues(transfer = 6, range = 1, standard = 6).isHdr)
        assertFalse(HdrInfo.fromMediaValues(transfer = 3, range = 1, standard = 1).isHdr)
        assertEquals("BT2020", HdrInfo.fromMediaValues(7, 1, 6).colorStandard)
    }

    @Test
    fun `frame timestamps detectam VFR e CFR`() {
        val cfr = FrameTimestamps(listOf(0L, 33_333_333L, 66_666_666L, 100_000_000L))
        assertFalse(cfr.isVfr())
        val vfr = FrameTimestamps(listOf(0L, 33_333_333L, 50_000_000L, 83_333_333L))
        assertTrue(vfr.isVfr())
        assertEquals(30.0, cfr.fpsEstimated(), 1.0)
        assertNotNull(cfr.nearestCfrFrameIndex(45_000_000L, 33_333_333L))
    }
}
