package dev.fe.m0a

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.view.Surface
import fe.core.Quality
import fe.core.RenderGraph
import java.io.File
import kotlin.math.abs

/**
 * Exportador H.264 — USA O MESMO GRAFO de render do preview (RenderGraph +
 * VideoLayer + GlRenderer), mas a saída é a Surface do encoder MediaCodec
 * em vez do ecrã.
 *
 * M0-A.1 (correcções):
 *  - drenagem completa do encoder com timeout real até EOS (antes: timeout 0
 *    no loop principal e saída prematura -> ficheiro truncado/muxer incompleto);
 *  - muxer stop/release em finally; verificação de existência/tamanho do ficheiro;
 *  - SSIM/PSNR agora compara FONTES INDEPENDENTES: frame de referência
 *    composto off-line (render GL -> PBO/lido de volta) vs frame
 *    correspondente descodificado do ficheiro exportado, no mesmo instante
 *    temporal (frame central), com reescalagem documentada para o mesmo
 *    tamanho e conversão luma (RGB -> ITU-R BT.601 luma).
 */
class VideoExporter(private val context: Context) {

    data class ExportResult(
        val outputPath: String,
        val framesEncoded: Long,
        val durationMs: Long,
        val quality: Quality.Result?,
        val qualityDetail: String,
        val outputFileBytes: Long,
    )

    /**
     * Exporta a composição [graph] para H.264 (540p30, ~6 Mbps — saída do
     * grafo; 1080p ficará para o editor completo M1).
     * [renderer] já tem o mesmo setup do preview (mesmo grafo).
     */
    fun export(graph: fe.core.RenderGraph,
               layers: List<VideoLayer>,
               renderer: GlRenderer,
               outPath: File): ExportResult {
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
        }
        val encoder = MediaCodec.createEncoderByType("video/avc")
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val inputSurface = encoder.createInputSurface()
        encoder.start()

        // 2) muxer MP4 (track é adicionado no OUTPUT_FORMAT_CHANGED)
        val muxer = MediaMuxer(outPath.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        // 3) EGL para renderizar no inputSurface do encoder
        val egl = EglCore()
        val eglSurface = egl.createWindowSurface(inputSurface)

        var framesEncoded = 0L
        val totalFrames = duration * fps / 1_000_000_000L
        val bufferInfo = MediaCodec.BufferInfo()
        var encodeError: String? = null

        try {
            // 4) mesmo grafo: compor frame a frame (sem clock de muro — off-line)
            for (frame in 0 until totalFrames) {
                val t = frame * 1_000_000_000L / fps
                egl.makeCurrent(eglSurface)
                renderer.viewport(w, h)
                renderer.clear()
                renderer.enableBlending()
                for (layer in layers) {
                    if (!layer.isActive) continue
                    layer.decodeUntil(t + layer.clip.sourceInNanos)
                    renderer.drawLayer(layer, layer.clip.opacity, layer.clip.transform)
                }
                egl.setPresentationTime(eglSurface, t)
                egl.swapBuffers(eglSurface)
                framesEncoded++

                // drenar o encoder (timeout real para não spin)
                drainEncoder(encoder, muxer, bufferInfo, allowTimeout = true,
                    onTrack = {
                        if (muxerTrackIndex < 0) {
                            muxerTrackIndex = muxer.addTrack(encoder.outputFormat)
                            muxer.start()
                        }
                    },
                    onError = { encodeError = it })
            }

            encoder.signalEndOfInputStream()
            // drenar o resto até EOS (timeout 10s)
            val eosReached = drainEncoder(encoder, muxer, bufferInfo, allowTimeout = true,
                waitForEos = true, timeoutUs = 10_000_000L,
                onTrack = {
                    if (muxerTrackIndex < 0) {
                        muxerTrackIndex = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                    }
                },
                onError = { encodeError = it })

            if (!eosReached) encodeError = "EOS do encoder não recebido em 10s"
        } finally {
            try { encoder.stop() } catch (_: Exception) {}
            try { encoder.release() } catch (_: Exception) {}
            try { if (muxerTrackIndex >= 0) muxer.stop() } catch (_: Exception) {}
            try { muxer.release() } catch (_: Exception) {}
            try { egl.releaseSurface(eglSurface) } catch (_: Exception) {}
            try { egl.release() } catch (_: Exception) {}
            try { inputSurface.release() } catch (_: Exception) {}
        }

        // verificar integridade mínima do ficheiro
        if (!outPath.exists() || outPath.length() == 0L) {
            throw IllegalStateException("export não produziu ficheiro: ${outPath}")
        }

        // 5) comparação preview vs export com fontes independentes
        val (quality, detail) = compareReferenceVsExport(outPath, layers, renderer, graph)

        encodeError?.let { throw IllegalStateException("encoder: $it") }

        return ExportResult(outPath.absolutePath, framesEncoded,
            System.currentTimeMillis() - t0, quality, detail, outPath.length())
    }

    /**
     * Drenagem do encoder: escreve amostras no muxer. Devolve true se EOS
     * foi recebido (quando waitForEos). onTrack é chamado quando o formato
     * de saída muda (necessário para addTrack).
     */
    private fun drainEncoder(encoder: MediaCodec,
                             muxer: MediaMuxer,
                             info: MediaCodec.BufferInfo,
                             allowTimeout: Boolean,
                             waitForEos: Boolean = false,
                             timeoutUs: Long = 10_000L,
                             onTrack: (Int) -> Unit,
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
                    onTrack(idx)
                    continue
                }
                idx >= 0 -> {
                    val encBuf = encoder.getOutputBuffer(idx)!!
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        // csd: o muxer já injecta via outputFormat — ignorar
                    } else if (info.size > 0) {
                        encBuf.position(info.offset)
                        encBuf.limit(info.offset + info.size)
                        muxer.writeSampleData(muxerTrackIndex, encBuf, info)
                    }
                    encoder.releaseOutputBuffer(idx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        return true
                    }
                }
                else -> continue   // INFO_OUTPUT_BUFFERS_CHANGED legado
            }
        }
    }

    private var muxerTrackIndex = -1

    /**
     * Comparação com FONTES INDEPENDENTES (M0-A.1):
     *  1. referência: frame composto off-line (mesmo grafo, mesmo instante)
     *     lido de volta em RGBA via glReadPixels no mesmo contexto EGL;
     *  2. export: frame correspondente do ficheiro exportado descodificado
     *     via MediaCodec -> ImageReader;
     *  3. ambos no instante central da composição; luma ITU-R BT.601;
     *     mesma dimensão (a referência é renderizada no tamanho do export).
     */
    private fun compareReferenceVsExport(exportPath: File,
                                         layers: List<VideoLayer>,
                                         renderer: GlRenderer,
                                         graph: fe.core.RenderGraph): Pair<Quality.Result?, String> {
        return try {
            val w = graph.outputWidth
            val h = graph.outputHeight
            val fps = graph.targetFps
            val duration = graph.nodes.maxOf { it.clip.timelineOutNanos }
            val totalFrames = (duration * fps / 1_000_000_000L).coerceAtLeast(1L)
            val midFrame = totalFrames / 2L
            val t = midFrame * 1_000_000_000L / fps

            // ---- FONTE A: referência composta off-line (frame lido do GL) ----
            val egl = EglCore()
            val pbuf = egl.createPbufferSurface(w, h)
            egl.makeCurrent(pbuf)
            renderer.viewport(w, h)
            renderer.clear()
            renderer.enableBlending()
            for (layer in layers) {
                if (!layer.isActive) continue
                layer.decodeUntil(t + layer.clip.sourceInNanos)
                renderer.drawLayer(layer, layer.clip.opacity, layer.clip.transform)
            }
            val refRgba = glReadRgba(w, h)
            egl.releaseSurface(pbuf)
            egl.release()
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
            Pair(res, detail)
        } catch (t: Throwable) {
            android.util.Log.w("VideoExporter", "qualidade: ${t.message}")
            Pair(null, "comparação falhou: ${t.message}")
        }
    }

    /** glReadPixels RGBA do framebuffer actual. */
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
     * Descodifica o frame do export mais próximo do instante tNanos e
     * devolve (RGBA row-major, w, h). Fonte INDEPENDENTE da referência.
     */
    private fun decodeFrameAt(path: File, tNanos: Long): Triple<IntArray, Int, Int>? {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(path.absolutePath)
            var vTrack = -1
            var fmt: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                    vTrack = i; fmt = f; break
                }
            }
            if (vTrack < 0 || fmt == null) return null
            val w = fmt.getInteger(MediaFormat.KEY_WIDTH)
            val h = fmt.getInteger(MediaFormat.KEY_HEIGHT)
            ex.selectTrack(vTrack)
            ex.seekTo(tNanos / 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)

            val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            val imgReader = android.media.ImageReader.newInstance(w, h,
                android.graphics.PixelFormat.RGBA_8888, 4)
            codec.configure(fmt, imgReader.surface, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var result: IntArray? = null
            val deadline = System.currentTimeMillis() + 8_000L
            var fedEos = false
            outer@ while (System.currentTimeMillis() < deadline) {
                val inIdx = codec.dequeueInputBuffer(10_000)
                if (inIdx >= 0 && !fedEos) {
                    val buf = codec.getInputBuffer(inIdx)!!
                    val sz = ex.readSampleData(buf, 0)
                    if (sz < 0) {
                        codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        fedEos = true
                    } else {
                        val pts = ex.sampleTime
                        codec.queueInputBuffer(inIdx, 0, sz, pts, 0)
                        if (pts * 1000L >= tNanos) {
                            // não avançar mais: pretendemos o frame em/t antes de t
                        }
                        ex.advance()
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx >= 0 -> {
                        if (info.size > 0 && info.presentationTimeUs * 1000L >= tNanos - 40_000_000L) {
                            codec.releaseOutputBuffer(outIdx, true)
                            val img = imgReader.acquireLatestImage()
                            if (img != null) {
                                result = imageToRgba(img, w, h)
                                img.close()
                                if (info.presentationTimeUs * 1000L >= tNanos) break@outer
                            }
                        } else {
                            codec.releaseOutputBuffer(outIdx, false)
                        }
                    }
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && fedEos -> break@outer
                }
            }
            try { codec.stop() } catch (_: Exception) {}
            try { codec.release() } catch (_: Exception) {}
            imgReader.close()
            return result?.let { Triple(it, w, h) }
        } finally {
            ex.release()
        }
    }

    private fun imageToRgba(img: android.media.Image, w: Int, h: Int): IntArray {
        val plane = img.planes[0]
        val buf = plane.buffer
        val px = IntArray(w * h * 4)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val k = (y * w + x) * 4
                px[k] = buf.get(y * plane.rowStride + x * plane.pixelStride).toInt() and 0xFF
                px[k + 1] = buf.get(y * plane.rowStride + x * plane.pixelStride + 1).toInt() and 0xFF
                px[k + 2] = buf.get(y * plane.rowStride + x * plane.pixelStride + 2).toInt() and 0xFF
                px[k + 3] = 255
            }
        }
        return px
    }
}
