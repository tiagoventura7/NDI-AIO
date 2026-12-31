package com.tiagoventura.ndiaio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.abs
import kotlin.math.pow

/** Entradas e saídas de som ligadas ao telemóvel, atualizadas ao ligar e desligar aparelhos. */
object AudioDevices {
    val inputs = MutableStateFlow<List<AudioDeviceInfo>>(emptyList())
    val outputs = MutableStateFlow<List<AudioDeviceInfo>>(emptyList())
    private lateinit var am: AudioManager

    private val usb = listOf(AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY)
    private val ins = usb + listOf(AudioDeviceInfo.TYPE_BUILTIN_MIC, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_LINE_ANALOG)
    private val outs = usb + listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_HDMI, 26 /* BLE_HEADSET */)

    fun init(c: Context, changed: () -> Unit) {
        am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        fun scan() {
            fun list(flag: Int, types: List<Int>) = am.getDevices(flag).filter { it.type in types }.distinctBy { key(it) }.sortedBy { !isUsb(it) }
            inputs.value = list(AudioManager.GET_DEVICES_INPUTS, ins); outputs.value = list(AudioManager.GET_DEVICES_OUTPUTS, outs)
            Log.i("NDI-AIO", "entradas de som: ${inputs.value.map { label(it) }}")
            changed()
        }
        am.registerAudioDeviceCallback(object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(d: Array<out AudioDeviceInfo>?) = scan()
            override fun onAudioDevicesRemoved(d: Array<out AudioDeviceInfo>?) = scan()
        }, null)
    }

    fun isUsb(d: AudioDeviceInfo) = d.type in usb
    /** O id do Android muda sempre que se volta a ligar o aparelho; tipo e nome mantêm-se. */
    fun key(d: AudioDeviceInfo) = "${if (isUsb(d)) "usb" else d.type}|${d.productName}|${if (isUsb(d)) "" else d.address}"

    /** A entrada escolhida, se estiver ligada; senão o USB; senão null (o Android decide). */
    fun input(k: String) = inputs.value.firstOrNull { k.isNotEmpty() && key(it) == k } ?: inputs.value.firstOrNull { isUsb(it) }
    fun output(k: String) = outputs.value.firstOrNull { k.isNotEmpty() && key(it) == k }

    fun label(d: AudioDeviceInfo) = when (d.type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> t("Microfone do telemóvel", "Phone mic") + when (d.address) { "bottom" -> t(" (baixo)", " (bottom)"); "back" -> t(" (trás)", " (back)"); else -> "" }
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> t("Altifalante", "Speaker")
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, 26 -> "Bluetooth · ${d.productName}"
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> t("Auricular com fio", "Wired headset")
        AudioDeviceInfo.TYPE_HDMI -> "HDMI"
        else -> "USB · ${d.productName.toString().removePrefix("USB-Audio - ")}"
    }
}

/** Captação a 48 kHz. Fica ativa com a câmara aberta, para se ver o nível antes de emitir. */
class Mic(private val ctx: Context, private val device: AudioDeviceInfo?, private val channels: Int, private val inner: MediaProjection? = null) {
    val usb = device != null && AudioDevices.isUsb(device)
    @Volatile var muted = false
    @Volatile var gainDb = 0
    @Volatile var level = 0f; private set
    @Volatile private var run = true
    @Volatile private var alive = true
    private var sender = 0L
    private var tap: (((FloatArray, Int, Int, Int) -> Unit))? = null
    private val rec = open()
    val ok get() = rec != null && alive
    val name = if (inner != null) t("Som do telemóvel", "Phone sound") else device?.let { AudioDevices.label(it) } ?: t("Microfone do telemóvel", "Phone mic")
    private val thread = rec?.let { r -> Thread({ loop(r) }, "mic").apply { start() } }

    /** Emissor NDI (0 = nenhum) e saída RTMP que recebem o som. */
    fun route(h: Long, t: (((FloatArray, Int, Int, Int) -> Unit))? = null) = synchronized(this) { sender = h; tap = t }

    @SuppressLint("MissingPermission")
    private fun open(): AudioRecord? {
        if (inner != null && Build.VERSION.SDK_INT >= 29) return try {
            // Som das outras apps. As que o proíbem (chamadas, streaming protegido) ficam em silêncio.
            val c = AudioPlaybackCaptureConfiguration.Builder(inner).addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME).addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
            AudioRecord.Builder().setAudioPlaybackCaptureConfig(c).setBufferSizeInBytes(32768)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build())
                .build().apply { startRecording() }
        } catch (e: Exception) { Log.w("NDI-AIO", "som interno: $e"); null }
        // Numa placa USB quer-se o sinal tal como chega, sem redução de ruído nem ganho automático.
        val raw = (ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager).getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        val sources = if (usb) listOfNotNull(MediaRecorder.AudioSource.UNPROCESSED.takeIf { raw }, MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.CAMCORDER)
            else listOf(MediaRecorder.AudioSource.CAMCORDER)
        for (src in sources) for (ch in listOf(AudioFormat.CHANNEL_IN_STEREO, AudioFormat.CHANNEL_IN_MONO)) try {
            val min = AudioRecord.getMinBufferSize(RATE, ch, AudioFormat.ENCODING_PCM_FLOAT)
            if (min <= 0) continue
            val r = AudioRecord(src, RATE, ch, AudioFormat.ENCODING_PCM_FLOAT, maxOf(min, 32768))
            if (r.state == AudioRecord.STATE_INITIALIZED) {
                if (device != null) r.preferredDevice = device
                r.startRecording()
                if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) return r
            }
            r.release()
        } catch (e: Exception) { Log.w("NDI-AIO", "mic: $e") }
        return null
    }

    private fun loop(r: AudioRecord) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        val ch = r.channelCount; val n = 960 // 20 ms
        val buf = FloatArray(n * ch); val out = FloatArray(n * 2)
        while (run) {
            val got = r.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
            if (got <= 0) { if (got < 0) break else continue }
            val gain = 10.0.pow(gainDb / 20.0).toFloat(); val f = got / ch
            var peak = 0f
            for (i in 0 until f) {
                val a = buf[i * ch]; val b = if (ch > 1) buf[i * ch + 1] else a
                val l = when (channels) { 2 -> b; 3 -> (a + b) / 2; else -> a }
                val q = when (channels) { 1 -> a; 3 -> l; else -> b }
                val x = if (muted) 0f else (l * gain).coerceIn(-1f, 1f); val y = if (muted) 0f else (q * gain).coerceIn(-1f, 1f)
                out[2 * i] = x; out[2 * i + 1] = y
                peak = maxOf(peak, abs(x), abs(y))
            }
            level = maxOf(peak, level * 0.85f)
            synchronized(this) { if (sender != 0L) Native.sendAudio(sender, out, f, 2, RATE); tap?.invoke(out, f, 2, RATE) }
        }
        alive = false
    }

    fun stop() { run = false; route(0); runCatching { rec?.stop() }; thread?.join(1000); rec?.release() }

    companion object { const val RATE = 48000 }
}
