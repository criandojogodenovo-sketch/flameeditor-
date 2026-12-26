package dev.fe.m0a

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import fe.core.FrameTimestamps
import fe.core.HdrInfo
import fe.core.MediaHeader
import fe.core.Rational
import fe.core.VfrClassification
import fe.core.classify
import fe.core.jitterNanos

/**
 * Camada de vídeo do grafo de render: um MediaCodec por clip, descodificando
 * para um SurfaceTexture próprio. O compositor GL consome as texturas.
 *
 * M0-A.1: decodeUntil() devolve o estado (entregue/atrasado/EOS) e expõe
 * isActive/framesDelivered/framesDropped reais por camada — a contagem de
 * descodificadores activos usa instâncias efectivamente funcionais.
 */
class VideoLayer(
    val clip: fe.core.Clip,
    val slot: Int,
    val surfaceTexture: SurfaceTexture,
) {
    val surface: android.view.Surface = android.view.Surface(surfaceTexture)
    private var codec: MediaCodec? = null
    private var extractor: MediaExtractor? = null
    private var inputDone = false
    private var outputEos = false
    private var codecStarted = false

    /** Decoder efectivamente configurado e a produzir frames. */
    var isActive: Boolean = false
        private set
    var codecName: String = ""
        private set
    var framesDelivered: Long = 0
    var framesDropped: Long = 0
    var lastPtsNanos: Long = -1L
    var colorInfo = HdrInfo.fromMediaValues(null, null, null)
        private set
    var width = 0
        private set
    var height = 0
        private set
    var inputEosSeen = false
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
                width = f.getInteger(MediaFormat.KEY_WIDTH)
                height = f.getInteger(MediaFormat.KEY_HEIGHT)
                openCodec(f)
                break
            }
        }
        if (codec == null) {
            throw IllegalStateException("sem track de vídeo descodificável: ${clip.mediaPath}")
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
        val codecFormat = MediaFormat.createVideoFormat(mime, width, height)
        val c = MediaCodec.createDecoderByType(mime)
        c.configure(codecFormat, surface, null, 0)
        c.start()
        codecStarted = true
        codecName = c.name
        codec = c
    }

    /** Marca a camada como activa após o primeiro frame sair do decoder. */
    fun markActive() { isActive = true }

    /** Resultado de uma passagem de decode (para o controlador). */
    sealed interface DecodeStatus {
        object Idle : DecodeStatus
        data class Delivered(val ptsNanos: Long) : DecodeStatus
        data class Dropped(val ptsNanos: Long) : DecodeStatus
        object Eos : DecodeStatus
    }

    /**
     * Alimenta o descodificador até um PTS >= targetPtsNanos sair
     * (frame disponível na textura) ou EOS. Devolve o último evento.
     */
    fun decodeUntil(targetPtsNanos: Long, timeoutUs: Long = 10_000L): DecodeStatus {
        val c = codec ?: return DecodeStatus.Eos
        val ex = extractor ?: return DecodeStatus.Eos

        var last: DecodeStatus = DecodeStatus.Idle
        // 1) drenar saída primeiro
        last = drainOutput(c, targetPtsNanos, timeoutUs, last)

        // 2) alimentar entrada enquanto houver material
        if (!inputDone) {
            val inIdx = c.dequeueInputBuffer(timeoutUs)
            if (inIdx >= 0) {
                val buf = c.getInputBuffer(inIdx)!!
                val size = ex.readSampleData(buf, 0)
                if (size < 0) {
                    c.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputDone = true
                    inputEosSeen = true
                } else {
                    val pts = ex.sampleTime * 1000L
                    c.queueInputBuffer(inIdx, 0, size, pts, 0)
                    ex.advance()
                }
            }
        }
        return last
    }

    private fun drainOutput(c: MediaCodec, targetPts: Long, timeoutUs: Long,
                            initial: DecodeStatus): DecodeStatus {
        var last = initial
        val info = MediaCodec.BufferInfo()
        while (true) {
            val outIdx = c.dequeueOutputBuffer(info, timeoutUs)
            when {
                outIdx >= 0 -> {
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    if (eos) outputEos = true
                    val pts = info.presentationTimeUs * 1000L
                    last = if (pts < targetPts - TOLERANCE_NS && !outputEos) {
                        // fotograma atrás do alvo -> largar (frame perdido por sync)
                        c.releaseOutputBuffer(outIdx, false)
                        framesDropped++
                        DecodeStatus.Dropped(pts)
                    } else {
                        // render para a textura (onTime / frame entregue)
                        c.releaseOutputBuffer(outIdx, true)
                        framesDelivered++
                        lastPtsNanos = pts
                        DecodeStatus.Delivered(pts)
                    }
                    if (outputEos) return DecodeStatus.Eos
                    if (pts > targetPts) return last      // já passámos o alvo
                }
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> return last
                else -> /* INFO_OUTPUT_FORMAT_CHANGED etc */ continue
            }
        }
    }

    /** Reinicia a posição do extractor para o instante do timeline. */
    fun seekTo(nanos: Long) {
        extractor?.seekTo(nanos / 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        inputDone = false
        outputEos = false
    }

    val isAtEos: Boolean get() = outputEos

    fun release() {
        isActive = false
        if (codecStarted) {
            try { codec?.stop() } catch (_: Exception) {}
        }
        try { codec?.release() } catch (_: Exception) {}
        codec = null
        codecStarted = false
        try { extractor?.release() } catch (_: Exception) {}
        extractor = null
        try { surface.release() } catch (_: Exception) {}
        try { surfaceTexture.release() } catch (_: Exception) {}
    }

    companion object {
        const val TOLERANCE_NS = 16_666_666L    // ~1 frame @30fps

        /**
         * Sonda o cabeçalho de um vídeo: HDR, VFR (timestamps), resolução, fps.
         * M0-A.1: a classificação HDR/VFR inclui origem e confiança —
         * UNSPECIFIED não é tratado como SDR confirmado; VFR exige
         * evidência dos deltas de PTS reais, não o FPS nominal do contentor.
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
                        // leitura de timestamps VFR: capturar até 240 PTS
                        val pts = mutableListOf<Long>()
                        ex.selectTrack(i)
                        while (pts.size < 240) {
                            val t = ex.sampleTime
                            if (t < 0) break
                            pts.add(t * 1000L)
                            if (!ex.advance()) break
                        }
                        val ts = if (pts.size >= 2) FrameTimestamps(pts) else null
                        val vfrClass = ts?.classify() ?: VfrClassification.INSUFFICIENT
                        val nominalFps = if (f.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                            Rational(f.getInteger(MediaFormat.KEY_FRAME_RATE).toLong(), 1)
                        } else Rational(30, 1)
                        val measuredFps = ts?.fpsEstimated()
                        return MediaHeader(
                            path = path,
                            width = f.getInteger(MediaFormat.KEY_WIDTH),
                            height = f.getInteger(MediaFormat.KEY_HEIGHT),
                            fps = measuredFps?.let { Rational((it * 1000).toLong(), 1000) } ?: nominalFps,
                            isHdr = hdr.isHdr,
                            colorTransfer = hdr.colorTransfer,
                            vfr = vfrClass == VfrClassification.VFR_CONFIRMED,
                            durationNanos = if (f.containsKey(MediaFormat.KEY_DURATION))
                                f.getLong(MediaFormat.KEY_DURATION) * 1000L else 0L,
                            vfrClassification = vfrClass,
                            vfrSamples = pts.size,
                            vfrJitterNanos = ts?.jitterNanos() ?: -1L,
                            hdrClassification = hdr.classification,
                            fpsMeasuredFromPts = measuredFps != null,
                        )
                    }
                }
            } finally { ex.release() }
            return MediaHeader(path)
        }
    }
}
