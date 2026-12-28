package com.tiagoventura.ndiaio

import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

/** Codificador H.264/HEVC por hardware, com entrada por Surface e saída direta para o NDI. */
class Encoder(
    private val sender: Long, private val hevc: Boolean, private val low: Boolean,
    private val w: Int, private val h: Int, private val fps: Int, bitrate: Int,
) {
    val bytes = AtomicLong(); val frames = AtomicLong()
    val surface: Surface
    private val codec: MediaCodec
    private var extra: ByteArray? = null
    @Volatile private var run = true
    private val thread: Thread

    init {
        val mime = if (hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        fun format(tuned: Boolean) = MediaFormat.createVideoFormat(mime, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            if (tuned) {
                setInteger(MediaFormat.KEY_BITRATE_MODE, android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setInteger(MediaFormat.KEY_LATENCY, 1)
                setInteger(MediaFormat.KEY_PROFILE, if (hevc) CodecProfileLevel.HEVCProfileMain else CodecProfileLevel.AVCProfileHigh)
                setInteger(MediaFormat.KEY_COLOR_STANDARD, if (h >= 720 || w >= 720) MediaFormat.COLOR_STANDARD_BT709 else MediaFormat.COLOR_STANDARD_BT601_NTSC)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
        }
        var c = MediaCodec.createEncoderByType(mime)
        try { c.configure(format(true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE) }
        catch (e: Exception) {
            // Alguns codificadores recusam opções avançadas: repetir só com o essencial.
            Log.w("NDI-AIO", "encoder: $e"); c.release()
            c = MediaCodec.createEncoderByType(mime)
            try { c.configure(format(false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE) }
            catch (e2: Exception) { c.release(); throw e2 }
        }
        codec = c
        surface = c.createInputSurface()
        c.start()
        thread = Thread({ drain() }, "enc-${if (low) "proxy" else "main"}").apply { start() }
    }

    private fun drain() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY)
        val info = MediaCodec.BufferInfo()
        try {
            while (run) {
                if (Native.sendNeedsKeyframe(sender)) keyframe()
                val i = codec.dequeueOutputBuffer(info, 20_000)
                if (i < 0) continue
                val b: ByteBuffer? = codec.getOutputBuffer(i)
                if (b != null && info.size > 0) {
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        extra = ByteArray(info.size).also { b.position(info.offset); b.get(it) }
                    } else {
                        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        Native.sendCompressed(sender, b, info.offset, info.size, if (key) extra else null, hevc, low, key,
                            info.presentationTimeUs, w, h, fps * 1000, 1000)
                        bytes.addAndGet(info.size.toLong()); frames.incrementAndGet()
                    }
                }
                codec.releaseOutputBuffer(i, false)
            }
        } catch (e: IllegalStateException) { Log.w("NDI-AIO", "encoder drain: $e") }
    }

    private var lastKey = 0L
    private fun keyframe() {
        val now = System.nanoTime()
        if (now - lastKey < 250_000_000) return
        lastKey = now
        codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
    }

    fun stop() {
        run = false; thread.join(1000)
        runCatching { codec.stop() }; runCatching { codec.release() }; runCatching { surface.release() }
    }
}
