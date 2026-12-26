package dev.fe.m0a

/**
 * Ponte JNI para o C++20 (DSP de áudio + Oboe).
 * Todas as funções nativas M0-A ficam aqui; erros lançam UnsatisfiedLinkError.
 */
object NativeLib {
    init {
        System.loadLibrary("fe_native")
    }

    // ---- AudioEngine (Oboe) ----
    external fun audioStart(sampleRate: Int): Boolean
    external fun audioStop()
    external fun audioSetGain(gain: Float)
    external fun audioFramesWritten(): Long
    external fun audioSampleRate(): Int

    // ---- DSP directo ----
    external fun dspApplyGain(pcm: FloatArray, gain: Float): FloatArray
    external fun dspMix(a: FloatArray, b: FloatArray): FloatArray
    external fun dspCut(pcm: FloatArray, cutStart: Long, cutEnd: Long): FloatArray
    external fun dspAvDriftMs(audioPtsNs: Long, videoPtsNs: Long): Double

    // ---- medições DSP (M0-A.1: janelas com amplitude conhecida) ----
    /** RMS de um buffer (medição de ganho com janela de energia, não amostra pontual). */
    external fun dspMeasureRms(pcm: FloatArray): Double
    /** Pico absoluto do buffer (detecção de clipping inesperado). */
    external fun dspMeasurePeak(pcm: FloatArray): Float
    /** Contagem de amostras saturadas em ±1.0 num buffer. */
    external fun dspClippedSamples(pcm: FloatArray): Long
}
