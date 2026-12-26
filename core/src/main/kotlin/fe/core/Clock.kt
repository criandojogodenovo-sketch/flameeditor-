package fe.core

/**
 * Relógio de composição: converte tempo real (muro) em tempo de timeline.
 * Suporta play/pause/seek e ciclo (loop) do benchmark de 5 minutos.
 * Puro Kotlin — sem Android (unidades em nanos, wall clock injectável).
 */
class CompositionClock(
    private val wallClock: () -> Long = { System.nanoTime() },
    val loopNanos: Long = 0L,          // 0 = sem ciclo
    val speed: Double = 1.0,
) {
    private var anchorWall = 0L
    private var anchorTimeline = 0L
    private var playing = false

    fun play() {
        if (playing) return
        anchorWall = wallClock()
        playing = true
    }

    fun pause() {
        if (!playing) return
        anchorTimeline = currentTimelineNanos()
        playing = false
    }

    fun seekTo(t: Long) {
        anchorTimeline = t.coerceAtLeast(0L)
        anchorWall = wallClock()
    }

    /** Tempo de timeline actual, com ciclo se configurado. */
    fun currentTimelineNanos(): Long {
        if (!playing) return anchorTimeline
        val elapsed = ((wallClock() - anchorWall) * speed).toLong()
        var t = anchorTimeline + elapsed
        if (loopNanos > 0 && t >= loopNanos) {
            t %= loopNanos                    // ciclo de benchmark
        }
        return t
    }

    /** Fotograma de composição para t (30 fps -> granularidade 33,3ms). */
    fun currentFrame(fps: Int): Long = Time.nanosToFrames(currentTimelineNanos(), fps)

    fun isPlaying(): Boolean = playing
}

/**
 * Director de benchmark: produz a sequência de fotogramas de composição
 * que o render loop deve exibir entre [startNanos, endNanos).
 * Determinístico — usado nos testes unitários e na instrumentação.
 */
class BenchmarkDirector(
    val durationNanos: Long,
    val fps: Int = 30,
    private val clock: CompositionClock = CompositionClock(),
) {
    data class FramePlan(val frameIndex: Long, val timelineNanos: Long)

    fun planFrames(): List<FramePlan> {
        val total = durationNanos * fps / NANO_PER_SEC
        return (0 until total).map { i ->
            FramePlan(i, i * NANO_PER_SEC / fps)
        }
    }

    /** Fotograma alvo para o instante de muro dado (para scheduling Choreographer). */
    fun frameAtWall(wallNanos: Long): Long = wallNanos * fps / NANO_PER_SEC
}
