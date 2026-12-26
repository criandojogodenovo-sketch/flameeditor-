package dev.fe.m0a

import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper

/**
 * SurfaceTexture com sinalização de frame disponível.
 *
 * M0-A.1 (ronda 2): updateTexImage() só pode consumir um frame DEPOIS de
 * onFrameAvailable — chamar antes do 1º frame deixa a textura indefinida
 * (ecrã preto). O listener publica a flag; quem desenha consome-a.
 */
class FrameSurface(val surfaceTexture: SurfaceTexture, val slot: Int) {
    @Volatile var frameAvailable: Boolean = false
        private set

    init {
        surfaceTexture.setOnFrameAvailableListener({
            frameAvailable = true
        }, Handler(Looper.getMainLooper()))
    }

    /** Espera (com timeout) que um frame esteja disponível. */
    fun awaitFrame(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!frameAvailable) {
            if (System.currentTimeMillis() >= deadline) return false
            Thread.sleep(2)
        }
        return true
    }

    /** Marca o frame pendente como consumido (chamado após updateTexImage). */
    fun consume() { frameAvailable = false }
}
