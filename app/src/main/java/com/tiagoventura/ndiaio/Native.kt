package com.tiagoventura.ndiaio

import java.nio.ByteBuffer

/** Funções da ponte JNI (cpp/bridge.cpp). Os "handles" são ponteiros nativos. */
object Native {
    init { System.loadLibrary("ndiaio") }

    external fun load(): String?
    external fun init(configDir: String): Boolean
    external fun shutdown()
    external fun version(): String

    external fun findCreate(groups: String?, ips: String?): Long
    external fun findList(h: Long): ByteArray
    external fun findDestroy(h: Long)

    external fun sendCreate(name: String, groups: String?): Long
    external fun sendDestroy(h: Long)
    external fun sendName(h: Long): ByteArray
    external fun sendStatus(h: Long): Int
    external fun sendNeedsKeyframe(h: Long): Boolean
    external fun sendUyvy(h: Long, buf: ByteBuffer, w: Int, hh: Int, stride: Int, fpsN: Int, fpsD: Int)
    external fun sendCompressed(
        h: Long, buf: ByteBuffer, off: Int, size: Int, extra: ByteArray?, hevc: Boolean, low: Boolean,
        key: Boolean, ptsUs: Long, w: Int, hh: Int, fpsN: Int, fpsD: Int,
    ): Boolean
    external fun sendAudio(h: Long, pcm: FloatArray, n: Int, ch: Int, rate: Int)

    external fun recvCreate(name: ByteArray, url: String?, compressed: Boolean, low: Boolean): Long
    external fun recvDestroy(h: Long)
    external fun recvVideo(h: Long, tex: Int, buf: ByteBuffer, info: IntArray, timeout: Int): Int
    external fun recvAudio(h: Long, out: FloatArray, buf: ByteBuffer, info: IntArray, timeout: Int): Int
    external fun recvTally(h: Long, pgm: Boolean, pvw: Boolean)
    external fun recvRequestKeyframe(h: Long)
    external fun recvConnections(h: Long): Int
    external fun recvDropped(h: Long): Long
    external fun ptzSupported(h: Long): Boolean
    external fun ptzMove(h: Long, pan: Float, tilt: Float)
    external fun ptzZoom(h: Long, z: Float)
    external fun ptzPreset(h: Long, n: Int, store: Boolean)
    external fun ptzAutoFocus(h: Long)
}
