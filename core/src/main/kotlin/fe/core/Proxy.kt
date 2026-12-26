package fe.core

/**
 * Especificação de um proxy (leve) gerado a partir de material original.
 * Puro Kotlin: descreve o contrato; a geração/leitura em Android usa
 * MediaCodec + leitura dos ficheiros proxy pela classe androidense.
 */
data class ProxySpec(
    val sourcePath: String,
    val proxyPath: String,
    val targetHeight: Int = 540,
    val targetFps: Int = 30,
    val videoBitrate: Int = 2_000_000,
    val audioPassthrough: Boolean = true,
) {
    val scale: Double get() = targetHeight.toDouble() / 1080.0 // 1080p -> 540p
}

/** Registo de um proxy gerado (carregável no arranque). */
data class ProxyRecord(
    val spec: ProxySpec,
    val generatedAtMs: Long,
    val durationNanos: Long,
    val checksumSha256: String,
    val frames: Long,
)

/** Erro de proxy com contexto para relatório. */
class ProxyException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Leitor de índice de proxies: mapa sourcePath -> ProxyRecord persistido
 * em JSON simples (chaves ordenadas p/ determinismo nos testes).
 */
class ProxyIndex(private val records: MutableMap<String, ProxyRecord> = linkedMapOf()) {
    fun put(record: ProxyRecord) { records[record.spec.sourcePath] = record }
    fun find(sourcePath: String): ProxyRecord? = records[sourcePath]
    fun all(): List<ProxyRecord> = records.values.toList()
    fun remove(sourcePath: String) { records.remove(sourcePath) }
    fun size(): Int = records.size

    companion object {
        /** Serialização determinística (para testes e cache de disco). */
        fun toJson(index: ProxyIndex): String {
            val sb = StringBuilder("{\n")
            val list = index.all().sortedBy { it.spec.sourcePath }
            for ((i, r) in list.withIndex()) {
                sb.append("  \"${r.spec.sourcePath}\": {")
                sb.append("\"proxyPath\":\"${r.spec.proxyPath}\",")
                sb.append("\"generatedAtMs\":${r.generatedAtMs},")
                sb.append("\"durationNanos\":${r.durationNanos},")
                sb.append("\"checksum\":\"${r.checksumSha256}\",")
                sb.append("\"frames\":${r.frames}")
                sb.append(if (i == list.size - 1) "}\n" else "},\n")
            }
            sb.append("}")
            return sb.toString()
        }

        /**
         * Parse do formato emitido por [toJson] (M0-A.1: o índice tem de
         * ser legível após reinício — devolve null se o texto estiver
         * corrompido, nunca um índice silenciosamente vazio quando há
         * dados válidos). Paths com aspas/newline não são suportados
         * (limitação documentada do formato simples).
         */
        fun fromJson(text: String): ProxyIndex? {
            if (!text.trim().startsWith("{")) return null
            val idx = ProxyIndex()
            val entryRe = Regex("\"([^\"]+)\":\\s*\\{([^{}]*)\\}")
            var parsed = 0
            for (m in entryRe.findAll(text)) {
                val source = m.groupValues[1]
                val body = m.groupValues[2]
                fun str(k: String): String? =
                    Regex("\"$k\":\"([^\"]*)\"").find(body)?.groupValues?.get(1)
                fun num(k: String): Long? =
                    Regex("\"$k\":(-?\\d+)").find(body)?.groupValues?.get(1)?.toLongOrNull()
                val proxy = str("proxyPath") ?: continue
                val gen = num("generatedAtMs") ?: continue
                idx.put(ProxyRecord(
                    ProxySpec(source, proxy),
                    generatedAtMs = gen,
                    durationNanos = num("durationNanos") ?: 0L,
                    checksumSha256 = str("checksum") ?: "",
                    frames = num("frames") ?: 0L,
                ))
                parsed++
            }
            // texto com estrutura mas sem entradas parseáveis = corrompido
            return if (parsed == 0 && text.contains(":")) null else idx
        }
    }
}

/**
 * Timestamps VFR: lista de (pts, duração efectiva) por fotograma.
 * A leitura real vem do extractor/MediaCodec em Android; aqui o modelo
 * e as operações de análise (VFR->CFR, min/max/mediana de deltas).
 */
data class FrameTimestamps(val ptsNanos: List<Long>) {
    init { require(ptsNanos.size >= 2) { "precisa >=2 timestamps" } }
    /**
     * PTS em ordem de apresentação. O extractor devolve as amostras em ordem
     * de DESCODIFICAÇÃO (B-frames reordenados) — os deltas/fps só são válidos
     * sobre a sequência ordenada (M0-A.1 fix: ordenar antes de calcular).
     */
    val presentationOrder: List<Long> get() = ptsNanos.sorted()
    val deltas: List<Long>
        get() = presentationOrder.zipWithNext { a, b -> b - a }
    fun isVfr(toleranceNanos: Long = 1_000_000L): Boolean {
        val d = deltas
        val first = d.first()
        return d.any { kotlin.math.abs(it - first) > toleranceNanos }
    }
    fun medianDeltaNanos(): Long {
        val sorted = deltas.sorted()
        return sorted[sorted.size / 2]
    }
    fun fpsEstimated(): Double = NANO_PER_SEC.toDouble() / medianDeltaNanos()
    /** Fotograma CFR mais próximo de um PTS VFR (drop/dup para preview). */
    fun nearestCfrFrameIndex(pts: Long, cfrDeltaNanos: Long): Long =
        ((pts + cfrDeltaNanos / 2) / cfrDeltaNanos).coerceAtLeast(0L)
}

/** Classificação de CFR/VFR com base em evidência dos PTS (não nominal). */
enum class VfrClassification { CFR_CONFIRMED, VFR_CONFIRMED, INSUFFICIENT }

fun FrameTimestamps.classify(minSamples: Int = 10,
                             toleranceNanos: Long = 1_000_000L): VfrClassification {
    if (ptsNanos.size < minSamples) return VfrClassification.INSUFFICIENT
    val med = medianDeltaNanos()
    return if (deltas.any { kotlin.math.abs(it - med) > toleranceNanos })
        VfrClassification.VFR_CONFIRMED else VfrClassification.CFR_CONFIRMED
}

/** Amplitude (max-min) dos deltas: jitter observado nos timestamps. */
fun FrameTimestamps.jitterNanos(): Long {
    val d = deltas
    if (d.isEmpty()) return 0L
    return (d.max() - d.min())
}

/**
 * Detecção de HDR a partir do formato reportado pelo extractor.
 * MediaFormat COLOR_TRANSFER_* / COLOR_RANGE_* mapeados aqui (sem Android).
 * M0-A.1: distingue HDR confirmado / SDR confirmado / desconhecido —
 * UNSPECIFIED NÃO é tratado como prova de SDR.
 */
enum class HdrClassification { HDR_CONFIRMED, SDR_CONFIRMED, UNKNOWN }

data class HdrInfo(
    val colorTransfer: String,     // "PQ", "HLG", "SDR", "UNSPECIFIED", ...
    val colorRange: String,        // "LIMITED", "FULL", "UNSPECIFIED"
    val colorStandard: String,     // "BT2020", "BT709", "UNSPECIFIED"
    val isHdr: Boolean,
) {
    val classification: HdrClassification
        get() = when (colorTransfer) {
            "PQ", "HLG" -> HdrClassification.HDR_CONFIRMED
            "SDR" -> HdrClassification.SDR_CONFIRMED
            else -> HdrClassification.UNKNOWN
        }

    companion object {
        /**
         * Constantes Android (MediaFormat / MediaCodecInfo.CodecCapabilities):
         * COLOR_TRANSFER_LINEAR=1, SDR_VIDEO=3, ST2084(PQ)=6, HLG=7;
         * COLOR_RANGE_UNSPECIFIED=0, FULL=1, LIMITED=2, EXTENDED=3;
         * COLOR_STANDARD_BT709=1, BT2020=6.
         * (M0-A.1 fix: antes 6/7 e 1/2 estavam trocados — HDR e range eram
         * classificados com o rótulo errado.)
         */
        fun fromMediaValues(transfer: Int?, range: Int?, standard: Int?): HdrInfo {
            val t = when (transfer) {
                6 -> "PQ"; 7 -> "HLG"; 3 -> "SDR"; 1 -> "LINEAR"; else -> "UNSPECIFIED"
            }
            val r = when (range) { 1 -> "FULL"; 2 -> "LIMITED"; 3 -> "EXTENDED"; else -> "UNSPECIFIED" }
            val s = when (standard) { 1 -> "BT709"; 6 -> "BT2020"; else -> "UNSPECIFIED" }
            return HdrInfo(t, r, s, t == "PQ" || t == "HLG")
        }
    }
}
