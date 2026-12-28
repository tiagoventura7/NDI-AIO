package com.tiagoventura.ndiaio

import android.Manifest
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

val Bg = Color(0xFF0B0D10); val Panel = Color(0xFF161A20); val Line = Color(0xFF2A303A)
val Accent = Color(0xFF4CC9F0); val Red = Color(0xFFE5383B); val Green = Color(0xFF38B000); val Dim = Color(0xFF9AA4B2)

class MainActivity : ComponentActivity() {
    private var visible = false
    var cameraWanted = true
        set(v) { field = v; sync() }

    private val listener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) = rotate()
    }

    @Suppress("DEPRECATION")
    private fun rotate() { Engine.rotation = windowManager.defaultDisplay.rotation }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        enableEdgeToEdge(SystemBarStyle.dark(0), SystemBarStyle.dark(0))
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        (getSystemService(DISPLAY_SERVICE) as DisplayManager).registerDisplayListener(listener, null)
        rotate()
        Engine.onStopped = { runOnUiThread { sync() } }
        setContent {
            MaterialTheme(darkColorScheme(primary = Accent, onPrimary = Color.Black, background = Bg, surface = Bg, surfaceContainer = Panel,
                surfaceContainerHigh = Panel, surfaceContainerHighest = Line, secondaryContainer = Line, onSurfaceVariant = Dim)) {
                Surface(Modifier.fillMaxSize(), color = Bg, contentColor = Color.White) { Root(this) }
            }
        }
    }

    override fun onStart() { super.onStart(); visible = true; rotate(); sync() }
    override fun onStop() { super.onStop(); visible = false; sync() }
    override fun onDestroy() {
        (getSystemService(DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(listener)
        super.onDestroy()
    }

    /** A câmara fica aberta enquanto estiver no ecrã ou em emissão. */
    fun sync() {
        val s = Engine.state.value
        if (visible && cameraWanted) { if (!s.open) Engine.openCamera() }
        else if (!s.live) Engine.closeCamera()
    }

    fun lockOrientation(on: Boolean) {
        requestedOrientation = if (on) ActivityInfo.SCREEN_ORIENTATION_LOCKED else ActivityInfo.SCREEN_ORIENTATION_FULL_USER
    }
}

@Composable
fun Root(a: MainActivity) {
    var tab by rememberSaveable { mutableStateOf(0) }
    var viewing by remember { mutableStateOf<Source?>(null) }
    val set by Store.flow.collectAsState()
    var black by remember { mutableStateOf(false) }
    val live by Engine.state.collectAsState()
    var granted by remember { mutableStateOf(Engine.hasCamera()) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = Engine.hasCamera(); a.sync()
    }
    fun request() {
        val p = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) p += Manifest.permission.POST_NOTIFICATIONS
        ask.launch(p.filter { a.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }.toTypedArray())
    }
    LaunchedEffect(Unit) { if (!granted) request() }
    LaunchedEffect(tab, viewing) { a.cameraWanted = tab == 0 && viewing == null }
    // Durante a emissão o formato da imagem não pode mudar, por isso o ecrã deixa de rodar.
    LaunchedEffect(live.live, viewing) { a.lockOrientation(live.live && viewing == null) }

    viewing?.let { s ->
        BackHandler { viewing = null }
        ViewerScreen(s) { viewing = null }
        return
    }
    if (black && live.live) { Blackout(live) { black = false }; return }
    BackHandler(tab != 0) { tab = 0 }

    val tabs = listOf(
        Triple(t("Câmara", "Camera"), Icons.Rounded.Videocam, 0),
        Triple(t("Fontes", "Sources"), Icons.Rounded.Cast, 1),
        Triple(t("Definições", "Settings"), Icons.Rounded.Settings, 2),
    )
    val full = tab == 0 && granted && set.full
    DisposableEffect(full) {
        val c = WindowCompat.getInsetsController(a.window, a.window.decorView)
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (full) c.hide(WindowInsetsCompat.Type.systemBars())
        onDispose { c.show(WindowInsetsCompat.Type.systemBars()) }
    }
    if (full) { FullCamera({ black = true }) { tab = it }; return }
    val content: @Composable () -> Unit = {
        when (tab) {
            0 -> CameraScreen(granted, ::request) { black = true }
            1 -> SourcesScreen { viewing = it }
            else -> SettingsScreen()
        }
    }
    if (LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE)
        Row(Modifier.fillMaxSize().background(Bg)) {
            NavigationRail(containerColor = Bg) {
                tabs.forEach { (n, i, k) -> NavigationRailItem(tab == k, { tab = k }, { Icon(i, null) }, label = { Text(n) }) }
            }
            Box(Modifier.weight(1f)) { content() }
        }
    else
        Column(Modifier.fillMaxSize().background(Bg)) {
            Box(Modifier.weight(1f)) { content() }
            NavigationBar(containerColor = Bg) {
                tabs.forEach { (n, i, k) -> NavigationBarItem(tab == k, { tab = k }, { Icon(i, null) }, label = { Text(n) }) }
            }
        }
}
