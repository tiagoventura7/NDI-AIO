package com.tiagoventura.ndiaio

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player as P
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import kotlin.math.abs

data class Clip(val uri: Uri, val name: String)
data class Playing(val clips: List<Clip> = emptyList(), val index: Int = 0, val playing: Boolean = false, val pos: Long = 0, val dur: Long = 0,
    val w: Int = 0, val h: Int = 0, val error: String? = null)

/** Leitor de vídeos do telemóvel. A imagem vai para o Engine e o som, em sincronia, para o NDI. */
@OptIn(UnstableApi::class)
object Player {
    val state = MutableStateFlow(Playing())
    /** Silencia só o altifalante do telemóvel; o NDI continua com som. */
    val quiet = MutableStateFlow(false)
    @Volatile var level = 0f; private set
    private lateinit var ctx: Context
    private var exo: ExoPlayer? = null
    private val tap = Tap()

    fun init(c: Context) { ctx = c }
    fun route(h: Long, t: (((FloatArray, Int, Int, Int) -> Unit))? = null) = tap.route(h, t)

    private fun player(): ExoPlayer = exo ?: ExoPlayer.Builder(ctx, object : DefaultRenderersFactory(ctx) {
        override fun buildAudioSink(c: Context, float: Boolean, params: Boolean): AudioSink? = super.buildAudioSink(c, float, params)?.let { Sink(it) }
    }).build().also { p ->
        exo = p
        p.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        p.setVideoSurface(Engine.videoSurface())
        p.repeatMode = if (Store.now.loop) P.REPEAT_MODE_ALL else P.REPEAT_MODE_OFF
        p.addListener(object : P.Listener {
            override fun onEvents(x: P, e: P.Events) = refresh()
            override fun onVideoSizeChanged(v: VideoSize) {
                val w = (v.width * v.pixelWidthHeightRatio).toInt()
                if (w > 0) { Engine.videoSize(w, v.height); state.update { it.copy(w = w, h = v.height) } }
            }
            override fun onPlayerError(e: PlaybackException) {
                android.util.Log.w("NDI-AIO", "vídeo: ${e.errorCodeName}")
                state.update { it.copy(error = t("Não foi possível reproduzir este vídeo", "Could not play this video") + " (${e.errorCodeName})") }
            }
        })
    }

    fun refresh() {
        val p = exo ?: return
        state.update { it.copy(index = p.currentMediaItemIndex, playing = p.isPlaying, pos = p.currentPosition.coerceAtLeast(0), dur = p.duration.takeIf { d -> d != C.TIME_UNSET } ?: 0) }
    }

    fun add(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val p = player(); val first = state.value.clips.isEmpty()
        val clips = uris.map { Clip(it, name(it)) }
        state.update { it.copy(clips = it.clips + clips, error = null) }
        p.addMediaItems(uris.map { MediaItem.fromUri(it) })
        if (first) { p.prepare(); p.play() }
    }
    private fun name(u: Uri) = runCatching {
        ctx.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull() ?: u.lastPathSegment ?: "?"

    fun remove(i: Int) { val p = exo ?: return; p.removeMediaItem(i); state.update { it.copy(clips = it.clips.filterIndexed { k, _ -> k != i }) }; refresh() }
    private fun ready() { val p = player(); state.update { it.copy(error = null) }; if (p.playbackState == P.STATE_IDLE) p.prepare() }
    fun toggle() { val p = player(); ready(); if (p.isPlaying) p.pause() else { if (p.playbackState == P.STATE_ENDED) p.seekToDefaultPosition(0); p.play() } }
    fun pause() { exo?.pause() }
    fun open(i: Int) { val p = player(); p.seekToDefaultPosition(i); ready(); p.play() }
    fun next() { exo?.seekToNextMediaItem(); ready() }
    fun previous() { exo?.seekToPrevious(); ready() }
    fun seek(ms: Long) { exo?.seekTo(ms); refresh() }
    fun loop(on: Boolean) { Store.edit { it.copy(loop = on) }; exo?.repeatMode = if (on) P.REPEAT_MODE_ALL else P.REPEAT_MODE_OFF }
    fun quiet(on: Boolean) { quiet.value = on; exo?.volume = if (on) 0f else 1f }

    /** Copia o som que vai para o altifalante, com a hora a que cada bloco deve ser ouvido. */
    private class Sink(s: AudioSink) : ForwardingAudioSink(s) {
        private var rate = 48000; private var ch = 2; private var enc = C.ENCODING_PCM_16BIT
        private var cur = Long.MIN_VALUE; private var start = 0
        override fun configure(f: Format, size: Int, map: IntArray?) {
            rate = f.sampleRate; ch = f.channelCount; enc = f.pcmEncoding
            super.configure(f, size, map)
        }
        override fun handleBuffer(b: ByteBuffer, pts: Long, n: Int): Boolean {
            if (pts != cur) { cur = pts; start = b.position() }
            val from = b.position(); val copy = b.duplicate().order(ByteOrder.nativeOrder())
            val done = super.handleBuffer(b, pts, n)
            val bytes = b.position() - from
            val size = if (enc == C.ENCODING_PCM_FLOAT) 4 else 2
            if (bytes > 0 && ch > 0 && (enc == C.ENCODING_PCM_16BIT || enc == C.ENCODING_PCM_FLOAT)) {
                val pcm = FloatArray(bytes / size)
                for (i in pcm.indices) pcm[i] = if (size == 4) copy.getFloat(from + i * 4) else copy.getShort(from + i * 2) / 32768f
                tap.put(Tap.Block(pts + (from - start).toLong() / size / ch * 1_000_000 / rate, pcm, ch, rate))
            }
            if (done) cur = Long.MIN_VALUE
            return done
        }
        override fun getCurrentPositionUs(ended: Boolean): Long = super.getCurrentPositionUs(ended).also { if (it != AudioSink.CURRENT_POSITION_NOT_SET) tap.at(it) }
        override fun play() { tap.running = true; super.play() }
        override fun pause() { tap.running = false; super.pause() }
        override fun flush() { tap.clear(); cur = Long.MIN_VALUE; super.flush() }
    }

    /** Fila que entrega cada bloco ao NDI no momento em que ele é ouvido. */
    private class Tap {
        class Block(val pts: Long, val pcm: FloatArray, val ch: Int, val rate: Int)
        private val q = ArrayDeque<Block>()
        private var pos = Long.MIN_VALUE; private var posAt = 0L; private var sender = 0L; private var more: (((FloatArray, Int, Int, Int) -> Unit))? = null
        @Volatile var running = false
        init { Thread({ loop() }, "video-audio").apply { isDaemon = true; priority = Thread.MAX_PRIORITY }.start() }

        @Synchronized fun put(b: Block) { if (q.size > 400) q.poll(); q.add(b) }
        @Synchronized fun at(us: Long) { pos = us; posAt = System.nanoTime() }
        @Synchronized fun clear() { q.clear(); pos = Long.MIN_VALUE }
        @Synchronized fun route(h: Long, t: (((FloatArray, Int, Int, Int) -> Unit))?) { sender = h; more = t }

        @Synchronized private fun step() {
            if (running && pos != Long.MIN_VALUE) {
                val now = pos + ((System.nanoTime() - posAt) / 1000).coerceAtMost(100_000)
                while (true) {
                    val b = q.peek() ?: break
                    if (b.pts > now) break
                    q.poll()
                    var peak = 0f; for (v in b.pcm) if (abs(v) > peak) peak = abs(v)
                    level = maxOf(peak, level * .8f)
                    if (sender != 0L) Native.sendAudio(sender, b.pcm, b.pcm.size / b.ch, b.ch, b.rate)
                    more?.invoke(b.pcm, b.pcm.size / b.ch, b.ch, b.rate)
                }
            } else level = 0f
        }
        private fun loop() { while (true) { step(); Thread.sleep(5) } }
    }
}
