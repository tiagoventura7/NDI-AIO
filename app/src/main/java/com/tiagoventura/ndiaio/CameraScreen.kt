package com.tiagoventura.ndiaio

import android.content.res.Configuration
import android.hardware.camera2.CameraMetadata
import android.os.SystemClock
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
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
    if (live.live && live.kind != Kind.CAMERA) {
        Column(Modifier.fillMaxSize().padding(24.dp), Arrangement.Center, Alignment.CenterHorizontally) {
            Text(if (live.kind == Kind.SCREEN) t("O ecrã está a ser transmitido", "The screen is being shared") else t("Há um vídeo a ser emitido", "A video is being sent"), Modifier.padding(bottom = 14.dp), fontSize = 18.sp)
            LiveCard(live, s)
            Button({ Engine.stop() }, Modifier.padding(top = 14.dp)) { Text(t("Parar e usar a câmara", "Stop and use the camera")) }
        }
        return
    }
    val wide = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val preview: @Composable (Modifier) -> Unit = { m ->
        Box(m, Alignment.Center) {
            Preview(live, c, grid, false)
            Column(Modifier.align(Alignment.TopStart).statusBarsPadding().padding(10.dp)) { Status(live, s) }
            Box(Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(8.dp)) { Mini(Icons.Rounded.Fullscreen, t("Ecrã inteiro", "Full screen")) { Store.edit { it.copy(full = true) } } }
        }
    }
    val panel: @Composable ColumnScope.() -> Unit = {
        live.error?.let { Text(it, Modifier.padding(bottom = 6.dp), Red, fontSize = 13.sp, textAlign = TextAlign.Center) }
        Column(Modifier.height(92.dp), Arrangement.Center) { ToolPanel(tool, live, c, s) }
        Spacer(Modifier.height(8.dp))
        Tools(tool, live, c, grid, { tool = it }, { grid = !grid }, black)
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly, Alignment.CenterVertically) { CamPicker(live); LiveButton(live); MicButton(c) }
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

/** Ecrã inteiro: a imagem ocupa o ecrã e os comandos ficam por cima. */
@Composable
fun FullCamera(black: () -> Unit, go: (Int) -> Unit) {
    val live by Engine.state.collectAsState()
    val s by Store.flow.collectAsState()
    val c by Engine.controls.collectAsState()
    var tool by rememberSaveable { mutableStateOf("") }
    var grid by rememberSaveable { mutableStateOf(false) }
    var clean by rememberSaveable { mutableStateOf(false) }
    val wide = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    BackHandler { if (clean) clean = false else Store.edit { it.copy(full = false) } }
    Box(Modifier.fillMaxSize().background(Color.Black), Alignment.Center) {
        Preview(live, c, grid, s.fullFill, false)
        if (live.program || live.preview) Box(Modifier.fillMaxSize().border(10.dp, if (live.program) Red else Green))
        if (clean) {
            Box(Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, null) { clean = false })
            return@Box
        }
        val safe = Modifier.windowInsetsPadding(WindowInsets.displayCutout.union(WindowInsets.systemGestures.only(WindowInsetsSides.Bottom)))
        Box(Modifier.fillMaxSize().then(safe).padding(10.dp)) {
            Column(Modifier.align(Alignment.TopStart).padding(6.dp)) { Status(live, s, wide && tool.isNotEmpty()) }
            val top: @Composable () -> Unit = {
                Mini(Icons.Rounded.FullscreenExit, t("Reduzido", "Reduced")) { Store.edit { it.copy(full = false) } }
                Mini(Icons.Rounded.AspectRatio, t("Encher ecrã", "Fill screen"), s.fullFill) { Store.edit { it.copy(fullFill = !it.fullFill) } }
                Mini(Icons.Rounded.VisibilityOff, t("Esconder comandos", "Hide controls")) { clean = true }
                Mini(Icons.Rounded.Cast, t("Fontes", "Sources")) { go(1) }
                Mini(Icons.Rounded.Settings, t("Definições", "Settings")) { go(2) }
            }
            if (wide) Row(Modifier.align(Alignment.TopEnd).padding(end = 88.dp), Arrangement.spacedBy(6.dp)) { top() }
            else Column(Modifier.align(Alignment.TopEnd), Arrangement.spacedBy(6.dp)) { top() }

            val controls: @Composable ColumnScope.() -> Unit = {
                live.error?.let { Text(it, Modifier.clip(RoundedCornerShape(8.dp)).background(Glass).padding(8.dp), Red, fontSize = 13.sp) }
                if (tool.isNotEmpty()) Box(Modifier.widthIn(max = 440.dp).clip(RoundedCornerShape(16.dp)).background(Glass).padding(12.dp, 8.dp)) { ToolPanel(tool, live, c, s) }
                Spacer(Modifier.height(8.dp))
                Box(Modifier.clip(RoundedCornerShape(16.dp)).background(Glass).padding(4.dp)) {
                    Tools(tool, live, c, grid, { tool = if (tool == it) "" else it }, { grid = !grid }, black)
                }
            }
            if (wide) {
                Column(Modifier.align(Alignment.BottomStart).padding(end = 96.dp), horizontalAlignment = Alignment.Start, content = controls)
                Column(Modifier.align(Alignment.CenterEnd), Arrangement.spacedBy(22.dp), Alignment.CenterHorizontally) { CamPicker(live, true); LiveButton(live); MicButton(c, true) }
            } else Column(Modifier.align(Alignment.BottomCenter), horizontalAlignment = Alignment.CenterHorizontally) {
                controls()
                Spacer(Modifier.height(14.dp))
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly, Alignment.CenterVertically) { CamPicker(live, true); LiveButton(live); MicButton(c, true) }
            }
        }
    }
}

val Glass = Color(0x99101318)

@Composable
private fun Mini(icon: ImageVector, name: String, on: Boolean = false, click: () -> Unit) =
    Box(Modifier.size(44.dp).clip(CircleShape).background(Glass).clickable(onClick = click), Alignment.Center) { Icon(icon, name, tint = if (on) Accent else Color.White) }

@Composable
private fun MicButton(c: Controls, glass: Boolean = false) =
    Round(if (c.mute) Icons.Rounded.MicOff else Icons.Rounded.Mic, t("Silenciar", "Mute"), if (c.mute) Red else Color.White, glass) { Engine.set { it.copy(mute = !it.mute) } }

@Composable
private fun Tools(tool: String, live: Live, c: Controls, grid: Boolean, pick: (String) -> Unit, toggleGrid: () -> Unit, black: () -> Unit) =
    Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(6.dp)) {
        Tool(Icons.Rounded.ZoomIn, "Zoom", tool == "zoom") { pick("zoom") }
        Tool(Icons.Rounded.Exposure, t("Exposição", "Exposure"), tool == "ev", c.ev != 0) { pick("ev") }
        Tool(Icons.Rounded.CenterFocusStrong, t("Foco", "Focus"), tool == "focus", c.focus != null) { pick("focus") }
        Tool(Icons.Rounded.WbSunny, t("Brancos", "White bal."), tool == "wb", c.awb != 1) { pick("wb") }
        Tool(if (live.micUsb) Icons.Rounded.Usb else Icons.Rounded.GraphicEq, t("Áudio", "Audio"), tool == "audio", live.micUsb) { pick("audio") }
        Tool(if (c.lock) Icons.Rounded.Lock else Icons.Rounded.LockOpen, "AE/AF", false, c.lock) { Engine.set { it.copy(lock = !it.lock) } }
        if (live.cam?.torch == true) Tool(if (c.torch) Icons.Rounded.FlashOn else Icons.Rounded.FlashOff, t("Luz", "Light"), false, c.torch) { Engine.set { it.copy(torch = !it.torch) } }
        Tool(Icons.Rounded.Flip, t("Espelho", "Mirror"), false, c.mirror) { Engine.set { it.copy(mirror = !it.mirror) } }
        Tool(Icons.Rounded.Grid3x3, t("Grelha", "Grid"), false, grid) { toggleGrid() }
        if (live.live) Tool(Icons.Rounded.DarkMode, t("Ecrã preto", "Black screen"), false) { black() }
    }

fun channelNames() = listOf(0 to t("Estéreo", "Stereo"), 1 to t("Só canal 1", "Channel 1 only"), 2 to t("Só canal 2", "Channel 2 only"), 3 to t("Soma 1+2", "Mix 1+2"))

@Composable
private fun Preview(live: Live, c: Controls, grid: Boolean, fill: Boolean, frame: Boolean = true) {
    val tally = when { live.program -> Red; live.preview -> Green; else -> Color.Transparent }
    var mark by remember { mutableStateOf<Offset?>(null) }
    LaunchedEffect(mark) { if (mark != null) { delay(1500); mark = null } }
    val cam by rememberUpdatedState(live.cam)
    val aspect = if (live.portrait) 9f / 16 else 16f / 9
    // Parte da imagem visível quando enche o ecrã (o resto é enviado, mas fica fora do ecrã)
    fun seen(w: Float, h: Float) = if (fill) Offset(minOf(1f, w / h / aspect), minOf(1f, aspect * h / w)) else Offset(1f, 1f)
    Box((if (fill) Modifier.fillMaxSize() else Modifier.aspectRatio(aspect, matchHeightConstraintsFirst = live.portrait))
        .pointerInput(fill, aspect) {
            detectTapGestures {
                mark = it; val v = seen(size.width.toFloat(), size.height.toFloat())
                Engine.tapFocus(.5f + (it.x / size.width - .5f) * v.x, .5f + (it.y / size.height - .5f) * v.y)
            }
        }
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
                val v = seen(size.width, size.height)
                val x = size.width * (.5f + (i / 3f - .5f) / v.x); val y = size.height * (.5f + (i / 3f - .5f) / v.y)
                drawLine(Color.White.copy(.35f), Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                drawLine(Color.White.copy(.35f), Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
            }
            mark?.let { drawCircle(Accent, 34.dp.toPx(), it, style = Stroke(2.dp.toPx())) }
        }
        if (frame) Box(Modifier.fillMaxSize().border(8.dp, tally))
    }
}

@Composable
private fun Status(live: Live, s: Settings, compact: Boolean = false) {
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(live.live) { while (true) { now = SystemClock.elapsedRealtime(); delay(500) } }
    @Composable fun chip(text: String, bg: Color = Color.Black.copy(.6f), fg: Color = Color.White) =
        Text(text, Modifier.padding(bottom = 4.dp).clip(RoundedCornerShape(6.dp)).background(bg).padding(8.dp, 3.dp), fg, fontSize = 12.sp,
            fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    val up = now - live.since
    if (live.program || live.preview) Text(if (live.program) "PROGRAM" else "PREVIEW",
        Modifier.padding(bottom = 6.dp).clip(RoundedCornerShape(8.dp)).background(if (live.program) Red else Green).padding(14.dp, 5.dp), Color.White, fontSize = 20.sp, fontWeight = FontWeight.Black)
    if (live.live) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            chip("● ${t("NO AR", "LIVE")} ${clock(up)}", Red)
            if (live.ndi) chip("${live.receivers} ${if (live.receivers == 1) t("recetor", "receiver") else t("recetores", "receivers")}")
        }
        if (!compact) chip(live.source)
        if (!compact) chip("${if (live.ndi) s.format.label else "RTMP"} · ${s.height}p · %.0f fps".format(live.fps) + if (live.mbps > 0) " · %.1f Mbps".format(live.mbps) else "")
        live.rtmp?.let { chip(rtmpText(it), fg = rtmpColor(it)); it.error?.let { m -> chip(m, fg = Color(0xFFFF6B6B)) } }
        if (s.trial && (!compact || up > HX_TRIAL_MS - 5 * 60_000)) {
            val left = (HX_TRIAL_MS - up).coerceAtLeast(0)
            chip(if (left > 0) t("HX em teste: restam ", "HX trial: ") + clock(left) + t("", " left") else t("Limite do teste HX atingido", "HX trial limit reached"),
                if (left < 5 * 60_000) Color(0xFFB45309) else Color.Black.copy(.6f))
        }
    } else {
        chip((if (s.ndi) s.format.label + (if (s.rtmpOn) " + RTMP" else "") else "RTMP") + " · ${s.height}p${s.fps}")
        if (live.open) chip("${t("Captação", "Capture")} ${live.capture}", fg = Dim)
    }
    if (live.mic) Row(Modifier.clip(RoundedCornerShape(6.dp)).background(Color.Black.copy(.6f)).padding(8.dp, 5.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        Icon(if (live.micUsb) Icons.Rounded.Usb else Icons.Rounded.Mic, null, Modifier.size(14.dp), if (live.micUsb) Accent else Color.White)
        Meter(live.level)
        if (live.micUsb) Text(live.micName.removePrefix("USB · "), Modifier.widthIn(max = 130.dp), Accent, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    } else if (live.open || live.live) chip(t("Sem microfone", "No microphone"), Color(0xFFB45309))
}

fun clock(ms: Long): String { val x = ms / 1000; return if (x >= 3600) "%d:%02d:%02d".format(x / 3600, x / 60 % 60, x % 60) else "%02d:%02d".format(x / 60, x % 60) }

@Composable
fun Meter(level: Float) {
    // −60 dB … 0 dB
    val v = if (level <= 0.001f) 0f else ((20 * kotlin.math.log10(level) + 60) / 60).coerceIn(0f, 1f)
    val col by animateColorAsState(if (level > .9f) Red else if (level > .5f) Color(0xFFF4A300) else Green, label = "")
    Box(Modifier.width(110.dp).height(6.dp).clip(CircleShape).background(Color.White.copy(.2f))) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(v).background(col))
    }
}

@Composable
private fun ToolPanel(tool: String, live: Live, c: Controls, s: Settings) {
    val cam = live.cam ?: return
    Column(Modifier.fillMaxWidth(), Arrangement.Center, Alignment.CenterHorizontally) {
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
            "audio" -> {
                val mics by AudioDevices.inputs.collectAsState()
                Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(6.dp)) {
                    (listOf("" to "Auto") + mics.map { AudioDevices.key(it) to AudioDevices.label(it) }).forEach { (k, n) ->
                        Pill(n, s.mic == k) { Store.edit { it.copy(mic = k) }; Engine.syncAudio() }
                    }
                }
                Spacer(Modifier.height(6.dp))
                Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(6.dp)) {
                    channelNames().forEach { (k, n) -> Pill(n, s.channels == k) { Store.edit { it.copy(channels = k) }; Engine.syncAudio() } }
                }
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
fun Round(icon: ImageVector, name: String, tint: Color = Color.White, glass: Boolean = false, click: () -> Unit) =
    Box(Modifier.size(52.dp).clip(CircleShape).background(if (glass) Glass else Panel).clickable(onClick = click), Alignment.Center) { Icon(icon, name, tint = tint) }

@Composable
private fun CamPicker(live: Live, glass: Boolean = false) {
    var open by remember { mutableStateOf(false) }
    Box {
        Round(Icons.Rounded.Cameraswitch, t("Trocar de câmara", "Switch camera"), glass = glass) { open = true }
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
        .border(14.dp, when { live.program -> Red; live.preview -> Green; else -> Color.Transparent }), Alignment.Center) {
        Text(t("A emitir · toca para voltar", "Streaming · tap to return"), color = Color(0xFF3A3F47), fontSize = 13.sp)
    }
