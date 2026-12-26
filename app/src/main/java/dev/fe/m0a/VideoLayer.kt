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
 * Correcções da auditoria M0-A.1 (ronda 2, "0/3 decoders" no aparelho):
 *  - decodeFirstFrame(): repete o pump até SAIR um frame (com timeout) —
 *    antes tryActivateWithFallback chamava decodeUntil(0) UMA vez e como o
 *    decoder ainda não tinha output pronto (INFO_TRY_AGAIN_LATER) marcava
 *    0/3 activos e nada era desenhado;
 *  - OnFrameAvailableListener: updateTexImage() só depois de o decoder
 *    entregar um frame à BufferQueue (FrameSurface);
 *  - frames ADIANTADOS em relação ao relógio são RETIDOS (buffer guardado)
 *    e entregues quando o relógio os alcança — antes eram renderizados de
 *    imediato para a textura (saltos à frente) ou atirados fora;
 *  - ciclo de 5 min: decodeUntilLooped() faz o módulo da duração do
 *    material e, no EOS (ou quando o alvo recua), seek+flush e continua —
 *    vídeos mais curtos que o ciclo REPETEM.
 */
class VideoLayer(
    val clip: fe.core.Clip,
    val slot: Int,
    surfaceTexture: SurfaceTexture,
) {
    val surface: android.view.Surface = android.view.Surface(surfaceTexture)
    val frameSurface = FrameSurface(surfaceTexture, slot)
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
    /** Duração do material (nanos) — para o ciclo dos vídeos curtos. */
    var durationNanos: Long = 0L
        private set

    /** Nº de seek+flush executados (ronda 2.1: contar seeks por ciclo). */
    var seekCount: Long = 0
        private set

    /** Buffer de saída RETIDO (frame adiantado em relação ao relógio). */
    private var heldIdx = -1
    private var heldPts = -1L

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
                durationNanos = if (f.containsKey(MediaFormat.KEY_DURATION))
                    f.getLong(MediaFormat.KEY_DURATION) * 1000L else 0L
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
        // ronda 2.1: CONFIGURAR COM O FORMATO DO TRACK (contém csd-0/csd-1 —
        // SPS/PPS do ficheiro). Antes usava-se createVideoFormat(mime,w,h),
        // um formato "nu" SEM parameter sets: sem csd, muitos decoders nunca
        // produzem output — ERA a causa real do 0/3 no aparelho e do 0/3 no
        // emulador (o ProxyGenerator, que configura com o formato do track,
        // descodifica sem problema; verificado na run 52018852910: prova4
        // PASS, prova1/prova3e5/prova7 0 activos).
        val c = CodecSelector.createDecoder(mime)
        c.configure(format, surface, null, 0)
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
        /** Frame adiantado retido — ainda não pode ser mostrado (antes do PTS). */
        object Held : DecodeStatus
        object Eos : DecodeStatus
    }

    /**
     * M0-A.1 ronda 2: bombear o decoder ATÉ SAIR UM FRAME (com timeout) —
     * um único decodeUntil(0) via de regra devolve Idle porque o decoder
     * precisa de vários inputs antes de ter output pronto.
     */
    fun decodeFirstFrame(timeoutMs: Long = 2_000L): DecodeStatus {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last: DecodeStatus = DecodeStatus.Idle
        while (System.currentTimeMillis() < deadline) {
            last = decodeUntil(0L)
            if (last is DecodeStatus.Delivered || last is DecodeStatus.Dropped) return last
            if (heldIdx >= 0) return DecodeStatus.Delivered(heldPts)  // saiu, está retido
            if (last is DecodeStatus.Eos || outputEos) return DecodeStatus.Eos
            // Idle: decoder a aquecer — continuar a alimentar
        }
        return last
    }

    /**
     * Descodifica com CICLO do material: o alvo é reduzido ao módulo da
     * duração do vídeo; quando o alvo RECUA (o material recomeçou) faz
     * seek+flush e continua. Usado pelo benchmark de 5 min e pelo export
     * quando o material é mais curto que a composição.
     *
     * Anti seek/flush repetidos (ronda 2.1):
     *  - rewindForLoop() REINICIA lastPtsNanos para o ponto de seek — a
     *    condição `local + TOL < lastPts` deixa de se verificar logo após o
     *    rewind (um único flush por ciclo);
     *  - NÃO se rebobina no EOS em si: com o material esgotado o frame fica
     *    congelado até o alvo recuar de facto (o rewind por EOS rebobinava
     *    a cauda da 1ª passagem — seek supérfluo e seeks/ciclo > 1).
     */
    fun decodeUntilLooped(targetPtsNanos: Long, timeoutUs: Long = 10_000L): DecodeStatus {
        if (durationNanos <= 0L) return decodeUntil(targetPtsNanos, timeoutUs)
        val local = targetPtsNanos % durationNanos
        if (local + TOLERANCE_NS < lastPtsNanos) {
            rewindForLoop(local)
        }
        return decodeUntil(local, timeoutUs)
    }

    /** Reposiciona o material para [nanos] e limpa o estado do codec. */
    fun rewindForLoop(nanos: Long) {
        if (heldIdx >= 0) {
            // libertar o buffer retido ANTES do flush (o índice não é válido depois)
            try { codec?.releaseOutputBuffer(heldIdx, false) } catch (_: Exception) {}
            heldIdx = -1; heldPts = -1L
        }
        codec?.flush()
        // PREVIOUS_SYNC: começa num sync ANTES do alvo; os frames atrás do
        // alvo são renderizados para a textura (overwrites invisíveis: só o
        // último conteúdo é desenhado) até chegar ao instante certo.
        extractor?.seekTo(nanos / 1000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        inputDone = false
        outputEos = false
        // REINICIAR lastPts para o ponto de seek: evita que decodeUntilLooped
        // volte a fazer seek+flush no tick seguinte (o alvo «recuou» apenas
        // porque o material recomeçou — não é um recuo real do relógio).
        lastPtsNanos = nanos
        seekCount++
    }

    /**
     * Alimenta o descodificador até ao instante [targetPtsNanos]: o frame
     * mostrado é sempre o MAIS RECENTE com pts <= alvo (regra estrita —
     * um frame adiantado NUNCA é mostrado antes do seu PTS).
     */
    fun decodeUntil(targetPtsNanos: Long, timeoutUs: Long = 10_000L): DecodeStatus {
        val c = codec ?: return DecodeStatus.Eos
        val ex = extractor ?: return DecodeStatus.Eos

        // 0) stream já esgotado (EOS consumido e nada retido): sair barato —
        //    sem isto o pump do export gastava o deadline de 2 s por tick
        //    depois do fim do material
        if (outputEos && heldIdx < 0) return DecodeStatus.Eos

        // 1) frame retido: mostrar só quando o relógio alcança o seu PTS;
        //    enquanto isso, NÃO drenar (os próximos seriam ainda mais
        //    adiantados) nem alimentar o decoder.
        var result: DecodeStatus? = null
        if (heldIdx >= 0) {
            if (heldPts > targetPtsNanos) return DecodeStatus.Held
            c.releaseOutputBuffer(heldIdx, true)
            framesDelivered++
            lastPtsNanos = heldPts
            result = DecodeStatus.Delivered(heldPts)
            heldIdx = -1; heldPts = -1L
        }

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
                    // ronda 2.1: queueInputBuffer recebe o PTS em
                    // MICROSEGUNDOS (ex.sampleTime já está em µs). Passar
                    // sampleTime*1000 (ns) inflava os PTS 1000x — o frame 1
                    // aparecia com PTS de 33 s e o retido nunca era entregue
                    // (del=1/held=true para sempre; run 52021465592).
                    c.queueInputBuffer(inIdx, 0, size, ex.sampleTime, 0)
                    ex.advance()
                }
            }
        }

        // 3) drenar saída (pode renderizar mais frames <= alvo e/ou reter o
        //    próximo adiantado)
        val drained = drainOutput(c, targetPtsNanos, timeoutUs)
        return if (drained is DecodeStatus.Idle && result != null) result else drained
    }

    private fun drainOutput(c: MediaCodec, targetPts: Long, timeoutUs: Long): DecodeStatus {
        var last: DecodeStatus = DecodeStatus.Idle
        val info = MediaCodec.BufferInfo()
        while (true) {
            val outIdx = c.dequeueOutputBuffer(info, timeoutUs)
            when {
                outIdx >= 0 -> {
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    if (eos) outputEos = true
                    val pts = info.presentationTimeUs * 1000L
                    if (eos) {
                        // fim de stream: descartar (sem conteúdo novo)
                        c.releaseOutputBuffer(outIdx, false)
                        if (info.size > 0) framesDropped++
                        // o retido é o último frame — render para congelar a textura
                        if (heldIdx >= 0) {
                            c.releaseOutputBuffer(heldIdx, true)
                            framesDelivered++
                            lastPtsNanos = heldPts
                            heldIdx = -1; heldPts = -1L
                        }
                        // aprende a duração real se o contentor não disse nada
                        if (lastPtsNanos + TOLERANCE_NS > durationNanos)
                            durationNanos = lastPtsNanos + TOLERANCE_NS
                        return DecodeStatus.Eos
                    }
                    if (pts > targetPts) {
                        // ADIANTADO em relação ao relógio: RETER e PARAR de
                        // drenar — nunca é mostrado antes do seu PTS e os
                        // próximos frames seriam ainda mais adiantados.
                        heldIdx = outIdx
                        heldPts = pts
                        return last
                    }
                    // pts <= alvo: é o frame MAIS RECENTE até ao instante
                    // pedido -> renderizar para a textura (o conteúdo
                    // intermédio nunca é desenhado; só o último fica).
                    c.releaseOutputBuffer(outIdx, true)
                    framesDelivered++
                    lastPtsNanos = pts
                    last = DecodeStatus.Delivered(pts)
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
    val hasHeldFrame: Boolean get() = heldIdx >= 0

    fun release() {
        isActive = false
        if (heldIdx >= 0) {
            try { codec?.releaseOutputBuffer(heldIdx, false) } catch (_: Exception) {}
            heldIdx = -1; heldPts = -1L
        }
        if (codecStarted) {
            try { codec?.stop() } catch (_: Exception) {}
        }
        try { codec?.release() } catch (_: Exception) {}
        codec = null
        codecStarted = false
        try { extractor?.release() } catch (_: Exception) {}
        extractor = null
        try { surface.release() } catch (_: Exception) {}
        try { frameSurface.surfaceTexture.release() } catch (_: Exception) {}
    }

    companion object {
        const val TOLERANCE_NS = 16_666_666L    // ~1 frame @30fps

        /**
         * Sonda o cabeçalho de um vídeo: HDR, VFR (timestamps), resolução, fps.
         * M0-A.1 ronda 2: os PTS vêm em ordem de DESCODIFICAÇÃO (B-frames
         * reordenados) — ordenar ANTES de calcular deltas/fps.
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
                        // ordem de apresentação (deltas/fps só fazem sentido ordenados)
                        val sortedPts = pts.sorted()
                        val ts = if (sortedPts.size >= 2) FrameTimestamps(sortedPts) else null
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
                            vfrSamples = sortedPts.size,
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
