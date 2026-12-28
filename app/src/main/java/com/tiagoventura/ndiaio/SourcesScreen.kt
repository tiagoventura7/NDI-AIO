package com.tiagoventura.ndiaio

import android.app.Activity
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

@Composable
fun SourcesScreen(open: (Source) -> Unit) {
    val list by Finder.sources.collectAsState()
    val err by Finder.error.collectAsState()
    var adding by remember { mutableStateOf(false) }
    DisposableEffect(Unit) { Finder.start(); onDispose { Finder.stop() } }
    Column(Modifier.fillMaxSize().statusBarsPadding().padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(t("Fontes NDI®", "NDI® sources"), fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Text(if (list.isEmpty()) t("A procurar na rede…", "Searching the network…") else "${list.size} " + if (list.size == 1) t("fonte encontrada", "source found") else t("fontes encontradas", "sources found"),
                    color = Dim, fontSize = 13.sp)
            }
            IconButton({ Finder.restart() }) { Icon(Icons.Rounded.Refresh, t("Atualizar", "Refresh")) }
            IconButton({ adding = true }) { Icon(Icons.Rounded.Add, t("Adicionar endereço IP", "Add IP address")) }
        }
        err?.let { Text(it, color = Red) }
        if (list.isEmpty()) Column(Modifier.fillMaxSize().padding(24.dp), Arrangement.Center, Alignment.CenterHorizontally) {
            CircularProgressIndicator(Modifier.size(32.dp), strokeWidth = 3.dp)
            Spacer(Modifier.height(20.dp))
            Text(t("Confirma que o telemóvel e o equipamento NDI estão na mesma rede. Se o Wi-Fi bloquear a descoberta automática, toca em + e escreve o IP do computador.",
                "Check that the phone and the NDI device are on the same network. If the Wi-Fi blocks automatic discovery, tap + and enter the computer's IP."),
                color = Dim, fontSize = 13.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
        else LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 16.dp)) {
            items(list, { it.name }) { s ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Panel).clickable { open(s) }.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(42.dp).clip(CircleShape).background(Line), Alignment.Center) { Icon(Icons.Rounded.PlayArrow, null, tint = Accent) }
                    Column(Modifier.padding(start = 14.dp).weight(1f)) {
                        Text(s.channel, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(s.machine + if (s.url.isNotEmpty()) " · ${s.url}" else "", color = Dim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
    if (adding) {
        var ip by remember { mutableStateOf(Store.now.ips) }
        AlertDialog({ adding = false }, containerColor = Panel,
            confirmButton = { TextButton({ Store.edit { it.copy(ips = ip.list()) }; adding = false; Finder.restart() }) { Text(t("Guardar", "Save")) } },
            dismissButton = { TextButton({ adding = false }) { Text(t("Cancelar", "Cancel")) } },
            title = { Text(t("Endereços IP", "IP addresses")) },
            text = {
                Column {
                    Text(t("IP dos computadores ou câmaras a procurar, separados por vírgulas.", "IPs of the computers or cameras to search, separated by commas."), color = Dim, fontSize = 13.sp)
                    OutlinedTextField(ip, { ip = it }, Modifier.padding(top = 10.dp), placeholder = { Text("192.168.1.20", color = Dim) }, singleLine = true)
                }
            })
    }
}

@Composable
fun ViewerScreen(src: Source, close: () -> Unit) {
    val set by Store.flow.collectAsState()
    val v = remember(src, set.viewerLow) { Viewer(src, set.viewerLow) }
    val st by v.state.collectAsState()
    var hud by remember { mutableStateOf(true) }
    var mute by remember { mutableStateOf(false) }
    var tally by remember { mutableIntStateOf(0) }
    var ptz by remember { mutableStateOf(false) }
    DisposableEffect(v) { onDispose { v.close() } }
    LaunchedEffect(v, mute) { v.mute = mute }
    LaunchedEffect(v, set.viewerFill) { v.fill = set.viewerFill; v.redraw() }
    val outs by AudioDevices.outputs.collectAsState()
    var outMenu by remember { mutableStateOf(false) }
    LaunchedEffect(v, outs, set.output) { v.output = AudioDevices.output(set.output) }
    LaunchedEffect(v, tally) { v.command { Native.recvTally(it, tally == 1, tally == 2) } }
    val act = LocalContext.current as Activity
    DisposableEffect(hud) {
        val c = WindowCompat.getInsetsController(act.window, act.window.decorView)
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (hud) c.show(WindowInsetsCompat.Type.systemBars()) else c.hide(WindowInsetsCompat.Type.systemBars())
        onDispose { c.show(WindowInsetsCompat.Type.systemBars()) }
    }
    Box(Modifier.fillMaxSize().background(Color.Black).pointerInput(Unit) { detectTapGestures { hud = !hud } }) {
        key(v) {
            AndroidView({ x ->
                SurfaceView(x).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(h: SurfaceHolder) = v.surface(h.surface, width, height)
                        override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) = v.resize(w, hh)
                        override fun surfaceDestroyed(h: SurfaceHolder) = v.surface(null, 0, 0)
                    })
                }
            }, Modifier.fillMaxSize())
        }
        if (!st.playing) Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
            if (st.error == null) CircularProgressIndicator(Modifier.size(32.dp), strokeWidth = 3.dp)
            Text(st.error ?: if (st.connected) t("Ligado, à espera de imagem…", "Connected, waiting for video…") else t("A ligar…", "Connecting…"), Modifier.padding(top = 14.dp), Color.White)
        }
        if (hud) {
            Row(Modifier.fillMaxWidth().background(Color.Black.copy(.6f)).statusBarsPadding().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(close) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, t("Voltar", "Back"), tint = Color.White) }
                Column(Modifier.weight(1f)) {
                    Text(src.name, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (st.w > 0) Text("${st.w}×${st.h} · %.0f/%.0f fps · ${st.codec}".format(st.fps, st.nominal) + if (st.dropped > 0) " · ${st.dropped} ${t("perdidos", "dropped")}" else "",
                        color = Dim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color.Black.copy(.6f)).navigationBarsPadding().padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (ptz && st.ptz) Ptz(v)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Btn(if (mute) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp, t("Som", "Sound"), !mute) { mute = !mute }
                    Box {
                        Btn(Icons.Rounded.Headphones, t("Saída", "Output"), set.output.isNotEmpty()) { outMenu = true }
                        DropdownMenu(outMenu, { outMenu = false }) {
                            (listOf("" to "Auto") + outs.map { AudioDevices.key(it) to AudioDevices.label(it) }).forEach { (k, n) ->
                                DropdownMenuItem({ Text(n, color = if (k == set.output) Accent else Color.White) }, { Store.edit { it.copy(output = k) }; outMenu = false })
                            }
                        }
                    }
                    Btn(Icons.Rounded.Speed, t("Proxy", "Proxy"), set.viewerLow) { Store.edit { it.copy(viewerLow = !it.viewerLow) } }
                    Btn(Icons.Rounded.AspectRatio, t("Encher", "Fill"), set.viewerFill) { Store.edit { it.copy(viewerFill = !it.viewerFill) } }
                    Btn(Icons.Rounded.RadioButtonChecked, when (tally) { 1 -> "Program"; 2 -> "Preview"; else -> "Tally" }, tally > 0, if (tally == 1) Red else Green) { tally = (tally + 1) % 3 }
                    if (st.ptz) Btn(Icons.Rounded.ControlCamera, "PTZ", ptz) { ptz = !ptz }
                }
            }
        }
        if (tally > 0) Box(Modifier.fillMaxSize().border(4.dp, if (tally == 1) Red else Green))
    }
}

@Composable
private fun Btn(icon: ImageVector, name: String, on: Boolean, color: Color = Accent, click: () -> Unit) =
    Column(Modifier.widthIn(min = 64.dp).clip(RoundedCornerShape(12.dp)).clickable(onClick = click).padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, null, tint = if (on) color else Color.White); Text(name, color = if (on) color else Color.White, fontSize = 11.sp)
    }

@Composable
private fun Ptz(v: Viewer) {
    @Composable fun hold(icon: ImageVector, name: String, on: (Long) -> Unit, off: (Long) -> Unit) =
        Box(Modifier.size(52.dp).clip(CircleShape).background(Panel).pointerInput(v) {
            detectTapGestures(onPress = { v.command(on); tryAwaitRelease(); v.command(off) })
        }, Alignment.Center) { Icon(icon, name, tint = Color.White) }
    val stop: (Long) -> Unit = { Native.ptzMove(it, 0f, 0f) }; val zs: (Long) -> Unit = { Native.ptzZoom(it, 0f) }
    var store by remember { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        // No NDI, pan positivo é para a esquerda.
        hold(Icons.Rounded.KeyboardArrowLeft, t("Esquerda", "Left"), { Native.ptzMove(it, .4f, 0f) }, stop)
        hold(Icons.Rounded.KeyboardArrowUp, t("Cima", "Up"), { Native.ptzMove(it, 0f, .4f) }, stop)
        hold(Icons.Rounded.KeyboardArrowDown, t("Baixo", "Down"), { Native.ptzMove(it, 0f, -.4f) }, stop)
        hold(Icons.Rounded.KeyboardArrowRight, t("Direita", "Right"), { Native.ptzMove(it, -.4f, 0f) }, stop)
        hold(Icons.Rounded.ZoomOut, t("Afastar", "Zoom out"), { Native.ptzZoom(it, -.4f) }, zs)
        hold(Icons.Rounded.ZoomIn, t("Aproximar", "Zoom in"), { Native.ptzZoom(it, .4f) }, zs)
    }
    Row(Modifier.padding(vertical = 6.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
        Text("Presets", color = Dim, fontSize = 12.sp)
        for (i in 1..4) Pill("$i", false) { val s = store; v.command { Native.ptzPreset(it, i, s) }; store = false }
        Pill(t("Gravar", "Store"), store) { store = !store }
    }
}
