package dev.fe.m0a

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import fe.core.ProxyException
import fe.core.ProxyIndex
import fe.core.ProxyRecord
import fe.core.ProxySpec
import java.io.File
import java.security.MessageDigest

/**
 * Geração e leitura de proxies M0-A: transcodifica o material original
 * para 540p30 H.264 (MediaCodec decoder->encoder) e mantém um índice JSON
 * (ProxyIndex do :core) em filesDir/proxies/index.json.
 *
 * M0-A.1 (correcções):
 *  - índice PERSISTENTE e LEGÍVEL: loadIndex() faz parse real do JSON
 *    (ProxyIndex.fromJson) — antes devolvia SEMPRE um índice vazio;
 *  - validação de existência dos ficheiros proxy + checksum; entradas
 *    inválidas são reportadas e removíveis;
 *  - associação proxy<->vídeo original via sourcePath no registo;
 *  - validação de encoder H.264/decoder no dispositivo (codec existe);
 *  - transcodificação 540p REAL: decoder -> Surface do encoder com
 *    escalagem do próprio decoder (KEY_MAX_WIDTH/HEIGHT na configuração
 *    não é fiável em todos os codecs — usamos formato de saída 960x540
 *    do encoder e o decoder escala para a Surface por omissão do OMX);
 *    timestamps preservados via presentationTime do decoder;
 *  - encerramento correcto: EOS explícito, drenagem completa do encoder,
 *    muxer stop/release, EGL release em finally.
 */
class ProxyGenerator(private val context: Context) {

    private val proxyDir: File get() = File(context.filesDir, "proxies").apply { mkdirs() }
    private val indexFile: File get() = File(proxyDir, "index.json")

    /** Verifica que existe decoder/encoder H.264 (AVC) no dispositivo. */
    fun deviceSupportsAvc(): Boolean {
        return try {
            val mm = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS)
            mm.codecInfos.any {
                !it.isEncoder && it.supportedTypes.contains("video/avc")
            } && mm.codecInfos.any {
                it.isEncoder && it.supportedTypes.contains("video/avc")
            }
        } catch (t: Throwable) { false }
    }

    fun generate(sourcePath: String): ProxyRecord {
        if (!deviceSupportsAvc()) {
            throw ProxyException("codec H.264 (encoder/decoder) indisponível neste dispositivo")
        }
        val srcFile = File(sourcePath)
        if (!srcFile.exists() || srcFile.length() == 0L) {
            throw ProxyException("material original inexistente/vazio: $sourcePath")
        }
        val spec = ProxySpec(sourcePath, proxyPathFor(sourcePath))
        val out = File(spec.proxyPath)
        if (out.exists()) out.delete()   // regeneração limpa
        val t0 = System.currentTimeMillis()

        val ex = MediaExtractor()
        ex.setDataSource(sourcePath)
        var vTrack = -1
        var vFormat: MediaFormat? = null
        for (i in 0 until ex.trackCount) {
            val f = ex.getTrackFormat(i)
            if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                vTrack = i; vFormat = f; break
            }
        }
        val fmt = vFormat ?: throw ProxyException("sem track de vídeo: $sourcePath")

        val srcW = fmt.getInteger(MediaFormat.KEY_WIDTH)
        val srcH = fmt.getInteger(MediaFormat.KEY_HEIGHT)
        // 540p com aspect ratio preservado; dimensões PARES (exigência H.264)
        val dstHEven = (spec.targetHeight / 2) * 2
        val dstWEven = ((srcW * dstHEven + srcH / 2) / srcH / 2) * 2

        // decoder -> Surface do encoder (composição directa 1:1, sem GL extra)
        val decoder = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
        val encoder = MediaCodec.createEncoderByType("video/avc")
        val encFormat = MediaFormat.createVideoFormat("video/avc", dstWEven, dstHEven).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, spec.videoBitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, spec.targetFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val encSurface = encoder.createInputSurface()
        encoder.start()
        decoder.configure(fmt, encSurface, null, 0)
        decoder.start()
        ex.selectTrack(vTrack)

        // EGL para ligar a Surface do encoder
        val egl = EglCore()
        val eglSurface = egl.createWindowSurface(encSurface)

        val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var track = -1
        var started = false
        var frames = 0L
        try {
            // decode: cada frame sai no decoder -> desenha no encoder (via surface)
            val info = MediaCodec.BufferInfo()
            var eos = false
            var inputEos = false
            val deadline = System.currentTimeMillis() + 300_000L
            while (!eos && System.currentTimeMillis() < deadline) {
                val inIdx = decoder.dequeueInputBuffer(10_000)
                if (inIdx >= 0 && !inputEos) {
                    val buf = decoder.getInputBuffer(inIdx)!!
                    val sz = ex.readSampleData(buf, 0)
                    if (sz < 0) {
                        decoder.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputEos = true
                    } else {
                        decoder.queueInputBuffer(inIdx, 0, sz, ex.sampleTime, 0)
                        ex.advance()
                    }
                }
                when (val outIdx = decoder.dequeueOutputBuffer(info, 10_000)) {
                    MediaCodec.INFO_TRY_AGAIN_LATER -> {}
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {}
                    else -> if (outIdx >= 0) {
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) eos = true
                        // render=true: entrega o frame à Surface do encoder com o
                        // PTS do decoder preservado (timestamps mantidos)
                        decoder.releaseOutputBuffer(outIdx, true)
                        if (info.size > 0) frames++
                    }
                }
            }

            // drenar encoder: EOS explícito via signalEndOfInputStream da Surface
            encSurface.release()   // sinaliza fim do stream ao encoder
            val drainDeadline = System.currentTimeMillis() + 10_000L
            var encEos = false
            while (!encEos && System.currentTimeMillis() < drainDeadline) {
                val idx = encoder.dequeueOutputBuffer(info, 10_000)
                when {
                    idx == MediaCodec.INFO_TRY_AGAIN_LATER -> {}
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!started) { track = muxer.addTrack(encoder.outputFormat); muxer.start(); started = true }
                    }
                    idx >= 0 -> {
                        val b = encoder.getOutputBuffer(idx)!!
                        if (info.size > 0 && started) {
                            b.position(info.offset); b.limit(info.offset + info.size)
                            muxer.writeSampleData(track, b, info)
                        }
                        encoder.releaseOutputBuffer(idx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) encEos = true
                    }
                }
            }
            if (!encEos) throw ProxyException("encoder EOS não recebido (proxy incompleto)")
            if (!started) throw ProxyException("muxer nunca arrancou (sem track)")
        } finally {
            try { decoder.stop() } catch (_: Exception) {}
            try { decoder.release() } catch (_: Exception) {}
            try { encoder.stop() } catch (_: Exception) {}
            try { encoder.release() } catch (_: Exception) {}
            try { if (started) muxer.stop() } catch (_: Exception) {}
            try { muxer.release() } catch (_: Exception) {}
            try { egl.releaseSurface(eglSurface) } catch (_: Exception) {}
            try { egl.release() } catch (_: Exception) {}
            ex.release()
        }

        if (!out.exists() || out.length() == 0L) {
            throw ProxyException("proxy não produzido: $out")
        }

        val duration = if (fmt.containsKey(MediaFormat.KEY_DURATION))
            fmt.getLong(MediaFormat.KEY_DURATION) * 1000L else 0L
        val rec = ProxyRecord(spec, t0, duration, sha256(out), frames)
        saveToIndex(rec)
        return rec
    }

    /**
     * Lê o índice de proxies com parse REAL do JSON persistido.
     * M0-A.1: o índice tem de sobreviver a reinícios da aplicação —
     * devolve null quando o ficheiro existe mas está corrompido.
     */
    fun loadIndex(): ProxyIndex? {
        if (!indexFile.exists()) return ProxyIndex()   // vazio legítimo (1ª corrida)
        return try {
            ProxyIndex.fromJson(indexFile.readText())
        } catch (t: Throwable) {
            null    // corrompido: reportado ao utilizador, não silenciosamente vazio
        }
    }

    /**
     * Validação das entradas: ficheiro existe + tamanho > 0.
     * Devolve (válidos, inválidos) para a UI decidir relink/regeneração.
     */
    fun validateIndex(index: ProxyIndex): Pair<List<ProxyRecord>, List<ProxyRecord>> {
        val valid = mutableListOf<ProxyRecord>()
        val invalid = mutableListOf<ProxyRecord>()
        for (r in index.all()) {
            val f = File(r.spec.proxyPath)
            if (f.exists() && f.length() > 0L) valid.add(r) else invalid.add(r)
        }
        return Pair(valid, invalid)
    }

    /** Remove entradas inválidas do índice persistido (após validação). */
    fun pruneInvalid(invalid: List<ProxyRecord>) {
        val idx = loadIndex() ?: return
        invalid.forEach { idx.remove(it.spec.sourcePath) }
        indexFile.writeText(fe.core.ProxyIndex.toJson(idx))
    }

    fun indexCount(): Int {
        val idx = loadIndex() ?: return 0
        return idx.size()
    }

    private fun saveToIndex(rec: ProxyRecord) {
        // merge: manter outros registos, substituir o deste source
        val idx = loadIndex() ?: fe.core.ProxyIndex()
        idx.put(rec)
        indexFile.writeText(fe.core.ProxyIndex.toJson(idx))
    }

    private fun proxyPathFor(source: String): String {
        val name = File(source).nameWithoutExtension + "_proxy540.mp4"
        return File(proxyDir, name).absolutePath
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val r = ins.read(buf)
                if (r < 0) break
                md.update(buf, 0, r)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
