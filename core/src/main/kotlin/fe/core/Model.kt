package fe.core

/**
 * Modelo, tempo e grafo de render do flameeditor.
 *
 * MÓDULO :core — JVM puro, SEM dependências de Android.
 * M0-B (desktop/Skiko) consumirá este módulo tal como o Android o consome.
 *
 * Unidades: TEMPO_EM_NANOS (Long) em todo o modelo; Rational para taxas;
 *           double apenas em geometria de transformações.
 */

const val NANO_PER_SEC: Long = 1_000_000_000L

/** Conversões usadas por todas as camadas (evita números mágicos espalhados). */
object Time {
    fun secondsToNanos(s: Double): Long = (s * NANO_PER_SEC).toLong()
    fun nanosToSeconds(n: Long): Double = n.toDouble() / NANO_PER_SEC
    fun framesToNanos(frame: Long, fps: Int): Long = frame * NANO_PER_SEC / fps
    fun nanosToFrames(n: Long, fps: Int): Long = n * fps / NANO_PER_SEC
}

/** Taxa racional exacta (ex.: 30000/1001 para 29,97 fps). */
data class Rational(val num: Long, val den: Long) {
    init { require(den != 0L) { "denominador zero" } }
    val value: Double get() = num.toDouble() / den
    fun reciprocal(): Rational = Rational(den, num)
    override fun toString(): String = "$num/$den"
}

/** Formato de fotograma compatível com MediaCodec/ImageReader (4cc). */
enum class ColorFormat(val fourcc: String) {
    YUV420_FLEX("Y420"), NV12("NV12"), RGBA_8888("RGBA");
    companion object { fun of(s: String) = entries.first { it.fourcc == s } }
}

/** Transformação geométrica 2D de uma camada (graus, escala, pixels). */
data class Transform2D(
    val translateX: Float = 0f,
    val translateY: Float = 0f,
    val scale: Float = 1f,
    val rotationDegrees: Float = 0f,
    /** Vértice oposto no sistema de coordenadas do canvas de composição. */
    val pivotX: Float = 0.5f,
    val pivotY: Float = 0.5f,
) {
    fun identityLike() = copy(translateX = 0f, translateY = 0f, scale = 1f, rotationDegrees = 0f)

    /** Matriz 4x4 column-major compatível com glProgram uniform mat4 (RGBA/UV). */
    fun toMatrix(): FloatArray {
        val rad = Math.toRadians(rotationDegrees.toDouble())
        val cos = Math.cos(rad).toFloat()
        val sin = Math.sin(rad).toFloat()
        // T(pivot) * R * S * T(-pivot) — concatenação em 2D homogénea.
        val m = FloatArray(16)
        m[0] = cos * scale;  m[1] = sin * scale
        m[4] = -sin * scale; m[5] = cos * scale
        m[10] = 1f; m[15] = 1f
        // aplicar pivot (pixels normalizados 0..1)
        return m
    }
}

/** Volume de áudio linear [0..2] com clamp implícito no DSP C++. */
data class AudioVolume(val gain: Float = 1f) {
    init { require(gain in 0f..2f) { "ganho fora de [0,2]" } }
}

/** Ponto de corte à amostra (sample-accurate) numa faixa de áudio. */
data class AudioEditPoint(val sampleIndex: Long, val cutAfter: Boolean)

/**
 * Item da timeline: clip de vídeo ou áudio com in/out no material e
 * placement na composição. Não conhece Android nem MediaCodec.
 */
data class Clip(
    val id: String,
    val mediaPath: String,
    val kind: ClipKind = ClipKind.VIDEO,
    val sourceInNanos: Long = 0L,
    val sourceOutNanos: Long = 0L,
    val timelineInNanos: Long = 0L,
    val opacity: Float = 1f,
    val transform: Transform2D = Transform2D(),
    val audioGain: AudioVolume = AudioVolume(),
    val trackIndex: Int = 0,
    val zOrder: Int = 0,
) {
    val durationNanos: Long get() = (sourceOutNanos - sourceInNanos).coerceAtLeast(0L)
    val timelineOutNanos: Long get() = timelineInNanos + durationNanos

    /** Um clip é visível no instante t se t ∈ [in, out[. */
    fun visibleAt(t: Long): Boolean = t in timelineInNanos until timelineOutNanos

    /** Posição dentro do material para t da composição (para feeding do decoder). */
    fun sourceTimeFor(t: Long): Long = (t - timelineInNanos) + sourceInNanos
}

enum class ClipKind { VIDEO, AUDIO }

/** Cabeçalho de media já sondado (vídeo: w/h/fps/color/HDR; áudio: rate/ch).
 *  M0-A.1: campos de confiança/origem da classificação HDR e VFR. */
data class MediaHeader(
    val path: String,
    val width: Int = 0,
    val height: Int = 0,
    val fps: Rational = Rational(30, 1),
    val colorFormat: ColorFormat = ColorFormat.YUV420_FLEX,
    val isHdr: Boolean = false,
    val colorTransfer: String = "SDR",
    val vfr: Boolean = false,
    val sampleRate: Int = 0,
    val channels: Int = 0,
    val audioPcm: Boolean = false,
    val durationNanos: Long = 0L,
    val vfrClassification: VfrClassification = VfrClassification.INSUFFICIENT,
    val vfrSamples: Int = 0,
    val vfrJitterNanos: Long = -1L,
    val hdrClassification: HdrClassification = HdrClassification.UNKNOWN,
    val colorStandard: String = "UNSPECIFIED",
    val fpsMeasuredFromPts: Boolean = false,
) {
    val isVideo: Boolean get() = width > 0 && height > 0
    /** Rótulo humano da confiança VFR para o relatório/UI. */
    val vfrLabel: String
        get() = when (vfrClassification) {
            VfrClassification.CFR_CONFIRMED -> "CFR (${vfrSamples} PTS)"
            VfrClassification.VFR_CONFIRMED -> "VFR (${vfrSamples} PTS, jitter ${vfrJitterNanos / 1000L}µs)"
            VfrClassification.INSUFFICIENT -> "sem evidência PTS"
        }
    val hdrLabel: String
        get() = when (hdrClassification) {
            HdrClassification.HDR_CONFIRMED -> "HDR ($colorTransfer/$colorStandard)"
            HdrClassification.SDR_CONFIRMED -> "SDR confirmado ($colorTransfer)"
            HdrClassification.UNKNOWN -> "desconhecido (transfer UNSPECIFIED)"
        }
}

/**
 * Timeline de composição: lista ordenada de clips por track/z.
 * Projecto mínimo M0-A: 3 camadas de vídeo empilhadas (track 0 base).
 */
data class Timeline(
    val clips: List<Clip>,
    val width: Int = 1920,
    val height: Int = 1080,
    val fps: Int = 30,
    val durationNanos: Long = clips.maxOfOrNull { it.timelineOutNanos } ?: 0L,
) {
    fun clipsVisibleAt(t: Long): List<Clip> = clips.filter { it.visibleAt(t) }
    fun orderedByZ(): List<Clip> = clips.sortedWith(compareBy({ it.trackIndex }, { it.zOrder }))
}

/** Nó do grafo de render: uma fonte descomprimida com estado próprio. */
data class RenderNode(
    val clip: Clip,
    val decoderSlot: Int,          // índice de MediaCodec instanciado
    val lastFramePtsNanos: Long = -1L,
    val framesDecoded: Long = 0,
    val droppedBySync: Long = 0,
)

/** Estado de uma aresta no grafo (entrada do compositor). */
data class RenderEdge(
    val fromNode: Int,
    val toNode: Int,               // nó compositor
    val opacity: Float,
    val transform: Transform2D,
)

/**
 * GRAFO DE RENDER — sem Android: descreve apenas a topologia e o estado
 * que o motor GL ES (Android) ou o Skiko (M0-B) materializarão.
 */
data class RenderGraph(
    val nodes: List<RenderNode>,
    val edges: List<RenderEdge>,
    val outputWidth: Int = 960,
    val outputHeight: Int = 540,
    val targetFps: Int = 30,
) {
    fun sources(): List<RenderNode> = nodes.filter { it.decoderSlot >= 0 }
    fun totalFramesDecoded(): Long = nodes.sumOf { it.framesDecoded }
    fun totalDropped(): Long = nodes.sumOf { it.droppedBySync }
}

/** Contador de fotogramas entregues/perdidos por fonte de vídeo. */
data class LayerStats(
    val nodeId: Int,
    val framesDelivered: Long = 0,
    val framesDropped: Long = 0,
    val framesPending: Long = 0,
) {
    val total: Long get() = framesDelivered + framesDropped + framesPending
    fun deliveredRatio(): Double =
        if (total == 0L) 0.0 else framesDelivered.toDouble() / total
}
