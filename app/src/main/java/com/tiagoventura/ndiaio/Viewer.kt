package com.tiagoventura.ndiaio

import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.opengl.EGLSurface
import android.opengl.GLES30.*
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class View(
    val playing: Boolean = false, val w: Int = 0, val h: Int = 0, val fps: Float = 0f, val nominal: Float = 0f, val codec: String = "",
    val connected: Boolean = false, val ptz: Boolean = false, val audio: String = "", val dropped: Long = 0, val error: String? = null,
)

/** Recebe e mostra uma fonte NDI. O vídeo SpeedHQ é aberto pela libndi; o H.264/HEVC (HX) pelo MediaCodec. */
class Viewer(private val src: Source, private val low: Boolean) {
    val state = MutableStateFlow(View())
    @Volatile var mute = false
    @Volatile var fill = false
    /** Saída de som escolhida (null = a que o Android estiver a usar, incluindo USB). */
    @Volatile var output: android.media.AudioDeviceInfo? = null
    @Volatile private var run = true
    private val jobs = ConcurrentLinkedQueue<() -> Unit>()

    private lateinit var egl: Egl
    private var win: EGLSurface? = null
    private var sw = 0; private var sh = 0
    private var recv = 0L
    private var hx = true
    private var audio: Audio? = null
    private var dec: Decoder? = null
    private lateinit var ext: Program
    private lateinit var unpack: Program
    private lateinit var rgb: Program
    private var raw = 0; private var rgbTex = 0; private var fbo = 0; private var fw = 0; private var fh = 0
    private var shown: (() -> Unit)? = null

    private val thread = Thread({
        try { loop() } catch (e: Throwable) { Log.e("NDI-AIO", "viewer", e); state.update { it.copy(error = e.message ?: "$e") } }
    }, "viewer").apply { start() }

    fun surface(s: Surface?, w: Int, h: Int) {
        val l = CountDownLatch(1)
        jobs += {
            egl.destroy(win); win = null; sw = w; sh = h
            if (s != null) { win = egl.window(s); win?.let { egl.current(it); egl.swapNoWait() }; shown?.invoke() }
            l.countDown()
        }
        if (thread.isAlive) l.await(1, TimeUnit.SECONDS)
    }
    fun resize(w: Int, h: Int) { jobs += { sw = w; sh = h; shown?.invoke() } }
    fun redraw() { jobs += { shown?.invoke() } }
    /** Executa um comando (tally, PTZ) com o recetor atual. */
    fun command(f: (Long) -> Unit) { jobs += { if (recv != 0L) f(recv) } }
    fun close() { run = false }

    private fun connect(compressed: Boolean) {
        audio?.stop(); audio = null
        if (recv != 0L) Native.recvDestroy(recv)
        hx = compressed
        recv = Native.recvCreate(src.name.toByteArray(), src.url, compressed, low)
        check(recv != 0L) { t("Não foi possível abrir a fonte", "Could not open the source") }
        audio = Audio(recv)
    }

    private fun loop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY)
        check(Ndi.acquire()) { Ndi.error ?: "NDI" }
        egl = Egl()
        try {
            ext = Program(Program.EXTERNAL); unpack = Program(Program.UNPACK); rgb = Program(Program.RGB)
            raw = texture(GL_TEXTURE_2D, false)
            val packet = ByteBuffer.allocateDirect(8 shl 20).order(ByteOrder.nativeOrder())
            val info = IntArray(9)
            // Primeiro pede vídeo comprimido; se a fonte for NDI normal, volta a ligar em modo descomprimido.
            connect(true)
            var frames = 0; var mark = SystemClock.elapsedRealtime(); var lastFrame = 0L; var tick = 0
            while (run) {
                while (true) (jobs.poll() ?: break)()
                val r = Native.recvVideo(recv, raw, packet, info, if (dec != null) 4 else 30)
                val now = SystemClock.elapsedRealtime()
                when (r) {
                    1, 2 -> {
                        if (dec != null) { dec?.stop(); dec = null }
                        convert(info[0], info[1], r == 1); frames++; lastFrame = now
                        meta(info, "NDI High Bandwidth")
                        shown = { present(info[0], info[1]) { rgb.draw(GL_TEXTURE_2D, rgbTex, Program.IDENTITY) } }
                        shown!!()
                    }
                    3, 4 -> {
                        val hevc = r == 4
                        var d = dec
                        if (d == null || d.hevc != hevc || d.w != info[0] || d.h != info[1]) {
                            d?.stop(); dec = null; d = null
                            if (info[6] == 1) {
                                egl.current(null)
                                d = Decoder(hevc, info[0], info[1], packet, info[7], info[8]); dec = d
                            } else if (tick % 20 == 0) Native.recvRequestKeyframe(recv)
                        }
                        d?.feed(packet, info[7])
                        lastFrame = now
                        meta(info, if (hevc) "NDI HX · HEVC" else "NDI HX · H.264")
                    }
                    5 -> { Log.i("NDI-AIO", "SpeedHQ: modo descomprimido"); connect(false) }
                }
                dec?.let { d ->
                    d.drain()
                    if (d.ready.getAndSet(0) > 0) {
                        egl.current(win); d.st.updateTexImage(); frames++
                        val m = FloatArray(16).also { d.st.getTransformMatrix(it) }
                        shown = { present(d.w, d.h) { ext.draw(OES_TARGET, d.tex, m) } }
                        shown!!()
                    }
                }
                tick++
                if (now - mark >= 1000) {
                    val fps = frames * 1000f / (now - mark); frames = 0; mark = now
                    val n = Native.recvConnections(recv)
                    state.update {
                        it.copy(fps = fps, connected = n > 0, playing = now - lastFrame < 2500 && lastFrame != 0L,
                            ptz = Native.ptzSupported(recv), dropped = Native.recvDropped(recv), audio = audio?.desc ?: "")
                    }
                    Log.i("NDI-AIO", "receção ${state.value}")
                }
            }
        } finally {
            audio?.stop(); dec?.stop()
            if (recv != 0L) Native.recvDestroy(recv)
            egl.destroy(win); egl.release()
            while (true) (jobs.poll() ?: break)
            Ndi.release()
        }
    }

    private fun meta(i: IntArray, codec: String) {
        val s = state.value; val f = i[2].toFloat() / i[3].coerceAtLeast(1)
        if (s.w != i[0] || s.h != i[1] || s.codec != codec || s.nominal != f || !s.playing)
            state.update { it.copy(w = i[0], h = i[1], codec = codec, nominal = f, playing = true, connected = true, error = null) }
    }

    /** UYVY/RGBA → textura RGB, para poder ampliar com filtro linear. */
    private fun convert(w: Int, h: Int, uyvy: Boolean) {
        egl.current(win)
        if (fw != w || fh != h) {
            if (rgbTex != 0) glDeleteTextures(1, intArrayOf(rgbTex), 0)
            rgbTex = texture(GL_TEXTURE_2D, true)
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, null)
            if (fbo == 0) { val f = IntArray(1); glGenFramebuffers(1, f, 0); fbo = f[0] }
            fw = w; fh = h
        }
        glBindFramebuffer(GL_FRAMEBUFFER, fbo)
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, rgbTex, 0)
        glViewport(0, 0, w, h)
        // A 1.ª linha do NDI é o topo; em OpenGL é o fundo.
        if (uyvy) unpack.draw(GL_TEXTURE_2D, raw, FLIP) { with(Program) { matrix(h); f("w", w.toFloat()) } }
        else rgb.draw(GL_TEXTURE_2D, raw, FLIP)
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
    }

    private fun present(w: Int, h: Int, draw: () -> Unit) {
        val s = win ?: return
        egl.current(s)
        glViewport(0, 0, sw, sh); glClearColor(0f, 0f, 0f, 1f); glClear(GL_COLOR_BUFFER_BIT)
        val k = if (fill) maxOf(sw.toFloat() / w, sh.toFloat() / h) else minOf(sw.toFloat() / w, sh.toFloat() / h)
        val vw = (w * k).toInt(); val vh = (h * k).toInt()
        glViewport((sw - vw) / 2, (sh - vh) / 2, vw, vh)
        draw(); egl.swap(s)
    }

    private companion object {
        val FLIP = FloatArray(16).also { android.opengl.Matrix.setIdentityM(it, 0); it[5] = -1f; it[13] = 1f }
    }

    /** Descodificador por hardware, criado na thread do visualizador. */
    private class Decoder(val hevc: Boolean, val w: Int, val h: Int, b: ByteBuffer, off: Int, extra: Int) {
        val tex = externalTexture()
        val ready = AtomicInteger()
        val st = SurfaceTexture(tex).apply { setOnFrameAvailableListener({ ready.incrementAndGet() }, Handler(Looper.getMainLooper())) }
        private val surface = Surface(st)
        private val info = MediaCodec.BufferInfo()
        private var pts = 0L
        private val codec: MediaCodec

        init {
            val mime = if (hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
            val f = MediaFormat.createVideoFormat(mime, w, h)
            f.setInteger(MediaFormat.KEY_PRIORITY, 0)
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 6 shl 20)
            if (extra > 0) f.setByteBuffer("csd-0", ByteBuffer.wrap(ByteArray(extra).also { b.position(off); b.get(it); b.position(0) }))
            codec = MediaCodec.createDecoderByType(mime)
            if (Build.VERSION.SDK_INT >= 30 && runCatching {
                    codec.codecInfo.getCapabilitiesForType(mime).isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
                }.getOrDefault(false)) f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            codec.configure(f, surface, null, 0)
            codec.start()
        }

        fun feed(b: ByteBuffer, size: Int) {
            val i = codec.dequeueInputBuffer(20_000)
            if (i < 0) return
            val d = codec.getInputBuffer(i)!!
            d.clear(); b.limit(size).position(0)
            if (size <= d.capacity()) d.put(b)
            b.clear()
            pts = maxOf(pts + 1, System.nanoTime() / 1000)
            codec.queueInputBuffer(i, 0, if (size <= d.capacity()) size else 0, pts, 0)
        }

        fun drain() {
            var last = -1
            while (true) {
                val i = codec.dequeueOutputBuffer(info, 0)
                if (i >= 0) { if (last >= 0) codec.releaseOutputBuffer(last, false); last = i }
                else if (i == MediaCodec.INFO_TRY_AGAIN_LATER) break
            }
            if (last >= 0) codec.releaseOutputBuffer(last, true)
        }

        fun stop() {
            runCatching { codec.stop() }; codec.release(); surface.release(); st.release()
            glDeleteTextures(1, intArrayOf(tex), 0)
        }
    }

    /** Som em estéreo com pouca memória intermédia. O AAC das câmaras HX passa pelo MediaCodec. */
    private inner class Audio(private val h: Long) {
        @Volatile private var on = true
        @Volatile var desc = ""
        private var track: AudioTrack? = null
        private var rate = 0
        private var dest: android.media.AudioDeviceInfo? = null
        private var aac: MediaCodec? = null
        private val bi = MediaCodec.BufferInfo()
        private val th = Thread({ runCatching { loop() }.onFailure { Log.w("NDI-AIO", "som: $it") } }, "viewer-audio").apply { start() }

        private fun out(r: Int): AudioTrack? {
            if (track != null && rate == r) return track
            track?.release(); rate = r
            val min = AudioTrack.getMinBufferSize(r, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
            track = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(r).setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                    .setBufferSizeInBytes(maxOf(min, r / 10 * 8)) // 100 ms
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY).build().apply { play() }
            }.getOrNull()
            return track
        }

        private fun play(pcm: FloatArray, n: Int, r: Int) {
            if (mute) pcm.fill(0f, 0, n * 2)
            val fresh = rate != r || track == null
            val tr = out(r) ?: return
            if (fresh || dest?.id != output?.id) { dest = output; tr.preferredDevice = dest }
            tr.write(pcm, 0, n * 2, AudioTrack.WRITE_NON_BLOCKING)
        }

        private fun loop() {
            val pcm = FloatArray(1 shl 16); val info = IntArray(5)
            val b = ByteBuffer.allocateDirect(1 shl 18).order(ByteOrder.nativeOrder())
            while (on) {
                val n = Native.recvAudio(h, pcm, b, info, 50)
                if (n > 0) { desc = "${info[0] / 1000} kHz · ${info[1]} ch"; play(pcm, n, info[0]) }
                else if (n == -1) { desc = "AAC · ${info[0] / 1000} kHz · ${info[1]} ch"; decode(b, info, pcm) }
            }
            track?.release(); runCatching { aac?.stop() }; aac?.release()
        }

        private fun decode(b: ByteBuffer, i: IntArray, pcm: FloatArray) {
            val c = aac ?: run {
                if (i[4] <= 0) return
                val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, i[0], i[1])
                f.setByteBuffer("csd-0", ByteBuffer.wrap(ByteArray(i[4]).also { b.position(i[3]); b.get(it); b.clear() }))
                MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply { configure(f, null, null, 0); start() }.also { aac = it }
            }
            val x = c.dequeueInputBuffer(10_000)
            if (x >= 0) {
                val d = c.getInputBuffer(x)!!; d.clear(); b.limit(i[3]).position(0); d.put(b); b.clear()
                c.queueInputBuffer(x, 0, i[3], System.nanoTime() / 1000, 0)
            }
            while (true) {
                val o = c.dequeueOutputBuffer(bi, 0)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
                if (o < 0) break
                val ch = c.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT); val sr = c.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                val s = c.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder()).asShortBuffer(); val n = minOf(bi.size / 2 / ch, pcm.size / 2)
                for (k in 0 until n) { pcm[2 * k] = s[k * ch] / 32768f; pcm[2 * k + 1] = s[k * ch + (if (ch > 1) 1 else 0)] / 32768f }
                c.releaseOutputBuffer(o, false); play(pcm, n, sr)
            }
        }

        fun stop() { on = false; th.join(1000) }
    }
}
