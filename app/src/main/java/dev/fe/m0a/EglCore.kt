package dev.fe.m0a

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.view.Surface

/**
 * Contexto EGL próprio (window surface + pbuffer) para render off-screen
 * e para o preview do SurfaceView. M0-A.1: extraído para ficheiro próprio
 * (usado por VideoExporter, ProxyGenerator e BenchmarkController).
 *
 * Correcções M0-A.1 (ronda 2, auditoria do aparelho):
 *  - EGL_RECORDABLE_ANDROID no eglChooseConfig (com fallback se o driver
 *    não tiver config recordable): obrigatório para que a Surface do
 *    MediaCodec (encoder) aceite o conteúdo EGL — sem isto, alguns
 *    encoders produzem frames pretos/vazios;
 *  - release() NÃO chama eglTerminate: o display EGL (default) é
 *    PARTILHADO com o resto do processo (view hierarchy, MediaCodec,
 *    outras instâncias EglCore) — terminar o display invalida surfaces e
 *    contextos alheios. Quem inicializa o display do sistema não o deve
 *    terminar (o Android inicializa-o à partida do processo).
 *  - surfaceWidth/surfaceHeight para o compositor acertar o viewport com
 *    o tamanho real da Surface do preview.
 */
class EglCore {
    private val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null

    init {
        check(EGL14.eglInitialize(display, IntArray(1), 0, IntArray(1), 0)) { "eglInitialize" }
        config = chooseConfig()
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
    }

    /**
     * Config com EGL_RECORDABLE_ANDROID (MediaCodec/encoder); se o driver
     * não tiver nenhuma, degrada para config 8888 sem recordable.
     */
    private fun chooseConfig(): EGLConfig {
        val base = mutableListOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
        )
        val withRecordable = (base + listOf(EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE)).toIntArray()
        val plain = (base + listOf(EGL14.EGL_NONE)).toIntArray()

        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        if (EGL14.eglChooseConfig(display, withRecordable, 0, configs, 0, 1, num, 0) && num[0] > 0) {
            return configs[0]!!
        }
        check(EGL14.eglChooseConfig(display, plain, 0, configs, 0, 1, num, 0) && num[0] > 0) {
            "eglChooseConfig (nem com nem sem EGL_RECORDABLE_ANDROID)"
        }
        return configs[0]!!
    }

    fun createWindowSurface(surface: Surface): EGLSurface {
        val s = EGL14.eglCreateWindowSurface(display, config, surface,
            intArrayOf(EGL14.EGL_NONE), 0)
        check(s != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface" }
        return s
    }

    /** Pbuffer off-screen para leitura de volta (glReadPixels) do render. */
    fun createPbufferSurface(w: Int, h: Int): EGLSurface {
        val s = EGL14.eglCreatePbufferSurface(display, config,
            intArrayOf(EGL14.EGL_WIDTH, w, EGL14.EGL_HEIGHT, h, EGL14.EGL_NONE), 0)
        check(s != EGL14.EGL_NO_SURFACE) { "eglCreatePbufferSurface" }
        return s
    }

    fun makeCurrent(s: EGLSurface) {
        check(EGL14.eglMakeCurrent(display, s, s, context)) { "eglMakeCurrent" }
    }

    fun setPresentationTime(s: EGLSurface, ptsNanos: Long) {
        EGLExt.eglPresentationTimeANDROID(display, s, ptsNanos)
    }

    fun swapBuffers(s: EGLSurface) {
        check(EGL14.eglSwapBuffers(display, s)) { "eglSwapBuffers" }
    }

    fun releaseSurface(s: EGLSurface) {
        if (s != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, s)
    }

    /** Dimensão real (píxeis) da EGLSurface dada. */
    fun surfaceWidth(s: EGLSurface): Int {
        val v = IntArray(1)
        check(EGL14.eglQuerySurface(display, s, EGL14.EGL_WIDTH, v, 0)) { "eglQuerySurface w" }
        return v[0]
    }

    fun surfaceHeight(s: EGLSurface): Int {
        val v = IntArray(1)
        check(EGL14.eglQuerySurface(display, s, EGL14.EGL_HEIGHT, v, 0)) { "eglQuerySurface h" }
        return v[0]
    }

    fun release() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
            EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroyContext(display, context)
        // SEM eglTerminate: o display default é partilhado pelo processo
        // (view system, MediaCodec, outras EglCore) — terminá-lo destrói
        // contextos/surfaces de terceiros (bug do ecrã preto pós-export).
    }

    companion object {
        /** Extensão Android: surface gravável pelo MediaCodec (não em EGL14). */
        const val EGL_RECORDABLE_ANDROID = 0x3142
    }
}
