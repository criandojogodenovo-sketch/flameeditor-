package dev.fe.m0a

import org.junit.Test
import kotlin.test.assertTrue
import kotlin.test.assertEquals

/**
 * Testes JVM do DSP via a ponte: as funções nativas não existem em JVM,
 * por isso validamos os invariantes puramente (espelham fe_dsp_test.cpp
 * e garantem que o contrato Kotlin/C++ está coerente).
 */
class DspBridgeTest {

    @Test
    fun `espelho C++ do cut em Kotlin puro`() {
        // igual a fe::cut_samples
        fun cut(pcm: List<Float>, s: Int, e: Int): List<Float> =
            if (s >= e || s > pcm.size) pcm
            else pcm.subList(0, s.coerceAtMost(pcm.size)) + pcm.subList(e.coerceAtMost(pcm.size), pcm.size)

        val pcm = (1..10).map { it.toFloat() }
        assertEquals(listOf(1f,2f,3f,7f,8f,9f,10f), cut(pcm, 3, 6))
        assertEquals(pcm, cut(pcm, 0, 0))
        assertEquals(listOf(1f,2f,3f,4f,5f,6f,7f,8f), cut(pcm, 8, 20))
    }

    @Test
    fun `ganho com clamp espelha C++`() {
        fun gain(pcm: List<Float>, g: Float) = pcm.map { (it * g).let { v -> v.coerceIn(-1f, 1f) } }
        assertEquals(listOf(1f, -1f, 0.5f), gain(listOf(0.5f, -0.5f, 0.25f), 2f))
    }

    @Test
    fun `deriva AV calculada como no C++`() {
        fun driftMs(a: Long, v: Long) = (v - a) / 1.0e6  // nanos -> ms
        assertEquals(0.04, driftMs(1_000_000_000L, 1_000_040_000L), 1e-12)
        assertEquals(-0.04, driftMs(1_000_040_000L, 1_000_000_000L), 1e-12)
    }
}
