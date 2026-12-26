package dev.fe.m0a

import android.media.MediaCodec
import android.media.MediaCodecList

/**
 * Selecção de decoder de vídeo (ronda 2.1).
 *
 * No EMULADOR, o primeiro decoder AVC é c2.goldfish.h264.decoder (decoder
 * "virtual" que delega no host) — em modo headless com swiftshader não
 * produz OUTPUT nenhum (run 52016896414: activação 0/1 com output_delay=8
 * e nenhum frame em 3 s). Nesses casos usa-se o decoder de SOFTWARE do
 * Android (c2.android.avc.decoder), que funciona em qualquer ambiente.
 *
 * Em dispositivos REAIS nada muda: não há codecs goldfish/virtio, segue-se
 * o decoder por omissão (normalmente o hardware).
 */
object CodecSelector {

    private fun isVirtualCodec(name: String): Boolean =
        name.contains("goldfish") || name.contains("virtio") || name.contains("emulator")

    /** Decoder para [mime]: o predefinido, excepto se for virtual -> SW. */
    fun createDecoder(mime: String): MediaCodec {
        return try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            val decoders = list.codecInfos
                .filter { !it.isEncoder && it.supportedTypes.contains(mime) }
            val first = decoders.firstOrNull()
            if (first != null && isVirtualCodec(first.name)) {
                val sw = decoders.firstOrNull {
                    it.name.startsWith("c2.android.") || it.name.startsWith("OMX.google.")
                }
                if (sw != null) {
                    android.util.Log.w("CodecSelector",
                        "decoder '${first.name}' é virtual — a usar '${sw.name}'")
                    return MediaCodec.createByCodecName(sw.name)
                }
            }
            MediaCodec.createDecoderByType(mime)
        } catch (t: Throwable) {
            // createByCodecName pode falhar (ex.: codec experimental) —
            // voltar ao predefinido
            android.util.Log.w("CodecSelector", "fallback ao decoder por omissão: ${t.message}")
            MediaCodec.createDecoderByType(mime)
        }
    }
}
