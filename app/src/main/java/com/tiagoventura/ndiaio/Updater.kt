package com.tiagoventura.ndiaio

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings as Sys
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class Release(val version: String, val notes: String, val url: String, val size: Long, val sha256: String?, val page: String)
data class Update(val checking: Boolean = false, val release: Release? = null, val ask: Boolean = false, val checked: Boolean = false,
    val progress: Float? = null, val installing: Boolean = false, val error: String? = null, val permission: Boolean = false)

/** Procura versões novas no GitHub, transfere o APK e entrega-o ao instalador do Android. */
object Updater {
    private const val API = "https://api.github.com/repos/tiagoventura7/NDI-AIO/releases?per_page=10"
    private const val ACTION = "com.tiagoventura.ndiaio.INSTALL"
    val state = MutableStateFlow(Update())
    private lateinit var ctx: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var last = 0L

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    fun init(c: Context) {
        ctx = c
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) = result(i)
        }
        if (Build.VERSION.SDK_INT >= 33) c.registerReceiver(r, IntentFilter(ACTION), Context.RECEIVER_NOT_EXPORTED) else c.registerReceiver(r, IntentFilter(ACTION), null, null)
    }

    private fun parts(v: String) = v.removePrefix("v").split('.', '-').map { it.toIntOrNull() ?: 0 }
    fun newer(a: String, b: String): Boolean {
        val x = parts(a); val y = parts(b)
        for (i in 0 until maxOf(x.size, y.size)) { val d = (x.getOrElse(i) { 0 }) - (y.getOrElse(i) { 0 }); if (d != 0) return d > 0 }
        return false
    }

    /** Ao abrir a app pergunta se houver versão nova; a pedido do utilizador diz também se está tudo em dia. */
    fun check(manual: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (state.value.checking || state.value.progress != null || (!manual && last != 0L && now - last < 60_000)) return
        last = now
        state.update { it.copy(checking = true, error = null, checked = false) }
        scope.launch {
            try {
                val r = latest()
                Log.i("NDI-AIO", "atualização: instalada ${BuildConfig.VERSION_NAME}, no GitHub ${r?.version}")
                val new = r?.takeIf { newer(it.version, BuildConfig.VERSION_NAME) }
                state.update { it.copy(checking = false, checked = true, release = new, ask = new != null && !Engine.state.value.live) }
            } catch (e: Exception) {
                Log.w("NDI-AIO", "atualização: $e")
                state.update { it.copy(checking = false, error = if (manual) t("Não foi possível verificar. Confirma a ligação à internet.", "Could not check. Make sure you are online.") else null) }
            }
        }
    }

    private fun latest(): Release? {
        val c = URL(API).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000; c.readTimeout = 10_000; c.setRequestProperty("Accept", "application/vnd.github+json")
        val all = try { check(c.responseCode == 200) { "HTTP ${c.responseCode}" }; JSONArray(c.inputStream.bufferedReader().readText()) } finally { c.disconnect() }
        var best: Release? = null
        for (i in 0 until all.length()) {
            val r = all.getJSONObject(i)
            if (r.optBoolean("draft")) continue
            val assets = r.getJSONArray("assets")
            // Só conta quando o APK já estiver compilado e anexado.
            val a = (0 until assets.length()).map { assets.getJSONObject(it) }.firstOrNull { it.getString("name").endsWith(".apk") && it.optString("state", "uploaded") == "uploaded" } ?: continue
            val v = r.getString("tag_name").removePrefix("v")
            if (best == null || newer(v, best.version)) best = Release(v, if (r.isNull("body")) "" else r.getString("body"), a.getString("browser_download_url"), a.getLong("size"),
                a.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:"), r.getString("html_url"))
        }
        return best
    }

    fun later() = state.update { it.copy(ask = false, permission = false, error = null) }

    fun install() {
        val r = state.value.release ?: return
        if (state.value.progress != null) return
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            // O Android pede uma vez autorização para a app instalar atualizações.
            state.update { it.copy(ask = true, permission = true) }
            ctx.startActivity(Intent(Sys.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        state.update { it.copy(progress = 0f, error = null, permission = false, ask = true) }
        scope.launch {
            val f = File(ctx.cacheDir, "update.apk")
            try {
                download(r, f)
                val info = ctx.packageManager.getPackageArchiveInfo(f.path, 0)
                check(info?.packageName == ctx.packageName) { "APK" }
                state.update { it.copy(progress = 1f, installing = true) }
                val pi = ctx.packageManager.packageInstaller
                val p = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(ctx.packageName); setSize(f.length()) }
                pi.openSession(pi.createSession(p)).use { s ->
                    s.openWrite("ndi-aio.apk", 0, f.length()).use { o -> f.inputStream().use { it.copyTo(o) }; s.fsync(o) }
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                    s.commit(PendingIntent.getBroadcast(ctx, 7, Intent(ACTION).setPackage(ctx.packageName), flags).intentSender)
                }
            } catch (e: Exception) {
                Log.w("NDI-AIO", "atualização: $e")
                state.update { it.copy(progress = null, installing = false, error = t("A transferência falhou. Tenta outra vez.", "The download failed. Try again.")) }
            } finally { f.delete() }
        }
    }

    private fun download(r: Release, f: File) {
        val c = URL(r.url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 30_000
        val md = MessageDigest.getInstance("SHA-256")
        try {
            check(c.responseCode == 200) { "HTTP ${c.responseCode}" }
            c.inputStream.use { i -> f.outputStream().use { o ->
                val b = ByteArray(1 shl 16); var got = 0L
                while (true) {
                    val n = i.read(b); if (n < 0) break
                    o.write(b, 0, n); md.update(b, 0, n); got += n
                    state.update { it.copy(progress = (got.toFloat() / r.size).coerceIn(0f, 1f)) }
                }
            } }
        } finally { c.disconnect() }
        check(f.length() == r.size) { "tamanho" }
        r.sha256?.let { want -> check(md.digest().joinToString("") { "%02x".format(it) } == want.lowercase()) { "sha256" } }
    }

    private fun result(i: Intent) {
        val s = i.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)
        Log.i("NDI-AIO", "instalador: $s ${i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
        if (s == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val ask = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java) else @Suppress("DEPRECATION") i.getParcelableExtra(Intent.EXTRA_INTENT)
            ask?.let { ctx.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            return
        }
        state.update {
            it.copy(progress = null, installing = false, ask = s != PackageInstaller.STATUS_FAILURE_ABORTED, error = when (s) {
                PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> null
                PackageInstaller.STATUS_FAILURE_BLOCKED -> t("O telemóvel bloqueou a instalação. Num Samsung, desliga o Bloqueador automático.", "The phone blocked the installation. On a Samsung, turn off Auto Blocker.")
                else -> t("O Android não conseguiu instalar esta versão.", "Android could not install this version.")
            })
        }
    }
}
