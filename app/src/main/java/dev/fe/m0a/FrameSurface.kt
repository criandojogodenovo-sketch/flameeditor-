package dev.fe.m0a

import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.HandlerThread

/**
 * SurfaceTexture com sinalização de frame disponível.
 *
 * M0-A.1 (ronda 2): updateTexImage() só pode consumir um frame DEPOIS de
 * onFrameAvailable — chamar antes do 1º frame deixa a textura indefinida
 * (ecrã preto). O listener publica a flag; quem desenha consome-a.
 *
 * M0-A.1 (ronda 2.1): além da flag binária, conta as CHEGADAS
 * (framesArrived) — cada releaseOutputBuffer(idx, true) gera exactamente
 * um onFrameAvailable. Quem desenha pode assim esperar pelo N-ésimo frame
 * e ter a certeza de que updateTexImage lacha o frame ENTREGUE (e não um
 * anterior ainda em trânsito): ver VideoExporter/BenchmarkController.
 *
 * O listener corre numa HandlerThread PRÓPRIA — o main looper pode não
 * estar a bombeirar (testes instrumentados sem Activity: run 52022612944
 * — rendered=16 arrived=1, o listener nunca disparou).
 */
class FrameSurface(val surfaceTexture: SurfaceTexture, val slot: Int) {
    @Volatile var frameAvailable: Boolean = false
        private set
    @Volatile private var framesArrivedCount: Long = 0

    init {
        surfaceTexture.setOnFrameAvailableListener({
            frameAvailable = true
            framesArrivedCount++
        }, Handler(arrivalThread.looper))
    }

    /** Nº total de frames que chegaram à BufferQueue. */
    val framesArrived: Long get() = framesArrivedCount

    /** Espera (com timeout) que um frame esteja disponível. */
    fun awaitFrame(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!frameAvailable) {
            if (System.currentTimeMillis() >= deadline) return false
            Thread.sleep(2)
        }
        return true
    }

    /**
     * Espera (com timeout) que [n] frames tenham CHEGADO — usado para
     * garantir que o frame libertado com releaseOutputBuffer(idx,true) já
     * está na BufferQueue antes de updateTexImage/desenhar.
     */
    fun awaitArrivals(n: Long, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (framesArrivedCount < n) {
            if (System.currentTimeMillis() >= deadline) return false
            Thread.sleep(2)
        }
        return true
    }

    /** Marca o frame pendente como consumido (chamado após updateTexImage). */
    fun consume() { frameAvailable = false }

    companion object {
        /** Thread dedicada para os callbacks onFrameAvailable. */
        private val arrivalThread = HandlerThread("FrameSurfaceArrivals").apply {
            isDaemon = true
            start()
        }
    }
}
