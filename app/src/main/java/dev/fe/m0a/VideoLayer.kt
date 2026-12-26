package dev.fe.m0a

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import fe.core.MediaHeader
import fe.core.Rational
import fe.core.HdrInfo
import fe.core.FrameTimestamps

/**
 * Camada de vídeo do grafo de render: um MediaCodec por clip, descodificando
 * para um SurfaceTexture próprio. O compositor GL consome as texturas.
 *
 * A política de sincronização: feed até ao PTS alvo e conta frames
 * entregues/perdidos por camada (LayerStats do :core).
 */
class VideoLayer(
    val clip: fe.core.Clip,
    val slot: Int,
    val surfaceTexture: SurfaceTexture,
) {
    val surface = Surface(surfaceTexture)
    private var codec: MediaCodec? = null
    private var extractor: MediaExtractor? = null
    private var inputDone = false
    private var outputEos = false

    var framesDelivered: Long = 0
    var framesDropped: Long = 0
    var lastPtsNanos: Long = -1L
    var colorInfo = HdrInfo.fromMediaValues(null, null, null)
        private set

    /** Abre extractor+codec. `mime` do track de vídeo do próprio ficheiro. */
    fun prepare() {
        val ex = MediaExtractor()
        extractor = ex
        ex.setDataSource(clip.mediaPath)
        for (i in 0 until ex.trackCount) {
            val f = ex.getTrackFormat(i)
            if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                ex.selectTrack(i)
                openCodec(f)
                break
            }
        }
    }

    private fun openCodec(format: MediaFormat) {
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        // HDR/timestamps VFR são lidos do formato antes de abrir o codec
        colorInfo = HdrInfo.fromMediaValues(
            if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER))
                format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else null,
            if (format.containsKey(MediaFormat.KEY_COLOR_RANGE))
                format.getInteger(MediaFormat.KEY_COLOR_RANGE) else null,
            if (format.containsKey(MediaFormat.KEY_COLOR_STANDARD))
                format.getInteger(MediaFormat.KEY_COLOR_STANDARD) else null,
        )
        val codecFormat = MediaFormat.createVideoFormat(
            mime,
            format.getInteger(MediaFormat.KEY_WIDTH),
            format.getInteger(MediaFormat.KEY_HEIGHT),
        )
        codec = MediaCodec.createDecoderByType(mime).apply {
            configure(codecFormat, surface, null, 0)
            start()
        }
    }

    /**
     * Alimenta o descodificador até um PTS >= targetPtsNanos sair
     * (frame disponível na textura) ou EOS. Conta entregues/perdidos.
     */
    fun decodeUntil(targetPtsNanos: Long, timeoutUs: Long = 10_000L) {
        val c = codec ?: return
        val ex = extractor ?: return

        // 1) drenar saída primeiro
        drainOutput(c, targetPtsNanos, timeoutUs)

        // 2) alimentar entrada se ainda necessário
        if (!inputDone) {
            val inIdx = c.dequeueInputBuffer(timeoutUs)
            if (inIdx >= 0) {
                val buf = c.getInputBuffer(inIdx)!!
                val size = ex.readSampleData(buf, 0)
                if (size < 0) {
                    c.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputDone = true
                } else {
                    val pts = ex.sampleTime * 1000L
                    c.queueInputBuffer(inIdx, 0, size, pts, 0)
                    ex.advance()
                }
            }
        }
    }

    private fun drainOutput(c: MediaCodec, targetPts: Long, timeoutUs: Long) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val outIdx = c.dequeueOutputBuffer(info, timeoutUs)
            when {
                outIdx >= 0 -> {
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        outputEos = true
                    }
                    val pts = info.presentationTimeUs * 1000L
                    if (pts < targetPts - TOLERANCE_NS && !outputEos) {
                        // fotograma atrás do alvo -> largar (frame perdido por sync)
                        c.releaseOutputBuffer(outIdx, false)
                        framesDropped++
                    } else {
                        // render para a textura (onTime / frame entregue)
                        c.releaseOutputBuffer(outIdx, true)
                        framesDelivered++
                        lastPtsNanos = pts
                    }
                    if (outputEos) return
                    if (pts > targetPts) return      // já passámos o alvo
                }
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                else -> /* INFO_OUTPUT_FORMAT_CHANGED etc */ continue
            }
        }
    }

    /** Reinicia a posição do extractor para o instante do timeline. */
    fun seekTo(nanos: Long) {
        extractor?.seekTo(nanos / 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        // descodificar até ao ponto exacto faz o render loop com decodeUntil
    }

    fun release() {
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
        extractor?.release()
        extractor = null
        surface.release()
    }

    companion object {
        const val TOLERANCE_NS = 16_666_666L    // ~1 frame @30fps

        /**
         * Sonda o cabeçalho de um vídeo: HDR, VFR (timestamps), resolução, fps.
         * Estática para o ecrã de benchmark listar antes de arrancar.
         */
        fun probeHeader(path: String): MediaHeader {
            val ex = MediaExtractor()
            try {
                ex.setDataSource(path)
                for (i in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(i)
                    if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                        val hdr = HdrInfo.fromMediaValues(
                            if (f.containsKey(MediaFormat.KEY_COLOR_TRANSFER))
                                f.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else null,
                            if (f.containsKey(MediaFormat.KEY_COLOR_RANGE))
                                f.getInteger(MediaFormat.KEY_COLOR_RANGE) else null,
                            if (f.containsKey(MediaFormat.KEY_COLOR_STANDARD))
                                f.getInteger(MediaFormat.KEY_COLOR_STANDARD) else null,
                        )
                        // leitura de timestamps VFR: capturar 120 PTS
                        val pts = mutableListOf<Long>()
                        val selected = i
                        ex.selectTrack(selected)
                        while (pts.size < 120) {
                            val t = ex.sampleTime
                            if (t < 0) break
                            pts.add(t * 1000L)
                            val step = if (pts.size % 40 == 0) 1 else 1
                            if (!ex.advance()) break
                        }
                        val ts = if (pts.size >= 2) FrameTimestamps(pts) else null
                        val fps = if (f.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                            Rational(f.getInteger(MediaFormat.KEY_FRAME_RATE).toLong(), 1)
                        } else Rational(30, 1)
                        return MediaHeader(
                            path = path,
                            width = f.getInteger(MediaFormat.KEY_WIDTH),
                            height = f.getInteger(MediaFormat.KEY_HEIGHT),
                            fps = fps,
                            isHdr = hdr.isHdr,
                            colorTransfer = hdr.colorTransfer,
                            vfr = ts?.isVfr() ?: false,
                            durationNanos = if (f.containsKey(MediaFormat.KEY_DURATION))
                                f.getLong(MediaFormat.KEY_DURATION) * 1000L else 0L,
                        )
                    }
                }
            } finally { ex.release() }
            return MediaHeader(path)
        }
    }
}
