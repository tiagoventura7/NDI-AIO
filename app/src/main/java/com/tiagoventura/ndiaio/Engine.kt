package com.tiagoventura.ndiaio

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics as CC
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest as CR
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.net.wifi.WifiManager
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.Matrix
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt

data class Cam(
    val id: String, val label: String, val front: Boolean, val zoom: Range<Float>, val ev: Range<Int>, val evStep: Float,
    val minFocus: Float, val torch: Boolean, val orientation: Int, val active: Rect, val awb: List<Int>, val regions: Boolean,
)

data class Controls(
    val zoom: Float = 1f, val ev: Int = 0, val focus: Float? = null, val awb: Int = CR.CONTROL_AWB_MODE_AUTO,
    val lock: Boolean = false, val torch: Boolean = false, val mirror: Boolean = false, val mute: Boolean = false,
)

enum class Kind { CAMERA, SCREEN, VIDEO }

data class Live(
    val cams: List<Cam> = emptyList(), val index: Int = 0, val open: Boolean = false, val capture: String = "",
    val live: Boolean = false, val since: Long = 0, val source: String = "", val receivers: Int = 0,
    val program: Boolean = false, val preview: Boolean = false, val fps: Float = 0f, val mbps: Float = 0f,
    val level: Float = 0f, val mic: Boolean = false, val micName: String = "", val micUsb: Boolean = false, val error: String? = null, val portrait: Boolean = false,
    val kind: Kind = Kind.CAMERA, val size: String = "", val ndi: Boolean = true, val rtmp: RtmpState? = null,
) { val cam get() = cams.getOrNull(index) }

/** Câmara → OpenGL → pré-visualização + NDI (HX por MediaCodec, ou UYVY para NDI High Bandwidth). */
object Engine {
    private const val TAG = "NDI-AIO"
    val state = MutableStateFlow(Live())
    val controls = MutableStateFlow(Controls())

    private lateinit var ctx: Context
    private val cm by lazy { ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager }
    private val gl = Handler(HandlerThread("gl", android.os.Process.THREAD_PRIORITY_DISPLAY).apply { start() }.looper)
    private val ch = Handler(HandlerThread("cam").apply { start() }.looper)

    // --- só na thread gl ---
    private var egl: Egl? = null
    private lateinit var ext: Program
    private lateinit var pack: Program
    private var tex = 0
    private var st: SurfaceTexture? = null
    private var pv: EGLSurface? = null
    private var pvW = 0; private var pvH = 0
    @Volatile private var out: Output? = null
    private var camSize = Size(1920, 1080)
    private var camOrient = 90; private var camFront = false
    private val stm = FloatArray(16); private val mm = FloatArray(16); private val tm = FloatArray(16)

    private var n = 0
    @Volatile var rotation = 0
        set(v) {
            val new = v != field
            field = v; state.update { it.copy(portrait = portraitNow()) }; if (new) reshape()
        }

    // --- só na thread cam ---
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var target: Surface? = null
    private var gen = 0
    private var fpsRange: Range<Int>? = null
    private var regions: Array<MeteringRectangle>? = null

    fun init(c: Context) { ctx = c; AudioDevices.init(c) { syncAudio() } }

    // ===================== Câmaras =====================

    private fun scan() {
        if (state.value.cams.isNotEmpty()) return
        val list = cm.cameraIdList.mapNotNull { id ->
            runCatching {
                val c = cm.getCameraCharacteristics(id)
                val caps = c[CC.REQUEST_AVAILABLE_CAPABILITIES] ?: intArrayOf()
                if (CC.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE !in caps) return@runCatching null
                val f = c[CC.LENS_FACING]
                val mm = runCatching {
                    (c[CC.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]!!.first() * 36f / c[CC.SENSOR_INFO_PHYSICAL_SIZE]!!.width).roundToInt()
                }.getOrNull()
                val face = when (f) {
                    CC.LENS_FACING_FRONT -> t("Frontal", "Front"); CC.LENS_FACING_BACK -> t("Traseira", "Back"); else -> "USB"
                }
                val zoom = if (Build.VERSION.SDK_INT >= 30) c[CC.CONTROL_ZOOM_RATIO_RANGE] else null
                Cam(id, face + (mm?.let { " · $it mm" } ?: ""), f == CC.LENS_FACING_FRONT,
                    zoom ?: Range(1f, c[CC.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM] ?: 1f),
                    c[CC.CONTROL_AE_COMPENSATION_RANGE] ?: Range(0, 0), c[CC.CONTROL_AE_COMPENSATION_STEP]?.toFloat() ?: 0f,
                    c[CC.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f, c[CC.FLASH_INFO_AVAILABLE] == true,
                    c[CC.SENSOR_ORIENTATION] ?: 90, c[CC.SENSOR_INFO_ACTIVE_ARRAY_SIZE]!!,
                    c[CC.CONTROL_AWB_AVAILABLE_MODES]?.toList() ?: listOf(1), (c[CC.CONTROL_MAX_REGIONS_AF] ?: 0) > 0)
            }.onFailure { Log.w(TAG, "câmara $id: $it") }.getOrNull()
        }
        state.update { it.copy(cams = list.sortedBy { it.front }) } // traseira primeiro
    }

    private fun pick(id: String): Pair<Size, Range<Int>?> {
        val s = Store.now
        val c = cm.getCameraCharacteristics(id)
        val map = c[CC.SCALER_STREAM_CONFIGURATION_MAP]!!
        val sizes = (map.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()).toList()
        val wide = sizes.filter { abs(it.width * 9 - it.height * 16) <= it.height / 4 }.ifEmpty { sizes }
        fun ok(z: Size) = map.getOutputMinFrameDuration(ImageFormat.PRIVATE, z).let { it == 0L || it <= 1_020_000_000L / s.fps }
        val size = wide.filter { it.height >= s.height }.minByOrNull { it.height }
            ?.let { z -> if (ok(z)) z else wide.filter { it.height >= 1080.coerceAtMost(s.height) && ok(it) }.maxByOrNull { it.height } ?: z }
            ?: wide.maxByOrNull { it.height } ?: Size(1280, 720)
        // Taxa fixa exata, senão a mais baixa que chegue (os fotogramas a mais são descartados).
        val r = c[CC.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]?.toList().orEmpty()
        val range = r.firstOrNull { it.lower == s.fps && it.upper == s.fps }
            ?: r.filter { it.upper >= s.fps }.sortedWith(compareBy({ it.upper }, { -it.lower })).firstOrNull()
            ?: r.maxWithOrNull(compareBy({ it.upper }, { it.lower }))
        return size to range
    }

    fun hasCamera() = ctx.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    fun hasMic() = ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** (Re)abre a câmara atual com as definições em vigor. */
    fun openCamera() {
        if (!hasCamera()) return
        ch.post {
            try {
                scan(); closeNow()
                val cam = state.value.cam ?: run { fail(t("Nenhuma câmara encontrada", "No camera found")); return@post }
                val (size, range) = pick(cam.id)
                fpsRange = range
                target = onGl { surface(cam, size) } ?: return@post
                open(cam, size, ++gen)
            } catch (e: Exception) { fail("${t("Erro na câmara", "Camera error")}: ${e.message}") }
        }
    }

    fun closeCamera() { ch.post { closeNow() } }

    private fun closeNow() {
        gen++
        runCatching { session?.close() }; session = null
        runCatching { device?.close() }; device = null
        state.update { it.copy(open = false) }
        syncAudio()
    }

    fun select(i: Int) {
        state.update { it.copy(index = i) }
        controls.update { it.copy(zoom = 1f, ev = 0, focus = null, lock = false, torch = false) }
        regions = null
        openCamera()
    }

    @SuppressLint("MissingPermission")
    private fun open(cam: Cam, size: Size, g: Int) {
        cm.openCamera(cam.id, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) {
                if (g != gen) { d.close(); return }
                device = d
                @Suppress("DEPRECATION")
                runCatching {
                    d.createCaptureSession(listOf(target!!), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            if (g != gen) return
                            session = s; apply()
                            syncAudio()
                            state.update { it.copy(open = true, error = null, capture = "${size.width}×${size.height} · ${fpsRange?.upper ?: "?"} fps") }
                        }
                        override fun onConfigureFailed(s: CameraCaptureSession) = fail(t("A câmara recusou esta resolução", "Camera rejected this resolution"))
                    }, ch)
                }.onFailure { fail("${it.message}") }
            }
            override fun onDisconnected(d: CameraDevice) { d.close(); if (g == gen) { device = null; session = null; state.update { it.copy(open = false) } } }
            override fun onError(d: CameraDevice, e: Int) { d.close(); if (g == gen) { device = null; session = null; fail("${t("Erro na câmara", "Camera error")} ($e)") } }
        }, ch)
    }

    private fun fail(m: String) { Log.w(TAG, m); state.update { it.copy(error = m) } }

    fun set(f: (Controls) -> Controls) { controls.update(f); mic?.muted = controls.value.mute; ch.post { apply() } }

    private fun request(d: CameraDevice, cam: Cam): CR.Builder = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
        val c = controls.value; val s = Store.now
        addTarget(target!!)
        set(CR.CONTROL_MODE, CR.CONTROL_MODE_AUTO)
        fpsRange?.let { set(CR.CONTROL_AE_TARGET_FPS_RANGE, it) }
        if (Build.VERSION.SDK_INT >= 30) set(CR.CONTROL_ZOOM_RATIO, c.zoom.coerceIn(cam.zoom.lower, cam.zoom.upper))
        else {
            val z = c.zoom.coerceAtLeast(1f); val a = cam.active
            val w = (a.width() / z / 2).toInt(); val h = (a.height() / z / 2).toInt()
            set(CR.SCALER_CROP_REGION, Rect(a.width() / 2 - w, a.height() / 2 - h, a.width() / 2 + w, a.height() / 2 + h))
        }
        set(CR.CONTROL_AE_EXPOSURE_COMPENSATION, c.ev.coerceIn(cam.ev.lower, cam.ev.upper))
        set(CR.CONTROL_AE_LOCK, c.lock)
        set(CR.CONTROL_AWB_MODE, c.awb); set(CR.CONTROL_AWB_LOCK, c.lock)
        if (s.antibanding) set(CR.CONTROL_AE_ANTIBANDING_MODE, CR.CONTROL_AE_ANTIBANDING_MODE_50HZ)
        set(CR.CONTROL_VIDEO_STABILIZATION_MODE, if (s.stabilize) CR.CONTROL_VIDEO_STABILIZATION_MODE_ON else CR.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        set(CR.FLASH_MODE, if (c.torch || s.tallyLight && cam.torch && state.value.program) CR.FLASH_MODE_TORCH else CR.FLASH_MODE_OFF)
        when {
            c.focus != null && cam.minFocus > 0 -> { set(CR.CONTROL_AF_MODE, CR.CONTROL_AF_MODE_OFF); set(CR.LENS_FOCUS_DISTANCE, c.focus * cam.minFocus) }
            cam.minFocus <= 0f && !cam.regions -> {}
            regions != null || c.lock -> set(CR.CONTROL_AF_MODE, CR.CONTROL_AF_MODE_AUTO)
            else -> set(CR.CONTROL_AF_MODE, CR.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        }
        regions?.let { set(CR.CONTROL_AF_REGIONS, it); set(CR.CONTROL_AE_REGIONS, it) }
    }

    private fun apply() {
        val d = device ?: return; val s = session ?: return; val cam = state.value.cam ?: return
        runCatching { s.setRepeatingRequest(request(d, cam).build(), null, ch) }.onFailure { Log.w(TAG, "request: $it") }
    }

    /** Toque para focar: x, y entre 0 e 1 na imagem pré-visualizada. */
    fun tapFocus(x: Float, y: Float) = ch.post {
        val d = device ?: return@post; val s = session ?: return@post; val cam = state.value.cam ?: return@post
        // Imagem no ecrã → orientação natural do telemóvel → sensor
        var u = if (controls.value.mirror != cam.front) 1 - x else x; var v = y
        repeat(rotation) { val a = u; u = 1 - v; v = a }
        if (cam.front) u = 1 - u
        repeat(cam.orientation / 90) { val a = u; u = v; v = 1 - a }
        val a = cam.active; val visible = a.width() * 9f / 16f
        val cx = u * a.width(); val cy = a.height() / 2f + (v - .5f) * visible.coerceAtMost(a.height().toFloat())
        val r = a.width() / 16
        val rect = Rect((cx - r).toInt().coerceIn(0, a.width() - 1), (cy - r).toInt().coerceIn(0, a.height() - 1),
            (cx + r).toInt().coerceIn(1, a.width()), (cy + r).toInt().coerceIn(1, a.height()))
        regions = arrayOf(MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX - 1))
        controls.update { it.copy(focus = null, lock = false) }
        apply()
        runCatching { s.capture(request(d, cam).apply { set(CR.CONTROL_AF_TRIGGER, CR.CONTROL_AF_TRIGGER_START) }.build(), null, ch) }
        ch.removeCallbacks(refocus); ch.postDelayed(refocus, 5000)
    }
    private val refocus = Runnable { if (!controls.value.lock) { regions = null; apply() } }

    // ===================== OpenGL =====================

    private fun <T> onGl(f: () -> T): T? {
        var r: T? = null; var err: Throwable? = null; val l = CountDownLatch(1)
        gl.post { try { r = f() } catch (e: Throwable) { err = e } finally { l.countDown() } }
        if (!l.await(5, TimeUnit.SECONDS)) return null
        err?.let { throw it }
        return r
    }

    private fun ensureGl(): Egl = egl ?: Egl().also {
        egl = it
        ext = Program(Program.EXTERNAL); pack = Program(Program.PACK)
        tex = externalTexture()
    }

    private var stSurface: Surface? = null
    private fun surface(cam: Cam, size: Size): Surface {
        ensureGl().current(null)
        stSurface?.release(); st?.release()
        GLES30.glDeleteTextures(1, intArrayOf(tex), 0); tex = externalTexture()
        camSize = size; camOrient = cam.orientation; camFront = cam.front
        val s = SurfaceTexture(tex).apply {
            setDefaultBufferSize(size.width, size.height)
            setOnFrameAvailableListener({ x -> if (x === st) frame() }, gl)
        }
        st = s
        return Surface(s).also { stSurface = it }
    }

    fun setPreview(s: Surface?, w: Int, h: Int) {
        runCatching {
            onGl {
                val e = ensureGl()
                e.destroy(pv); pv = null
                if (s != null) { pv = e.window(s); pvW = w; pvH = h; pv?.let { e.current(it); e.swapNoWait() } }
            }
        }.onFailure { fail("OpenGL: ${it.message}") }
    }
    fun resizePreview(w: Int, h: Int) { gl.post { pvW = w; pvH = h } }

    /** Matriz que leva as coordenadas da saída (direita, sem espelho) às da textura da câmara. */
    private fun matrix(w: Int, h: Int): FloatArray {
        val rot = rotation
        val swap = (camOrient % 180 == 90) != (rot % 2 == 1)
        val cw = (if (swap) camSize.height else camSize.width).toFloat(); val chh = (if (swap) camSize.width else camSize.height).toFloat()
        val ca = cw / chh; val oa = w.toFloat() / h
        val sx = if (oa < ca) oa / ca else 1f; val sy = if (oa > ca) ca / oa else 1f
        val flip = if (camFront != controls.value.mirror) -1f else 1f
        Matrix.setIdentityM(tm, 0)
        Matrix.translateM(tm, 0, .5f, .5f, 0f)
        Matrix.rotateM(tm, 0, -90f * rot, 0f, 0f, 1f)
        Matrix.scaleM(tm, 0, sx * flip, sy, 1f)
        Matrix.translateM(tm, 0, -.5f, -.5f, 0f)
        Matrix.multiplyMM(mm, 0, stm, 0, tm, 0)
        return mm
    }

    private fun portraitNow() = ((state.value.cam?.orientation ?: 90) % 180 == 90) == (rotation % 2 == 0)

    // ===================== Ecrã e vídeos =====================

    /** Imagem que não vem da câmara: o ecrã do telemóvel ou um vídeo. Só na thread gl. */
    private class Feed(val kind: Kind) {
        val tex = externalTexture()
        val st = SurfaceTexture(tex)
        val surface = Surface(st)
        var w = 1920; var h = 1080
        var fresh = false; var any = false
        val m = FloatArray(16)
        init { st.setOnFrameAvailableListener({ fresh = true }, gl) }
        fun take(): Boolean {
            if (!fresh) return false
            fresh = false
            if (runCatching { st.updateTexImage() }.isFailure) return false
            st.getTransformMatrix(m); any = true
            return true
        }
        fun close() { surface.release(); st.release(); GLES30.glDeleteTextures(1, intArrayOf(tex), 0) }
    }

    private var screen: Feed? = null
    private var video: Feed? = null
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    /** Verdadeiro quando a pré-visualização pertence ao separador dos vídeos. */
    @Volatile var videoPreview = false
        set(v) { field = v; gl.post { ticking() } }

    /**
     * O ecrã só dá uma imagem nova quando algo muda e um vídeo tem a sua própria cadência,
     * por isso o envio segue um relógio certo e repete a última imagem quando é preciso.
     */
    private var tickAt = 0L
    private fun ticking() {
        gl.removeCallbacks(tick)
        if (out?.kind.let { it != null && it != Kind.CAMERA } || (videoPreview && video != null)) { tickAt = SystemClock.uptimeMillis(); tickN = 0; gl.post(tick) }
    }
    private var tickN = 0L
    private val tick = object : Runnable {
        override fun run() {
            val e = egl ?: return
            val o = out?.takeIf { it.kind != Kind.CAMERA }
            e.current(null)
            val v = video; val fresh = v?.take() == true
            screen?.take()
            val f = if (o?.kind == Kind.SCREEN) screen else if (o != null) v else null
            if (o != null && f != null) try { o.draw(e, o.clock(System.nanoTime())) } catch (x: Exception) { Log.w(TAG, "saída: $x") }
            val p = pv
            if (videoPreview && p != null && v != null && (fresh || tickN % 10 == 0L)) {
                e.current(p); paint(v, pvW, pvH, false); e.swap(p)
            }
            if (o == null && !(videoPreview && v != null)) return
            val fps = o?.s?.fps ?: 60
            var at = tickAt + ++tickN * 1000 / fps
            val now = SystemClock.uptimeMillis()
            if (at < now - 200) { tickAt = now; tickN = 0; at = now }
            gl.postAtTime(this, at)
        }
    }

    /** Desenha a imagem inteira, centrada e com faixas pretas se for preciso. */
    private fun paint(f: Feed, w: Int, h: Int, packed: Boolean) {
        GLES30.glViewport(0, 0, if (packed) w / 2 else w, h)
        // Preto em UYVY é (128, 16, 128, 16)
        if (packed) GLES30.glClearColor(128 / 255f, 16 / 255f, 128 / 255f, 16 / 255f) else GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        if (!f.any) return
        val k = minOf(w.toFloat() / f.w, h.toFloat() / f.h)
        val rw = (f.w * k).roundToInt().coerceAtMost(w).let { if (w - it < 8) w else it and 3.inv() }; val rh = (f.h * k).roundToInt().coerceAtMost(h).let { if (h - it < 8) h else it }
        val x = (w - rw) / 2 and 1.inv(); val y = (h - rh) / 2
        if (packed) {
            GLES30.glViewport(x / 2, y, rw / 2, rh)
            pack.draw(OES_TARGET, f.tex, f.m) { with(Program) { matrix(h); f("px", 1f / rw) } }
        } else {
            GLES30.glViewport(x, y, rw, rh)
            ext.draw(OES_TARGET, f.tex, f.m)
        }
    }

    /** Superfície onde o leitor de vídeo desenha. */
    fun videoSurface(): Surface? = runCatching {
        onGl { ensureGl().current(null); val f = video ?: Feed(Kind.VIDEO).also { video = it }; ticking(); f.surface }
    }.onFailure { fail("OpenGL: ${it.message}") }.getOrNull()

    fun videoSize(w: Int, h: Int) { if (w > 0 && h > 0) gl.post { video?.let { it.w = w; it.h = h }; reshape() } }

    private val dm by lazy { ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager }
    @Suppress("DEPRECATION")
    private fun realSize(): Size { val p = android.graphics.Point(); dm.getDisplay(android.view.Display.DEFAULT_DISPLAY).getRealSize(p); return Size(p.x, p.y) }

    private val displays = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        // A partir do Android 14 é o próprio sistema que avisa do tamanho (também quando se partilha só uma app).
        override fun onDisplayChanged(id: Int) { if (id == 0 && Build.VERSION.SDK_INT < 34) realSize().let { screenSize(it.width, it.height) } }
    }

    /** Só na thread gl. */
    private fun screenSize(w: Int, h: Int) {
        val f = screen ?: return
        if (w <= 0 || h <= 0 || (f.w == w && f.h == h)) return
        f.w = w; f.h = h
        val c = capture(w, h)
        f.st.setDefaultBufferSize(c.width, c.height)
        runCatching { display?.resize(c.width, c.height, ctx.resources.displayMetrics.densityDpi); display?.surface = f.surface }
        Log.i(TAG, "ecrã ${w}x$h -> captação ${c.width}x${c.height}")
        reshape()
    }
    private fun capture(w: Int, h: Int): Size {
        val k = minOf(1f, 3840f / maxOf(w, h))
        return Size((w * k).toInt() and 1.inv(), (h * k).toInt() and 1.inv())
    }

    /** Começa a transmitir o ecrã. Chamado pelo serviço, já em primeiro plano, como o Android exige. */
    fun startScreen(p: MediaProjection) { gl.post {
        stopNow(false)
        try {
            val e = ensureGl(); e.current(null)
            val z = realSize(); val c = capture(z.width, z.height)
            val f = Feed(Kind.SCREEN).also { it.w = z.width; it.h = z.height; it.st.setDefaultBufferSize(c.width, c.height) }
            screen = f; projection = p
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { if (projection === p) stopNow() }
                override fun onCapturedContentResize(w: Int, h: Int) = screenSize(w, h)
            }, gl)
            display = p.createVirtualDisplay("NDI-AIO", c.width, c.height, ctx.resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, f.surface, null, gl)
            if (Build.VERSION.SDK_INT < 34) dm.registerDisplayListener(displays, gl)
            startNow(Kind.SCREEN)
        } catch (x: Exception) { fail("${t("Não foi possível captar o ecrã", "Could not capture the screen")}: ${x.message}") }
        if (out == null) { closeScreen(); StreamService.stop(ctx) }
    } }

    private fun closeScreen() {
        runCatching { dm.unregisterDisplayListener(displays) }
        val p = projection; projection = null
        runCatching { display?.release() }; display = null
        runCatching { p?.stop() }
        egl?.current(null); screen?.close(); screen = null
    }

    private fun frame() {
        val e = egl ?: return; val s = st ?: return
        e.current(null)
        runCatching { s.updateTexImage() }.onFailure { return }
        s.getTransformMatrix(stm)
        if (n++ % 1000 == 0) Log.i(TAG, "câmara: $n fotogramas, ecrã $rotation, sensor $camOrient, matriz ${stm.joinToString(" ") { "%.0f".format(it) }}")
        out?.takeIf { it.kind == Kind.CAMERA }?.let { o ->
            val ts = o.clock(s.timestamp)
            if (o.due(ts)) try { o.draw(e, ts) } catch (x: Exception) { Log.w(TAG, "saída: $x") }
        }
        if (!videoPreview) pv?.let { p ->
            e.current(p)
            GLES30.glViewport(0, 0, pvW, pvH)
            ext.draw(OES_TARGET, tex, matrix(pvW, pvH))
            e.swap(p)
        }
    }

    // ===================== Som =====================

    private val ah = Handler(HandlerThread("audio").apply { start() }.looper)
    @Volatile private var mic: Mic? = null
    private var micFor: Any? = null
    private var audioTo = 0L
    private var audioTap: (((FloatArray, Int, Int, Int) -> Unit))? = null

    /** Chamar quando muda a entrada, o ganho, os canais ou os aparelhos ligados. Pode trocar-se durante a emissão. */
    fun syncAudio() { ah.removeCallbacks(audioJob); ah.postDelayed(audioJob, 150) }
    private val audioJob = Runnable { syncMic() }

    private fun syncMic() {
        val kind = out?.kind
        val wanted = hasMic() && kind != Kind.VIDEO && (state.value.open || kind != null)
        val s = Store.now
        val inner = projection.takeIf { kind == Kind.SCREEN && !s.screenMic && Build.VERSION.SDK_INT >= 29 }
        val dev = if (inner != null) null else AudioDevices.input(s.mic)
        val key = listOf(dev?.id, s.channels, inner)
        if (!wanted || mic == null || mic?.ok != true || micFor != key) {
            mic?.stop(); mic = null; micFor = null
            if (wanted) {
                mic = Mic(ctx, dev, if (inner != null) 0 else s.channels, inner).also { it.muted = controls.value.mute; it.route(audioTo, audioTap) }; micFor = key
                Log.i(TAG, "som: ${mic?.name} usb=${mic?.usb} ok=${mic?.ok} canais=${s.channels}")
            }
        }
        mic?.gainDb = if (inner != null) 0 else s.gainDb
        state.update { it.copy(mic = mic?.ok == true, micName = mic?.name ?: "", micUsb = mic?.usb == true, level = 0f) }
        ah.removeCallbacks(meter); if (mic?.ok == true || kind == Kind.VIDEO) ah.post(meter)
    }
    private val meter = object : Runnable {
        override fun run() {
            if (out?.kind == Kind.VIDEO) { state.update { it.copy(level = Player.level) }; ah.postDelayed(this, 80); return }
            val m = mic ?: return
            if (!m.ok) { syncAudio(); return } // aparelho desligado: volta a escolher
            state.update { it.copy(level = m.level) }
            ah.postDelayed(this, 80)
        }
    }

    // ===================== Emissão =====================

    private class Output(val sender: Long, val s: Settings, val kind: Kind, val w: Int, val h: Int) {
        var main: Encoder? = null; var proxy: Encoder? = null; var reader: ImageReader? = null
        var hi: EGLSurface? = null; var lo: EGLSurface? = null
        /** O RTMP mantém o mesmo tamanho do princípio ao fim, porque os serviços não aceitam mudanças a meio. */
        var rtmp: RtmpOut? = null; var live: EGLSurface? = null
        val sent = AtomicLong()
        private var next = 0L; private var n = 0
        private val k = 640f / maxOf(w, h)
        val lw = (w * k / 8).roundToInt() * 8; val lh = (h * k / 8).roundToInt() * 8
        val each = if (s.fps > 30) 2 else 1

        private var cam0 = 0L; private var sys0 = 0L; private var jumps = 0; private var prev = 0L
        /**
         * Passa o relógio da câmara para uma linha de tempo única e sempre crescente. Ao trocar de câmara o relógio
         * pode saltar; se a câmara der marcas de tempo sem sentido, usa-se a hora de chegada.
         */
        fun clock(ts: Long): Long {
            val now = System.nanoTime()
            if (jumps > 3) return maxOf(prev + 1_000_000, now).also { prev = it }
            if (sys0 == 0L || abs((ts - cam0) - (now - sys0)) > 500_000_000L) { if (sys0 != 0L) jumps++; cam0 = ts; sys0 = now }
            return maxOf(prev + 1_000_000, sys0 + ts - cam0).also { prev = it }
        }

        fun due(ts: Long): Boolean {
            val step = 1_000_000_000L / s.fps
            if (next != 0L && ts < next - step * 3 / 10 && next - ts < step * 4) return false
            next = if (next == 0L || ts - next > step * 2 || next - ts >= step * 4) ts + step else next + step
            return true
        }

        private fun image(w: Int, h: Int, packed: Boolean) {
            if (kind != Kind.CAMERA) { paint((if (kind == Kind.SCREEN) screen else video) ?: return, w, h, packed); return }
            GLES30.glViewport(0, 0, if (packed) w / 2 else w, h)
            if (packed) pack.draw(OES_TARGET, tex, matrix(w, h)) { with(Program) { matrix(h); f("px", 1f / w) } }
            else ext.draw(OES_TARGET, tex, matrix(w, h))
        }

        /** Imagem inteira num quadro fixo; com o telemóvel rodado, a câmara fica com faixas pretas em vez de cortada. */
        private fun framed(w: Int, h: Int) {
            if (kind != Kind.CAMERA || (h > w) == portraitNow()) { image(w, h, false); return }
            GLES30.glViewport(0, 0, w, h); GLES30.glClearColor(0f, 0f, 0f, 1f); GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            val a = if (portraitNow()) 9f / 16 else 16f / 9
            val vw = minOf(w.toFloat(), h * a).roundToInt(); val vh = minOf(h.toFloat(), w / a).roundToInt()
            GLES30.glViewport((w - vw) / 2, (h - vh) / 2, vw, vh)
            ext.draw(OES_TARGET, tex, matrix(vw, vh))
        }

        fun draw(e: Egl, ts: Long) {
            live?.let { val r = rtmp!!; e.current(it); framed(r.w, r.h); e.time(it, ts); e.swap(it) }
            hi?.let { e.current(it); image(w, h, reader != null); e.time(it, ts); e.swap(it) }
            lo?.let { if (n++ % each == 0) { e.current(it); image(lw, lh, false); e.time(it, ts); e.swap(it) } }
        }
    }

    /** Tamanho do vídeo a enviar, conforme a origem e a orientação. */
    private fun outSize(kind: Kind, s: Settings): Size {
        if (kind == Kind.CAMERA) return if (portraitNow()) Size(s.height, s.width) else Size(s.width, s.height)
        val f = (if (kind == Kind.SCREEN) screen else video)
        if (!s.follow || f == null) return Size(s.width, s.height)
        // O lado maior fica no limite do formato 16:9 para não exceder os codificadores.
        val k = minOf(s.height.toFloat() / minOf(f.w, f.h), 3840f / maxOf(f.w, f.h))
        fun a(v: Int) = ((v * k / 8).roundToInt() * 8).coerceAtLeast(160)
        return Size(a(f.w), a(f.h))
    }

    /** Ao rodar durante a emissão, troca o formato do vídeo sem fechar a fonte NDI. */
    private fun reshape() { gl.removeCallbacks(reshapeNow); gl.postDelayed(reshapeNow, 350) }
    private val reshapeNow = Runnable {
        val o = out ?: return@Runnable; val e = egl ?: return@Runnable
        val z = outSize(o.kind, o.s)
        if (z.width == o.w && z.height == o.h) return@Runnable
        close(o, e)
        try {
            out = build(o.sender, o.s, o.kind, z, e).also { it.rtmp = o.rtmp; it.live = o.live }
            lastF = 0; lastB = 0
            state.update { it.copy(size = "${z.width}×${z.height}") }
            Log.i(TAG, "formato ${o.w}x${o.h} -> ${z.width}x${z.height}")
        } catch (x: Exception) { Log.w(TAG, "formato: $x"); fail(t("O telemóvel não suporta este formato", "This phone does not support this format")); out = o; stopNow() }
    }

    private val sendThread by lazy { Handler(HandlerThread("ndi-send", android.os.Process.THREAD_PRIORITY_DISPLAY).apply { start() }.looper) }
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    fun start() { gl.post { if (state.value.open) startNow(Kind.CAMERA) } }
    fun startVideo() { gl.post { if (video != null) { startNow(Kind.VIDEO); ticking() } } }

    private fun startNow(kind: Kind) {
        if (out != null) return
        val e = ensureGl(); val s = Store.now
        val name = when (kind) { Kind.CAMERA -> s.sourceName.trim().ifEmpty { "Camera" }; Kind.SCREEN -> t("Ecrã", "Screen"); Kind.VIDEO -> t("Vídeo", "Video") }
        val target = if (s.rtmpOn) s.rtmp.target() ?: run { fail(RtmpOut.badAddress()); return } else null
        if (s.ndi && !Ndi.acquire()) { fail("NDI: ${Ndi.error}"); return }
        val h = if (s.ndi) Native.sendCreate(name, s.groups.list()) else 0L
        if (s.ndi && h == 0L) { Ndi.release(); fail(t("Não foi possível criar a fonte NDI", "Could not create the NDI source")); return }
        val z = outSize(kind, s)
        val o = try { build(h, s, kind, z, e) } catch (x: Exception) {
            Log.w(TAG, "saída: $x")
            if (h != 0L) { Native.sendDestroy(h); Ndi.release() }
            fail("${t("O telemóvel não suporta este formato", "This phone does not support this format")}: ${s.format.label} ${s.height}p${s.fps}")
            return
        }
        if (target != null) try {
            val q = if (s.rtmp.height in 1 until s.height) outSize(kind, s.copy(height = s.rtmp.height)) else z
            o.rtmp = RtmpOut(s.rtmp, target, q.width, q.height, s.fps) { x -> state.update { if (it.live) it.copy(rtmp = x) else it } }
            o.live = checkNotNull(e.window(o.rtmp!!.video.surface)) { "EGL" }
        } catch (x: Exception) {
            Log.w(TAG, "rtmp: $x"); free(o, e)
            fail("${t("O telemóvel não suporta este formato", "This phone does not support this format")}: RTMP"); return
        }
        out = o
        val r = o.rtmp; val tap: ((FloatArray, Int, Int, Int) -> Unit)? = if (r != null) { p, n, c, f -> r.audio(p, n, c, f) } else null
        if (kind == Kind.VIDEO) Player.route(h, tap)
        ah.post { audioTo = if (kind == Kind.VIDEO) 0 else h; audioTap = if (kind == Kind.VIDEO) null else tap; mic?.route(audioTo, audioTap); syncMic() }
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ndiaio:live").apply { setReferenceCounted(false); acquire(12 * 3600_000L) }
        @Suppress("DEPRECATION")
        wifi = (ctx.getSystemService(Context.WIFI_SERVICE) as WifiManager).createWifiLock(
            if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF, "ndiaio:live")
            .apply { setReferenceCounted(false); runCatching { acquire() } }
        state.update {
            it.copy(live = true, kind = kind, size = "${z.width}×${z.height}", since = SystemClock.elapsedRealtime(), error = null,
                source = if (h != 0L) String(Native.sendName(h)).substringBefore('\t') else name, fps = 0f, mbps = 0f,
                ndi = s.ndi, rtmp = r?.let { RtmpState(service = s.rtmp.service.label, size = "${r.w}×${r.h}") })
        }
        Log.i(TAG, "NO AR ${state.value.source} ${o.w}x${o.h} ${s.outputs} ${s.format}")
        StreamService.start(ctx)
        ticking()
        last = SystemClock.elapsedRealtime(); lastF = 0; lastB = 0
        gl.postDelayed(stats, 250)
    }

    private var last = 0L; private var lastF = 0L; private var lastB = 0L
    private val stats = object : Runnable {
        private var i = 0
        override fun run() {
            val o = out ?: return
            val x = if (o.sender != 0L) Native.sendStatus(o.sender) else 0
            val was = state.value.program
            state.update { it.copy(receivers = x and 0xffff, program = x shr 16 and 1 == 1, preview = x shr 17 and 1 == 1) }
            if (Store.now.tallyLight && was != state.value.program) ch.post { apply() }
            if (++i % 10 == 0) {
                val now = SystemClock.elapsedRealtime(); val dt = (now - last) / 1000f
                val f = o.main?.frames?.get() ?: if (o.sender != 0L) o.sent.get() else o.rtmp?.video?.frames?.get() ?: 0L
                val b = (o.main?.bytes?.get() ?: 0) + (o.proxy?.bytes?.get() ?: 0)
                state.update { it.copy(fps = (f - lastF).coerceAtLeast(0) / dt, mbps = (b - lastB) * 8 / dt / 1e6f) }
                last = now; lastF = f; lastB = b
                if (i % 100 == 0 || i == 20 || i == 50) Log.i(TAG, "envio fps=%.1f mbps=%.1f recetores=%d".format(state.value.fps, state.value.mbps, state.value.receivers))
            }
            gl.postDelayed(this, 100)
        }
    }

    /** Cria os codificadores (HX) ou o leitor de imagem (High Bandwidth) para um tamanho. */
    private fun build(h: Long, s: Settings, kind: Kind, z: Size, e: Egl): Output {
        val o = Output(h, s, kind, z.width, z.height)
        if (h == 0L) return o // só RTMP
        try {
            if (s.format == Format.FULL) {
                o.reader = ImageReader.newInstance(o.w / 2, o.h, PixelFormat.RGBA_8888, 3).apply {
                    setOnImageAvailableListener({ r ->
                        r.acquireLatestImage()?.use { i ->
                            val p = i.planes[0]
                            Native.sendUyvy(h, p.buffer, o.w, o.h, p.rowStride, s.fps * 1000, 1000)
                            o.sent.incrementAndGet()
                        }
                    }, sendThread)
                }
                o.hi = e.window(o.reader!!.surface)
            } else {
                val hevc = s.format == Format.HEVC
                o.main = ndiEncoder(h, hevc, false, o.w, o.h, s.fps, s.bitrate)
                o.hi = e.window(o.main!!.surface)
                // A versão reduzida serve os recetores em baixa largura de banda (multiview, pré-visualização).
                if (s.proxy) runCatching {
                    o.proxy = ndiEncoder(h, hevc, true, o.lw, o.lh, s.fps / o.each, 1_000_000)
                    o.lo = e.window(o.proxy!!.surface)
                }.onFailure { Log.w(TAG, "proxy: $it") }
            }
            checkNotNull(o.hi) { "EGL" }
            return o
        } catch (x: Exception) { close(o, e); throw x }
    }

    private fun ndiEncoder(h: Long, hevc: Boolean, low: Boolean, w: Int, hh: Int, fps: Int, bps: Int) =
        Encoder(if (low) "proxy" else "main", hevc, w, hh, fps, bps, 1, { Native.sendNeedsKeyframe(h) }) { b, off, size, extra, key, us ->
            Native.sendCompressed(h, b, off, size, extra, hevc, low, key, us, w, hh, fps * 1000, 1000)
        }

    private fun close(o: Output, e: Egl) {
        e.destroy(o.hi); e.destroy(o.lo); o.hi = null; o.lo = null
        o.main?.stop(); o.proxy?.stop(); o.main = null; o.proxy = null
        o.reader?.let { r ->
            r.setOnImageAvailableListener(null, null)
            val l = CountDownLatch(1); sendThread.post { l.countDown() }; l.await(2, TimeUnit.SECONDS)
            r.close()
        }
        o.reader = null
    }

    fun stop() { gl.post { stopNow() } }

    private fun stopNow(service: Boolean = true) {
        val o = out ?: return
        out = null
        gl.removeCallbacks(stats)
        egl?.let { free(o, it) }
        if (o.kind == Kind.SCREEN) closeScreen()
        syncAudio()
        runCatching { wake?.release() }; runCatching { wifi?.release() }
        state.update { it.copy(live = false, kind = Kind.CAMERA, receivers = 0, program = false, preview = false, fps = 0f, mbps = 0f, rtmp = null, portrait = portraitNow()) }
        if (Store.now.tallyLight) ch.post { apply() }
        if (service) StreamService.stop(ctx)
        ticking()
        onStopped?.invoke()
    }
    /** Chamado depois de parar, para fechar a câmara se a app estiver em segundo plano. */
    var onStopped: (() -> Unit)? = null

    private fun free(o: Output, e: Egl) {
        Player.route(0)
        // O som deixa de usar o emissor antes de este ser destruído.
        val quiet = CountDownLatch(1)
        ah.post { audioTo = 0; audioTap = null; mic?.route(0); quiet.countDown() }
        quiet.await(3, TimeUnit.SECONDS)
        close(o, e)
        e.destroy(o.live); o.live = null
        o.rtmp?.stop(); o.rtmp = null
        if (o.sender != 0L) { Native.sendDestroy(o.sender); Ndi.release() }
    }
}
