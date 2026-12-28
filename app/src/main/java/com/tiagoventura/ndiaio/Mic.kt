package com.tiagoventura.ndiaio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import kotlin.math.abs
import kotlin.math.pow

/** Captação do microfone a 48 kHz para a fonte NDI. */
class Mic(private val ctx: Context, private val sender: Long, private val s: Settings) {
    @Volatile var muted = false
    @Volatile var level = 0f; private set
    @Volatile private var run = true
    private val rec = open()
    val ok get() = rec != null
    private val thread = rec?.let { r -> Thread({ loop(r) }, "mic").apply { start() } }

    @SuppressLint("MissingPermission")
    private fun open(): AudioRecord? {
        for (ch in if (s.stereo) listOf(AudioFormat.CHANNEL_IN_STEREO, AudioFormat.CHANNEL_IN_MONO) else listOf(AudioFormat.CHANNEL_IN_MONO)) try {
            val min = AudioRecord.getMinBufferSize(RATE, ch, AudioFormat.ENCODING_PCM_FLOAT)
            if (min <= 0) continue
            val r = AudioRecord(MediaRecorder.AudioSource.CAMCORDER, RATE, ch, AudioFormat.ENCODING_PCM_FLOAT, maxOf(min, 32768))
            if (r.state == AudioRecord.STATE_INITIALIZED) {
                inputs(ctx).firstOrNull { it.id == s.micId }?.let { r.preferredDevice = it }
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
        val buf = FloatArray(n * ch); val gain = 10.0.pow(s.gainDb / 20.0).toFloat()
        while (run) {
            val got = r.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
            if (got <= 0) { if (got < 0) break else continue }
            var peak = 0f
            for (i in 0 until got) {
                val v = if (muted) 0f else (buf[i] * gain).coerceIn(-1f, 1f)
                buf[i] = v; if (abs(v) > peak) peak = abs(v)
            }
            level = maxOf(peak, level * 0.85f)
            Native.sendAudio(sender, buf, got / ch, ch, RATE)
        }
    }

    fun stop() { run = false; thread?.join(500); runCatching { rec?.stop() }; rec?.release() }

    companion object {
        const val RATE = 48000
        fun inputs(c: Context): List<AudioDeviceInfo> =
            (c.getSystemService(Context.AUDIO_SERVICE) as AudioManager).getDevices(AudioManager.GET_DEVICES_INPUTS)
                .filter { it.type in listOf(AudioDeviceInfo.TYPE_BUILTIN_MIC, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET,
                    AudioDeviceInfo.TYPE_USB_ACCESSORY, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_LINE_ANALOG) }
        fun label(d: AudioDeviceInfo) = when (d.type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> t("Microfone interno", "Built-in mic") + (d.address.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth · ${d.productName}"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> t("Auricular com fio", "Wired headset")
            else -> "USB · ${d.productName}"
        }
    }
}
