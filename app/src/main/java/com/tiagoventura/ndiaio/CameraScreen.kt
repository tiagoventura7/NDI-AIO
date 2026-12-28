package com.tiagoventura.ndiaio

import android.content.res.Configuration
import android.hardware.camera2.CameraMetadata
import android.os.SystemClock
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import kotlin.math.log2
import kotlin.math.pow

const val HX_TRIAL_MS = 30 * 60_000L

@Composable
fun CameraScreen(granted: Boolean, request: () -> Unit, black: () -> Unit) {
    val live by Engine.state.collectAsState()
    val s by Store.flow.collectAsState()
    val c by Engine.controls.collectAsState()
    var tool by rememberSaveable { mutableStateOf("zoom") }
    var grid by rememberSaveable { mutableStateOf(false) }
    if (!granted) {
        Column(Modifier.fillMaxSize().padding(32.dp), Arrangement.Center, Alignment.CenterHorizontally) {
            Text(t("A app precisa da câmara e do microfone para emitir.", "The app needs the camera and microphone to stream."), textAlign = TextAlign.Center)
            Spacer(Modifier.height(16.dp))
            Button(request) { Text(t("Dar permissão", "Grant permission")) }
            Text(t("Se nada acontecer, ativa as permissões nas definições do Android.", "If nothing happens, enable the permissions in Android settings."),
                Modifier.padding(top = 12.dp), Dim, fontSize = 12.sp, textAlign = TextAlign.Center)
        }
        return
    }
    val wide = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val preview: @Composable (Modifier) -> Unit = { m ->
        Box(m, Alignment.Center) {
            Preview(live, c, grid)
            Column(Modifier.align(Alignment.TopStart).statusBarsPadding().padding(10.dp)) { Status(live, s) }
        }
    }
    val panel: @Composable ColumnScope.() -> Unit = {
        live.error?.let { Text(it, Modifier.padding(bottom = 6.dp), Red, fontSize = 13.sp, textAlign = TextAlign.Center) }
        ToolPanel(tool, live, c)
        Spacer(Modifier.height(8.dp))
        Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
            val cam = live.cam
            Tool(Icons.Rounded.ZoomIn, "Zoom", tool == "zoom") { tool = "zoom" }
            Tool(Icons.Rounded.Exposure, t("Exposição", "Exposure"), tool == "ev", c.ev != 0) { tool = "ev" }
            Tool(Icons.Rounded.CenterFocusStrong, t("Foco", "Focus"), tool == "focus", c.focus != null) { tool = "focus" }
            Tool(Icons.Rounded.WbSunny, t("Brancos", "White bal."), tool == "wb", c.awb != 1) { tool = "wb" }
            Tool(if (c.lock) Icons.Rounded.Lock else Icons.Rounded.LockOpen, "AE/AF", false, c.lock) { Engine.set { it.copy(lock = !it.lock) } }
            if (cam?.torch == true) Tool(if (c.torch) Icons.Rounded.FlashOn else Icons.Rounded.FlashOff, t("Luz", "Light"), false, c.torch) { Engine.set { it.copy(torch = !it.torch) } }
            Tool(Icons.Rounded.Flip, t("Espelho", "Mirror"), false, c.mirror) { Engine.set { it.copy(mirror = !it.mirror) } }
            Tool(Icons.Rounded.Grid3x3, t("Grelha", "Grid"), false, grid) { grid = !grid }
            if (live.live) Tool(Icons.Rounded.DarkMode, t("Ecrã preto", "Black screen"), false) { black() }
        }
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
            CamPicker(live)
            LiveButton(live)
            Round(if (c.mute) Icons.Rounded.MicOff else Icons.Rounded.Mic, t("Microfone", "Microphone"), if (c.mute) Red else Color.White) {
                Engine.set { it.copy(mute = !it.mute) }
            }
        }
    }
    if (wide) Row(Modifier.fillMaxSize()) {
        preview(Modifier.weight(1f).fillMaxHeight())
        Column(Modifier.width(300.dp).fillMaxHeight().verticalScroll(rememberScrollState()).systemBarsPadding().padding(12.dp),
            Arrangement.Center, Alignment.CenterHorizontally, panel)
    } else Column(Modifier.fillMaxSize()) {
        preview(Modifier.weight(1f).fillMaxWidth())
        Column(Modifier.fillMaxWidth().padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally, content = panel)
    }
}

@Composable
private fun Preview(live: Live, c: Controls, grid: Boolean) {
    val tally = when { live.program -> Red; live.preview -> Green; else -> Color.Transparent }
    var mark by remember { mutableStateOf<Offset?>(null) }
    LaunchedEffect(mark) { if (mark != null) { delay(1500); mark = null } }
    val cam by rememberUpdatedState(live.cam)
    Box(Modifier.aspectRatio(if (live.portrait) 9f / 16 else 16f / 9, matchHeightConstraintsFirst = live.portrait)
        .pointerInput(Unit) { detectTapGestures { mark = it; Engine.tapFocus(it.x / size.width, it.y / size.height) } }
        .pointerInput(Unit) {
            detectTransformGestures { _, _, z, _ ->
                val k = cam ?: return@detectTransformGestures
                if (z != 1f) Engine.set { it.copy(zoom = (it.zoom * z).coerceIn(k.zoom.lower, k.zoom.upper)) }
            }
        }) {
        AndroidView({ x ->
            SurfaceView(x).apply {
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(h: SurfaceHolder) = Engine.setPreview(h.surface, width, height)
                    override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) = Engine.resizePreview(w, hh)
                    override fun surfaceDestroyed(h: SurfaceHolder) = Engine.setPreview(null, 0, 0)
                })
            }
        }, Modifier.fillMaxSize())
        Canvas(Modifier.fillMaxSize()) {
            if (grid) for (i in 1..2) {
                val x = size.width * i / 3; val y = size.height * i / 3
                drawLine(Color.White.copy(.35f), Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                drawLine(Color.White.copy(.35f), Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
            }
            mark?.let { drawCircle(Accent, 34.dp.toPx(), it, style = Stroke(2.dp.toPx())) }
        }
        Box(Modifier.fillMaxSize().border(5.dp, tally))
    }
}

@Composable
private fun Status(live: Live, s: Settings) {
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(live.live) { while (true) { now = SystemClock.elapsedRealtime(); delay(500) } }
    @Composable fun chip(text: String, bg: Color = Color.Black.copy(.6f), fg: Color = Color.White) =
        Text(text, Modifier.padding(bottom = 4.dp).clip(RoundedCornerShape(6.dp)).background(bg).padding(8.dp, 3.dp), fg, fontSize = 12.sp,
            fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    val up = now - live.since
    if (live.live) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            chip("● ${t("NO AR", "LIVE")} ${clock(up)}", Red)
            chip("${live.receivers} ${if (live.receivers == 1) t("recetor", "receiver") else t("recetores", "receivers")}")
        }
        chip(live.source)
        chip("${s.format.label} · ${s.height}p · %.0f fps".format(live.fps) + if (live.mbps > 0) " · %.1f Mbps".format(live.mbps) else "")
        if (s.format != Format.FULL && !s.licensed) {
            val left = (HX_TRIAL_MS - up).coerceAtLeast(0)
            chip(if (left > 0) t("HX em teste: restam ", "HX trial: ") + clock(left) + t("", " left") else t("Limite do teste HX atingido", "HX trial limit reached"),
                if (left < 5 * 60_000) Color(0xFFB45309) else Color.Black.copy(.6f))
        }
        Meter(if (live.mic) live.level else 0f)
        if (!live.mic) chip(t("Sem microfone", "No microphone"), Color(0xFFB45309))
    } else {
        chip("${s.format.label} · ${s.height}p${s.fps}")
        if (live.open) chip("${t("Captação", "Capture")} ${live.capture}", fg = Dim)
    }
}

fun clock(ms: Long): String { val x = ms / 1000; return if (x >= 3600) "%d:%02d:%02d".format(x / 3600, x / 60 % 60, x % 60) else "%02d:%02d".format(x / 60, x % 60) }

@Composable
private fun Meter(level: Float) {
    // −60 dB … 0 dB
    val v = if (level <= 0.001f) 0f else ((20 * kotlin.math.log10(level) + 60) / 60).coerceIn(0f, 1f)
    val col by animateColorAsState(if (level > .9f) Red else if (level > .5f) Color(0xFFF4A300) else Green, label = "")
    Box(Modifier.width(140.dp).height(6.dp).clip(CircleShape).background(Color.Black.copy(.6f))) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(v).background(col))
    }
}

@Composable
private fun ToolPanel(tool: String, live: Live, c: Controls) {
    val cam = live.cam ?: return
    Column(Modifier.fillMaxWidth().height(92.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        when (tool) {
            "zoom" -> {
                val lo = cam.zoom.lower; val hi = cam.zoom.upper
                Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(5.dp)) {
                    (listOf(lo) + listOf(1f, 2f, 3f, 5f, 10f)).filter { it in lo..hi }.distinct().take(6).forEach { z ->
                        Pill("%.1f".format(z).removeSuffix(".0").removeSuffix(",0") + "×", kotlin.math.abs(c.zoom - z) < .05f) { Engine.set { it.copy(zoom = z) } }
                    }
                }
                val span = log2(hi / lo)
                if (span > 0) Slider(log2(c.zoom / lo) / span, { v -> Engine.set { it.copy(zoom = lo * 2f.pow(v * span)) } })
            }
            "ev" -> {
                Text("%+.1f EV".format(c.ev * cam.evStep), color = Accent, fontWeight = FontWeight.Bold)
                if (cam.ev.lower < cam.ev.upper)
                    Slider(c.ev.toFloat(), { v -> Engine.set { it.copy(ev = Math.round(v)) } }, valueRange = cam.ev.lower.toFloat()..cam.ev.upper.toFloat())
            }
            "focus" -> if (cam.minFocus <= 0) Text(t("Esta câmara tem foco fixo", "This camera has fixed focus"), color = Dim) else {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Pill("Auto", c.focus == null) { Engine.set { it.copy(focus = null) } }
                    Pill("Manual", c.focus != null) { Engine.set { it.copy(focus = it.focus ?: 0f) } }
                }
                if (c.focus != null) Slider(c.focus, { v -> Engine.set { it.copy(focus = v) } })
                else Text(t("Toca na imagem para focar", "Tap the image to focus"), Modifier.padding(top = 8.dp), Dim, fontSize = 12.sp)
            }
            "wb" -> Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(6.dp)) {
                listOf(CameraMetadata.CONTROL_AWB_MODE_AUTO to "Auto", CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT to t("Tungsténio", "Tungsten"),
                    CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT to t("Fluorescente", "Fluorescent"), CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT to t("Luz do dia", "Daylight"),
                    CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to t("Nublado", "Cloudy")).filter { it.first in cam.awb }.forEach { (m, n) ->
                    Pill(n, c.awb == m) { Engine.set { it.copy(awb = m) } }
                }
            }
        }
    }
}

@Composable
fun Pill(text: String, on: Boolean, enabled: Boolean = true, click: () -> Unit) =
    Box(Modifier.heightIn(min = 40.dp).clip(CircleShape).background(if (on) Accent else Panel).clickable(enabled, onClick = click).padding(12.dp, 9.dp), Alignment.Center) {
        Text(text, color = if (on) Color.Black else if (enabled) Color.White else Dim, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }

@Composable
private fun Tool(icon: ImageVector, name: String, selected: Boolean, active: Boolean = false, click: () -> Unit) =
    Column(Modifier.widthIn(min = 60.dp).clip(RoundedCornerShape(12.dp)).background(if (selected) Panel else Color.Transparent).clickable(onClick = click).padding(6.dp, 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, null, tint = if (active || selected) Accent else Color.White)
        Text(name, color = if (active || selected) Accent else Dim, fontSize = 11.sp, maxLines = 1)
    }

@Composable
fun Round(icon: ImageVector, name: String, tint: Color = Color.White, click: () -> Unit) =
    Box(Modifier.size(52.dp).clip(CircleShape).background(Panel).clickable(onClick = click), Alignment.Center) { Icon(icon, name, tint = tint) }

@Composable
private fun CamPicker(live: Live) {
    var open by remember { mutableStateOf(false) }
    Box {
        Round(Icons.Rounded.Cameraswitch, t("Trocar de câmara", "Switch camera")) { open = true }
        DropdownMenu(open, { open = false }) {
            live.cams.forEachIndexed { i, k ->
                DropdownMenuItem({ Text(k.label, color = if (i == live.index) Accent else Color.White) }, { open = false; if (i != live.index) Engine.select(i) })
            }
        }
    }
}

@Composable
private fun LiveButton(live: Live) {
    val name = if (live.live) t("Parar emissão", "Stop streaming") else t("Iniciar emissão", "Start streaming")
    Box(Modifier.size(76.dp).border(4.dp, if (live.open) Color.White else Dim, CircleShape).padding(9.dp).clip(CircleShape)
        .clickable(enabled = live.open || live.live) { if (live.live) Engine.stop() else Engine.start() }.semantics { contentDescription = name }, Alignment.Center) {
        if (live.live) Box(Modifier.size(28.dp).clip(RoundedCornerShape(6.dp)).background(Red))
        else Box(Modifier.fillMaxSize().background(if (live.open) Red else Line, CircleShape))
    }
}

/** Ecrã preto com a emissão ativa, para poupar bateria e calor. */
@Composable
fun Blackout(live: Live, close: () -> Unit) =
    Box(Modifier.fillMaxSize().background(Color.Black).clickable(onClick = close)
        .border(4.dp, when { live.program -> Red; live.preview -> Green; else -> Color.Transparent }), Alignment.Center) {
        Text(t("A emitir · toca para voltar", "Streaming · tap to return"), color = Color(0xFF3A3F47), fontSize = 13.sp)
    }
