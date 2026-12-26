package fe.core

import kotlin.math.max
import kotlin.math.min

/**
 * Comparação de qualidade preview vs export.
 * SSIM/PSNR sobre luma (Y) — puro Kotlin para testes unitários;
 * a leitura de píxeis do export (Android) alimenta estes cálculos.
 */
object Quality {

    fun mse(a: IntArray, b: IntArray): Double {
        require(a.size == b.size) { "tamanhos diferentes: ${a.size} vs ${b.size}" }
        if (a.isEmpty()) return 0.0
        var s = 0.0
        for (i in a.indices) {
            val d = (a[i] - b[i]).toDouble()
            s += d * d
        }
        return s / a.size
    }

    fun psnrDb(a: IntArray, b: IntArray, peak: Int = 255): Double {
        val m = mse(a, b)
        if (m == 0.0) return Double.POSITIVE_INFINITY
        return 10.0 * kotlin.math.log10(peak.toDouble() * peak / m)
    }

    /**
     * SSIM 8x8 por janela (implementação padrão: mean/var/covariance).
     * Simplificada para luma inteiro 0..255 — suficiente para comparar
     * preview 540p vs export 1080p reescalado ao mesmo tamanho.
     */
    fun ssim(a: IntArray, b: IntArray, win: Int = 8, c1: Double = 6.5025, c2: Double = 58.5225): Double {
        require(a.size == b.size) { "tamanhos diferentes" }
        val n = a.size
        if (n < win * win) return 1.0
        var total = 0.0
        var windows = 0
        var i = 0
        while (i + win <= n) {
            var muA = 0.0; var muB = 0.0
            for (k in 0 until win) { muA += a[i + k]; muB += b[i + k] }
            muA /= win; muB /= win
            var varA = 0.0; var varB = 0.0; var cov = 0.0
            for (k in 0 until win) {
                val da = a[i + k] - muA; val db = b[i + k] - muB
                varA += da * da; varB += db * db; cov += da * db
            }
            varA /= (win - 1).toDouble(); varB /= (win - 1).toDouble(); cov /= (win - 1).toDouble()
            val l = (2 * muA * muB + c1) / (muA * muA + muB * muB + c1)
            val cs = (2 * cov + c2) / (varA + varB + c2)
            total += l * cs
            windows++
            i += win
        }
        return if (windows == 0) 1.0 else total / windows
    }

    /** Comparação global de um par de fotogramas (PSNR+SSIM). */
    data class Result(val psnrDb: Double, val ssim: Double) {
        override fun toString(): String = "PSNR=%.2f dB, SSIM=%.4f".format(psnrDb, ssim)
    }

    fun compare(a: IntArray, b: IntArray): Result = Result(psnrDb(a, b), ssim(a, b))

    /** Escala nearest-neighbour de luma (para alinhar 1080p vs 540p). */
    fun resampleNearest(src: IntArray, srcW: Int, srcH: Int, dstW: Int, dstH: Int): IntArray {
        require(src.size == srcW * srcH) { "src não é ${srcW}x${srcH}" }
        val out = IntArray(dstW * dstH)
        for (y in 0 until dstH) {
            val sy = min(srcH - 1, y * srcH / dstH)
            for (x in 0 until dstW) {
                val sx = min(srcW - 1, x * srcW / dstW)
                out[y * dstW + x] = src[sy * srcW + sx]
            }
        }
        return out
    }

    /** Clamp de luma para manter 0..255 em todos os cálculos. */
    fun clamp(v: Int): Int = max(0, min(255, v))
}
