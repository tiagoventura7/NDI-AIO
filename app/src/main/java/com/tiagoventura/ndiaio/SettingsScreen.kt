package com.tiagoventura.ndiaio

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen() {
    val s by Store.flow.collectAsState()
    val live by Engine.state.collectAsState()
    val free = !live.live
    val ctx = LocalContext.current
    val uri = LocalUriHandler.current
    val version = remember { Ndi.version() }

    @Composable fun section(title: String, content: @Composable ColumnScope.() -> Unit) {
        Text(title, Modifier.padding(top = 20.dp, bottom = 8.dp), Accent, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Panel).padding(14.dp), Arrangement.spacedBy(12.dp), content = content)
    }
    @Composable fun <T> choice(name: String, all: List<Pair<T, String>>, value: T, enabled: Boolean = free, set: (T) -> Unit) = Column {
        Text(name, fontSize = 14.sp)
        FlowRow(Modifier.padding(top = 6.dp), Arrangement.spacedBy(6.dp), Arrangement.spacedBy(6.dp)) {
            all.forEach { (v, n) ->
                Box(Modifier.clip(RoundedCornerShape(10.dp)).background(if (v == value) Accent else Line).clickable(enabled) { set(v) }.padding(12.dp, 9.dp)) {
                    Text(n, color = if (v == value) Color.Black else if (enabled) Color.White else Dim, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                }
            }
        }
    }
    @Composable fun toggle(name: String, note: String?, value: Boolean, enabled: Boolean = free, set: (Boolean) -> Unit) = Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { Text(name, fontSize = 14.sp); note?.let { Text(it, color = Dim, fontSize = 12.sp, lineHeight = 16.sp) } }
        Switch(value, set, enabled = enabled)
    }
    @Composable fun field(name: String, value: String, hint: String = "", secret: Boolean = false, set: (String) -> Unit) {
        var x by remember { mutableStateOf(value) }
        OutlinedTextField(x, { x = it; set(it) }, Modifier.fillMaxWidth(), enabled = free, label = { Text(name) }, placeholder = { Text(hint, color = Dim) }, singleLine = true,
            visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None)
    }
    fun cam(f: (Settings) -> Settings) { Store.edit(f) }

    Column(Modifier.fillMaxSize().statusBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(16.dp, 12.dp)) {
        Text(t("Definições", "Settings"), fontSize = 24.sp, fontWeight = FontWeight.Bold)
        if (!free) Text(t("Para a emissão para alterar o vídeo e a rede.", "Stop streaming to change video and network."), color = Color(0xFFF4A300), fontSize = 13.sp)

        section(t("FONTE", "SOURCE")) {
            field(t("Nome da câmara", "Camera name"), s.sourceName) { v -> Store.edit { it.copy(sourceName = v) } }
            field(t("Nome do telemóvel na rede", "Phone name on the network"), s.machine) { v -> Store.edit { it.copy(machine = v) } }
            Text(t("Aparece como ", "Shown as ") + "${s.machine.trim().ifEmpty { "—" }} (${s.sourceName.trim()})", color = Dim, fontSize = 12.sp)
        }
        section(t("VÍDEO", "VIDEO")) {
            choice(t("Saída", "Output"), listOf(1 to "NDI", 2 to "RTMP", 3 to "NDI + RTMP"), (if (s.ndi) 1 else 0) + (if (s.rtmpOn) 2 else 0)) { v -> cam { it.copy(ndi = v and 1 != 0, rtmpOn = v and 2 != 0) } }
            if (s.ndi) {
                choice(t("Formato NDI", "NDI format"), Format.entries.map { it to it.label }, s.format) { v -> cam { it.copy(format = v) } }
                Text(when (s.format) {
                    Format.FULL -> t("Máxima qualidade e mínimo atraso, sem limite de tempo. Usa cerca de 100 a 150 Mbps em 1080p: precisa de bom Wi-Fi ou de cabo de rede por USB-C.",
                        "Best quality and lowest latency, no time limit. Uses roughly 100–150 Mbps at 1080p: needs good Wi-Fi or USB-C Ethernet.")
                    else -> t("Pouca largura de banda, ideal para Wi-Fi.", "Low bandwidth, ideal for Wi-Fi.") + if (s.licensed) "" else
                        t(" Sem licença, o NDI limita cada emissão HX a 30 minutos.", " Without a licence, NDI limits each HX stream to 30 minutes.")
                }, color = if (s.format != Format.FULL && !s.licensed) Color(0xFFF4A300) else Dim, fontSize = 12.sp, lineHeight = 16.sp)
            }
            choice(t("Resolução", "Resolution"), listOf(540, 720, 1080, 1440, 2160).map { it to if (it == 2160) "4K" else "${it}p" }, s.height) { v -> cam { it.copy(height = v) } }
            choice(t("Fotogramas por segundo", "Frame rate"), listOf(24, 25, 30, 50, 60).map { it to "$it" }, s.fps) { v -> cam { it.copy(fps = v) } }
            if (s.ndi && s.format != Format.FULL) {
                choice(t("Débito NDI", "NDI bitrate"), listOf(0 to "Auto (%.0f Mbps)".format(s.copy(mbps = 0).bitrate / 1e6)) + listOf(5, 8, 12, 20, 35, 50).map { it to "$it Mbps" }, s.mbps) { v -> cam { it.copy(mbps = v) } }
                toggle(t("Enviar também proxy", "Also send proxy"), t("Imagem reduzida para multiviews e pré-visualizações", "Small image for multiviews and previews"), s.proxy) { v -> cam { it.copy(proxy = v) } }
            }
            if (s.rtmpOn) RtmpOptions(s, free, { n, all, v, set -> choice(n, all, v, set = set) }, { n, v, h, x, set -> field(n, v, h, x, set) }, { n, d, v, set -> toggle(n, d, v, set = set) })
            choice(t("Rotação do ecrã", "Screen rotation"), listOf(0 to t("Automática", "Automatic"), 1 to t("Horizontal", "Landscape"), 2 to t("Vertical", "Portrait")), s.rotate, true) { v -> Store.edit { it.copy(rotate = v) } }
            toggle(t("Fixar a orientação durante a emissão", "Lock orientation while streaming"), t("Desligado: ao rodar o telemóvel, o vídeo passa de horizontal a vertical sem parar", "Off: rotating the phone switches the video between landscape and portrait without stopping"), s.rotateLock, true) { v -> Store.edit { it.copy(rotateLock = v) } }
            toggle(t("Estabilização digital", "Digital stabilisation"), t("Pode aumentar o atraso e recortar a imagem", "May add latency and crop the image"), s.stabilize) { v -> cam { it.copy(stabilize = v) } }
            toggle(t("Evitar cintilação (50 Hz)", "Anti-flicker (50 Hz)"), null, s.antibanding) { v -> cam { it.copy(antibanding = v) } }
        }
        section(t("ÁUDIO", "AUDIO")) {
            val mics by AudioDevices.inputs.collectAsState()
            choice(t("Entrada", "Input"), listOf("" to "Auto") + mics.map { AudioDevices.key(it) to AudioDevices.label(it) }, s.mic, true) { v -> Store.edit { it.copy(mic = v) }; Engine.syncAudio() }
            Text(t("Em Auto, a app usa a placa ou o microfone USB assim que o ligares.", "In Auto, the app uses the USB interface or mic as soon as you plug it in."), color = Dim, fontSize = 12.sp, lineHeight = 16.sp)
            choice(t("Canais", "Channels"), channelNames(), s.channels, true) { v -> Store.edit { it.copy(channels = v) }; Engine.syncAudio() }
            Column {
                Text(t("Ganho", "Gain") + " %+d dB".format(s.gainDb), fontSize = 14.sp)
                Slider(s.gainDb.toFloat(), { v -> Store.edit { it.copy(gainDb = Math.round(v)) }; Engine.syncAudio() }, valueRange = -20f..20f)
            }
        }
        section("TALLY") {
            Text(t("Vermelho em Program, verde em Preview. Vem do programa que recebe a câmara (vMix, OBS, TriCaster, Studio Monitor).",
                "Red for Program, green for Preview. Comes from the software receiving the camera (vMix, OBS, TriCaster, Studio Monitor)."), color = Dim, fontSize = 12.sp, lineHeight = 16.sp)
            toggle(t("Acender o flash em Program", "Turn the flash on in Program"), t("Avisa quem está à frente da câmara traseira", "Tells whoever is in front of the rear camera"), s.tallyLight, true) { v -> Store.edit { it.copy(tallyLight = v) }; Engine.set { it } }
        }
        section(t("REDE", "NETWORK")) {
            field(t("Endereços IP extra", "Extra IP addresses"), s.ips, "192.168.1.20, 192.168.2.5") { v -> Store.edit { it.copy(ips = v) } }
            field("Discovery Server", s.discovery, "192.168.1.10") { v -> Store.edit { it.copy(discovery = v) } }
            field(t("Grupos", "Groups"), s.groups, "public") { v -> Store.edit { it.copy(groups = v) } }
        }
        section(t("LICENÇA NDI HX", "NDI HX LICENCE")) {
            Text(t("O envio e a receção de HX usam o NDI Advanced SDK. Sem Vendor ID funciona em modo de teste, com limite de 30 minutos por emissão. O Vendor ID pede-se à Vizrt NDI: licensing@ndi.video.",
                "Sending and receiving HX uses the NDI Advanced SDK. Without a Vendor ID it runs in trial mode, limited to 30 minutes per stream. Request a Vendor ID from Vizrt NDI: licensing@ndi.video."),
                color = Dim, fontSize = 12.sp, lineHeight = 16.sp)
            field("Vendor name", s.vendorName) { v -> Store.edit { it.copy(vendorName = v) } }
            field("Vendor ID", s.vendorId, secret = true) { v -> Store.edit { it.copy(vendorId = v) } }
        }
        section(t("ACERCA", "ABOUT")) {
            Text("NDI-AIO ${BuildConfig.VERSION_NAME}", fontWeight = FontWeight.SemiBold)
            val u by Updater.state.collectAsState()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button({ if (u.release != null) Updater.state.value = u.copy(ask = true) else Updater.check(true) }, enabled = !u.checking && u.progress == null) {
                    Text(u.release?.let { t("Atualizar para ${it.version}", "Update to ${it.version}") } ?: t("Procurar atualizações", "Check for updates"))
                }
                Text(when { u.checking -> t("A procurar…", "Checking…"); u.error != null -> u.error!!; u.release != null -> t("Há uma versão nova", "New version available"); u.checked -> t("Tens a versão mais recente", "You are up to date"); else -> "" },
                    Modifier.padding(start = 12.dp), if (u.error != null) Red else Dim, fontSize = 12.sp)
            }
            Text(version, color = Dim, fontSize = 12.sp)
            Text(t("NDI® é uma marca registada da Vizrt NDI AB. App independente, sem ligação à Vizrt.", "NDI® is a registered trademark of Vizrt NDI AB. Independent app, not affiliated with Vizrt."), color = Dim, fontSize = 12.sp)
            Text("ndi.video", Modifier.clickable { uri.openUri("https://ndi.video/") }, Accent, fontSize = 13.sp)
        }
        Spacer(Modifier.height(24.dp))
    }
}

/** Opções da saída RTMP, dentro da área do vídeo. */
@Composable
private fun RtmpOptions(s: Settings, free: Boolean, choice: @Composable (String, List<Pair<Any, String>>, Any, (Any) -> Unit) -> Unit,
    field: @Composable (String, String, String, Boolean, (String) -> Unit) -> Unit, toggle: @Composable (String, String?, Boolean, (Boolean) -> Unit) -> Unit) {
    val r = s.rtmp
    fun set(f: (Rtmp) -> Rtmp) = Store.edit { it.copy(rtmp = f(it.rtmp)) }
    val scope = rememberCoroutineScope()
    var show by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var result by remember(r) { mutableStateOf<Pair<Boolean, String>?>(null) }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Bg).padding(12.dp), Arrangement.spacedBy(12.dp)) {
        Text(t("SAÍDA RTMP", "RTMP OUTPUT"), color = Accent, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        choice(t("Serviço", "Service"), Service.entries.map { it to it.label }, r.service) { v -> set { it.copy(service = v as Service) } }
        if (r.service == Service.CUSTOM) field(t("Endereço do servidor", "Server address"), r.url, "rtmp://192.168.1.50/live", false) { v -> set { it.copy(url = v) } }
        else Text(r.service.url, color = Dim, fontSize = 12.sp)
        key(show) { field(t("Chave da emissão", "Stream key"), r.key, "", !show) { v -> set { it.copy(key = v) } } }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (show) t("Esconder chave", "Hide key") else t("Mostrar chave", "Show key"), Modifier.clip(RoundedCornerShape(8.dp)).clickable { show = !show }.padding(4.dp, 8.dp), Accent, fontSize = 13.sp)
            Spacer(Modifier.weight(1f))
            OutlinedButton({
                testing = true; result = null
                scope.launch { val e = withContext(Dispatchers.IO) { RtmpOut.test(r) }; testing = false; result = if (e == null) true to t("Ligação aceite pelo servidor", "The server accepted the connection") else false to e }
            }, enabled = free && !testing) { Text(if (testing) t("A testar…", "Testing…") else t("Testar ligação", "Test connection")) }
        }
        result?.let { (ok, m) -> Text(m, color = if (ok) Color(0xFF5BD75B) else Color(0xFFFF6B6B), fontSize = 13.sp) }
        choice(t("Resolução RTMP", "RTMP resolution"), listOf(0 to t("Igual", "Same")) + listOf(540, 720, 1080).filter { it < s.height }.map { it to "${it}p" }, if (r.height < s.height) r.height else 0) { v -> set { it.copy(height = v as Int) } }
        val h = if (r.height in 1 until s.height) r.height else s.height
        choice(t("Débito do vídeo", "Video bitrate"), listOf(0 to "Auto (%.1f Mbps)".format(r.copy(kbps = 0).videoBps(h, s.fps) / 1e6)) + listOf(2500, 4000, 6000, 9000, 13000, 20000).map { it to "%.1f Mbps".format(it / 1e3).replace(".0 ", " ").replace(",0 ", " ") }, r.kbps) { v -> set { it.copy(kbps = v as Int) } }
        choice(t("Débito do som", "Audio bitrate"), listOf(96, 128, 160, 192, 256).map { it to "$it kbps" }, r.audioKbps) { v -> set { it.copy(audioKbps = v as Int) } }
        choice(t("Intervalo entre keyframes", "Keyframe interval"), listOf(1, 2, 4).map { it to "$it s" }, r.gop) { v -> set { it.copy(gop = v as Int) } }
        toggle(t("Débito adaptativo", "Adaptive bitrate"), t("Baixa a qualidade quando a rede não aguenta, em vez de perder imagem", "Lowers quality when the network struggles instead of losing picture"), r.adaptive) { v -> set { it.copy(adaptive = v) } }
        Text(t("Vídeo em H.264 e som em AAC a 48 kHz. Se a ligação cair, a app volta a ligar sozinha. A orientação fica a do início da emissão.",
            "H.264 video and 48 kHz AAC audio. If the connection drops, the app reconnects by itself. The orientation stays as it was when the stream started."), color = Dim, fontSize = 12.sp, lineHeight = 16.sp)
    }
}
