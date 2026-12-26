package dev.fe.m0a

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.SurfaceView
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import fe.core.LiveMetrics
import fe.core.MediaHeader
import fe.core.ProxyIndex
import fe.core.ProxyRecord
import fe.core.RunState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ---------------------------------------------------------------- tema
val GraphiteBg = Color(0xFF1A1D21)      // fundo dark graphite
val GraphiteSurface = Color(0xFF24282D) // cartões
val GraphiteBorder = Color(0xFF3A3F46)  // linhas
val Orange = Color(0xFFFF7A1A)          // acção
val OrangeDim = Color(0xFF4A2A12)       // acção secundária/fundo
val TextPrimary = Color(0xFFF2F2F2)
val TextSecondary = Color(0xFF9AA0A6)
val ErrorRed = Color(0xFFFF4D4D)
val OkGreen = Color(0xFF39D353)
val WarnAmber = Color(0xFFFFC233)

/**
 * Ecrã de diagnóstico M0-A.1 (Jetpack Compose, tema dark graphite + laranja):
 *  1. importar 3 vídeos via SAF (permissões persistíveis + URIs guardadas);
 *  2. metadados reais de cada vídeo (probe MediaExtractor);
 *  3. preview real: SurfaceView + EGL + MediaCodec -> SurfaceTexture -> GL;
 *  4. benchmark 5 min com progresso, métricas ao vivo, cancelável;
 *  5. export H.264 com SSIM/PSNR de fontes independentes;
 *  6. proxy 540p + índice persistente;
 *  7. DSP áudio (medições RMS/pico/clipping) + deriva A/V;
 *  8. sonda HDR/VFR com classificação por evidência.
 */
class MainActivity : androidx.activity.ComponentActivity() {

    private val PICK_VIDEOS = 1001

    val benchmarkCtl = BenchmarkController(this)   // público p/ DiagnosticEngine
    private val engine = DiagnosticEngine(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            DiagnosticApp(
                engine = engine,
                benchmark = benchmarkCtl,
                onPickVideos = ::pickVideos,
            )
        }
    }

    // ------------------------------------------------------------ SAF
    fun pickVideos() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = "video/*"
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        startActivityForResult(i, PICK_VIDEOS)
    }

    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req != PICK_VIDEOS || res != RESULT_OK || data == null) return
        val uris = mutableListOf<Uri>()
        data.data?.let { uris.add(it) }
        data.clipData?.let { cd ->
            for (i in 0 until cd.itemCount) uris.add(cd.getItemAt(i).uri)
        }
        if (uris.isEmpty()) {
            engine.logEvent("SAF: nenhum ficheiro seleccionado")
            return
        }
        engine.logEvent("SAF: ${uris.size} ficheiro(s) recebido(s)")
        lifecycleScope.launch(Dispatchers.IO) { engine.importVideos(uris) }
    }

    override fun onDestroy() {
        benchmarkCtl.stop()
        engine.release()
        super.onDestroy()
    }
}

// -------------------------------------------------------------------- UI
@Composable
fun DiagnosticApp(engine: DiagnosticEngine,
                  benchmark: BenchmarkController,
                  onPickVideos: () -> Unit) {
    val state by engine.state.collectAsStateWithLifecycle()
    val live by benchmark.live.collectAsStateWithLifecycle()

    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Orange,
            background = GraphiteBg,
            surface = GraphiteSurface,
            error = ErrorRed,
        )
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = GraphiteBg) {
            // M0-A.1 ronda 2: o SurfaceView do preview é FIXO, FORA da
            // LazyColumn — dentro da lista, o scroll destruía a surface e
            // parava o benchmark a meio. O preview fica sempre visível;
            // os cartões é que fazem scroll por baixo.
            Column(modifier = Modifier.fillMaxSize()) {
                PreviewCard(state, live, benchmark)
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
                    contentPadding = PaddingValues(vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    item { Header(state) }
                    item { VideoList(state) }
                    item { BenchmarkCard(state, live, benchmark) }
                    item { ExportCard(state) }
                    item { ProxyCard(state) }
                    item { DspCard(state) }
                    item { ProbeCard(state) }
                    item { LogCard(state) }
                    item { Spacer(Modifier.height(24.dp)) }
                }
            }
        }
    }
}

@Composable
fun Header(state: DiagnosticEngine.EngineState) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("FLAME EDITOR", color = Orange, fontWeight = FontWeight.Bold,
            fontSize = 22.sp, fontFamily = FontFamily.Monospace)
        Spacer(Modifier.width(8.dp))
        Text("M0-A.1 · diagnóstico", color = TextSecondary, fontSize = 14.sp)
        Spacer(Modifier.weight(1f))
        val picks = state.videos.size
        Badge(text = "$picks/3 vídeos",
            color = when { picks >= 3 -> OkGreen; picks > 0 -> WarnAmber; else -> TextSecondary })
    }
}

@Composable
fun VideoList(state: DiagnosticEngine.EngineState) {
    if (state.videos.isEmpty()) {
        Card(colors = CardDefaults.cardColors(containerColor = GraphiteSurface)) {
            Column(Modifier.padding(16.dp)) {
                Text("Sem vídeos importados", color = TextSecondary)
                Spacer(Modifier.height(8.dp))
                Button(onClick = state.onPickVideos, colors = ButtonDefaults.buttonColors(
                    containerColor = Orange, contentColor = Color.Black)) {
                    Text("Importar 3 vídeos (SAF)")
                }
                Text("H.264 1080p30 · ≥60 s · 3 ficheiros",
                    color = TextSecondary, fontSize = 12.sp)
            }
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            state.videos.forEachIndexed { i, v ->
                VideoRow(i, v, state.onPickVideos)
            }
            if (state.videos.size < 3) {
                OutlinedButton(onClick = state.onPickVideos,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Orange)) {
                    Text("Importar mais (${3 - state.videos.size})")
                }
            }
        }
    }
}

@Composable
fun VideoRow(index: Int, v: VideoInfo, onPick: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = GraphiteSurface),
        modifier = Modifier.fillMaxWidth().animateContentSize()) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("#${index + 1}", color = Orange, fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(v.displayName, color = TextPrimary, fontWeight = FontWeight.Medium,
                        maxLines = 1)
                    Text(v.metaLine, color = TextSecondary, fontSize = 12.sp, maxLines = 2)
                }
                Badge(text = when (v.importState) {
                    ImportState.PENDING -> "a importar…"
                    ImportState.COPYING -> "a copiar…"
                    ImportState.READY -> "pronto"
                    ImportState.FAILED -> "FALHOU"
                }, color = when (v.importState) {
                    ImportState.READY -> OkGreen
                    ImportState.FAILED -> ErrorRed
                    ImportState.PENDING, ImportState.COPYING -> WarnAmber
                })
            }
            v.error?.let {
                Text("erro: $it", color = ErrorRed, fontSize = 12.sp)
            }
        }
    }
}

@Composable
fun PreviewCard(state: DiagnosticEngine.EngineState, live: LiveMetrics, benchmark: BenchmarkController) {
    Card(colors = CardDefaults.cardColors(containerColor = GraphiteSurface),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(top = 16.dp)) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("PREVIEW 540p30", color = TextPrimary, fontWeight = FontWeight.Bold,
                    fontSize = 13.sp, fontFamily = FontFamily.Monospace)
                Spacer(Modifier.weight(1f))
                Badge(text = when (live.state) {
                    RunState.RUNNING -> "RUNNING"
                    RunState.FINISHED -> "TERMINADO"
                    RunState.CANCELLED -> "CANCELADO"
                    RunState.FAILED -> "FALHOU"
                    RunState.IDLE -> "inactivo"
                }, color = when (live.state) {
                    RunState.RUNNING -> Orange
                    RunState.FINISHED -> OkGreen
                    RunState.FAILED -> ErrorRed
                    else -> TextSecondary
                })
            }
            Spacer(Modifier.height(8.dp))
            // preview real: SurfaceView usado pelo BenchmarkController via EGL.
            // SEMPRE presente (mesmo sem vídeos) — a surface não pode ser
            // criada/destruída pelo estado da lista.
            Box(Modifier.fillMaxWidth().height(220.dp)) {
                AndroidView(factory = { ctx ->
                    SurfaceView(ctx).apply {
                        previewRefForBenchmark = this
                        holder.addCallback(benchmark.surfaceCallback)
                    }
                }, modifier = Modifier
                    .fillMaxWidth()
                    .height(220.dp)
                    .background(Color.Black))
                if (state.videos.count { it.importState == ImportState.READY } == 0) {
                    Text("importa vídeos para o preview",
                        color = TextSecondary, fontSize = 12.sp,
                        modifier = Modifier.align(Alignment.Center))
                }
            }
            Text("frames entregues ${live.framesDelivered} · perdidos ${live.framesDropped}",
                color = TextSecondary, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
        }
    }
}

/** SurfaceView do preview partilhada com o BenchmarkController. */
var previewRefForBenchmark: SurfaceView? = null

@Composable
fun BenchmarkCard(state: DiagnosticEngine.EngineState, live: LiveMetrics, benchmark: BenchmarkController) {
    Card(colors = CardDefaults.cardColors(containerColor = GraphiteSurface)) {
        Column(Modifier.padding(12.dp)) {
            Text("BENCHMARK 5 MIN", color = TextPrimary, fontWeight = FontWeight.Bold,
                fontSize = 13.sp, fontFamily = FontFamily.Monospace)
            Spacer(Modifier.height(8.dp))
            if (live.state == RunState.RUNNING) {
                LinearProgressIndicator(
                    progress = { live.progress },
                    modifier = Modifier.fillMaxWidth().height(10.dp),
                    color = Orange, trackColor = GraphiteBorder)
                Spacer(Modifier.height(8.dp))
                Row {
                    MetricCell("tempo", formatMs(live.elapsedMs))
                    MetricCell("decoders", "${live.activeDecoders}/${live.configuredDecoders}")
                    MetricCell("fps obs.", "%.1f".format(live.fpsObserved))
                }
                Spacer(Modifier.height(6.dp))
                Row {
                    MetricCell("heap", "${live.androidHeapKb / 1024} MB")
                    MetricCell("nativo", "${live.nativeHeapKb / 1024} MB")
                    MetricCell("térmico", live.thermalStatus)
                }
                live.lastError?.let {
                    Text("erro: $it", color = ErrorRed, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                }
                Spacer(Modifier.height(8.dp))
                Button(onClick = { benchmark.stop() }, colors = ButtonDefaults.buttonColors(
                    containerColor = ErrorRed, contentColor = Color.Black),
                    modifier = Modifier.fillMaxWidth()) {
                    Text("Cancelar benchmark")
                }
            } else {
                val ready = state.videos.count { it.importState == ImportState.READY }
                Button(onClick = {
                    val sv = previewRefForBenchmark
                    val paths = state.videos.filter { it.importState == ImportState.READY }
                        .map { it.localPath }
                    if (sv != null && paths.size >= 3) {
                        benchmark.startWith(paths, sv)
                    }
                }, enabled = ready >= 3,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Orange, contentColor = Color.Black),
                    modifier = Modifier.fillMaxWidth()) {
                    Text(if (ready >= 3) "Arrancar benchmark (3×1080p30 → 540p30)"
                    else "faltam ${3 - ready} vídeo(s)")
                }
                if (live.state == RunState.FINISHED || live.state == RunState.CANCELLED ||
                    live.state == RunState.FAILED) {
                    Spacer(Modifier.height(6.dp))
                    Text("última sessão: ${live.framesDelivered} entregues, " +
                        "${live.framesDropped} perdidos, ${live.activeDecoders} decoders",
                        color = TextSecondary, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
fun MetricCell(label: String, value: String) {
    Column(Modifier.padding(end = 16.dp)) {
        Text(value, color = TextPrimary, fontFamily = FontFamily.Monospace,
            fontSize = 15.sp, fontWeight = FontWeight.Medium)
        Text(label, color = TextSecondary, fontSize = 11.sp)
    }
}

@Composable
fun ExportCard(state: DiagnosticEngine.EngineState) {
    ActionCard(title = "EXPORT H.264 + SSIM/PSNR", result = state.exportResult,
        error = state.exportError, running = state.exportRunning,
        label = "Exportar composição", onRun = state.onRunExport)
}

@Composable
fun ProxyCard(state: DiagnosticEngine.EngineState) {
    Card(colors = CardDefaults.cardColors(containerColor = GraphiteSurface)) {
        Column(Modifier.padding(12.dp)) {
            Text("PROXY 540p", color = TextPrimary, fontWeight = FontWeight.Bold,
                fontSize = 13.sp, fontFamily = FontFamily.Monospace)
            Spacer(Modifier.height(8.dp))
            Text("índice: ${state.proxyIndexSummary}", color = TextSecondary, fontSize = 12.sp)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = state.onRunProxy,
                    enabled = state.videos.any { it.importState == ImportState.READY } &&
                        !state.proxyRunning,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Orange, contentColor = Color.Black)) {
                    Text(if (state.proxyRunning) "a gerar…" else "Gerar proxy (1º vídeo)")
                }
                OutlinedButton(onClick = state.onLoadIndex,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Orange)) {
                    Text("Ler índice")
                }
            }
            state.proxyResult?.let {
                Text(it, color = OkGreen, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
            }
            state.proxyError?.let {
                Text("erro: $it", color = ErrorRed, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
            }
            state.proxyInvalid?.let {
                if (it.isNotEmpty()) {
                    Text("inválidos (ficheiro em falta): ${it.size} — regenera",
                        color = WarnAmber, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                }
            }
        }
    }
}

@Composable
fun DspCard(state: DiagnosticEngine.EngineState) {
    Card(colors = CardDefaults.cardColors(containerColor = GraphiteSurface)) {
        Column(Modifier.padding(12.dp)) {
            Text("DSP ÁUDIO (C++20 + OBOE)", color = TextPrimary, fontWeight = FontWeight.Bold,
                fontSize = 13.sp, fontFamily = FontFamily.Monospace)
            Spacer(Modifier.height(8.dp))
            Button(onClick = state.onRunDsp, enabled = !state.dspRunning,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Orange, contentColor = Color.Black)) {
                Text(if (state.dspRunning) "a medir…" else "Medir DSP + deriva A/V")
            }
            state.dspResult?.let {
                Text(it, color = TextPrimary, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(top = 6.dp))
            }
            state.dspError?.let {
                Text("erro: $it", color = ErrorRed, fontSize = 12.sp)
            }
        }
    }
}

@Composable
fun ProbeCard(state: DiagnosticEngine.EngineState) {
    Card(colors = CardDefaults.cardColors(containerColor = GraphiteSurface)) {
        Column(Modifier.padding(12.dp)) {
            Text("SONDA HDR/VFR", color = TextPrimary, fontWeight = FontWeight.Bold,
                fontSize = 13.sp, fontFamily = FontFamily.Monospace)
            Spacer(Modifier.height(8.dp))
            Button(onClick = state.onProbe,
                enabled = state.videos.any { it.importState == ImportState.READY },
                colors = ButtonDefaults.buttonColors(
                    containerColor = Orange, contentColor = Color.Black)) {
                Text("Analisar vídeos importados")
            }
            state.probeResult?.let {
                Text(it, color = TextPrimary, fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(top = 6.dp))
            }
            state.probeError?.let {
                Text("erro: $it", color = ErrorRed, fontSize = 12.sp)
            }
        }
    }
}

@Composable
fun ActionCard(title: String, result: String?, error: String?, running: Boolean,
               label: String, onRun: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = GraphiteSurface)) {
        Column(Modifier.padding(12.dp)) {
            Text(title, color = TextPrimary, fontWeight = FontWeight.Bold,
                fontSize = 13.sp, fontFamily = FontFamily.Monospace)
            Spacer(Modifier.height(8.dp))
            Button(onClick = onRun, enabled = !running,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Orange, contentColor = Color.Black)) {
                Text(if (running) "a processar…" else label)
            }
            result?.let {
                Text(it, color = TextPrimary, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(top = 6.dp))
            }
            error?.let {
                Text("erro: $it", color = ErrorRed, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
            }
        }
    }
}

@Composable
fun LogCard(state: DiagnosticEngine.EngineState) {
    Card(colors = CardDefaults.cardColors(containerColor = GraphiteSurface)) {
        Column(Modifier.padding(12.dp)) {
            Text("EVENTOS", color = TextSecondary, fontWeight = FontWeight.Bold,
                fontSize = 12.sp, fontFamily = FontFamily.Monospace)
            Spacer(Modifier.height(6.dp))
            val log = state.log
            if (log.isEmpty()) {
                Text("sem eventos", color = TextSecondary, fontSize = 11.sp)
            } else {
                log.takeLast(12).forEach { line ->
                    Text(line, color = when {
                        line.contains("FALHOU", true) || line.contains("erro", true) -> ErrorRed
                        else -> TextSecondary
                    }, fontSize = 11.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(vertical = 1.dp))
                }
            }
        }
    }
}

@Composable
fun Badge(text: String, color: Color) {
    Box(Modifier.background(color.copy(alpha = 0.16f), RoundedCornerShape(50)).padding(horizontal = 10.dp, vertical = 3.dp)) {
        Text(text, color = color, fontSize = 11.sp, fontWeight = FontWeight.Medium)
    }
}

fun formatMs(ms: Long): String {
    val s = ms / 1000
    return "%02d:%02d".format(s / 60, s % 60)
}

// ------------------------------------------------------------------ state
enum class ImportState { PENDING, COPYING, READY, FAILED }

data class VideoInfo(
    val uri: String,
    val displayName: String,
    val localPath: String,
    val importState: ImportState,
    val metaLine: String = "",
    val error: String? = null,
)

