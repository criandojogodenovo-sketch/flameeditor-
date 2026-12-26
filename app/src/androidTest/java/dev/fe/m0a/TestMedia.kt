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
 * Vídeos de teste para os testes instrumentados M0-A.1 (ronda 2/2.1).
 * Gera ficheiros MP4 H.264 reais via MediaCodec encoder + EglCore —
 * self-contained (funciona no emulador CI sem assets).
 *
 * PADRÃO (ronda 2.1): cada frame CODIFICA O SEU NÚMERO EM COR:
 *  - banda superior (25%): cor fixa brilhante (varia por vídeo, hueBase);
 *  - banda central (50%): cor = 3 nibbles do índice do frame —
 *    R = (i % 16)*16+8, G = ((i/16) % 16)*16+8, B = ((i/256) % 16)*16+8;
 *  - banda inferior (25%): cor fixa complementar.
 * Assim o teste pode LER o índice do frame mostrado (preview ou export)
 * e verificar que corresponde ao instante pedido.
 *
 * Gera:
 *  - v0: 1920×1080 @30 fps,  10 s  (1080p30 válido)
 *  - v1: 1920×1080 @30 fps,  10 s  (1080p30 válido)
 *  - v2: 1280×720  @25 fps,  4 s   (NÃO é 1080p30 — para os avisos)
 *  - v3: 1920×1080 @30 fps,  10 s  (1080p30 válido)
 *  - v4: 1920×1080 @12,5 fps, 10 s (frame de 80 ms — fps fraccionário)
 */
object TestMedia {

    /** Tolerância de leitura de cada canal antes de arredondar ao nibble. */
    const val NIBBLE_TOLERANCE = 6

    @Volatile private var cache: List<String>? = null

    @Synchronized
    fun videos(ctx: Context): List<String> {
        cache?.let { if (it.all { p -> File(p).exists() && File(p).length() > 0 }) return it }
        val dir = File(ctx.cacheDir, "testmedia").apply { mkdirs() }
        val out = listOf(
            gen(dir, "v0_1080p30.mp4", 1920, 1080, 30.0, 10, hueBase = 0),
            gen(dir, "v1_1080p30.mp4", 1920, 1080, 30.0, 10, hueBase = 120),
            gen(dir, "v2_720p25.mp4", 1280, 720, 25.0, 4, hueBase = 240),
            gen(dir, "v3_1080p30.mp4", 1920, 1080, 30.0, 10, hueBase = 300),
            gen(dir, "v4_1080p12_5.mp4", 1920, 1080, 12.5, 10, hueBase = 60),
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

    // ------------------------------------------- codificação do nº de frame
    /** Cor (0..255 por canal) que codifica o índice do frame [i] (mod 4096). */
    fun indexColor(i: Int): IntArray {
        val n0 = i and 0xF
        val n1 = (i shr 4) and 0xF
        val n2 = (i shr 8) and 0xF
        return intArrayOf(n0 * 16 + 8, n1 * 16 + 8, n2 * 16 + 8)
    }

    /**
     * Índice do frame implícito numa cor lida (r,g,b em 0..255); -1 se a cor
     * não está dentro da tolerância de nenhum nibble válido por canal.
     */
    fun decodeFrameIndex(r: Int, g: Int, b: Int): Int {
        fun nibble(v: Int): Int {
            val n = Math.round((v - 8) / 16.0).toInt()
            if (n < 0 || n > 15) return -1
            if (kotlin.math.abs(v - (n * 16 + 8)) > NIBBLE_TOLERANCE) return -1
            return n
        }
        val n0 = nibble(r); val n1 = nibble(g); val n2 = nibble(b)
        if (n0 < 0 || n1 < 0 || n2 < 0) return -1
        return n0 + (n1 shl 4) + (n2 shl 8)
    }

    // ------------------------------------------------------------- geração
    private fun gen(dir: File, name: String, w: Int, h: Int, fps: Double,
                    seconds: Int, hueBase: Int): String {
        val out = File(dir, name)
        if (out.exists() && out.length() > 0L) return out.absolutePath

        val format = MediaFormat.createVideoFormat("video/avc", w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 6_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, Math.round(fps).toInt())
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            // ronda 2.1: padrão de cor EXPLÍCITO — sem isto o encoder usa um
            // default e o decoder outro (BT.601 vs BT.709) e as cores
            // saturadas desviam na ida-e-volta (184,8,8)->(184,0,10), o que
            // quebrava a leitura do nº de frame codificado em cor.
            setInteger(MediaFormat.KEY_COLOR_STANDARD,
                MediaCodecInfo.CodecCapabilities.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_RANGE,
                MediaCodecInfo.CodecCapabilities.COLOR_RANGE_LIMITED)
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
        val total = Math.round(seconds * fps).toInt()
        try {
            for (i in 0 until total) {
                val t = (i * 1_000_000_000L / fps).toLong()
                drawIndexedFrame(i, w, h, hueBase)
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

    /**
     * Frame com o índice [i] CODIFICADO NA COR: banda central (50%) com a cor
     * do índice; bandas superior/inferior fixas brilhantes (variação espacial
     * para o teste de «não preto» e distinção entre vídeos via hueBase).
     */
    private fun drawIndexedFrame(i: Int, w: Int, h: Int, hueBase: Int) {
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glViewport(0, 0, w, h)
        // banda superior fixa (hue do vídeo, brilhante)
        val top = hsvToRgb(((hueBase % 360) / 360f), 0.8f, 1f)
        GLES20.glClearColor(top[0], top[1], top[2], 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        // banda inferior fixa (hue complementar)
        val bot = hsvToRgb(((hueBase + 180) % 360 / 360f), 0.8f, 1f)
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
        GLES20.glScissor(0, 0, w, h / 4)
        GLES20.glClearColor(bot[0], bot[1], bot[2], 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        // banda central: COR DO ÍNDICE DO FRAME
        val c = indexColor(i)
        GLES20.glScissor(0, h / 4, w, h / 2)
        GLES20.glClearColor(c[0] / 255f, c[1] / 255f, c[2] / 255f, 1f)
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
