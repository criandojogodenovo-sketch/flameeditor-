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

/** Estado de execução visível na UI durante um benchmark/export (M0-A.1). */
enum class RunState { IDLE, RUNNING, FINISHED, CANCELLED, FAILED }

/**
 * Métricas ao vivo para a interface de diagnóstico: actualizadas pelo
 * render loop e lidas pela UI. Campos simples, thread-safe via copy.
 */
data class LiveMetrics(
    val state: RunState = RunState.IDLE,
    val elapsedMs: Long = 0L,
    val totalMs: Long = 0L,
    val framesDelivered: Long = 0L,
    val framesDropped: Long = 0L,
    val activeDecoders: Int = 0,
    val configuredDecoders: Int = 0,
    val androidHeapKb: Long = 0L,
    val nativeHeapKb: Long = 0L,
    val thermalStatus: String = "NONE",
    val lastError: String? = null,
) {
    val progress: Float
        get() = if (totalMs <= 0L) 0f else (elapsedMs.toFloat() / totalMs).coerceIn(0f, 1f)
    val fpsObserved: Double
        get() = if (elapsedMs <= 0L) 0.0 else framesDelivered * 1000.0 / elapsedMs
}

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
