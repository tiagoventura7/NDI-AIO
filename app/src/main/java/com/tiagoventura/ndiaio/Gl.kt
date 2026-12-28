package com.tiagoventura.ndiaio

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30.*
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Contexto EGL + programas usados pela câmara e pelo visualizador. Usar sempre na mesma thread. */
class Egl {
    private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val config: EGLConfig
    private val context: android.opengl.EGLContext
    private val dummy: EGLSurface

    init {
        val v = IntArray(2)
        check(EGL14.eglInitialize(display, v, 0, v, 1)) { "eglInitialize" }
        fun choose(recordable: Boolean): EGLConfig? {
            val a = mutableListOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            )
            if (recordable) { a += 0x3142; a += 1 } // EGL_RECORDABLE_ANDROID
            a += EGL14.EGL_NONE
            val out = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
            EGL14.eglChooseConfig(display, a.toIntArray(), 0, out, 0, 1, n, 0)
            return if (n[0] > 0) out[0] else null
        }
        config = choose(true) ?: choose(false) ?: error("eglChooseConfig")
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        dummy = EGL14.eglCreatePbufferSurface(display, config,
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        current(null)
    }

    fun window(s: Surface): EGLSurface? {
        val e = runCatching { EGL14.eglCreateWindowSurface(display, config, s, intArrayOf(EGL14.EGL_NONE), 0) }.getOrNull()
        return if (e == null || e == EGL14.EGL_NO_SURFACE) null else e
    }
    fun current(s: EGLSurface?) = EGL14.eglMakeCurrent(display, s ?: dummy, s ?: dummy, context)
    fun swapNoWait() = EGL14.eglSwapInterval(display, 0)
    fun time(s: EGLSurface, ns: Long) = EGLExt.eglPresentationTimeANDROID(display, s, ns)
    fun swap(s: EGLSurface) = EGL14.eglSwapBuffers(display, s)
    fun destroy(s: EGLSurface?) { if (s != null) { current(null); EGL14.eglDestroySurface(display, s) } }
    fun release() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, dummy)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
    }
}

class Program(frag: String) {
    private val id: Int
    private val locs = HashMap<String, Int>()

    init {
        fun sh(type: Int, src: String): Int {
            val s = glCreateShader(type)
            glShaderSource(s, src); glCompileShader(s)
            val ok = IntArray(1); glGetShaderiv(s, GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { glGetShaderInfoLog(s) }
            return s
        }
        id = glCreateProgram()
        glAttachShader(id, sh(GL_VERTEX_SHADER, VERT)); glAttachShader(id, sh(GL_FRAGMENT_SHADER, frag))
        glBindAttribLocation(id, 0, "p")
        glLinkProgram(id)
        val ok = IntArray(1); glGetProgramiv(id, GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { glGetProgramInfoLog(id) }
    }

    fun loc(n: String) = locs.getOrPut(n) { glGetUniformLocation(id, n) }

    fun draw(target: Int, tex: Int, m: FloatArray, set: Program.() -> Unit = {}) {
        glUseProgram(id)
        glActiveTexture(GL_TEXTURE0); glBindTexture(target, tex)
        glUniform1i(loc("t"), 0)
        glUniformMatrix4fv(loc("m"), 1, false, m, 0)
        set()
        glEnableVertexAttribArray(0)
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 0, QUAD)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
    }

    companion object {
        val IDENTITY = FloatArray(16).also { android.opengl.Matrix.setIdentityM(it, 0) }
        private val QUAD = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }
        private const val VERT = """
            attribute vec2 p; varying vec2 uv;
            void main() { gl_Position = vec4(p, 0.0, 1.0); uv = p * 0.5 + 0.5; }"""
        private const val HEAD = "precision highp float;\nvarying vec2 uv; uniform mat4 m;\n"
        private const val OES = "#extension GL_OES_EGL_image_external : require\n"

        /** Textura externa (câmara ou descodificador) → RGB */
        const val EXTERNAL = OES + HEAD + """uniform samplerExternalOES t;
            void main() { gl_FragColor = vec4(texture2D(t, (m * vec4(uv, 0.0, 1.0)).xy).rgb, 1.0); }"""

        const val RGB = HEAD + """uniform sampler2D t;
            void main() { gl_FragColor = vec4(texture2D(t, (m * vec4(uv, 0.0, 1.0)).xy).rgb, 1.0); }"""

        /** Textura externa → UYVY (2 píxeis em cada RGBA), BT.709 ou BT.601, gama limitada */
        const val PACK = OES + HEAD + """uniform samplerExternalOES t; uniform float px; uniform vec3 k;
            vec3 at(float x) { return texture2D(t, (m * vec4(x, uv.y, 0.0, 1.0)).xy).rgb; }
            void main() {
                vec3 a = at(uv.x - 0.5 * px), b = at(uv.x + 0.5 * px), c = (a + b) * 0.5;
                float ya = dot(a, k), yb = dot(b, k), yc = dot(c, k);
                gl_FragColor = vec4(
                    ((c.b - yc) / (2.0 * (1.0 - k.b)) * 224.0 + 128.0) / 255.0, (ya * 219.0 + 16.0) / 255.0,
                    ((c.r - yc) / (2.0 * (1.0 - k.r)) * 224.0 + 128.0) / 255.0, (yb * 219.0 + 16.0) / 255.0);
            }"""

        /** UYVY → RGB. "w" é a largura em píxeis. */
        const val UNPACK = HEAD + """uniform sampler2D t; uniform float w; uniform vec3 k;
            void main() {
                vec4 s = texture2D(t, (m * vec4(uv, 0.0, 1.0)).xy);
                float odd = step(1.0, mod(floor(uv.x * w), 2.0));
                float y = (mix(s.g, s.a, odd) * 255.0 - 16.0) / 219.0;
                float u = (s.r * 255.0 - 128.0) / 224.0, v = (s.b * 255.0 - 128.0) / 224.0;
                float r = y + 2.0 * (1.0 - k.r) * v, b = y + 2.0 * (1.0 - k.b) * u;
                gl_FragColor = vec4(r, (y - k.r * r - k.b * b) / k.g, b, 1.0);
            }"""

        fun Program.matrix(h: Int) =
            if (h >= 720) glUniform3f(loc("k"), 0.2126f, 0.7152f, 0.0722f) else glUniform3f(loc("k"), 0.299f, 0.587f, 0.114f)
        fun Program.f(n: String, v: Float) = glUniform1f(loc(n), v)
    }
}

fun texture(target: Int, linear: Boolean): Int {
    val t = IntArray(1); glGenTextures(1, t, 0); glBindTexture(target, t[0])
    val f = if (linear) GL_LINEAR else GL_NEAREST
    glTexParameteri(target, GL_TEXTURE_MIN_FILTER, f); glTexParameteri(target, GL_TEXTURE_MAG_FILTER, f)
    glTexParameteri(target, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE); glTexParameteri(target, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
    return t[0]
}
fun externalTexture() = texture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, true)
const val OES_TARGET = GLES11Ext.GL_TEXTURE_EXTERNAL_OES
