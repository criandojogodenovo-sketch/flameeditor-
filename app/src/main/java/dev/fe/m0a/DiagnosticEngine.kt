package dev.fe.m0a

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import fe.core.HdrClassification
import fe.core.MediaHeader
import fe.core.ProxyIndex
import fe.core.VfrClassification
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.PI
import kotlin.math.sin

/**
 * Motor do ecrã de diagnóstico M0-A.1: mantém o estado da UI e executa
 * importação SAF (com permissões persistíveis e URIs guardadas),
 * sondagem de metadados, export, proxy, DSP e sonda HDR/VFR.
 *
 * Importação (correcções):
 *  - takePersistableUriPermission: a permissão de leitura sobrevive a
 *    reinícios (antes perdia-se; obrigava a reimportar);
 *  - URIs guardadas em prefs (lista string) — recuperáveis no arranque;
 *  - cópia local para cacheDir com verificação de tamanho (MediaExtractor
 *    precisa de ficheiro seekable; URI fd não é fiável em todos os APKs);
 *  - metadados reais via VideoLayer.probeHeader (w/h/fps/HDR/VFR/duração).
 */
class DiagnosticEngine(private val activity: Activity) {

    data class EngineState(
        val videos: List<VideoInfo> = emptyList(),
        val onPickVideos: () -> Unit = {},
        val onRunExport: () -> Unit = {},
        val exportResult: String? = null,
        val exportError: String? = null,
        val exportRunning: Boolean = false,
        val onRunProxy: () -> Unit = {},
        val proxyResult: String? = null,
        val proxyError: String? = null,
        val proxyRunning: Boolean = false,
        val proxyInvalid: List<String> = emptyList(),
        val proxyIndexSummary: String = "não lido",
        val onLoadIndex: () -> Unit = {},
        val onRunDsp: () -> Unit = {},
        val dspResult: String? = null,
        val dspError: String? = null,
        val dspRunning: Boolean = false,
        val onProbe: () -> Unit = {},
        val probeResult: String? = null,
        val probeError: String? = null,
        val log: List<String> = emptyList(),
    )

    private val _state = MutableStateFlow(EngineState())
    val state: StateFlow<EngineState> = _state.asStateFlow()

    private val scope = kotlinx.coroutines.MainScope()
    private val gen = ProxyGenerator(activity)
    private val exporter = VideoExporter(activity)
    // M0-A.1 ronda 2.1: contexto de APLICAÇÃO para prefs/resolve — a
    // Activity pode ser destruída enquanto a coroutine de restauro corre
    // (ex.: ActivityScenario em testes) e ContextWrapper de uma Activity
    // destruída lança NullPointerException no getSharedPreferences —
    // crash do processo inteiro (run 52016896414).
    // GETTER (não val de constructor): o engine é campo da Activity e é
    // instanciado ANTES do attachBaseContext — activity.applicationContext
    // no constructor lançava NPE na instanciação da própria Activity
    // (run 52018069893).
    private val appContext: Context get() = activity.applicationContext
    private val benchCtl: BenchmarkController get() = (activity as? MainActivity)?.benchmarkCtl
        ?: BenchmarkController(activity)

    init {
        _state.value = _state.value.copy(
            onPickVideos = { (activity as? MainActivity)?.pickVideos() },
            onRunExport = ::runExport,
            onRunProxy = ::runProxy,
            onLoadIndex = ::loadIndex,
            onRunDsp = ::runDsp,
            onProbe = ::runProbe,
        )
        // recuperar URIs guardadas de sessão anterior (índice persistente)
        scope.launch(Dispatchers.IO) { restoreSavedUris() }
    }

    fun logEvent(line: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        _state.value = _state.value.copy(log = _state.value.log + "$ts  $line")
        Log.d("FeEngine", line)
    }

    // ------------------------------------------------------------- SAF
    suspend fun importVideos(uris: List<Uri>) = withContext(Dispatchers.IO) {
        val current = _state.value.videos.toMutableList()
        for (u in uris) {
            if (current.size >= 3) {
                logEvent("importação: ignorado (máximo 3): ${displayName(u)}")
                continue
            }
            val name = displayName(u)
            logEvent("import: $name — a copiar para cache local")
            current.add(VideoInfo(uri = u.toString(), displayName = name,
                localPath = "", importState = ImportState.COPYING))
            _state.value = _state.value.copy(videos = current.toList())
            try {
                // 1) permissão persistente de leitura (sobrevive a reinício)
                try {
                    activity.contentResolver.takePersistableUriPermission(
                        u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    logEvent("SAF: permissão persistente OK")
                } catch (t: SecurityException) {
                    logEvent("SAF: permissão persistente indisponível (${t.message})")
                }
                // 2) cópia local seekable
                val dst = File(activity.cacheDir, "src_${System.currentTimeMillis()}_${current.size - 1}.mp4")
                activity.contentResolver.openInputStream(u)?.use { ins ->
                    dst.outputStream().use { ins.copyTo(it) }
                } ?: throw IllegalStateException("openInputStream devolveu null")
                if (dst.length() == 0L) throw IllegalStateException("ficheiro copiado vazio")
                // 3) metadados reais
                val header = VideoLayer.probeHeader(dst.absolutePath)
                val meta = buildString {
                    append("${header.width}×${header.height} @ ${header.fps}fps ")
                    if (header.durationNanos > 0)
                        append("· ${header.durationNanos / 1_000_000_000L}s ")
                    append("· ${header.hdrLabel} · ${header.vfrLabel}")
                }
                current[current.indexOfFirst { it.localPath == "" && it.displayName == name }] =
                    VideoInfo(u.toString(), name, dst.absolutePath, ImportState.READY, meta)
                _state.value = _state.value.copy(videos = current.toList())
                saveUris(current.filter { it.importState == ImportState.READY }
                    .map { it.uri })
                logEvent("import OK: $name (${dst.length() / 1024 / 1024} MB copiado)")
            } catch (t: Throwable) {
                val idx = current.indexOfFirst { it.localPath == "" && it.displayName == name }
                if (idx >= 0) {
                    current[idx] = current[idx].copy(importState = ImportState.FAILED,
                        error = t.message ?: t.javaClass.simpleName)
                    _state.value = _state.value.copy(videos = current.toList())
                }
                logEvent("import FALHOU: $name — ${t.message}")
            }
        }
    }

    private fun displayName(u: Uri): String = try {
        activity.contentResolver.query(u, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else u.lastPathSegment ?: "?"
        } ?: (u.lastPathSegment ?: "?")
    } catch (_: Exception) { u.lastPathSegment ?: "?" }

    private fun saveUris(uris: List<String>) {
        appContext.getSharedPreferences("m0a1", Context.MODE_PRIVATE)
            .edit().putString("savedUris", uris.joinToString("\n")).apply()
    }

    private fun savedUris(): List<String> {
        val s = appContext.getSharedPreferences("m0a1", Context.MODE_PRIVATE)
            .getString("savedUris", "") ?: ""
        return s.lines().filter { it.isNotBlank() }
    }

    /**
     * M0-A.1 ronda 2: RESTAURO REAL — reimporta as URIs guardadas (a cache
     * local pode ter sido limpa pelo sistema entre execuções; a permissão
     * persistente permite re-copiar/re-sondar). Antes só registava um log.
     *
     * Ronda 2.1: NUNCA pode crashar o processo — corre numa coroutine
     * durante onCreate; se a Activity morrer a meio (rotação/testes),
     * aborta em silêncio.
     */
    private suspend fun restoreSavedUris() = withContext(Dispatchers.IO) {
        try {
            val saved = savedUris()
            if (saved.isEmpty()) return@withContext
            // só restaurar com a Activity viva (contentResolver/SAF dela)
            if (activity.isFinishing || activity.isDestroyed) {
                Log.d("FeEngine", "restauro abortado: activity a morrer")
                return@withContext
            }
            logEvent("arranque: ${saved.size} URI(s) de sessão anterior — a restaurar")
            val restored = mutableListOf<Uri>()
            for (s in saved.take(3)) {
                try {
                    val u = Uri.parse(s)
                    // só restaura URIs com permissão de leitura persistida válida
                    val hasPermission = appContext.contentResolver.persistedUriPermissions
                        .any { it.uri == u && it.isReadPermission }
                    if (!hasPermission) {
                        logEvent("restauro: sem permissão persistente para $s — ignorada")
                        continue
                    }
                    restored.add(u)
                } catch (t: Throwable) {
                    logEvent("restauro: URI inválida ($s): ${t.message}")
                }
            }
            if (restored.isEmpty()) {
                logEvent("restauro: nenhuma URI recuperável")
                return@withContext
            }
            // reutiliza o caminho de importação (permissão + cópia local + probe)
            importVideos(restored)
            val ok = _state.value.videos.count { it.importState == ImportState.READY }
            logEvent("restauro: $ok vídeo(s) reimportado(s) de sessão anterior")
        } catch (t: Throwable) {
            // o restauro é best-effort: um crash aqui derruba o processo
            // inteiro (coroutine sem supervisor no uncaught handler)
            Log.w("FeEngine", "restauro falhou (ignorado): ${t.message}")
        }
    }

    // ------------------------------------------------------------ export
    private fun runExport() {
        if (_state.value.exportRunning) return
        _state.value = _state.value.copy(exportRunning = true, exportError = null,
            exportResult = null)
        scope.launch(Dispatchers.IO) {
            try {
                // M0-A.1 ronda 2: o export cria AS PRÓPRIAS camadas — passam-se
                // os vídeos PRONTOS (não as camadas do benchmark, libertadas
                // no fim da sessão).
                val paths = _state.value.videos
                    .filter { it.importState == ImportState.READY }
                    .map { it.localPath }
                val res = withContext(Dispatchers.IO) { benchCtl.runExport(paths) }
                val txt = "ficheiro: ${res.outputPath}\n" +
                    "frames codificados: ${res.framesEncoded} em ${res.durationMs} ms\n" +
                    "tamanho: ${res.outputFileBytes / 1024} KB\n" +
                    "qualidade: ${res.quality ?: "n/d"}\n" +
                    "(${res.qualityDetail})"
                _state.value = _state.value.copy(exportResult = txt, exportRunning = false)
                logEvent("export OK: ${res.framesEncoded} frames")
            } catch (t: Throwable) {
                _state.value = _state.value.copy(exportError = t.message
                    ?: t.javaClass.simpleName, exportRunning = false)
                logEvent("export FALHOU: ${t.message}")
                Log.e("FeEngine", "export falhou", t)
            }
        }
    }

    // ------------------------------------------------------------- proxy
    private fun runProxy() {
        if (_state.value.proxyRunning) return
        val source = _state.value.videos.firstOrNull { it.importState == ImportState.READY }
        if (source == null) {
            _state.value = _state.value.copy(proxyError = "sem vídeo pronto")
            return
        }
        _state.value = _state.value.copy(proxyRunning = true, proxyError = null, proxyResult = null)
        scope.launch(Dispatchers.IO) {
            try {
                val rec = gen.generate(source.localPath)
                _state.value = _state.value.copy(
                    proxyResult = "proxy: ${rec.spec.proxyPath}\n" +
                        "frames=${rec.frames} dur=${rec.durationNanos / 1_000_000L}ms " +
                        "sha256=${rec.checksumSha256.take(12)}…",
                    proxyRunning = false)
                logEvent("proxy OK (${rec.frames} frames)")
                loadIndexNow()
            } catch (t: Throwable) {
                _state.value = _state.value.copy(
                    proxyError = t.message ?: t.javaClass.simpleName, proxyRunning = false)
                logEvent("proxy FALHOU: ${t.message}")
                Log.e("FeEngine", "proxy falhou", t)
            }
        }
    }

    private fun loadIndex() {
        scope.launch(Dispatchers.IO) { loadIndexNow() }
    }

    private fun loadIndexNow() {
        try {
            val idx: ProxyIndex? = gen.loadIndex()
            if (idx == null) {
                _state.value = _state.value.copy(
                    proxyIndexSummary = "índice CORROMPIDO (ficheiro existe mas ilegível)",
                    proxyError = "índice corrompido — regenera os proxies")
                logEvent("índice de proxies: CORROMPIDO")
                return
            }
            val (valid, invalid) = gen.validateIndex(idx)
            _state.value = _state.value.copy(
                proxyIndexSummary = "${idx.size()} registos · ${valid.size} válidos" +
                    if (invalid.isNotEmpty()) " · ${invalid.size} inválidos" else "",
                proxyInvalid = invalid.map { it.spec.sourcePath })
            logEvent("índice lido: ${idx.size()} registos (${invalid.size} inválidos)")
        } catch (t: Throwable) {
            _state.value = _state.value.copy(proxyIndexSummary = "erro: ${t.message}")
            logEvent("índice FALHOU: ${t.message}")
        }
    }

    // --------------------------------------------------------------- DSP
    /**
     * Medição DSP M0-A.1 (correcção do gain/mix=0):
     * mede com JANELAS de amplitude conhecida via RMS nativo — nunca com
     * uma amostra pontual (a sinusoide 1kHz@48kHz cruza o zero na amostra
     * 12000 exactamente, que era o bug da M0-A).
     */
    private fun runDsp() {
        if (_state.value.dspRunning) return
        _state.value = _state.value.copy(dspRunning = true, dspError = null, dspResult = null)
        scope.launch(Dispatchers.IO) {
            try {
                val out = StringBuilder()
                // PCM de teste: 1 kHz, 48 kHz, amplitude 0.5 (1 s)
                val pcm = FloatArray(48_000) { i ->
                    (0.5 * sin(2.0 * PI * 1000.0 * i / 48_000.0)).toFloat()
                }
                val rmsIn = NativeLib.dspMeasureRms(pcm)     // esperado 0.35355
                val gained = NativeLib.dspApplyGain(pcm, 0.5f)
                val rmsGain = NativeLib.dspMeasureRms(gained) // esperado 0.17678
                val mixed = NativeLib.dspMix(gained, gained)
                val rmsMix = NativeLib.dspMeasureRms(mixed)   // esperado 0.35355 (2×0.17678)
                val cut = NativeLib.dspCut(pcm, 12_000, 24_000)
                val peakIn = NativeLib.dspMeasurePeak(pcm)
                val clipped = NativeLib.dspClippedSamples(pcm)

                // Oboe: abrir stream e medir frames escritos
                val oboeOk = NativeLib.audioStart(48_000)
                Thread.sleep(300)   // aquecer o stream
                NativeLib.audioSetGain(0.5f)
                Thread.sleep(200)
                val frames = NativeLib.audioFramesWritten()
                val sr = NativeLib.audioSampleRate()
                NativeLib.audioStop()
                val drift = NativeLib.dspAvDriftMs(1_000_000_000L, 1_040_000_000L)

                out.appendLine("medições com janelas de amplitude conhecida:")
                out.appendLine("  RMS entrada:        %.5f (esperado 0.35355)".format(rmsIn))
                out.appendLine("  RMS gain 0.5:      %.5f (esperado 0.17678)".format(rmsGain))
                out.appendLine("  RMS mix(2×gain):   %.5f (esperado 0.35355)".format(rmsMix))
                out.appendLine("  pico entrada:      %.3f (esperado 0.500)".format(peakIn))
                out.appendLine("  clipping:          $clipped amostras (esperado 0)")
                out.appendLine("  cut 12000..24000:  ${cut.size} amostras (esperado 36000)")
                out.appendLine("  Oboe: ${if (oboeOk) "stream OK" else "FALHOU a abrir"} — " +
                    "${frames} frames escritos @${sr} Hz")
                out.appendLine("  deriva A/V (sintética): %.1f ms (esperado 40.0)".format(drift))
                _state.value = _state.value.copy(dspResult = out.toString(), dspRunning = false)
                logEvent("DSP: gain medido por RMS = %.3f".format(rmsGain / rmsIn))
            } catch (t: Throwable) {
                _state.value = _state.value.copy(
                    dspError = t.message ?: t.javaClass.simpleName, dspRunning = false)
                logEvent("DSP FALHOU: ${t.message}")
            }
        }
    }

    // ---------------------------------------------------------- sonda HDR/VFR
    private fun runProbe() {
        val ready = _state.value.videos.filter { it.importState == ImportState.READY }
        if (ready.isEmpty()) {
            _state.value = _state.value.copy(probeError = "sem vídeos prontos")
            return
        }
        scope.launch(Dispatchers.IO) {
            val sb = StringBuilder()
            var anyHdr = false; var anyVfr = false
            for (v in ready) {
                try {
                    val h = VideoLayer.probeHeader(v.localPath)
                    sb.appendLine("${v.displayName}:")
                    sb.appendLine("  ${h.width}×${h.height} @ ${h.fps}" +
                        if (h.fpsMeasuredFromPts) " (medido de PTS)" else " (nominal)")
                    sb.appendLine("  HDR: ${h.hdrLabel}")
                    sb.appendLine("  VFR: ${h.vfrLabel}")
                    if (h.hdrClassification == HdrClassification.HDR_CONFIRMED) anyHdr = true
                    if (h.vfrClassification == VfrClassification.VFR_CONFIRMED) anyVfr = true
                } catch (t: Throwable) {
                    sb.appendLine("${v.displayName}: sonda FALHOU — ${t.message}")
                }
            }
            sb.appendLine("resumo: HDR confirmado=${anyHdr} VFR confirmado=${anyVfr}")
            _state.value = _state.value.copy(probeResult = sb.toString(), probeError = null)
            logEvent("sonda HDR/VFR concluída")
        }
    }

    fun release() {
        scope.cancel()
    }
}
