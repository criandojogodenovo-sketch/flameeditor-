package dev.fe.m0a

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Testes instrumentados do DSP C++20 no aparelho (C33).
 * Correm com: ./gradlew connectedAndroidTest
 * NÃO TESTADO na sandbox (sem aparelho).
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

    @Test fun oboeStarts() {
        assertTrue(NativeLib.audioStart(48_000))
        Thread.sleep(100)
        assertTrue(NativeLib.audioFramesWritten() > 0)
        NativeLib.audioStop()
    }
}
