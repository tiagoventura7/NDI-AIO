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

/**
 * Codificador H.264/HEVC por hardware, com entrada por Surface. Cada pacote sai por [sink] (buffer, posição, tamanho,
 * SPS/PPS nos keyframes, keyframe, tempo em µs), que devolve false se precisar de uma cópia do buffer.
 */
class Encoder(
    private val tag: String, private val hevc: Boolean, private val w: Int, private val h: Int, private val fps: Int, bitrate: Int,
    private val gop: Int, private val wantsKey: () -> Boolean,
    private val sink: (ByteBuffer, Int, Int, ByteArray?, Boolean, Long) -> Boolean,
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
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, gop)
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
        thread = Thread({ drain() }, "enc-$tag").apply { start() }
    }

    private fun drain() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY)
        val info = MediaCodec.BufferInfo()
        try {
            while (run) {
                // Há codificadores que ignoram o intervalo pedido: sem keyframes regulares, quem se liga a meio não vê nada.
                if (wantsKey() || keyAt != 0L && System.nanoTime() - keyAt > gop * 1_200_000_000L) keyframe()
                val i = codec.dequeueOutputBuffer(info, 20_000)
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    // SPS/PPS (e VPS) também vêm no formato; nem todos os codificadores os enviam num pacote à parte.
                    val f = codec.outputFormat
                    val all = listOf("csd-0", "csd-1").mapNotNull { k -> if (f.containsKey(k)) f.getByteBuffer(k) else null }
                        .map { x -> ByteArray(x.remaining()).also { x.duplicate().get(it) } }
                    if (all.isNotEmpty()) extra = all.reduce { a, x -> a + x }
                }
                if (i < 0) continue
                val b: ByteBuffer? = codec.getOutputBuffer(i)
                if (b != null && info.size > 0) {
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        extra = ByteArray(info.size).also { b.position(info.offset); b.get(it) }
                    } else {
                        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0 || isKey(b, info.offset, info.size)
                        if (seen++ < 3) Log.i("NDI-AIO", "pacote $tag ${codec.name} key=$key size=${info.size} extra=${extra?.size}")
                        if (key) keyAt = System.nanoTime()
                        fun send(x: ByteBuffer, at: Int) = sink(x, at, info.size, if (key) extra else null, key, info.presentationTimeUs)
                        if (copying || !send(b, info.offset)) {
                            if (!copying) Log.i("NDI-AIO", "buffer do codificador sem acesso direto: a copiar")
                            copying = true
                            if ((scratch?.capacity() ?: 0) < info.size) scratch = ByteBuffer.allocateDirect(info.size * 2)
                            val d = scratch!!
                            d.clear(); b.limit(info.offset + info.size).position(info.offset); d.put(b)
                            send(d, 0)
                        }
                        bytes.addAndGet(info.size.toLong()); frames.incrementAndGet()
                    }
                }
                codec.releaseOutputBuffer(i, false)
            }
        } catch (e: IllegalStateException) { Log.w("NDI-AIO", "encoder drain: $e") }
    }

    private var seen = 0
    private var copying = false
    private var scratch: ByteBuffer? = null
    /** Procura uma fatia IDR nos primeiros NAL, para o caso de o codificador não assinalar o keyframe. */
    private fun isKey(b: ByteBuffer, off: Int, size: Int): Boolean {
        for (i in off until off + minOf(size, 512) - 4) if (b.get(i).toInt() == 0 && b.get(i + 1).toInt() == 0 && b.get(i + 2).toInt() == 1) {
            val x = b.get(i + 3).toInt()
            if (hevc) { if (x shr 1 and 63 in 16..21) return true } else if (x and 31 == 5) return true
        }
        return false
    }

    private var lastKey = 0L
    private var keyAt = 0L
    /** Muda o débito em andamento. */
    fun bitrate(bps: Int) { runCatching { codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps) }) } }

    fun keyframe() {
        val now = System.nanoTime()
        if (now - lastKey < 250_000_000) return
        lastKey = now
        runCatching { codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
    }

    fun stop() {
        run = false; thread.join(1000)
        runCatching { codec.stop() }; runCatching { codec.release() }; runCatching { surface.release() }
    }
}
