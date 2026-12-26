package dev.fe.m0a

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.GLES20
import java.io.File

/**
 * Vídeos de teste para os testes instrumentados M0-A.1 (ronda 2).
 * Gera ficheiros MP4 H.264 reais com padrão animado BRILHANTE (fundo colorido
 * rotativo + barra branca móvel) via MediaCodec encoder + EglCore —
 * self-contained (funciona no emulador CI sem assets).
 *
 * Gera:
 *  - v0: 1920×1080 @30fps, 10 s  (1080p30 válido)
 *  - v1: 1920×1080 @30fps, 10 s  (1080p30 válido)
 *  - v2: 1280×720  @25fps, 4 s   (NÃO é 1080p30 — para os avisos)
 *  - v3: 1920×1080 @30fps, 10 s  (1080p30 válido)
 */
object TestMedia {

    @Volatile private var cache: List<String>? = null

    @Synchronized
    fun videos(ctx: Context): List<String> {
        cache?.let { if (it.all { p -> File(p).exists() && File(p).length() > 0 }) return it }
        val dir = File(ctx.cacheDir, "testmedia").apply { mkdirs() }
        val out = listOf(
            gen(dir, "v0_1080p30.mp4", 1920, 1080, 30, 10, hueBase = 0),
            gen(dir, "v1_1080p30.mp4", 1920, 1080, 30, 10, hueBase = 120),
            gen(dir, "v2_720p25.mp4", 1280, 720, 25, 4, hueBase = 240),
            gen(dir, "v3_1080p30.mp4", 1920, 1080, 30, 10, hueBase = 300),
        )
        cache = out
        return out
    }

    /** Duração (nanos) de um ficheiro de vídeo via MediaExtractor. */
    fun durationNanos(path: String): Long {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(path)
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true &&
                    f.containsKey(MediaFormat.KEY_DURATION)) {
                    return f.getLong(MediaFormat.KEY_DURATION) * 1000L
                }
            }
        } finally { ex.release() }
        return -1L
    }

    // ------------------------------------------------------------- geração
    private fun gen(dir: File, name: String, w: Int, h: Int, fps: Int,
                    seconds: Int, hueBase: Int): String {
        val out = File(dir, name)
        if (out.exists() && out.length() > 0L) return out.absolutePath

        val format = MediaFormat.createVideoFormat("video/avc", w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 6_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val encoder = MediaCodec.createEncoderByType("video/avc")
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = encoder.createInputSurface()
        encoder.start()

        val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val session = MuxerSession(muxer)

        val egl = EglCore()   // config com EGL_RECORDABLE_ANDROID (fix #7)
        val eglSurface = egl.createWindowSurface(surface)
        egl.makeCurrent(eglSurface)

        val info = MediaCodec.BufferInfo()
        val total = seconds * fps
        try {
            for (i in 0 until total) {
                val t = i * 1_000_000_000L / fps
                drawPatternFrame(i, total, w, h, hueBase)
                egl.setPresentationTime(eglSurface, t)
                egl.swapBuffers(eglSurface)
                // drenar o encoder sem bloquear
                drain(encoder, session, info, waitForEos = false)
            }
            encoder.signalEndOfInputStream()
            check(drain(encoder, session, info, waitForEos = true)) { "EOS do encoder não chegou" }
        } finally {
            try { encoder.stop() } catch (_: Exception) {}
            try { encoder.release() } catch (_: Exception) {}
            try { if (session.started) muxer.stop() } catch (_: Exception) {}
            try { muxer.release() } catch (_: Exception) {}
            try { egl.releaseSurface(eglSurface) } catch (_: Exception) {}
            try { egl.release() } catch (_: Exception) {}
            try { surface.release() } catch (_: Exception) {}
        }
        check(out.exists() && out.length() > 0L) { "geração de $name falhou" }
        return out.absolutePath
    }

    /** Fundo colorido animado + barra branca móvel (sem shaders: clear/scissor). */
    private fun drawPatternFrame(i: Int, total: Int, w: Int, h: Int, hueBase: Int) {
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glViewport(0, 0, w, h)
        val hue = ((hueBase + i * 360f / (total * 2f)) % 360f) / 360f
        val rgb = hsvToRgb(hue, 0.75f, 1f)
        GLES20.glClearColor(rgb[0], rgb[1], rgb[2], 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        // barra branca que percorre o ecrã (conteúdo em movimento)
        val barW = (w / 10f).toInt().coerceAtLeast(8)
        val x = ((i.toFloat() / total) * (w + barW) - barW).toInt().coerceIn(0, w - 1)
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
        GLES20.glScissor(x, 0, barW.coerceAtMost(w - x), h)
        GLES20.glClearColor(1f, 1f, 1f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
    }

    /** Estado do muxer durante a drenagem do encoder. */
    private class MuxerSession(val muxer: MediaMuxer) {
        var track = -1
        var started = false
        fun onFormat(encoder: MediaCodec) {
            if (!started) {
                track = muxer.addTrack(encoder.outputFormat)
                muxer.start()
                started = true
            }
        }
        fun write(encoder: MediaCodec, info: MediaCodec.BufferInfo, idx: Int) {
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) return
            if (info.size > 0 && started) {
                val b = encoder.getOutputBuffer(idx)!!
                b.position(info.offset); b.limit(info.offset + info.size)
                muxer.writeSampleData(track, b, info)
            }
        }
    }

    private fun drain(encoder: MediaCodec, m: MuxerSession, info: MediaCodec.BufferInfo,
                      waitForEos: Boolean): Boolean {
        val deadline = System.currentTimeMillis() + 20_000L
        while (true) {
            val idx = encoder.dequeueOutputBuffer(info, if (waitForEos) 10_000L else 0L)
            when {
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!waitForEos) return false
                    if (System.currentTimeMillis() > deadline) return false
                }
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> m.onFormat(encoder)
                idx >= 0 -> {
                    m.write(encoder, info, idx)
                    encoder.releaseOutputBuffer(idx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
                }
            }
        }
    }

    private fun hsvToRgb(h: Float, s: Float, v: Float): FloatArray {
        val i = (h * 6).toInt()
        val f = h * 6 - i
        val p = v * (1 - s); val q = v * (1 - f * s); val t = v * (1 - (1 - f) * s)
        return when (i % 6) {
            0 -> floatArrayOf(v, t, p)
            1 -> floatArrayOf(q, v, p)
            2 -> floatArrayOf(p, v, t)
            3 -> floatArrayOf(p, q, v)
            4 -> floatArrayOf(t, p, v)
            else -> floatArrayOf(v, p, q)
        }
    }
}
