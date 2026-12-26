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
     * Janelas 2D (win x win) sobre a imagem em raster row-major — as
     * amostras de uma janela são vizinhas espaciais reais, não blocos
     * lineares de bytes não adjacentes.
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

    /**
     * SSIM 2D correcto: janelas win×win em raster w×h (M0-A.1 — usado na
     * comparação preview/export, onde a estrutura espacial importa).
     */
    fun ssim2d(a: IntArray, b: IntArray, w: Int, h: Int,
               win: Int = 8, c1: Double = 6.5025, c2: Double = 58.5225): Double {
        require(a.size == w * h && b.size == w * h) { "raster ${w}x${h} esperado" }
        if (w < win || h < win) return 1.0
        var total = 0.0
        var windows = 0L
        for (y0 in 0..h - win step win) {
            for (x0 in 0..w - win step win) {
                var muA = 0.0; var muB = 0.0
                for (y in 0 until win) for (x in 0 until win) {
                    val k = (y0 + y) * w + (x0 + x)
                    muA += a[k]; muB += b[k]
                }
                val cnt = (win * win).toDouble()
                muA /= cnt; muB /= cnt
                var varA = 0.0; var varB = 0.0; var cov = 0.0
                for (y in 0 until win) for (x in 0 until win) {
                    val k = (y0 + y) * w + (x0 + x)
                    val da = a[k] - muA; val db = b[k] - muB
                    varA += da * da; varB += db * db; cov += da * db
                }
                val d = cnt - 1.0
                varA /= d; varB /= d; cov /= d
                val l = (2 * muA * muB + c1) / (muA * muA + muB * muB + c1)
                val cs = (2 * cov + c2) / (varA + varB + c2)
                total += l * cs
                windows++
            }
        }
        return if (windows == 0L) 1.0 else total / windows
    }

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

    /**
     * RGBA intercalado (r,g,b,a por pixel) -> luma ITU-R BT.601
     * (Y = 0.299R + 0.587G + 0.114B). Documentado: a conversão de cor é
     * aplicada a AMBAS as fontes antes da comparação, pelo que o
     * arredondamento é comum e não introduz viés entre elas.
     */
    fun rgbToLuma(rgba: IntArray): IntArray {
        val n = rgba.size / 4
        val out = IntArray(n)
        for (i in 0 until n) {
            val r = rgba[i * 4]; val g = rgba[i * 4 + 1]; val b = rgba[i * 4 + 2]
            out[i] = clamp((0.299 * r + 0.587 * g + 0.114 * b).toInt())
        }
        return out
    }
}
