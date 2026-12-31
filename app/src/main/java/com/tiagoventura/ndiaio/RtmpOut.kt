package com.tiagoventura.ndiaio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

enum class Phase { CONNECTING, LIVE, RETRY }
data class RtmpState(val phase: Phase = Phase.CONNECTING, val service: String = "", val mbps: Float = 0f, val error: String? = null, val dropped: Int = 0, val size: String = "")

/** Emissão RTMP: codifica H.264 e AAC, envia e volta a ligar sozinha se a rede falhar. */
class RtmpOut(private val r: Rtmp, private val target: RtmpTarget, val w: Int, val h: Int, private val fps: Int, private val changed: (RtmpState) -> Unit) {
    private class Pkt(val video: Boolean, val key: Boolean, val us: Long, val data: ByteArray)

    private val top = r.videoBps(h.coerceAtMost(w), fps)
    @Volatile private var rate = top
    private val q = ArrayDeque<Pkt>()
    private var waitKey = true
    private var dropped = 0
    @Volatile private var run = true
    @Volatile private var avc: ByteArray? = null
    private val sent = AtomicLong()
    private var state = RtmpState(service = r.service.label, size = "${w}×$h")
    val video: Encoder = Encoder("rtmp", false, w, h, fps, top, r.gop, { false }) { b, off, size, extra, key, us ->
        if (key && extra != null) avc = Flv.avcHeader(extra)
        val a = ByteArray(size); val d = b.duplicate(); d.limit(off + size); d.position(off); d.get(a)
        push(Pkt(true, key, us, Flv.avc(a, key)))
        true
    }
    private val aac = Aac()
    private val thread = Thread({ loop() }, "rtmp").apply { start() }

    /** Som em PCM, tal como vai para o NDI. */
    fun audio(pcm: FloatArray, n: Int, ch: Int, rate: Int) = aac.push(pcm, n, ch, rate)

    private fun push(p: Pkt) = synchronized(q) {
        if (p.video) {
            // Rede lenta: deita fora vídeo até ao próximo keyframe, em vez de acumular atraso.
            if (!waitKey && q.isNotEmpty() && p.us - q.peekFirst()!!.us > 3_000_000) { q.removeAll { it.video }; waitKey = true; dropped++; video.keyframe() }
            if (waitKey) { if (!p.key) return@synchronized; waitKey = false }
        } else if (q.size > 2000) return@synchronized
        q.add(p); (q as Object).notifyAll()
    }
    private fun set(f: (RtmpState) -> RtmpState) { state = f(state); if (run) changed(state) }
    private fun reset() = synchronized(q) { q.clear(); waitKey = true }

    private fun loop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY)
        var fails = 0
        while (run) {
            val c = RtmpClient(target)
            try {
                c.connect()
                if (!run) { c.close(); break }
                Log.i("NDI-AIO", "rtmp ligado a ${target.host} ${w}x$h ${rate / 1000} kbps")
                reset(); video.keyframe()
                set { it.copy(phase = Phase.LIVE, error = null) }
                fails = 0
                stream(c)
            } catch (e: Exception) {
                if (run) {
                    Log.w("NDI-AIO", "rtmp: ${c.stage} ${e.javaClass.simpleName} ${e.message?.replace(target.key, "…")}")
                    val m = describe(e)
                    set { it.copy(phase = Phase.RETRY, error = m, mbps = 0f) }
                }
            } finally { c.close() }
            // 2, 4, 6… até 15 segundos entre tentativas
            val until = System.nanoTime() + minOf(15, 2 * ++fails) * 1_000_000_000L
            while (run && System.nanoTime() < until) Thread.sleep(50)
        }
    }

    private fun stream(c: RtmpClient) {
        c.metadata(w, h, fps, rate / 1000, r.audioKbps)
        var base = -1L; var lastV = 0; var lastA = 0; var header: ByteArray? = null
        var bytes = 0L; var mark = System.nanoTime(); var good = mark
        while (run) {
            val p = synchronized(q) {
                if (q.isEmpty()) (q as Object).wait(200)
                q.poll()
            }
            val now = System.nanoTime()
            if (now - mark > 1_000_000_000) {
                val mbps = bytes * 8 / ((now - mark) / 1e9f) / 1e6f; bytes = 0; mark = now
                set { it.copy(mbps = mbps, dropped = dropped) }
                if (r.adaptive) {
                    val lag = synchronized(q) { if (q.size < 2) 0L else q.peekLast()!!.us - q.peekFirst()!!.us }
                    if (lag > 800_000) { if (rate > top / 5) { rate = maxOf(top / 5, rate * 3 / 4); video.bitrate(rate); Log.i("NDI-AIO", "rtmp débito -> ${rate / 1000} kbps") }; good = now }
                    else if (rate < top && now - good > 10_000_000_000) { rate = minOf(top, rate * 5 / 4); video.bitrate(rate); good = now }
                }
            }
            if (p == null) continue
            if (base < 0) {
                if (!p.video || !p.key) continue // começa sempre num keyframe
                base = p.us
                aac.config?.let { c.audio(0, Flv.aacHeader(it)) }
            }
            if (p.us < base) continue
            // Os tempos nunca andam para trás
            val ms = ((p.us - base) / 1000).toInt()
            if (p.video) {
                if (p.key && avc != null && !avc.contentEquals(header)) { header = avc; c.video(maxOf(ms, lastV), avc!!) }
                if (header == null) { base = -1; continue }
                lastV = maxOf(ms, lastV); c.video(lastV, p.data)
            } else { lastA = maxOf(ms, lastA); c.audio(lastA, p.data) }
            bytes += p.data.size; sent.addAndGet(p.data.size.toLong())
        }
    }

    fun stop() {
        run = false
        video.stop(); aac.stop()
        synchronized(q) { (q as Object).notifyAll() }
        thread.join(1500)
    }

    /** Som em AAC estéreo a 48 kHz. Sem som, envia silêncio: há serviços que recusam emissões sem faixa de áudio. */
    private inner class Aac {
        @Volatile var config: ByteArray? = null
        private val fifo = ArrayDeque<ShortArray>(); private var head = 0; private var held = 0
        private var pos = 0.0; private var pl = 0f; private var pr = 0f
        private val codec: MediaCodec
        private val th: Thread
        private val t0 = System.nanoTime()

        init {
            val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 2)
            f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            f.setInteger(MediaFormat.KEY_BIT_RATE, r.audioKbps * 1000); f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAME * 4)
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); codec.start()
            th = Thread({ try { work() } catch (e: Exception) { if (run) Log.w("NDI-AIO", "aac: $e") } }, "rtmp-aac").apply { start() }
        }

        fun push(pcm: FloatArray, n: Int, ch: Int, rate: Int) {
            if (!run || n <= 0 || ch <= 0) return
            fun s(v: Float) = (v.coerceIn(-1f, 1f) * 32767).toInt().toShort()
            val out: ShortArray
            if (rate == RATE) { out = ShortArray(n * 2); for (i in 0 until n) { out[2 * i] = s(pcm[i * ch]); out[2 * i + 1] = s(pcm[i * ch + (if (ch > 1) 1 else 0)]) } }
            else {
                // Vídeos a 44,1 kHz, por exemplo: interpolação linear para 48 kHz
                val step = rate.toDouble() / RATE; val tmp = ShortArray(((n + 2) / step).toInt() * 2 + 4); var k = 0
                while (pos < n) {
                    val i = pos.toInt(); val f = (pos - i).toFloat()
                    val al = if (i == 0) pl else pcm[(i - 1) * ch]; val ar = if (i == 0) pr else pcm[(i - 1) * ch + (if (ch > 1) 1 else 0)]
                    val bl = pcm[i * ch]; val br = pcm[i * ch + (if (ch > 1) 1 else 0)]
                    if (k + 1 < tmp.size) { tmp[k++] = s(al + (bl - al) * f); tmp[k++] = s(ar + (br - ar) * f) }
                    pos += step
                }
                pos -= n; pl = pcm[(n - 1) * ch]; pr = pcm[(n - 1) * ch + (if (ch > 1) 1 else 0)]
                out = tmp.copyOf(k)
            }
            synchronized(fifo) { if (held < RATE) { fifo.add(out); held += out.size / 2 } }
        }

        private fun take(d: ShortArray): Boolean = synchronized(fifo) {
            if (held < FRAME) return false
            var k = 0
            while (k < d.size) {
                val a = fifo.peek()!!; val n = minOf(d.size - k, a.size - head)
                System.arraycopy(a, head, d, k, n); k += n; head += n
                if (head == a.size) { fifo.poll(); head = 0 }
            }
            held -= FRAME
            true
        }

        private fun work() {
            val pcm = ShortArray(FRAME * 2); val zero = ShortArray(FRAME * 2); val info = MediaCodec.BufferInfo()
            var written = 0L; var drift = 0.0
            while (run) {
                val due = (System.nanoTime() - t0) * RATE / 1_000_000_000
                var block: ShortArray? = null
                if (take(pcm)) {
                    // Hora a que este bloco foi captado: agora, menos o que ainda está à espera. Se o contador do som se
                    // afastar dessa hora, acerta-se, para a imagem e o som nunca se desencontrarem.
                    block = pcm
                    val real = due - synchronized(fifo) { held } - FRAME; val err = real - written
                    drift += (err - drift) * 0.05
                    if (err > RATE * 15 / 100) { written = real; drift = 0.0 }
                    else if (drift > RATE * 4 / 100) { written += drift.toLong(); drift = 0.0 }
                    else if (drift < -RATE * 4 / 100) { block = null; drift += FRAME }
                } else if (due - written > RATE * 3 / 10) block = zero // sem som: silêncio
                else Thread.sleep(5)
                if (block != null) {
                    var i = -1; var tries = 0
                    while (run && i < 0 && tries++ < 15) { i = codec.dequeueInputBuffer(20_000); if (i < 0) drain(info) }
                    if (i >= 0) {
                        val b = codec.getInputBuffer(i)!!; b.clear(); b.order(java.nio.ByteOrder.nativeOrder()).asShortBuffer().put(block)
                        codec.queueInputBuffer(i, 0, FRAME * 4, t0 / 1000 + written * 1_000_000 / RATE, 0)
                        written += FRAME
                    }
                }
                drain(info)
            }
        }

        private fun drain(info: MediaCodec.BufferInfo) {
            while (true) {
                val o = codec.dequeueOutputBuffer(info, 0)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { codec.outputFormat.getByteBuffer("csd-0")?.let { x -> config = ByteArray(x.remaining()).also { x.duplicate().get(it) } }; continue }
                if (o < 0) break
                val x = codec.getOutputBuffer(o)!!
                if (info.size > 0) {
                    val a = ByteArray(info.size); x.position(info.offset); x.get(a)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) config = a
                    else push(Pkt(false, false, info.presentationTimeUs, Flv.aac(a)))
                }
                codec.releaseOutputBuffer(o, false)
            }
        }

        fun stop() { th.join(500); runCatching { codec.stop() }; codec.release() }
    }

    companion object {
        private const val RATE = 48000
        private const val FRAME = 1024

        fun describe(e: Exception): String = when {
            e is RtmpRefused && ("BadName" in "${e.message}" || "Rejected" in "${e.message}" || "nauthorized" in "${e.message}") -> t("O servidor recusou a emissão. Confirma a chave e se a emissão está criada.", "The server refused the stream. Check the key and that the live event exists.")
            e is RtmpRefused -> t("O servidor recusou a emissão", "The server refused the stream") + " (${"${e.message}".take(80)})"
            e is java.net.UnknownHostException -> t("Endereço não encontrado. Confirma o servidor e a internet.", "Address not found. Check the server and your internet.")
            e is javax.net.ssl.SSLException -> t("A ligação segura (RTMPS) falhou", "The secure connection (RTMPS) failed")
            e is java.net.ConnectException || e is java.net.SocketTimeoutException -> t("O servidor não responde", "The server is not responding")
            else -> t("A ligação caiu", "The connection dropped")
        }

        /** Liga, pede para publicar e desliga, sem enviar imagem. Devolve null se correu bem. */
        fun test(r: Rtmp): String? {
            val c = RtmpClient(r.target() ?: return badAddress())
            return try { c.connect(); null } catch (e: Exception) { describe(e) } finally { c.close() }
        }
        fun badAddress() = t("Falta o servidor ou a chave da emissão RTMP. Vai a Definições → Vídeo.", "The RTMP server or stream key is missing. Go to Settings → Video.")
    }
}
