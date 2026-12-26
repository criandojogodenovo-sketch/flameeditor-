package dev.fe.m0a

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.view.Surface
import fe.core.Quality
import fe.core.RenderGraph
import fe.core.Transform2D
import java.io.File

/**
 * Exportador H.264 — USA O MESMO GRAFO de render do preview (RenderGraph),
 * mas com RECURSOS PRÓPRIOS: cria as suas camadas (VideoLayer), o seu
 * EglCore (sobre a Surface de entrada do encoder) e o seu GlRenderer.
 * A saída é a Surface do encoder MediaCodec em vez do ecrã.
 *
 * Correcções da auditoria M0-A.1 (ronda 2):
 *  - EXPORT INDEPENDENTE: antes recebia as camadas/renderer do benchmark,
 *    que são LIBERTADAS no fim da sessão (preview ficava preto/erro).
 *    Agora as camadas são criadas aqui e o export FALHA se 0 activas;
 *  - SSIM/PSNR SEM ImageReader RGBA (muitos decoders não entregam RGBA a
 *    uma Surface ImageReader): o export é descodificado para SurfaceTexture
 *    e lido com GL (glReadPixels) — o mesmo caminho da referência;
 *  - material curto: decodeUntilLooped repete o material (ciclo) para
 *    cobrir a duração da composição.
 */
class VideoExporter(private val context: Context) {

    data class ExportResult(
        val outputPath: String,
        val framesEncoded: Long,
        val durationMs: Long,
        val quality: Quality.Result?,
        val qualityDetail: String,
        val outputFileBytes: Long,
        /** Seeks (seek+flush) executados pelas camadas durante o encode. */
        val seekCount: Long,
    )

    /**
     * Exporta a composição [graph] para H.264 (540p30, ~6 Mbps — saída do
     * grafo; 1080p ficará para o editor completo M1).
     * Cria e liberta TODOS os recursos (camadas/EGL/renderer).
     */
    fun export(graph: RenderGraph, outPath: File): ExportResult {
        val w = graph.outputWidth
        val h = graph.outputHeight
        val fps = graph.targetFps
        val duration = graph.nodes.maxOf { it.clip.timelineOutNanos }
        val t0 = System.currentTimeMillis()

        // 1) encoder H.264 com Surface de entrada
        val format = MediaFormat.createVideoFormat("video/avc", w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 6_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            // ronda 2.1: padrão de cor explícito (round-trip consistente com
            // o decoder — ver TestMedia)
            setInteger(MediaFormat.KEY_COLOR_STANDARD,
                MediaCodecInfo.CodecCapabilities.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_RANGE,
                MediaCodecInfo.CodecCapabilities.COLOR_RANGE_LIMITED)
        }
        val encoder = MediaCodec.createEncoderByType("video/avc")
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val inputSurface = encoder.createInputSurface()
        encoder.start()

        // 2) muxer MP4 (track é adicionado no OUTPUT_FORMAT_CHANGED)
        val muxer = MediaMuxer(outPath.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val session = MuxerSession(muxer)

        // 3) recursos PRÓPRIOS: EGL sobre a Surface do encoder + camadas
        var egl: EglCore? = null
        var eglSurface: android.opengl.EGLSurface? = null
        val layers = mutableListOf<VideoLayer>()
        var renderer: GlRenderer? = null

        var framesEncoded = 0L
        val totalFrames = duration * fps / 1_000_000_000L
        val bufferInfo = MediaCodec.BufferInfo()
        var encodeError: String? = null
        var quality: Quality.Result? = null
        var qualityDetail = ""
        var seekCount = 0L

        try {
            egl = EglCore()
            eglSurface = egl.createWindowSurface(inputSurface)
            egl.makeCurrent(eglSurface!!)

            for ((i, node) in graph.nodes.withIndex()) {
                val st = SurfaceTexture(0)
                st.setDefaultBufferSize(1920, 1080)
                st.detachFromGLContext()
                val layer = VideoLayer(node.clip, i, st)
                layer.prepare()
                layers.add(layer)
            }
            val r = GlRenderer(graph)
            r.setup()
            renderer = r

            // activar camadas — FALHAR se 0 (nada para exportar)
            val active = activateLayers(layers)
            if (active == 0) {
                throw IllegalStateException(
                    "export: 0 camadas activas — nenhum decoder entregou frames")
            }

            // 4) compor frame a frame (sem clock de muro — off-line).
            // Em CADA instante: descodificar até ao instante t e ESPERAR que
            // o(s) frame(s) entregue(s) CHEGUE(M) à BufferQueue
            // (onFrameAvailable) antes do updateTexImage/desenhar — sem isto
            // o draw lacha o frame ANTERIOR ainda em trânsito (off-by-one).
            for (frame in 0 until totalFrames) {
                val t = frame * 1_000_000_000L / fps
                egl.makeCurrent(eglSurface!!)
                r.viewport(w, h)
                r.clear()
                r.enableBlending()
                for (layer in layers) {
                    if (!layer.isActive) continue
                    val arrBase = layer.frameSurface.framesArrived
                    val delivered = layer.framesDelivered
                    decodeToInstant(layer, t + layer.clip.sourceInNanos)
                    if (layer.framesDelivered > delivered) {
                        check(layer.frameSurface.awaitArrivals(
                            arrBase + (layer.framesDelivered - delivered), 2_000L)) {
                            "layer ${layer.slot}: frame entregue não chegou à textura"
                        }
                    }
                    r.drawLayer(layer, layer.clip.opacity, layer.clip.transform)
                }
                egl.setPresentationTime(eglSurface!!, t)
                egl.swapBuffers(eglSurface!!)
                framesEncoded++

                // drenar o encoder (timeout real para não spin)
                drainEncoder(encoder, session, bufferInfo, allowTimeout = true,
                    onError = { encodeError = it })
            }
            // seeks do CICLO executados durante o encode (1 por passagem do
            // material) — capturado ANTES da comparação de qualidade
            seekCount = layers.sumOf { it.seekCount }
            android.util.Log.i("VideoExporter", "export stats: frames=$framesEncoded " +
                "seeks=$seekCount muxerTrack=${session.track}/${session.started} " +
                layers.joinToString {
                    "L${it.slot}(durMs=${it.durationNanos / 1_000_000}," +
                        "del=${it.framesDelivered},drop=${it.framesDropped}," +
                        "lastPtsMs=${it.lastPtsNanos / 1_000_000}," +
                        "eos=${it.isAtEos},held=${it.hasHeldFrame})"
                })

            encoder.signalEndOfInputStream()
            // drenar o resto até EOS (timeout 10s)
            val eosReached = drainEncoder(encoder, session, bufferInfo, allowTimeout = true,
                waitForEos = true, timeoutUs = 10_000_000L,
                onError = { encodeError = it })

            if (!eosReached) encodeError = "EOS do encoder não recebido em 10s"

            // FINALIZAR o muxer ANTES da leitura de qualidade: sem stop(), o
            // MP4 não tem moov (índice de tracks) — o decodeFrameAt lia um
            // ficheiro não finalizado e via «sem track de vídeo»
            // (run 52022612944: 'sem track' 3 s após 'export stats').
            try {
                if (session.started) muxer.stop()
                session.started = false
            } catch (t: Throwable) {
                encodeError = "muxer.stop: ${t.message}"
            }

            // 5) comparação com fontes independentes (antes de libertar o EGL:
            //    as SurfaceTexture das camadas estão anexadas a este contexto)
            if (outPath.exists() && outPath.length() > 0L && encodeError == null) {
                try {
                    val (q, d) = compareReferenceVsExport(
                        outPath, layers, r, egl, eglSurface!!, graph)
                    quality = q; qualityDetail = d
                } catch (t: Throwable) {
                    android.util.Log.w("VideoExporter", "qualidade: ${t.message}")
                    qualityDetail = "comparação falhou: ${t.message}"
                }
            }
        } finally {
            layers.forEach { it.release() }
            try { renderer?.release() } catch (_: Exception) {}
            try { encoder.stop() } catch (_: Exception) {}
            try { encoder.release() } catch (_: Exception) {}
            try { if (session.started) muxer.stop() } catch (_: Exception) {}
            try { muxer.release() } catch (_: Exception) {}
            try { eglSurface?.let { egl?.releaseSurface(it) } } catch (_: Exception) {}
            try { egl?.release() } catch (_: Exception) {}
            try { inputSurface.release() } catch (_: Exception) {}
        }

        // verificar integridade mínima do ficheiro
        if (!outPath.exists() || outPath.length() == 0L) {
            throw IllegalStateException("export não produziu ficheiro: ${outPath}")
        }

        encodeError?.let { throw IllegalStateException("encoder: $it") }

        return ExportResult(outPath.absolutePath, framesEncoded,
            System.currentTimeMillis() - t0, quality, qualityDetail, outPath.length(),
            seekCount)
    }

    /** Activação com retry: cada camada tem de ENTREGAR um frame. */
    private fun activateLayers(layers: List<VideoLayer>): Int {
        var active = 0
        for (layer in layers) {
            try {
                val st = layer.decodeFirstFrame(ACTIVATE_TIMEOUT_MS)
                if (st is VideoLayer.DecodeStatus.Delivered ||
                    st is VideoLayer.DecodeStatus.Dropped) {
                    layer.markActive(); active++
                }
            } catch (t: Throwable) {
                android.util.Log.w("VideoExporter",
                    "layer ${layer.slot}: ${t.message}")
            }
        }
        return active
    }

    /**
     * Descodifica a camada até ao instante [target] COM DETERMINISMO:
     * bombeia enquanto o decoder não confirmar o estado — só sai com Held
     * (o próximo frame é adiantado => a textura já tem o frame mais
     * recente <= target), Eos (fim do material) ou deadline (best effort).
     * Sem isto, um tick podia desenhar um frame anterior ainda em trânsito.
     */
    private fun decodeToInstant(layer: VideoLayer, target: Long) {
        val deadline = System.currentTimeMillis() + 2_000L
        var st = layer.decodeUntilLooped(target)
        while (st !is VideoLayer.DecodeStatus.Held && st !is VideoLayer.DecodeStatus.Eos &&
            System.currentTimeMillis() < deadline) {
            st = layer.decodeUntilLooped(target)
        }
    }

    companion object {
        /** Timeout de activação por camada (igual ao benchmark). */
        const val ACTIVATE_TIMEOUT_MS = 3_000L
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

    /**
     * Drenagem do encoder: escreve amostras no muxer. Devolve true se EOS
     * foi recebido (quando waitForEos).
     */
    private fun drainEncoder(encoder: MediaCodec,
                             m: MuxerSession,
                             info: MediaCodec.BufferInfo,
                             allowTimeout: Boolean,
                             waitForEos: Boolean = false,
                             timeoutUs: Long = 10_000L,
                             onError: (String) -> Unit): Boolean {
        val deadline = System.currentTimeMillis() + 10_000L
        while (true) {
            val idx = if (waitForEos || allowTimeout)
                encoder.dequeueOutputBuffer(info, timeoutUs)
            else encoder.dequeueOutputBuffer(info, 0)
            when {
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!waitForEos) return false
                    if (System.currentTimeMillis() > deadline) return false
                }
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    m.onFormat(encoder)
                    continue
                }
                idx >= 0 -> {
                    m.write(encoder, info, idx)
                    encoder.releaseOutputBuffer(idx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        return true
                    }
                }
                else -> continue   // INFO_OUTPUT_BUFFERS_CHANGED legado
            }
        }
    }

    /**
     * Comparação com FONTES INDEPENDENTES:
     *  1. referência: frame composto off-line (mesmas camadas/renderer, no
     *     mesmo contexto EGL — pbuffer) lido com glReadPixels;
     *  2. export: frame correspondente do FICHEIRO exportado descodificado
     *     para SurfaceTexture e lido com GL (sem ImageReader RGBA — muitos
     *     decoders não produzem RGBA numa Surface ImageReader);
     *  3. ambos no instante central da composição; luma ITU-R BT.601.
     */
    private fun compareReferenceVsExport(exportPath: File,
                                         layers: List<VideoLayer>,
                                         renderer: GlRenderer,
                                         egl: EglCore,
                                         encEglSurface: android.opengl.EGLSurface,
                                         graph: RenderGraph): Pair<Quality.Result?, String> {
        val w = graph.outputWidth
        val h = graph.outputHeight
        val fps = graph.targetFps
        val duration = graph.nodes.maxOf { it.clip.timelineOutNanos }
        val totalFrames = (duration * fps / 1_000_000_000L).coerceAtLeast(1L)
        val midFrame = totalFrames / 2L
        val t = midFrame * 1_000_000_000L / fps

        // ---- FONTE A: referência composta off-line (frame lido do GL) ----
        val pbuf = egl.createPbufferSurface(w, h)
        egl.makeCurrent(pbuf)
        renderer.viewport(w, h)
        renderer.clear()
        renderer.enableBlending()
        for (layer in layers) {
            if (!layer.isActive) continue
            val arrBase = layer.frameSurface.framesArrived
            val delivered = layer.framesDelivered
            decodeToInstant(layer, t + layer.clip.sourceInNanos)
            if (layer.framesDelivered > delivered) {
                // esperar o frame do instante certo CHEGAR antes de desenhar
                layer.frameSurface.awaitArrivals(
                    arrBase + (layer.framesDelivered - delivered), 2_000L)
            }
            renderer.drawLayer(layer, layer.clip.opacity, layer.clip.transform)
        }
        val refRgba = glReadRgba(w, h)
        egl.releaseSurface(pbuf)
        egl.makeCurrent(encEglSurface)   // restaurar para limpeza consistente
        if (refRgba == null) return Pair(null, "referência GL não pôde ser lida")

        // ---- FONTE B: frame do export descodificado no mesmo instante ----
        val expFrame = decodeFrameAt(exportPath, t) ?: return Pair(null, "frame do export não descodificado")
        val (expRgba, expW, expH) = expFrame

        // alinhar dimensões: reescalar a referência para o tamanho do export
        // (export deve ter w×h do grafo; se diferir, reescala nearest documentada)
        val refLuma = Quality.rgbToLuma(refRgba)
        val expLuma = Quality.rgbToLuma(expRgba)
        val a: IntArray; val b: IntArray
        if (expW == w && expH == h) {
            a = refLuma; b = expLuma
        } else {
            a = Quality.resampleNearest(refLuma, w, h, expW, expH)
            b = expLuma
        }
        val res = Quality.compare(a, b)
        val detail = "comparação independente @t=${t / 1_000_000}ms (frame $midFrame): " +
            "referência GL ${w}x${h} vs export ${expW}x${expH}; " +
            "luma BT.601; PSNR=%.2f dB SSIM=%.4f (SSIM2D=%.4f)".format(
                res.psnrDb, res.ssim, Quality.ssim2d(a, b, expW, expH))
        return Pair(res, detail)
    }

    /** glReadPixels RGBA do framebuffer actual (flip vertical incluído). */
    private fun glReadRgba(w: Int, h: Int): IntArray? {
        return try {
            val px = java.nio.ByteBuffer.allocateDirect(w * h * 4)
                .order(java.nio.ByteOrder.nativeOrder())
            android.opengl.GLES20.glReadPixels(0, 0, w, h,
                android.opengl.GLES20.GL_RGBA, android.opengl.GLES20.GL_UNSIGNED_BYTE, px)
            val out = IntArray(w * h * 4)
            // GL lê de baixo para cima: flip vertical
            for (y in 0 until h) {
                px.position((h - 1 - y) * w * 4)
                for (x in 0 until w) {
                    out[(y * w + x) * 4] = px.get().toInt() and 0xFF
                    out[(y * w + x) * 4 + 1] = px.get().toInt() and 0xFF
                    out[(y * w + x) * 4 + 2] = px.get().toInt() and 0xFF
                    out[(y * w + x) * 4 + 3] = px.get().toInt() and 0xFF
                }
            }
            out
        } catch (t: Throwable) { null }
    }

    /**
     * Descodifica o frame de [path] no instante [tNanos] (o mais próximo,
     * nunca à frente) e devolve (RGBA row-major, w, h). Fonte INDEPENDENTE
     * da referência: MediaCodec -> SurfaceTexture -> GL -> glReadPixels
     * (M0-A.1 ronda 2: SEM ImageReader RGBA — o decoder decide o formato
     * da Surface; a leitura é sempre feita pelo lado GL).
     * Público: usado pelo SSIM/PSNR e pelos testes instrumentados.
     */
    fun decodeFrameAt(path: File, tNanos: Long): Triple<IntArray, Int, Int>? {
        val ex = MediaExtractor()
        var egl: EglCore? = null
        var codec: MediaCodec? = null
        var fs: FrameSurface? = null
        var renderer: GlRenderer? = null
        var pbuf: android.opengl.EGLSurface? = null
        try {
            // ronda 2.1: leitura transitória do ficheiro recém-escrito (parse
            // sem track logo após o muxer.stop) — reintentar o scan
            var vTrack = -1
            var fmt: MediaFormat? = null
            for (attempt in 0 until 3) {
                ex.setDataSource(path.absolutePath)
                for (i in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(i)
                    if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                        vTrack = i; fmt = f; break
                    }
                }
                if (vTrack >= 0) break
                android.util.Log.w("VideoExporter",
                    "decodeFrameAt(${path.name}): sem track (tentativa ${attempt + 1})")
                Thread.sleep(250)
            }
            if (vTrack < 0 || fmt == null) {
                android.util.Log.w("VideoExporter",
                    "decodeFrameAt(${path.name}): sem track de vídeo após 3 tentativas")
                return null
            }
            val w = fmt.getInteger(MediaFormat.KEY_WIDTH)
            val h = fmt.getInteger(MediaFormat.KEY_HEIGHT)
            ex.selectTrack(vTrack)
            ex.seekTo(tNanos / 1000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            egl = EglCore()
            pbuf = egl.createPbufferSurface(w, h)
            egl.makeCurrent(pbuf)

            val st = SurfaceTexture(0)
            st.setDefaultBufferSize(w, h)
            st.detachFromGLContext()
            fs = FrameSurface(st, 0)
            renderer = GlRenderer()          // canvas = frame do export
            renderer.canvas(w, h)
            renderer.setup()

            codec = CodecSelector.createDecoder(fmt.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(fmt, Surface(st), null, 0)
            codec.start()

            // ANEXAR ANTES DE DESCODIFICAR: a fila da SurfaceTexture sem
            // consumidor anexado ENCHE (~3-5 buffers) e o codec aplica
            // backpressure — os releaseOutputBuffer(true) deixam de entregar
            // e onFrameAvailable não dispara (run 52024196773: rendered=16
            // arrived=1). O aquecimento consome (updateTexImage) cada frame.
            renderer.attach(fs)

            val info = MediaCodec.BufferInfo()
            var fedEos = false
            var result: IntArray? = null
            val deadline = System.currentTimeMillis() + 10_000L
            val halfFrame = 500_000_000L / 30L / 2   // metade de um frame @30fps

            // M0-A.1 ronda 2.1: contar as CHEGADAS — cada
            // releaseOutputBuffer(idx, true) gera exactamente um
            // onFrameAvailable; antes de desenhar esperamos que TODOS os
            // frames libertados tenham chegado, garantindo que updateTexImage
            // lacha o frame do instante pedido.
            val arrBase = fs.framesArrived
            var rendered = 0L

            /** Consome (latch) um frame aquecido — drena a BufferQueue. */
            fun consumeWarmed(timeoutMs: Long = 300L) {
                if (fs!!.awaitFrame(timeoutMs)) {
                    fs.surfaceTexture.updateTexImage()
                    fs.consume()
                }
            }

            fun drawAndRead(): IntArray? {
                // todos os frames libertados já chegaram (garantido pelo
                // awaitArrivals antes de chamar); latch do último
                if (!fs!!.awaitFrame(1_000L)) return null
                renderer!!.viewport(w, h)
                renderer!!.clear()
                renderer!!.drawSurface(fs, 1f, Transform2D())
                return glReadRgba(w, h)
            }

            /** Espera todos os frames libertados chegarem à BufferQueue. */
            fun awaitRendered(timeoutMs: Long = 2_000L): Boolean =
                fs.awaitArrivals(arrBase + rendered, timeoutMs)

            outer@ while (System.currentTimeMillis() < deadline) {
                // alimentar o decoder
                if (!fedEos) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val sz = ex.readSampleData(buf, 0)
                        if (sz < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            fedEos = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sz, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                if (outIdx >= 0) {
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    val pts = info.presentationTimeUs * 1000L
                    when {
                        // frame à hora: renderizar, ESPERAR A CHEGADA, desenhar, ler
                        pts >= tNanos - halfFrame && pts <= tNanos + halfFrame -> {
                            codec.releaseOutputBuffer(outIdx, true)
                            rendered++
                            if (awaitRendered()) result = drawAndRead()
                            break@outer
                        }
                        // ainda antes do instante: renderizar e CONSUMIR
                        // (updateTexImage) — drena a fila, evita backpressure
                        pts < tNanos - halfFrame && !eos -> {
                            codec.releaseOutputBuffer(outIdx, true)
                            rendered++
                            consumeWarmed()
                        }
                        // passou o instante: a textura tem o último frame aquecido
                        else -> {
                            if (awaitRendered(1_000L)) result = drawAndRead()
                            if (!eos) codec.releaseOutputBuffer(outIdx, false)
                            break@outer
                        }
                    }
                    if (eos) {
                        // EOS sem frame na janela: desenhar o que ficou na textura
                        if (awaitRendered(1_000L)) result = drawAndRead()
                        break@outer
                    }
                } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && fedEos) {
                    if (fs.frameAvailable) result = drawAndRead()
                    break@outer
                }
            }
            android.util.Log.i("VideoExporter",
                "decodeFrameAt(${path.name}, tMs=${tNanos / 1_000_000}): " +
                    "rendered=$rendered arrived=${fs.framesArrived} result=${result != null}")
            return result?.let { Triple(it, w, h) }
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { renderer?.release() } catch (_: Exception) {}
            try { fs?.surfaceTexture?.release() } catch (_: Exception) {}
            try { pbuf?.let { egl?.releaseSurface(it) } } catch (_: Exception) {}
            try { egl?.release() } catch (_: Exception) {}
            ex.release()
        }
    }
}
