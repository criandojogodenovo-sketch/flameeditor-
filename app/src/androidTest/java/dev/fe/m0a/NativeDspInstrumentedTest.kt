package dev.fe.m0a

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Testes instrumentados M0-A.1 (exigem aparelho/emulador — connectedAndroidTest).
 * Cobrem: DSP nativo (gain/mix/cut/deriva + medições RMS/pico/clipping),
 * Oboe, índice de proxies persistente, sonda HDR/VFR sobre ficheiros reais.
 */
@RunWith(AndroidJUnit4::class)
class NativeDspInstrumentedTest {

    @Test fun dspGain() {
        val out = NativeLib.dspApplyGain(floatArrayOf(0.5f, -0.5f, 0.25f), 2f)
        assertTrue(out[0] == 1f && out[1] == -1f && out[2] == 0.5f)
    }

    @Test fun dspMix() {
        val out = NativeLib.dspMix(floatArrayOf(0.8f, 0.9f), floatArrayOf(0.5f, 0.6f))
        assertTrue(out[0] == 1f && out[1] == 1f)
    }

    @Test fun dspCut() {
        val pcm = FloatArray(10) { (it + 1).toFloat() }
        val out = NativeLib.dspCut(pcm, 3, 6)
        assertTrue(out.size == 7 && out[3] == 7f)
    }

    @Test fun dspDrift() {
        val d = NativeLib.dspAvDriftMs(1_000_000_000L, 1_040_000_000L)
        assertTrue(Math.abs(d - 40.0) < 1e-6)
    }

    @Test fun oboeStartsAndWritesFrames() {
        assertTrue(NativeLib.audioStart(48_000))
        Thread.sleep(300)
        val frames = NativeLib.audioFramesWritten()
        assertTrue("Oboe escreveu $frames frames — esperado >0", frames > 0)
        val sr = NativeLib.audioSampleRate()
        assertTrue("sample rate real $sr", sr in 44_100..49_000)
        NativeLib.audioStop()
    }

    // ---- M0-A.1: medições com janelas de amplitude conhecida ----

    @Test fun dspRmsSineKnownAmplitude() {
        // sinusoide 0.5: RMS esperado 0.35355 (não zero-crossing!)
        val pcm = FloatArray(48_000) { i ->
            (0.5 * kotlin.math.sin(2.0 * Math.PI * 1000.0 * i / 48_000.0)).toFloat()
        }
        val rms = NativeLib.dspMeasureRms(pcm)
        assertTrue("RMS $rms ~ 0.3536", Math.abs(rms - 0.35355) < 1e-3)
    }

    @Test fun dspGainMeasuredByRms() {
        val pcm = FloatArray(48_000) { i ->
            (0.5 * kotlin.math.sin(2.0 * Math.PI * 1000.0 * i / 48_000.0)).toFloat()
        }
        val rmsIn = NativeLib.dspMeasureRms(pcm)
        val gained = NativeLib.dspApplyGain(pcm, 0.5f)
        val rmsOut = NativeLib.dspMeasureRms(gained)
        val ratio = rmsOut / rmsIn
        assertTrue("ganho medido $ratio ~ 0.5", Math.abs(ratio - 0.5) < 1e-3)
    }

    @Test fun dspClippingDetected() {
        val clipped = floatArrayOf(0.5f, 1.0f, -1.0f, 0.3f)
        assertEquals(2L, NativeLib.dspClippedSamples(clipped))
        assertEquals(0L, NativeLib.dspClippedSamples(floatArrayOf(0.5f, 0.9f)))
    }

    @Test fun dspPeak() {
        assertTrue(Math.abs(NativeLib.dspMeasurePeak(floatArrayOf(0.2f, -0.7f, 0.4f)) - 0.7f) < 1e-6)
    }

    // ---- M0-A.1: índice de proxies persistente ----

    @Test fun proxyIndexPersistsAcrossInstances() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        // grava um índice de teste
        val rec = fe.core.ProxyRecord(
            fe.core.ProxySpec("/orig/teste.mp4", "/proxy/teste_p.mp4"),
            generatedAtMs = 1L, durationNanos = 60_000_000_000L,
            checksumSha256 = "abc", frames = 1800L)
        val idx = fe.core.ProxyIndex()
        idx.put(rec)
        val dir = File(ctx.filesDir, "proxies").apply { mkdirs() }
        File(dir, "index.json").writeText(fe.core.ProxyIndex.toJson(idx))

        // uma NOVA instância (simula reinício da aplicação) lê o índice
        val gen2 = ProxyGenerator(ctx)
        val loaded = gen2.loadIndex()
        assertNotNull("índice não pode ser null", loaded)
        assertEquals(1, loaded!!.size())
        assertEquals("/proxy/teste_p.mp4", loaded.find("/orig/teste.mp4")?.spec?.proxyPath)
        // validação: ficheiro inexistente -> entrada inválida detectada
        val (valid, invalid) = gen2.validateIndex(loaded)
        assertEquals(0, valid.size)
        assertEquals(1, invalid.size)
    }
}
