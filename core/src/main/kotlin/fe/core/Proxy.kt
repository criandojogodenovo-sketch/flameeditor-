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
    }
}

/**
 * Timestamps VFR: lista de (pts, duração efectiva) por fotograma.
 * A leitura real vem do extractor/MediaCodec em Android; aqui o modelo
 * e as operações de análise (VFR->CFR, min/max/mediana de deltas).
 */
data class FrameTimestamps(val ptsNanos: List<Long>) {
    init { require(ptsNanos.size >= 2) { "precisa >=2 timestamps" } }
    val deltas: List<Long> get() = ptsNanos.zipWithNext { a, b -> b - a }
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

/**
 * Detecção de HDR a partir do formato reportado pelo extractor.
 * MediaFormat COLOR_TRANSFER_* / COLOR_RANGE_* mapeados aqui (sem Android).
 */
data class HdrInfo(
    val colorTransfer: String,     // "PQ", "HLG", "SDR", ...
    val colorRange: String,        // "LIMITED", "FULL", "UNSPECIFIED"
    val colorStandard: String,     // "BT2020", "BT709", "UNSPECIFIED"
    val isHdr: Boolean,
) {
    companion object {
        fun fromMediaValues(transfer: Int?, range: Int?, standard: Int?): HdrInfo {
            val t = when (transfer) {
                7 -> "PQ"; 6 -> "HLG"; 3 -> "SDR"; else -> "UNSPECIFIED"
            }
            val r = when (range) { 1 -> "LIMITED"; 2 -> "FULL"; else -> "UNSPECIFIED" }
            val s = when (standard) { 1 -> "BT709"; 6 -> "BT2020"; else -> "UNSPECIFIED" }
            return HdrInfo(t, r, s, t == "PQ" || t == "HLG")
        }
    }
}
