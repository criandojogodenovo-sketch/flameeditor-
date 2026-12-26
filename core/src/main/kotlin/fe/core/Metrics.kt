package fe.core

/**
 * Métricas de sessão de preview/export em memória.
 * Objecto de valor puro — serialização fica em formatadores (Android/JSON).
 */
data class SessionMetrics(
    val sessionStartWallMs: Long = 0L,
    val framesDelivered: Long = 0L,
    val framesDropped: Long = 0L,
    val activeDecoders: Int = 0,
    val peakAndroidHeapKb: Long = 0L,
    val peakNativeHeapKb: Long = 0L,
    val thermalStatus: String = "NONE",
    val errors: List<String> = emptyList(),
    val durationMs: Long = 0L,
) {
    val totalFrames: Long get() = framesDelivered + framesDropped
    fun deliveredRatio(): Double =
        if (totalFrames == 0L) 0.0 else framesDelivered.toDouble() / totalFrames
}

/** Amostra periódica (1/s) de memória e térmico para o gráfico do relatório. */
data class MemorySample(
    val wallMs: Long,
    val androidHeapKb: Long,
    val nativeHeapKb: Long,
    val thermalStatus: String,
)

/** Deriva A/V medida pela medição do benchmark (ms, sinal = vídeo à frente). */
data class AvDrift(
    val audioPtsNanos: Long,
    val videoPtsNanos: Long,
    val driftMs: Double,
)

/** Relatório partilhável gerado pelo ecrã de benchmark. */
data class BenchmarkReport(
    val deviceModel: String,
    val androidVersion: String,
    val soc: String,
    val session: SessionMetrics,
    val memorySamples: List<MemorySample>,
    val perLayer: List<LayerStats>,
    val fallbackApplied: String? = null,   // §11.3 — se aplicado no C33
    val notes: List<String> = emptyList(),
)
