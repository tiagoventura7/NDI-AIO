package com.tiagoventura.ndiaio

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Random
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** O servidor respondeu, mas recusou a emissão (chave errada, canal já em uso…). */
class RtmpRefused(message: String) : IOException(message)

data class RtmpTarget(val tls: Boolean, val host: String, val port: Int, val app: String, val key: String) {
    val tcUrl get() = "${if (tls) "rtmps" else "rtmp"}://$host${if (port == (if (tls) 443 else 1935)) "" else ":$port"}/$app"

    companion object {
        /** Aceita o endereço e a chave em separado, ou tudo junto no endereço. */
        fun parse(address: String, streamKey: String): RtmpTarget? {
            val a = address.trim(); val tls = a.startsWith("rtmps://", true)
            if (!tls && !a.startsWith("rtmp://", true)) return null
            val rest = a.substringAfter("://"); val hostPort = rest.substringBefore('/')
            var path = rest.substringAfter('/', "").trimEnd('/')
            var key = streamKey.trim().trimStart('/')
            if (key.isEmpty()) {
                val cut = path.substringBefore('?').lastIndexOf('/')
                if (cut <= 0) return null
                key = path.substring(cut + 1); path = path.substring(0, cut)
            }
            val v6 = hostPort.startsWith("[")
            val host = if (v6) hostPort.substringAfter('[').substringBefore(']') else hostPort.substringBefore(':')
            val portText = if (v6) hostPort.substringAfter(']').removePrefix(":") else hostPort.substringAfter(':', "")
            val port = if (portText.isEmpty()) (if (tls) 443 else 1935) else portText.toIntOrNull() ?: return null
            if (host.isEmpty() || path.isEmpty() || key.isEmpty() || port !in 1..65535) return null
            return RtmpTarget(tls, host, port, path, key)
        }
    }
}

/** Cliente RTMP/RTMPS mínimo, só para publicar H.264 + AAC. Sem dependências do Android. */
class RtmpClient(private val target: RtmpTarget) {
    private lateinit var socket: Socket
    private lateinit var input: DataInputStream
    private lateinit var output: BufferedOutputStream
    private val replies = LinkedBlockingQueue<List<Any?>>()
    @Volatile private var broken: IOException? = null
    @Volatile private var closed = false
    private var stream = 0
    /** Até onde chegou a ligação, para explicar as falhas. */
    var stage = "tcp"; private set

    fun connect(timeout: Int = 10_000) {
        val raw = Socket()
        socket = raw
        raw.tcpNoDelay = true; raw.sendBufferSize = 256 * 1024
        raw.connect(InetSocketAddress(target.host, target.port), timeout)
        raw.soTimeout = timeout
        if (target.tls) {
            val s = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, target.host, target.port, true) as SSLSocket
            // Um SSLSocket simples não confirma o nome do servidor: é preciso pedi-lo.
            s.sslParameters = s.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            stage = "tls"; s.startHandshake(); socket = s
        }
        input = DataInputStream(BufferedInputStream(socket.getInputStream()))
        output = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)
        stage = "handshake"; handshake()
        socket.soTimeout = 0
        Thread({ read() }, "rtmp-read").apply { isDaemon = true }.start()

        stage = "connect"
        control(1, OUT_CHUNK)
        command(3, 0, "connect", 1.0, linkedMapOf("app" to target.app, "type" to "nonprivate", "flashVer" to "FMLE/3.0 (compatible; NDI-AIO)", "tcUrl" to target.tcUrl))
        result(1.0, timeout)
        command(3, 0, "releaseStream", 2.0, null, target.key)
        command(3, 0, "FCPublish", 3.0, null, target.key)
        command(3, 0, "createStream", 4.0, null)
        stream = (result(4.0, timeout).getOrNull(3) as? Double)?.toInt() ?: throw IOException("createStream")
        stage = "publish"
        command(4, stream, "publish", 5.0, null, target.key, "live")
        val end = System.nanoTime() + timeout * 1_000_000L
        while (true) {
            // Vários serviços, com uma chave errada, limitam-se a fechar a ligação neste ponto.
            val r = try { next(end) } catch (e: IOException) { throw if (broken != null && e !is RtmpRefused) RtmpRefused("NetStream.Publish.Rejected (ligação fechada)") else e }
            if (r[0] == "onStatus") {
                val info = r.getOrNull(3) as? Map<*, *>; val code = "${info?.get("code")}"
                if (code == "NetStream.Publish.Start") { stage = "live"; break }
                if (info?.get("level") == "error") throw RtmpRefused("$code ${info["description"] ?: ""}".trim())
            }
        }
    }

    private fun handshake() {
        val c1 = ByteArray(1536); Random().nextBytes(c1); for (i in 0 until 8) c1[i] = 0
        output.write(3); output.write(c1); output.flush()
        if (input.readUnsignedByte() != 3) throw IOException("RTMP?")
        val s1 = ByteArray(1536); input.readFully(s1)
        output.write(s1); output.flush()
        input.readFully(ByteArray(1536))
    }

    private fun next(end: Long): List<Any?> {
        while (true) {
            broken?.let { throw it }
            val left = (end - System.nanoTime()) / 1_000_000
            if (left <= 0) throw IOException("timeout")
            return replies.poll(minOf(left, 200), TimeUnit.MILLISECONDS) ?: continue
        }
    }

    private fun result(id: Double, timeout: Int): List<Any?> {
        val end = System.nanoTime() + timeout * 1_000_000L
        while (true) {
            val r = next(end)
            if (r.getOrNull(1) != id) continue
            if (r[0] == "_result") return r
            if (r[0] == "_error") {
                val i = r.getOrNull(3) as? Map<*, *>
                throw RtmpRefused("${i?.get("code") ?: "_error"} ${i?.get("description") ?: ""}".trim())
            }
        }
    }

    // ---- Envio ----

    fun metadata(w: Int, h: Int, fps: Int, videoKbps: Int, audioKbps: Int) {
        val b = Amf(); b.put("@setDataFrame"); b.put("onMetaData")
        b.array(linkedMapOf("width" to w.toDouble(), "height" to h.toDouble(), "framerate" to fps.toDouble(), "videocodecid" to 7.0, "videodatarate" to videoKbps.toDouble(),
            "audiocodecid" to 10.0, "audiodatarate" to audioKbps.toDouble(), "audiosamplerate" to 48000.0, "audiosamplesize" to 16.0, "stereo" to true, "encoder" to "NDI-AIO"))
        message(4, 18, stream, 0, b.bytes())
    }
    fun video(ms: Int, body: ByteArray) = message(6, 9, stream, ms, body)
    fun audio(ms: Int, body: ByteArray) = message(5, 8, stream, ms, body)

    private fun command(csid: Int, sid: Int, name: String, id: Double, vararg args: Any?) {
        val b = Amf(); b.put(name); b.put(id); args.forEach { b.put(it) }
        message(csid, 20, sid, 0, b.bytes())
    }
    private fun control(type: Int, v: Int) = message(2, type, 0, 0, byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte()))

    private fun message(csid: Int, type: Int, sid: Int, ms: Int, body: ByteArray) {
        broken?.let { throw it }
        synchronized(output) {
            val long = ms >= 0xFFFFFF || ms < 0
            output.write(csid)
            u24(if (long) 0xFFFFFF else ms); u24(body.size); output.write(type)
            for (s in 0..24 step 8) output.write(sid ushr s) // little-endian
            if (long) u32(ms)
            var at = 0
            while (true) {
                val n = minOf(OUT_CHUNK, body.size - at)
                output.write(body, at, n); at += n
                if (at >= body.size) break
                output.write(0xC0 or csid)
                if (long) u32(ms) // acima de 4 h 39 min o tempo repete-se em cada fragmento
            }
            output.flush()
        }
    }
    private fun u24(v: Int) { output.write(v ushr 16); output.write(v ushr 8); output.write(v) }
    private fun u32(v: Int) { output.write(v ushr 24); output.write(v ushr 16); output.write(v ushr 8); output.write(v) }

    // ---- Receção ----

    private class Chunk { var ts = 0; var len = 0; var type = 0; var ext = false; var data = ByteArray(0); var at = 0 }

    private fun read() {
        val streams = HashMap<Int, Chunk>(); var size = 128
        try {
            while (!closed) {
                val b = input.readUnsignedByte(); val fmt = b shr 6
                val cs = when (val c = b and 63) { 0 -> 64 + input.readUnsignedByte(); 1 -> 64 + input.readUnsignedByte() + input.readUnsignedByte() * 256; else -> c }
                val c = streams.getOrPut(cs) { Chunk() }
                if (fmt < 3) { c.ts = r24(); c.ext = c.ts == 0xFFFFFF }
                if (fmt < 2) { c.len = r24(); c.type = input.readUnsignedByte() }
                if (fmt == 0) input.readInt()
                if (c.ext) input.readInt()
                if (c.at == 0) { if (c.len > 1 shl 20) throw IOException("RTMP"); c.data = ByteArray(c.len) }
                val n = minOf(size, c.len - c.at)
                input.readFully(c.data, c.at, n); c.at += n
                if (c.at < c.len) continue
                c.at = 0; val d = c.data
                when (c.type) {
                    1 -> if (d.size >= 4) size = i32(d, 0).coerceIn(1, 1 shl 24)
                    4 -> if (d.size >= 6 && d[1].toInt() == 6) message(2, 4, 0, 0, byteArrayOf(0, 7, d[2], d[3], d[4], d[5])) // ping → pong
                    20 -> {
                        val r = AmfReader(d).all()
                        if (stream != 0 && r.firstOrNull() == "onStatus" && (r.getOrNull(3) as? Map<*, *>)?.get("level") == "error" && replies.isEmpty())
                            broken = RtmpRefused("${(r[3] as Map<*, *>)["code"]}")
                        if (replies.size < 50) replies.add(r)
                    }
                }
            }
        } catch (e: Exception) { if (!closed && broken == null) broken = e as? IOException ?: IOException("RTMP: $e") }
    }
    private fun r24() = (input.readUnsignedByte() shl 16) or (input.readUnsignedByte() shl 8) or input.readUnsignedByte()
    private fun i32(d: ByteArray, i: Int) = (d[i].toInt() and 255 shl 24) or (d[i + 1].toInt() and 255 shl 16) or (d[i + 2].toInt() and 255 shl 8) or (d[i + 3].toInt() and 255)

    fun close() {
        if (closed) return
        // A despedida não pode ficar presa numa ligação morta.
        if (broken == null && stream != 0) {
            val t = Thread({ runCatching { command(3, 0, "FCUnpublish", 6.0, null, target.key); command(3, 0, "deleteStream", 7.0, null, stream.toDouble()) } }, "rtmp-bye")
            t.isDaemon = true; t.start(); t.join(500)
        }
        closed = true
        runCatching { socket.close() }
    }

    private companion object { const val OUT_CHUNK = 4096 }
}

/** Escrita AMF0, o formato das mensagens de comando do RTMP. */
private class Amf {
    private val o = ByteArrayOutputStream()
    fun bytes(): ByteArray = o.toByteArray()
    private fun key(s: String) { val b = s.toByteArray(); o.write(b.size shr 8); o.write(b.size); o.write(b, 0, b.size) }
    fun put(v: Any?) {
        when (v) {
            null -> o.write(5)
            is String -> { o.write(2); key(v) }
            is Boolean -> { o.write(1); o.write(if (v) 1 else 0) }
            is Double -> { o.write(0); val l = v.toRawBits(); for (s in 56 downTo 0 step 8) o.write((l ushr s).toInt()) }
            is Map<*, *> -> { o.write(3); pairs(v) }
        }
    }
    fun array(m: Map<String, Any>) { o.write(8); for (s in 24 downTo 0 step 8) o.write(m.size ushr s); pairs(m) }
    private fun pairs(m: Map<*, *>) { m.forEach { (k, x) -> key("$k"); put(x) }; o.write(0); o.write(0); o.write(9) }
}

private class AmfReader(private val d: ByteArray) {
    private var p = 0
    fun all(): List<Any?> { val r = ArrayList<Any?>(); try { while (p < d.size) r.add(value(0)) } catch (_: Exception) {}; return r }
    private fun u8() = d[p++].toInt() and 255
    private fun str(n: Int): String { val s = String(d, p, n); p += n; return s }
    private fun value(depth: Int): Any? {
        if (depth > 8) throw IOException("AMF")
        return when (val t = u8()) {
            0 -> { var l = 0L; repeat(8) { l = l shl 8 or u8().toLong() }; Double.fromBits(l) }
            1 -> u8() != 0
            2 -> str(u8() shl 8 or u8())
            3, 8 -> {
                if (t == 8) p += 4
                val m = LinkedHashMap<String, Any?>()
                while (true) { val k = str(u8() shl 8 or u8()); if (k.isEmpty() && d[p].toInt() == 9) { p++; break }; m[k] = value(depth + 1) }
                m
            }
            10 -> { val n = (u8() shl 24) or (u8() shl 16) or (u8() shl 8) or u8(); List(n.coerceIn(0, 1000)) { value(depth + 1) } }
            5, 6 -> null
            else -> throw IOException("AMF $t")
        }
    }
}

/** Conversões de H.264 (Annex B) e AAC para o formato FLV usado pelo RTMP. */
object Flv {
    /** Posições (início, fim) de cada NAL, sem os códigos de início. */
    fun nals(b: ByteArray): List<IntRange> {
        val r = ArrayList<IntRange>(); var start = -1; var i = 0
        while (i + 2 < b.size) {
            if (b[i + 2] > 1) { i += 3; continue }
            if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) {
                if (start >= 0) r.add(start until trim(b, start, i))
                start = i + 3; i += 3
            } else i++
        }
        if (start in 0 until b.size) r.add(start until trim(b, start, b.size))
        return r.filter { !it.isEmpty() }
    }
    private fun trim(b: ByteArray, from: Int, to: Int): Int { var e = to; while (e > from && b[e - 1].toInt() == 0) e--; return e }

    /** AVCDecoderConfigurationRecord a partir dos SPS/PPS. */
    fun avcHeader(extra: ByteArray): ByteArray? {
        val n = nals(extra)
        val sps = n.firstOrNull { extra[it.first].toInt() and 31 == 7 }?.let { extra.copyOfRange(it.first, it.last + 1) } ?: return null
        val pps = n.firstOrNull { extra[it.first].toInt() and 31 == 8 }?.let { extra.copyOfRange(it.first, it.last + 1) } ?: return null
        return byteArrayOf(0x17, 0, 0, 0, 0, 1, sps[1], sps[2], sps[3], 0xFF.toByte(), 0xE1.toByte(), (sps.size shr 8).toByte(), sps.size.toByte()) + sps +
            byteArrayOf(1, (pps.size shr 8).toByte(), pps.size.toByte()) + pps
    }

    fun avc(b: ByteArray, key: Boolean): ByteArray {
        val keep = nals(b).filter { b[it.first].toInt() and 31 !in 7..9 }
        val out = ByteArray(5 + keep.sumOf { 4 + it.last - it.first + 1 })
        out[0] = if (key) 0x17 else 0x27; out[1] = 1
        var p = 5
        for (r in keep) {
            val n = r.last - r.first + 1
            out[p] = (n ushr 24).toByte(); out[p + 1] = (n ushr 16).toByte(); out[p + 2] = (n ushr 8).toByte(); out[p + 3] = n.toByte()
            System.arraycopy(b, r.first, out, p + 4, n); p += 4 + n
        }
        return out
    }
    fun aacHeader(config: ByteArray) = byteArrayOf(0xAF.toByte(), 0) + config
    fun aac(frame: ByteArray) = byteArrayOf(0xAF.toByte(), 1) + frame
}
