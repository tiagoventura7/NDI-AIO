package com.tiagoventura.ndiaio

import android.content.Context
import android.os.Build
import android.provider.Settings as Sys
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.Locale

/** Texto em português ou inglês, conforme o idioma do telemóvel. */
fun t(pt: String, en: String) = if (Locale.getDefault().language == "pt") pt else en

enum class Format(val label: String) { H264("HX · H.264"), HEVC("HX · HEVC"), FULL("NDI High Bandwidth") }

data class Settings(
    val sourceName: String = "Camera",
    val machine: String = "",
    val format: Format = Format.H264,
    val height: Int = 1080,
    val fps: Int = 30,
    val mbps: Int = 0,               // 0 = automático
    val proxy: Boolean = true,
    val stabilize: Boolean = false,
    val antibanding: Boolean = true, // 50 Hz
    val channels: Int = 0,           // 0 = estéreo, 1 = só canal 1, 2 = só canal 2, 3 = soma 1+2
    val mic: String = "",            // vazio = automático (prefere USB)
    val output: String = "",
    val full: Boolean = false,
    val fullFill: Boolean = false,
    val tallyLight: Boolean = false,
    val rotate: Int = 0,             // 0 = com o sensor, 1 = horizontal, 2 = vertical
    val rotateLock: Boolean = false, // fixa a orientação durante a emissão
    val follow: Boolean = false,     // ecrã e vídeos: false = 16:9 horizontal, true = formato da imagem
    val screenMic: Boolean = false,  // ecrã: false = som do telemóvel, true = microfone
    val loop: Boolean = true,
    val gainDb: Int = 0,
    val groups: String = "",
    val ips: String = "",
    val discovery: String = "",
    val vendorName: String = "",
    val vendorId: String = "",
    val viewerLow: Boolean = false,
    val viewerFill: Boolean = false,
) {
    val width get() = height * 16 / 9
    val licensed get() = vendorId.isNotBlank()
    val bitrate: Int
        get() {
            if (mbps > 0) return mbps * 1_000_000
            // ~0,2 bit por pixel em H.264; o HEVC precisa de cerca de 65 %
            val b = width.toLong() * height * fps * 0.2 * (if (format == Format.HEVC) 0.65 else 1.0)
            return b.toLong().coerceIn(3_000_000, 60_000_000).toInt()
        }
}

object Store {
    val flow = MutableStateFlow(Settings())
    val now get() = flow.value
    private lateinit var ctx: Context
    private val prefs by lazy { ctx.getSharedPreferences("settings", Context.MODE_PRIVATE) }

    fun init(c: Context) {
        ctx = c
        val d = Settings()
        val model = runCatching { Sys.Global.getString(c.contentResolver, Sys.Global.DEVICE_NAME) }.getOrNull()
        val p = prefs
        flow.value = Settings(
            p.getString("source", d.sourceName)!!,
            p.getString("machine", null) ?: (model ?: Build.MODEL),
            runCatching { Format.valueOf(p.getString("format", "")!!) }.getOrDefault(d.format),
            p.getInt("height", d.height), p.getInt("fps", d.fps), p.getInt("mbps", d.mbps),
            p.getBoolean("proxy", d.proxy), p.getBoolean("stabilize", d.stabilize),
            p.getBoolean("antibanding", d.antibanding), p.getInt("channels", 0),
            p.getString("micKey", "")!!, p.getString("output", "")!!,
            p.getBoolean("full", false), p.getBoolean("fullFill", false), p.getBoolean("tallyLight", false),
            p.getInt("rotate", 0), p.getBoolean("rotateLock", false), p.getBoolean("follow", false), p.getBoolean("screenMic", false), p.getBoolean("loop", true), p.getInt("gain", 0),
            p.getString("groups", "")!!, p.getString("ips", "")!!, p.getString("discovery", "")!!,
            p.getString("vendorName", "")!!, p.getString("vendorId", "")!!,
            p.getBoolean("viewerLow", false), p.getBoolean("viewerFill", false),
        )
    }

    fun edit(f: (Settings) -> Settings) {
        val s = f(flow.value)
        flow.value = s
        prefs.edit()
            .putString("source", s.sourceName).putString("machine", s.machine).putString("format", s.format.name)
            .putInt("height", s.height).putInt("fps", s.fps).putInt("mbps", s.mbps)
            .putBoolean("proxy", s.proxy).putBoolean("stabilize", s.stabilize)
            .putBoolean("antibanding", s.antibanding).putInt("channels", s.channels)
            .putString("micKey", s.mic).putString("output", s.output)
            .putBoolean("full", s.full).putBoolean("fullFill", s.fullFill).putBoolean("tallyLight", s.tallyLight)
            .putInt("rotate", s.rotate).putBoolean("rotateLock", s.rotateLock).putBoolean("follow", s.follow).putBoolean("screenMic", s.screenMic).putBoolean("loop", s.loop)
            .putInt("gain", s.gainDb)
            .putString("groups", s.groups).putString("ips", s.ips).putString("discovery", s.discovery)
            .putString("vendorName", s.vendorName).putString("vendorId", s.vendorId)
            .putBoolean("viewerLow", s.viewerLow).putBoolean("viewerFill", s.viewerFill)
            .apply()
    }
}
