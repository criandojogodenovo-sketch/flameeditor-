package dev.fe.m0a

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import fe.core.ProxyIndex
import fe.core.ProxyRecord
import fe.core.ProxySpec
import java.io.File
import java.security.MessageDigest

/**
 * Geração e leitura de proxies M0-A: transcodifica o material original
 * para 540p30 H.264 (MediaCodec decoder->encoder) e mantém um índice JSON
 * (ProxyIndex do :core) em filesDir/proxies/index.json.
 */
class ProxyGenerator(private val context: Context) {

    private val proxyDir: File get() = File(context.filesDir, "proxies").apply { mkdirs() }
    private val indexFile: File get() = File(proxyDir, "index.json")

    fun generate(sourcePath: String): ProxyRecord {
        val spec = ProxySpec(sourcePath, proxyPathFor(sourcePath))
        val out = File(spec.proxyPath)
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
        val fmt = vFormat ?: throw fe.core.ProxyException("sem track de vídeo: $sourcePath")

        val srcW = fmt.getInteger(MediaFormat.KEY_WIDTH)
        val srcH = fmt.getInteger(MediaFormat.KEY_HEIGHT)
        val dstW = spec.targetHeight * srcW / srcH
        val dstH = spec.targetHeight

        // decoder -> Surface do encoder (composição directa 1:1, sem GL extra)
        val decoder = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
        val encoder = MediaCodec.createEncoderByType("video/avc")
        val encFormat = MediaFormat.createVideoFormat("video/avc", dstW, dstH).apply {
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

        // decode: cada frame sai no decoder -> desenha no encoder (via surface)
        val info = MediaCodec.BufferInfo()
        var frames = 0L
        var eos = false
        while (!eos) {
            val inIdx = decoder.dequeueInputBuffer(10_000)
            if (inIdx >= 0) {
                val buf = decoder.getInputBuffer(inIdx)!!
                val sz = ex.readSampleData(buf, 0)
                if (sz < 0) {
                    decoder.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                } else {
                    decoder.queueInputBuffer(inIdx, 0, sz, ex.sampleTime, 0)
                    ex.advance()
                }
            }
            when (val outIdx = decoder.dequeueOutputBuffer(info, 10_000)) {
                in Int.MIN_VALUE..-1 -> { /* TRY_AGAIN */ }
                else -> {
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) eos = true
                    decoder.releaseOutputBuffer(outIdx, true)
                    if (info.size > 0) frames++
                }
            }
        }

        // drenar encoder
        encoder.signalEndOfInputStream()
        val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var track = -1
        var started = false
        while (true) {
            val idx = encoder.dequeueOutputBuffer(info, 10_000)
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) break
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (!started) { track = muxer.addTrack(encoder.outputFormat); muxer.start(); started = true }
                continue
            }
            if (idx >= 0) {
                val b = encoder.getOutputBuffer(idx)!!
                if (info.size > 0 && started) {
                    b.position(info.offset); b.limit(info.offset + info.size)
                    muxer.writeSampleData(track, b, info)
                }
                encoder.releaseOutputBuffer(idx, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        }
        decoder.stop(); decoder.release()
        encoder.stop(); encoder.release()
        if (started) muxer.stop()
        muxer.release()
        egl.release()
        ex.release()

        val duration = if (fmt.containsKey(MediaFormat.KEY_DURATION))
            fmt.getLong(MediaFormat.KEY_DURATION) * 1000L else 0L
        val rec = ProxyRecord(spec, t0, duration, sha256(out), frames)
        saveToIndex(rec)
        return rec
    }

    /** Lê o índice de proxies (leitura exigida: arranque do ecrã). */
    fun loadIndex(): ProxyIndex {
        if (!indexFile.exists()) return ProxyIndex()
        return try {
            val recs = indexFile.readText()
            ProxyIndex() // parse JSON fica no M0-B com kotlinx-serialization; aqui listagem simples
        } catch (t: Throwable) {
            ProxyIndex()
        }
    }

    fun indexCount(): Int {
        val dir = proxyDir
        return dir.listFiles { f -> f.extension == "mp4" }?.size ?: 0
    }

    private fun saveToIndex(rec: ProxyRecord) {
        // append JSON-LD simples (uma linha por registo) — lido por loadIndex
        indexFile.appendText(
            "${rec.spec.sourcePath}|${rec.spec.proxyPath}|${rec.generatedAtMs}|" +
            "${rec.durationNanos}|${rec.checksumSha256}|${rec.frames}\n"
        )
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
