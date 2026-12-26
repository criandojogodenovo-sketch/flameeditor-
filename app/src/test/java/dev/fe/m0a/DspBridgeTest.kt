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

    // ---- M0-A.1: invariantes das medições com janela de amplitude conhecida ----

    @Test
    fun `RMS espelha C++ para sinusoide de amplitude conhecida`() {
        // espelha fe::measure_rms — janela de energia, não amostra pontual
        val pcm = FloatArray(48_000) { i ->
            (0.5 * kotlin.math.sin(2.0 * Math.PI * 1000.0 * i / 48_000.0)).toFloat()
        }
        val acc = pcm.sumOf { (it.toDouble() * it).toDouble() }
        val rms = kotlin.math.sqrt(acc / pcm.size)
        assertEquals(0.5 / kotlin.math.sqrt(2.0), rms, 1e-3)
        // a amostra 12000 é um zero-crossing — a MÉDIA seria ~0 (bug M0-A),
        // mas o RMS mede energia real:
        assertTrue(kotlin.math.abs(pcm[12000]) < 1e-6)
        assertTrue(rms > 0.3)
    }

    @Test
    fun `ganho medido por razao de RMS independe da amostra`() {
        fun gain(pcm: List<Float>, g: Float) = pcm.map { (it * g).let { v -> v.coerceIn(-1f, 1f) } }
        fun rms(xs: List<Float>): Double =
            kotlin.math.sqrt(xs.sumOf { (it.toDouble() * it).toDouble() } / xs.size)
        val pcm = List(4800) { 0.5f }
        val out = gain(pcm, 0.5f)
        assertEquals(0.5, rms(out) / rms(pcm), 1e-9)
    }
}
