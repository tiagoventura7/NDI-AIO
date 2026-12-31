package com.tiagoventura.ndiaio

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.media.projection.MediaProjectionManager
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay

/** Pede autorização e começa a transmitir o ecrã. */
@Composable
fun ScreenTab() {
    val live by Engine.state.collectAsState()
    val s by Store.flow.collectAsState()
    val ctx = LocalContext.current
    val on = live.live && live.kind == Kind.SCREEN
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK && r.data != null) StreamService.startScreen(ctx, r.resultCode, r.data!!)
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).statusBarsPadding().padding(16.dp, 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(t("Transmitir ecrã", "Share screen"), Modifier.fillMaxWidth(), fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Text(t("Envia por ${s.outputs} tudo o que aparece no telemóvel, mesmo com outras apps abertas.", "Sends everything on the phone over ${s.outputs}, even with other apps open."), Modifier.fillMaxWidth(), Dim, fontSize = 13.sp)
        Spacer(Modifier.height(20.dp))
        if (on) LiveCard(live, s) else {
            Box(Modifier.size(112.dp).clip(CircleShape).background(Panel), Alignment.Center) { Icon(Icons.Rounded.ScreenShare, null, Modifier.size(52.dp), Accent) }
            if (live.live) Text(t("Já há uma emissão a decorrer. Se continuares, essa emissão pára.", "There is already a live stream. If you continue, it will stop."), Modifier.padding(top = 14.dp), Color(0xFFF4A300), fontSize = 13.sp, textAlign = TextAlign.Center)
        }
        live.error?.let { Text(it, Modifier.padding(top = 12.dp), Red, fontSize = 13.sp, textAlign = TextAlign.Center) }
        Spacer(Modifier.height(20.dp))
        BigButton(on, t("Transmitir ecrã por ", "Share screen over ") + s.outputs) {
            if (on) Engine.stop() else {
                if (live.live) Engine.stop()
                ask.launch((ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager).createScreenCaptureIntent())
            }
        }
        Spacer(Modifier.height(20.dp))
        Card2 {
            Choice(t("Som", "Sound"), listOf(false to t("Som do telemóvel", "Phone sound"), true to t("Microfone", "Microphone")), s.screenMic) { v -> Store.edit { it.copy(screenMic = v) }; Engine.syncAudio() }
            FollowChoice(s, !live.live)
        }
        Text(t("As notificações também aparecem na transmissão: ativa o modo Não incomodar. Se bloqueares o telemóvel, a transmissão pode parar. Vídeos protegidos (Netflix, por exemplo) ficam a preto.",
            "Notifications also show up in the stream: turn on Do Not Disturb. Locking the phone may stop the stream. Protected videos (Netflix, for example) show as black."), Modifier.padding(top = 14.dp), Dim, fontSize = 12.sp, lineHeight = 16.sp)
    }
}

@Composable
private fun Card2(c: @Composable ColumnScope.() -> Unit) = Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Panel).padding(14.dp), Arrangement.spacedBy(12.dp), content = c)

@Composable
private fun <T> Choice(name: String, all: List<Pair<T, String>>, value: T, enabled: Boolean = true, set: (T) -> Unit) = Column {
    Text(name, Modifier.padding(bottom = 6.dp), fontSize = 14.sp)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        all.forEach { (v, n) ->
            Box(Modifier.clip(RoundedCornerShape(10.dp)).background(if (v == value) Accent else Line).clickable(enabled) { set(v) }.padding(12.dp, 9.dp)) {
                Text(n, color = if (v == value) Color.Black else if (enabled) Color.White else Dim, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun FollowChoice(s: Settings, enabled: Boolean) =
    Choice(t("Formato enviado", "Sent format"), listOf(false to t("16:9 horizontal", "16:9 landscape"), true to t("Igual à imagem", "Same as image")), s.follow, enabled) { v -> Store.edit { it.copy(follow = v) } }

@Composable
private fun BigButton(on: Boolean, text: String, enabled: Boolean = true, click: () -> Unit) =
    Button(click, Modifier.fillMaxWidth().heightIn(min = 56.dp), enabled = enabled, shape = RoundedCornerShape(16.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Red, contentColor = Color.White)) {
        Icon(if (on) Icons.Rounded.Stop else Icons.Rounded.Sensors, null); Spacer(Modifier.width(10.dp))
        Text(if (on) t("Parar emissão", "Stop streaming") else text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
    }

/** Estado da emissão do ecrã ou de um vídeo. */
@Composable
fun LiveCard(live: Live, s: Settings) = Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Panel)
    .border(4.dp, when { live.program -> Red; live.preview -> Green; else -> Color.Transparent }, RoundedCornerShape(14.dp)).padding(16.dp), Arrangement.spacedBy(6.dp)) {
    var now by remember { mutableLongStateOf(android.os.SystemClock.elapsedRealtime()) }
    LaunchedEffect(Unit) { while (true) { now = android.os.SystemClock.elapsedRealtime(); delay(500) } }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("● ${t("NO AR", "LIVE")} ${clock(now - live.since)}", color = Red, fontWeight = FontWeight.Bold)
        if (live.program || live.preview) Text(if (live.program) "PROGRAM" else "PREVIEW", Modifier.clip(RoundedCornerShape(6.dp)).background(if (live.program) Red else Green).padding(8.dp, 2.dp), Color.White, fontSize = 13.sp, fontWeight = FontWeight.Black)
    }
    Text(live.source, fontWeight = FontWeight.SemiBold)
    if (live.ndi) Text("${live.receivers} ${if (live.receivers == 1) t("recetor", "receiver") else t("recetores", "receivers")} · ${live.size} · %.0f fps".format(live.fps) + if (live.mbps > 0) " · %.1f Mbps".format(live.mbps) else "", color = Dim, fontSize = 13.sp)
    live.rtmp?.let { RtmpLine(it) }
    if (s.trial) Text(t("HX em teste: restam ", "HX trial, left: ") + clock((HX_TRIAL_MS - (now - live.since)).coerceAtLeast(0)), color = Color(0xFFF4A300), fontSize = 13.sp)
    if (live.mic || live.kind == Kind.VIDEO) Meter(live.level) else Text(t("Sem som", "No sound"), color = Dim, fontSize = 12.sp)
}

/** Estado da ligação RTMP numa linha. */
fun rtmpText(r: RtmpState) = "RTMP · ${r.service} · " + when (r.phase) {
    Phase.CONNECTING -> t("a ligar…", "connecting…"); Phase.LIVE -> t("ligado", "connected") + " · ${r.size} · %.1f Mbps".format(r.mbps); Phase.RETRY -> t("a tentar de novo…", "retrying…")
}
fun rtmpColor(r: RtmpState) = when (r.phase) { Phase.CONNECTING -> Color(0xFFF4A300); Phase.LIVE -> Color(0xFF5BD75B); Phase.RETRY -> Color(0xFFFF6B6B) }

@Composable
fun RtmpLine(r: RtmpState) = Column {
    Text(rtmpText(r), color = rtmpColor(r), fontSize = 13.sp)
    r.error?.let { Text(it, color = Color(0xFFFF6B6B), fontSize = 12.sp) }
}

/** Vídeos do telemóvel: lista, comandos e envio por NDI. */
@Composable
fun VideoTab() {
    val live by Engine.state.collectAsState()
    val s by Store.flow.collectAsState()
    val v by Player.state.collectAsState()
    val quiet by Player.quiet.collectAsState()
    val on = live.live && live.kind == Kind.VIDEO
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { Player.add(it) }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { Player.add(it) }
    DisposableEffect(Unit) {
        Engine.videoPreview = true
        onDispose { Engine.videoPreview = false; if (Engine.state.value.let { !it.live || it.kind != Kind.VIDEO }) Player.pause() }
    }
    LaunchedEffect(Unit) { while (true) { Player.refresh(); delay(400) } }
    val wide = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    val picture: @Composable (Modifier) -> Unit = { m ->
        Box(m.background(Color.Black), Alignment.Center) {
            AndroidView({ x ->
                SurfaceView(x).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(h: SurfaceHolder) = Engine.setPreview(h.surface, width, height)
                        override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) = Engine.resizePreview(w, hh)
                        override fun surfaceDestroyed(h: SurfaceHolder) = Engine.setPreview(null, 0, 0)
                    })
                }
            }, Modifier.fillMaxSize())
            if (v.clips.isEmpty()) Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Rounded.VideoLibrary, null, Modifier.size(48.dp), Dim)
                Text(t("Escolhe vídeos do telemóvel", "Pick videos from the phone"), Modifier.padding(top = 8.dp), Dim)
            }
            Box(Modifier.fillMaxSize().border(6.dp, if (on && live.program) Red else if (on && live.preview) Green else Color.Transparent))
        }
    }
    val controls: @Composable ColumnScope.() -> Unit = {
        (v.error ?: live.error)?.let { Text(it, Modifier.padding(vertical = 6.dp), Red, fontSize = 13.sp) }
        if (v.clips.isNotEmpty()) {
            var drag by remember { mutableStateOf<Float?>(null) }
            Slider(drag ?: (if (v.dur > 0) v.pos.toFloat() / v.dur else 0f).coerceIn(0f, 1f), { drag = it }, onValueChangeFinished = { drag?.let { Player.seek((it * v.dur).toLong()) }; drag = null })
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                Text(clock(drag?.let { (it * v.dur).toLong() } ?: v.pos), color = Dim, fontSize = 12.sp); Text(clock(v.dur), color = Dim, fontSize = 12.sp)
            }
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
                Round(Icons.Rounded.Repeat, t("Repetir", "Repeat"), if (s.loop) Accent else Color.White) { Player.loop(!s.loop) }
                Round(Icons.Rounded.SkipPrevious, t("Anterior", "Previous")) { Player.previous() }
                Box(Modifier.size(64.dp).clip(CircleShape).background(Accent).clickable { Player.toggle() }, Alignment.Center) {
                    Icon(if (v.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (v.playing) t("Pausa", "Pause") else t("Reproduzir", "Play"), Modifier.size(34.dp), Color.Black)
                }
                Round(Icons.Rounded.SkipNext, t("Seguinte", "Next")) { Player.next() }
                Round(if (quiet) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp, t("Som no telemóvel", "Sound on phone"), if (quiet) Red else Color.White) { Player.quiet(!quiet) }
            }
            Spacer(Modifier.height(14.dp))
        }
        if (on) { LiveCard(live, s); Spacer(Modifier.height(12.dp)) }
        BigButton(on, t("Emitir vídeo por ", "Send video over ") + s.outputs, on || (v.clips.isNotEmpty() && !live.live)) { if (on) Engine.stop() else Engine.startVideo() }
        if (live.live && !on) Text(t("Pára a outra emissão para emitires vídeos.", "Stop the other stream to send videos."), Modifier.padding(top = 6.dp), Color(0xFFF4A300), fontSize = 12.sp)
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({ gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)) }) { Icon(Icons.Rounded.VideoLibrary, null); Spacer(Modifier.width(8.dp)); Text(t("Galeria", "Gallery")) }
            OutlinedButton({ files.launch(arrayOf("video/*")) }) { Icon(Icons.Rounded.FolderOpen, null); Spacer(Modifier.width(8.dp)); Text(t("Ficheiros", "Files")) }
        }
        v.clips.forEachIndexed { i, c ->
            Row(Modifier.fillMaxWidth().padding(top = 8.dp).clip(RoundedCornerShape(12.dp)).background(if (i == v.index) Line else Panel).clickable { Player.open(i) }.padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(if (i == v.index) Icons.Rounded.PlayArrow else Icons.Rounded.Movie, null, tint = if (i == v.index) Accent else Dim)
                Text(c.name, Modifier.weight(1f).padding(horizontal = 12.dp), if (i == v.index) Accent else Color.White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                IconButton({ Player.remove(i) }) { Icon(Icons.Rounded.Close, t("Retirar da lista", "Remove from list"), tint = Dim) }
            }
        }
        Spacer(Modifier.height(12.dp))
        Card2 { FollowChoice(s, !live.live) }
        Spacer(Modifier.height(16.dp))
    }
    if (wide) Row(Modifier.fillMaxSize()) {
        picture(Modifier.weight(1f).fillMaxHeight())
        Column(Modifier.width(340.dp).fillMaxHeight().verticalScroll(rememberScrollState()).systemBarsPadding().padding(14.dp), content = controls)
    } else Column(Modifier.fillMaxSize().statusBarsPadding()) {
        picture(Modifier.fillMaxWidth().aspectRatio(16f / 9))
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(14.dp), content = controls)
    }
}

/** Pergunta se se quer atualizar e mostra o progresso. */
@Composable
fun UpdateDialog() {
    val u by Updater.state.collectAsState()
    val r = u.release ?: return
    if (!u.ask) return
    val uri = LocalUriHandler.current
    val busy = u.progress != null
    AlertDialog({ if (!busy) Updater.later() }, containerColor = Panel,
        icon = { Icon(Icons.Rounded.SystemUpdate, null, tint = Accent) },
        title = { Text(t("Nova versão ${r.version}", "New version ${r.version}")) },
        text = {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()), Arrangement.spacedBy(10.dp)) {
                Text(t("Tens a versão ${BuildConfig.VERSION_NAME}. Queres atualizar agora?", "You have version ${BuildConfig.VERSION_NAME}. Update now?"))
                if (u.permission) Text(t("Autoriza o NDI-AIO a instalar apps, volta aqui e toca em Atualizar.", "Allow NDI-AIO to install apps, come back here and tap Update."), color = Color(0xFFF4A300), fontSize = 13.sp)
                u.error?.let { Text(it, color = Red, fontSize = 13.sp); Text(t("Transferir no navegador", "Download in the browser"), Modifier.clickable { uri.openUri(r.page) }, Accent, fontSize = 13.sp) }
                if (busy) {
                    LinearProgressIndicator({ u.progress ?: 0f }, Modifier.fillMaxWidth())
                    Text(if (u.installing) t("A instalar…", "Installing…") else t("A transferir… ", "Downloading… ") + "%.0f%%".format((u.progress ?: 0f) * 100), color = Dim, fontSize = 12.sp)
                } else if (r.notes.isNotBlank()) Text(r.notes.replace(Regex("[*\r]"), "").trim(), color = Dim, fontSize = 13.sp, lineHeight = 18.sp)
            }
        },
        confirmButton = { TextButton({ Updater.install() }, enabled = !busy) { Text(t("Atualizar", "Update")) } },
        dismissButton = { TextButton({ Updater.later() }, enabled = !busy) { Text(t("Mais tarde", "Later")) } })
}
