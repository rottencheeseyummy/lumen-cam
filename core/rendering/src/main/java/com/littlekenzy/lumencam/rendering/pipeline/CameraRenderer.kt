package com.littlekenzy.lumencam.rendering.pipeline

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.littlekenzy.lumencam.domain.camera.PreviewInput
import com.littlekenzy.lumencam.domain.camera.PreviewTarget
import com.littlekenzy.lumencam.domain.model.ActiveLut3DRegistry
import com.littlekenzy.lumencam.domain.model.CustomLut3DPayload
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.domain.model.LookState
import com.littlekenzy.lumencam.domain.model.QualityProfile
import com.littlekenzy.lumencam.rendering.GlassRegion
import com.littlekenzy.lumencam.rendering.GlassTint
import com.littlekenzy.lumencam.rendering.PreviewRect
import com.littlekenzy.lumencam.rendering.RenderStats
import com.littlekenzy.lumencam.rendering.encoder.PacedSlot
import com.littlekenzy.lumencam.rendering.gl.EglCore
import com.littlekenzy.lumencam.rendering.gl.GlFramebuffer
import com.littlekenzy.lumencam.rendering.gl.GlUtil
import com.littlekenzy.lumencam.rendering.gl.GradeBinder
import com.littlekenzy.lumencam.rendering.gl.Lut3DTextureCache
import com.littlekenzy.lumencam.rendering.gl.LutTextureCache
import com.littlekenzy.lumencam.rendering.gl.ShaderLibrary
import com.littlekenzy.lumencam.rendering.gl.Uniforms
import com.littlekenzy.lumencam.rendering.stabilization.GyroStabilizer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

private const val TAG = "CameraRenderer"

/**
 * An extra output the renderer draws the processed frame into (MediaCodec input surfaces
 * for video recording and the Live Photo ring buffer).
 *
 * @param ptsFor maps (cameraFrameTimestampNs, wallNowNs) to a presentation time in ns, or
 * returns null to skip the frame (time-lapse decimation, pause, frame-rate capping).
 */
class RenderSink(
    val surface: Surface,
    val width: Int,
    val height: Int,
    val rotate90: Boolean = false,
    /**
     * When > 0 (e.g. 60 for forced 60 fps CFR video), [slotsFor] schedules exact rational CFR slots
     * (with smooth GPU temporal interpolation when the camera sensor temporarily runs < target fps)
     * and the renderer disables VSYNC blocking & adapts preview cadence so the encoder never stalls.
     */
    val forcedCfrFps: Int = 0,
    val slotsFor: ((frameTimestampNs: Long, wallNowNs: Long) -> List<PacedSlot>)? = null,
    /**
     * Always-on background sink (Live Photo warm encoder). Background sinks never block the
     * viewfinder histogram/blur while idle; [isActive] reports when a Live Photo clip is actively
     * being recorded so the renderer can temporarily skip `glReadPixels` histogram stalls.
     */
    val background: Boolean = false,
    val isActive: () -> Boolean = { true },
    val ptsFor: (frameTimestampNs: Long, wallNowNs: Long) -> Long?,
) {
    internal var eglSurface: EGLSurface? = null
}

/**
 * GPU camera pipeline (OpenGL ES 3.0) running on its own high-priority thread.
 *
 * Camera pipeline overview
 * ------------------------
 *   Camera HAL ──► SurfaceTexture (external OES texture) ──► [1] grade pass ──► scene FBO
 *                                                             │ crop/rotate/mirror/EIS (uUvMatrix)
 *                                                             │ exposure/WB/contrast/sat/curve/LUT
 *        [2] portrait (optional): blur(scene) + elliptical focus mask ──► scene FBO'
 *        [3] blur(scene) at 1/4–1/8 res (frosted backdrop for glass + ambient letterbox)
 *        [4] composite to the SurfaceView: viewfinder + liquid glass SDF + peaking/zebra
 *        [5] sinks: copy scene to MediaCodec surfaces (video / Live Photo) with PTS
 *        [6] every 6th frame: 64×64 readback for the live histogram
 *
 * The camera backends (CameraX / Camera2) only see this class through [PreviewTarget].
 * All GL state is confined to [thread]; public setters are thread-safe and simply post
 * or publish volatile values that the next frame picks up.
 */
class CameraRenderer(private val context: Context) : PreviewTarget {

    private val thread = HandlerThread("LumenGL", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)

    private var egl: EglCore? = null
    private var pbuffer: EGLSurface? = null
    private var window: EGLSurface? = null
    private var windowW = 0
    private var windowH = 0

    private lateinit var shaders: ShaderLibrary
    private lateinit var luts: LutTextureCache
    private val luts3D = Lut3DTextureCache(maxEntries = 8)
    private var sinkRawFbo: GlFramebuffer? = null

    private var programsHeavy: Boolean? = null
    private var gradeProgram = 0
    private lateinit var gradeU: Uniforms
    private var blurProgram = 0
    private lateinit var blurU: Uniforms
    private var portraitProgram = 0
    private lateinit var portraitU: Uniforms
    private var compositeProgram = 0
    private lateinit var compositeU: Uniforms
    private var copyProgram = 0
    private lateinit var copyU: Uniforms

    private class Input(val id: Long, val tex: Int, val st: SurfaceTexture, val surface: Surface, val w: Int, val h: Int)

    private val inputs = HashMap<Long, Input>()
    private var active: Input? = null
    private val nextId = AtomicLong(1)
    private val uiRenderPending = AtomicBoolean(false)
    @Volatile private var lastCameraDrawNs = 0L
    private var hasFrame = false
    private val texMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private val uvMatrix = FloatArray(16)
    private val uvMatrixB = FloatArray(16)
    private val normS = FloatArray(16)
    private val normOut = FloatArray(16)
    private val displayDensity = context.resources.displayMetrics.density
    private var frameTimestampNs = 0L

    @Volatile private var rotationDeg = 0
    @Volatile private var mirrored = false
    @Volatile private var fillSx = 1f
    @Volatile private var fillSy = 1f
    /** Additional GPU zoom factor (> 1.0) applied beyond the hardware lens ceiling for Force 100× Zoom. */
    @Volatile private var extraDigitalZoom = 1f
    @Volatile var displayRotationDeg = 0

    @Volatile private var look = LookState()
    @Volatile private var lookDirty = true
    @Volatile private var quality = QualityProfile.forTier(DeviceTier.MID)
    /** Optional override for scene FBO max long edge (e.g. 3840 in 4K video mode). */
    @Volatile private var maxSceneLongEdge = 0
    @Volatile private var previewRect: PreviewRect? = null
    @Volatile private var glassRegions: List<GlassRegion> = emptyList()
    @Volatile private var glassTint = GlassTint.DARK
    @Volatile private var glassReflectivity = 0.45f
    @Volatile private var peaking = false
    @Volatile private var zebra = false
    @Volatile private var histogramEnabled = false
    @Volatile private var stabilizer: GyroStabilizer? = null
    @Volatile private var flashStartNs = 0L

    private var sceneW = 0
    private var sceneH = 0
    private var gradedFbo: GlFramebuffer? = null
    private var prevGradedFbo: GlFramebuffer? = null
    private var hasPrevGraded = false
    private var portraitFbo: GlFramebuffer? = null
    private var blurA: GlFramebuffer? = null
    private var blurB: GlFramebuffer? = null
    private var cachedBackdropTex = 0
    private var blurFrameCounter = 0
    private var histFbo: GlFramebuffer? = null
    private var blurDs = 0
    private var curveTex = 0
    private var lutTex = 0
    private val stab = FloatArray(3)
    private val stabB = FloatArray(3)
    private var rsActive = false
    private val rectData = FloatArray(40)
    private val radiiData = FloatArray(10)
    private val histBuffer: ByteBuffer = ByteBuffer.allocateDirect(64 * 64 * 4).order(ByteOrder.nativeOrder())

    private val sinks = ArrayList<RenderSink>()
    private var recordingActive = false
    private var highFpsRecording = false

    private val _stats = MutableStateFlow(RenderStats())
    val stats: StateFlow<RenderStats> = _stats.asStateFlow()
    private val _histogram = MutableStateFlow<IntArray?>(null)
    val histogram: StateFlow<IntArray?> = _histogram.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    /** Non-null when the GPU pipeline could not start (e.g. no GLES 3.0). */
    val error: StateFlow<String?> = _error.asStateFlow()

    private var frameCount = 0
    private var statFrames = 0
    private var statStartMs = SystemClock.elapsedRealtime()
    private var statCpuNs = 0L
    private val startNs = System.nanoTime()

    /** Current scene (processed frame) size; recorders size their encoders from this. */
    @Volatile var sceneSize: Pair<Int, Int> = 0 to 0
        private set

    init {
        handler.post {
            try {
                val core = EglCore()
                egl = core
                pbuffer = core.createPbufferSurface()
                core.makeCurrent(pbuffer!!)
                shaders = ShaderLibrary(context)
                luts = LutTextureCache(context)
                luts3D.probeCapabilities()
                ensurePrograms(quality.heavyShaders)
            } catch (t: Throwable) {
                Log.e(TAG, "GL init failed", t)
                _error.value = "Your GPU does not support OpenGL ES 3.0 (${t.message})"
            }
        }
    }

    // ------------------------------------------------------------------ public API

    fun attachWindow(surface: Surface, width: Int, height: Int) = handler.post {
        val core = egl ?: return@post
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            runCatching { surface.setFrameRate(60f, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE) }
        }
        window?.let { core.releaseSurface(it) }
        window = runCatching { core.createWindowSurface(surface) }.getOrNull()
        windowW = width
        windowH = height
        drawFrame()
    }

    fun resizeWindow(width: Int, height: Int) = handler.post {
        windowW = width
        windowH = height
        drawFrame()
    }

    /** Must complete before SurfaceHolder.Callback.surfaceDestroyed returns. */
    fun detachWindow() {
        val latch = CountDownLatch(1)
        handler.post {
            val core = egl
            window?.let { w ->
                core?.let { c ->
                    pbuffer?.let { c.makeCurrent(it) }
                    c.releaseSurface(w)
                }
            }
            window = null
            latch.countDown()
        }
        latch.await(500, TimeUnit.MILLISECONDS)
    }

    fun setLook(newLook: LookState) {
        if (newLook != look) {
            look = newLook
            lookDirty = true
            requestRender()
        }
    }

    fun setQuality(profile: QualityProfile) {
        quality = profile
        requestRender()
    }

    /** Sets the maximum scene FBO long edge (pass 3840 for 4K video, 0 to use quality tier default). */
    fun setMaxSceneLongEdge(maxLongEdge: Int) {
        if (maxLongEdge != maxSceneLongEdge) {
            maxSceneLongEdge = maxLongEdge
            requestRender()
        }
    }

    /** Sets extra GPU hybrid zoom beyond hardware lens max (`1f` = none, up to `100f`). */
    fun setExtraDigitalZoom(zoom: Float) {
        val clamped = zoom.coerceIn(1f, 100f)
        if (clamped != extraDigitalZoom) {
            extraDigitalZoom = clamped
            requestRender()
        }
    }

    fun setPreviewRect(rect: PreviewRect) {
        if (rect != previewRect) {
            previewRect = rect
            requestRender()
        }
    }

    fun setGlassRegions(regions: List<GlassRegion>) {
        val clamped = regions.take(10)
        if (clamped == glassRegions) return
        glassRegions = clamped
        requestRender()
    }

    fun setGlassTint(tint: GlassTint) {
        glassTint = tint
        requestRender()
    }

    /** Glass optical strength (0.15..0.85, default 0.45 = 1.0x bilalgursen/liquid-glass v3.2 baseline). */
    fun setGlassReflectivity(reflectivity: Float) {
        glassReflectivity = reflectivity.coerceIn(0.15f, 0.85f)
        requestRender()
    }

    fun setAssists(focusPeaking: Boolean, zebraStripes: Boolean, histogram: Boolean) {
        peaking = focusPeaking
        zebra = zebraStripes
        histogramEnabled = histogram
        if (!histogram) _histogram.value = null
    }

    /** Enables gyro EIS (null disables). The renderer never stabilises mirrored (front) streams. */
    fun setStabilizer(stabilizer: GyroStabilizer?) {
        this.stabilizer = stabilizer
    }

    fun setLensFocalRatio(focalOverWidth: Float, focalOverHeight: Float) {
        stabilizer?.let {
            it.focalOverWidth = focalOverWidth
            it.focalOverHeight = focalOverHeight
        }
    }

    fun triggerShutterFlash() {
        flashStartNs = System.nanoTime()
    }

    fun addSink(sink: RenderSink) = handler.post {
        val core = egl ?: return@post
        sink.eglSurface = runCatching { core.createWindowSurface(sink.surface) }
            .onFailure { Log.e(TAG, "sink surface failed", it) }
            .getOrNull()
        if (sink.eglSurface != null) {
            sinks.add(sink)
            recordingActive = sinks.any { !it.background }
            highFpsRecording = sinks.any { !it.background && it.forcedCfrFps >= 60 }
        }
    }

    /** Removes a sink and waits until the GL thread no longer draws into it. */
    suspend fun removeSink(sink: RenderSink) {
        val done = CompletableDeferred<Unit>()
        handler.post {
            sinks.remove(sink)
            recordingActive = sinks.any { !it.background }
            highFpsRecording = sinks.any { !it.background && it.forcedCfrFps >= 60 }
            val core = egl
            sink.eglSurface?.let { s ->
                core?.let { c ->
                    pbuffer?.let { c.makeCurrent(it) }
                    c.releaseSurface(s)
                }
            }
            sink.eglSurface = null
            done.complete(Unit)
        }
        done.await()
    }

    fun requestRender() {
        // When the camera stream is actively delivering 30/60 fps frames, the next camera frame
        // will pick up any UI/glass/look changes within < 33 ms — avoid extra back-to-back
        // eglSwapBuffers calls that stall onFrameAvailable and cause preview stutter.
        val lastDraw = lastCameraDrawNs
        if (hasFrame && System.nanoTime() - lastDraw < 45_000_000L) return
        if (!uiRenderPending.compareAndSet(false, true)) return
        handler.post {
            uiRenderPending.set(false)
            // A camera frame queued ahead of this task already drew the latest UI.
            if (lastDraw == lastCameraDrawNs) drawFrame(newCameraFrame = false)
        }
    }

    fun release() {
        handler.post {
            recordingActive = false
            highFpsRecording = false
            val core = egl
            if (core != null) {
                runCatching { pbuffer?.let { core.makeCurrent(it) } }
                inputs.values.forEach { releaseInputGl(it) }
                inputs.clear()
                releaseFbos()
                if (::luts.isInitialized) luts.release()
                luts3D.release()
                GlUtil.deleteTexture(curveTex)
                deletePrograms()
                sinks.forEach { s -> s.eglSurface?.let { core.releaseSurface(it) } }
                sinks.clear()
                window?.let { core.releaseSurface(it) }
                pbuffer?.let { core.releaseSurface(it) }
                core.release()
            }
            egl = null
            thread.quitSafely()
        }
    }

    // ------------------------------------------------------------ PreviewTarget

    override suspend fun acquireInput(width: Int, height: Int): PreviewInput =
        suspendCancellableCoroutine { cont ->
            handler.post {
                try {
                    checkNotNull(egl) { _error.value ?: "GPU pipeline not ready" }
                    val tex = GlUtil.createOesTexture()
                    val st = SurfaceTexture(tex)
                    st.setDefaultBufferSize(width, height)
                    val input = Input(nextId.getAndIncrement(), tex, st, Surface(st), width, height)
                    st.setOnFrameAvailableListener({ onFrameAvailable(input) }, handler)
                    inputs[input.id] = input
                    active = input
                    hasFrame = false
                    cont.resume(PreviewInput(input.id, input.surface, width, height))
                } catch (t: Throwable) {
                    cont.resumeWithException(t)
                }
            }
        }

    override fun releaseInput(input: PreviewInput) {
        handler.post {
            inputs.remove(input.id)?.let {
                releaseInputGl(it)
                if (active === it) {
                    active = null
                    hasFrame = false
                }
            }
        }
    }

    override fun setStreamTransform(rotationDegrees: Int, mirrored: Boolean) {
        rotationDeg = ((rotationDegrees % 360) + 360) % 360
        this.mirrored = mirrored
        Log.d(TAG, "stream transform rotation=$rotationDeg mirrored=$mirrored")
        requestRender()
    }

    override fun viewToBuffer(viewX: Float, viewY: Float): Pair<Float, Float> {
        val m = FloatArray(16)
        buildUvMatrix(m, withStabilization = false)
        val inVec = floatArrayOf(viewX, 1f - viewY, 0f, 1f)
        val out = FloatArray(4)
        Matrix.multiplyMV(out, 0, m, 0, inVec, 0)
        return out[0].coerceIn(0f, 1f) to (1f - out[1]).coerceIn(0f, 1f)
    }

    // ------------------------------------------------------------- frame loop

    private fun onFrameAvailable(input: Input) {
        if (egl == null) return
        try {
            input.st.updateTexImage()
        } catch (t: Throwable) {
            Log.w(TAG, "updateTexImage failed", t)
            return
        }
        if (input !== active) return
        // updateTexImage can consume several queued buffers at once. Ignore
        // redundant callbacks before doing another full GPU pass and swap.
        val timestamp = input.st.timestamp
        if (hasFrame && timestamp > 0L && timestamp == frameTimestampNs) return
        if (!hasFrame) hasPrevGraded = false
        input.st.getTransformMatrix(texMatrix)
        normalizeTexMatrix(texMatrix)
        frameTimestampNs = timestamp
        if (!hasFrame) Log.d(TAG, "first frame ${input.w}x${input.h}")
        hasFrame = true
        lastCameraDrawNs = System.nanoTime()
        drawFrame(newCameraFrame = true)
    }

    /**
     * Some camera HALs/frameworks bake the sensor rotation into the SurfaceTexture buffer
     * transform, others only a vertical flip. The camera backends report the *full*
     * sensor->display rotation, so here we strip any 90° rotation/reflection from the
     * transform and keep only the y-flip (plus crop scale/offset). Result: the rotation is
     * applied exactly once, in uUvMatrix, on every device.
     *
     * Math: Tst(p) = A·p + t. With Ra = A rounded to an axis-aligned orthogonal matrix and
     * F = diag(1, -1), we post-multiply by S(p) = Raᵀ·F·(p − ½) + ½ so Tst·S ≈ scale·F.
     */
    private fun normalizeTexMatrix(m: FloatArray) {
        val a = m[0]; val b = m[4]; val c = m[1]; val d = m[5]
        val max = maxOf(abs(a), abs(b), abs(c), abs(d))
        if (max < 1e-6f) return
        fun r(x: Float) = if (abs(x / max) < 0.5f) 0f else sign(x)
        val ra = r(a); val rb = r(b); val rc = r(c); val rd = r(d)
        val s00 = ra; val s01 = -rc; val s10 = rb; val s11 = -rd
        if (s00 == 1f && s11 == 1f && s01 == 0f && s10 == 0f) return // already a pure flip
        val s = normS
        s.fill(0f)
        s[0] = s00; s[1] = s10; s[4] = s01; s[5] = s11; s[10] = 1f; s[15] = 1f
        s[12] = 0.5f - (s00 * 0.5f + s01 * 0.5f)
        s[13] = 0.5f - (s10 * 0.5f + s11 * 0.5f)
        Matrix.multiplyMM(normOut, 0, m, 0, s, 0)
        normOut.copyInto(m)
    }

    private fun drawFrame(newCameraFrame: Boolean = false) {
        val core = egl ?: return
        val input = active ?: return
        if (!hasFrame) return
        val rect = previewRect ?: PreviewRect(0f, 0f, windowW.toFloat(), windowH.toFloat())
        if (rect.width <= 0f || rect.height <= 0f) return
        val target = window
        if (target == null && sinks.isEmpty()) return

        val t0 = System.nanoTime()
        try {
            core.makeCurrent(target ?: pbuffer!!)
            val q = quality
            ensurePrograms(q.heavyShaders)
            ensureScene(input, rect.aspect, q)
            if (lookDirty) uploadLook()
            val currentLook = look

            // [1] grade: camera OES -> scene (rolling-shutter-aware gyro EIS: first row / last row)
            val graded = gradedFbo!!
            graded.bind()
            if (newCameraFrame) sampleStabilization()
            buildUvMatrix(uvMatrix, withStabilization = true, s = stab)
            buildUvMatrix(uvMatrixB, withStabilization = true, s = stabB)
            val customLut = ActiveLut3DRegistry.current
            val lut3DTex = luts3D.getOrUpload(customLut)
            val frameTimeSec = ((t0 - startNs) / 1e9f) % 1000f
            GLES30.glUseProgram(gradeProgram)
            GLES30.glUniformMatrix4fv(gradeU["uTexMatrix"], 1, false, texMatrix, 0)
            GLES30.glUniformMatrix4fv(gradeU["uUvMatrix"], 1, false, uvMatrix, 0)
            GLES30.glUniformMatrix4fv(gradeU["uUvMatrixB"], 1, false, uvMatrixB, 0)
            GLES30.glUniform1f(gradeU["uRsBlend"], if (rsActive) 1f else 0f)
            GradeBinder.bind(
                gradeU, currentLook, input.tex, oes = true, lutTex = lutTex, curveTex = curveTex,
                timeSec = frameTimeSec,
                inputTexelX = 1f / input.w, inputTexelY = 1f / input.h,
                outputAspect = sceneW.toFloat() / sceneH,
                lut3DTex = lut3DTex,
                lut3D = customLut,
            )
            GlUtil.drawQuad()
            var scene = graded

            // Preview-only LUT mode: when recording video with bakeIntoVideo == false, render a
            // flat/un-LUT'd scene copy for encoder sinks while keeping the LUT visible in viewfinder.
            var sinkScene = scene
            if (newCameraFrame && sinks.isNotEmpty() && customLut != null && !customLut.bakeIntoVideo) {
                val rawFbo = sinkRawFbo ?: GlFramebuffer(sceneW, sceneH).also { sinkRawFbo = it }
                rawFbo.bind()
                GLES30.glUseProgram(gradeProgram)
                GLES30.glUniformMatrix4fv(gradeU["uTexMatrix"], 1, false, texMatrix, 0)
                GLES30.glUniformMatrix4fv(gradeU["uUvMatrix"], 1, false, uvMatrix, 0)
                GLES30.glUniformMatrix4fv(gradeU["uUvMatrixB"], 1, false, uvMatrixB, 0)
                GLES30.glUniform1f(gradeU["uRsBlend"], if (rsActive) 1f else 0f)
                GradeBinder.bind(
                    gradeU, currentLook, input.tex, oes = true, lutTex = 0, curveTex = curveTex,
                    timeSec = frameTimeSec,
                    inputTexelX = 1f / input.w, inputTexelY = 1f / input.h,
                    outputAspect = sceneW.toFloat() / sceneH,
                    lut3DTex = luts3D.dummyTexture(),
                    lut3D = null,
                )
                GlUtil.drawQuad()
                sinkScene = rawFbo
            }

            // [2] synthetic bokeh
            if (currentLook.portrait.enabled && q.portraitBlur) {
                val blurred = blur(scene, spread = 1.6f, iterations = 2)
                val out = portraitFbo ?: GlFramebuffer(sceneW, sceneH).also { portraitFbo = it }
                out.bind()
                GLES30.glUseProgram(portraitProgram)
                GLES30.glUniformMatrix4fv(portraitU["uUvMatrix"], 1, false, GradeBinder.IDENTITY, 0)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, scene.texture)
                GLES30.glUniform1i(portraitU["uSharp"], 0)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, blurred)
                GLES30.glUniform1i(portraitU["uBlur"], 1)
                val p = currentLook.portrait
                // focus is top-left view space; scene texture has v pointing up
                GLES30.glUniform2f(portraitU["uFocus"], p.focusX, 1f - p.focusY)
                GLES30.glUniform1f(portraitU["uRadius"], p.radius)
                GLES30.glUniform1f(portraitU["uStrength"], p.strength)
                GLES30.glUniform1f(portraitU["uAspect"], sceneW.toFloat() / sceneH)
                GlUtil.drawQuad()
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                scene = out
            }

            // [3] encoder sinks: feed ONLY genuine new camera frames (with smooth GPU temporal
            // interpolation when a 30 fps sensor bridges 60 fps CFR slots), BEFORE display swapBuffers.
            if (newCameraFrame && sinks.isNotEmpty()) {
                val now = System.nanoTime()
                val prevTex = if (hasPrevGraded && sinkScene === scene) prevGradedFbo?.texture ?: sinkScene.texture else sinkScene.texture
                for (sink in sinks) {
                    val s = sink.eglSurface ?: continue
                    val slotFn = sink.slotsFor
                    if (sink.forcedCfrFps > 0 && slotFn != null) {
                        val slots = slotFn(frameTimestampNs, now)
                        if (slots.isEmpty()) continue
                        core.makeCurrent(s)
                        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                        GLES30.glViewport(0, 0, sink.width, sink.height)
                        for (slot in slots) {
                            copy(sinkScene.texture, rotated90 = sink.rotate90, prevTexture = prevTex, blend = slot.blendAlpha)
                            core.setPresentationTime(s, slot.ptsNs)
                            core.swapBuffers(s)
                        }
                    } else {
                        val pts = sink.ptsFor(frameTimestampNs, now) ?: continue
                        core.makeCurrent(s)
                        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                        GLES30.glViewport(0, 0, sink.width, sink.height)
                        copy(sinkScene.texture, rotated90 = sink.rotate90)
                        core.setPresentationTime(s, pts)
                        core.swapBuffers(s)
                    }
                }
                core.makeCurrent(target ?: pbuffer!!)
            }

            // [4]+[5] backdrop blur + liquid glass composite to screen on EVERY camera frame (full 60 fps
            // smooth viewfinder!). While actively encoding 60 fps (video or active Live Photo burst),
            // update the frosted 1/4-res blur backdrop every 3rd frame (visually identical behind the
            // small glass pills) to save 2 FBO passes/frame and keep encoder pacing rock-solid at 60 fps.
            val activeEncodeNow = recordingActive || sinks.any { it.background && it.isActive() }
            val highFpsEncodeNow = highFpsRecording || sinks.any { it.background && it.forcedCfrFps >= 60 && it.isActive() }
            if (target != null && windowW > 0 && windowH > 0) {
                val needBlur = !highFpsEncodeNow || cachedBackdropTex == 0 || (blurFrameCounter % 3 == 0)
                blurFrameCounter++
                val backdrop = if (needBlur) {
                    blur(scene, spread = 1.6f, iterations = 1).also { cachedBackdropTex = it }
                } else {
                    cachedBackdropTex
                }
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                GLES30.glViewport(0, 0, windowW, windowH)
                composite(scene, backdrop, rect, q)
                core.swapBuffers(target)
            }

            // Zero-copy ping-pong swap so prevGradedFbo always holds the previous graded frame
            // for smooth 60 fps temporal bridge blending when needed.
            if (newCameraFrame && gradedFbo != null && prevGradedFbo != null && scene === gradedFbo) {
                val tmp = prevGradedFbo
                prevGradedFbo = gradedFbo
                gradedFbo = tmp
                hasPrevGraded = true
            }

            // [6] histogram (skip glReadPixels flush during ANY active video/Live Photo capture so GPU never stalls!)
            frameCount++
            if (histogramEnabled && !activeEncodeNow && frameCount % 6 == 0) readHistogram(scene)
        } catch (t: Throwable) {
            Log.e(TAG, "drawFrame failed", t)
        }
        updateStats(System.nanoTime() - t0, input)
    }

    /**
     * Samples the gyro stabilizer once per genuine camera frame: correction for the first and the
     * last sensor row (rolling shutter). Both are zero when EIS is off or the stream is mirrored.
     */
    private fun sampleStabilization() {
        val st = stabilizer
        if (st != null && !mirrored) {
            val inp = active
            val swap = rotationDeg == 90 || rotationDeg == 270
            val bufAspect = if (inp != null && inp.w > 0 && inp.h > 0) {
                if (swap) inp.h.toFloat() / inp.w.toFloat() else inp.w.toFloat() / inp.h.toFloat()
            } else {
                9f / 16f
            }
            st.correctionsForFrame(frameTimestampNs, displayRotationDeg, stab, stabB, bufAspect)
            rsActive = true
        } else {
            stab[0] = 0f; stab[1] = 0f; stab[2] = 0f
            stabB[0] = 0f; stabB[1] = 0f; stabB[2] = 0f
            rsActive = false
        }
    }

    /**
     * uUvMatrix = T(.5) · Rz(rotation) · Mirror · [EIS: T(dx,dy) · S(1/a,1) · Rz(θ) · S(a,1) · S(1/margin)] · Fill · T(-.5)
     * Maps upright output uv to (pre-SurfaceTexture-transform) buffer uv.
     *
     * Roll rotation is sandwiched with the upright sensor-buffer aspect ratio `bufAspect` so
     * rotation is strictly Euclidean (zero parallelogram shear on 9:16 / 4:3 frames).
     */
    private fun buildUvMatrix(out: FloatArray, withStabilization: Boolean, s: FloatArray = stab) {
        Matrix.setIdentityM(out, 0)
        Matrix.translateM(out, 0, 0.5f, 0.5f, 0f)
        Matrix.rotateM(out, 0, rotationDeg.toFloat(), 0f, 0f, 1f)
        if (mirrored) Matrix.scaleM(out, 0, -1f, 1f, 1f)
        val st = stabilizer
        if (withStabilization && st != null && !mirrored) {
            val inp = active
            val swap = rotationDeg == 90 || rotationDeg == 270
            val bufAspect = if (inp != null && inp.w > 0 && inp.h > 0) {
                if (swap) inp.h.toFloat() / inp.w.toFloat() else inp.w.toFloat() / inp.h.toFloat()
            } else {
                9f / 16f
            }
            Matrix.translateM(out, 0, s[0], s[1], 0f)
            Matrix.scaleM(out, 0, 1f / bufAspect, 1f, 1f)
            Matrix.rotateM(out, 0, s[2], 0f, 0f, 1f)
            Matrix.scaleM(out, 0, bufAspect, 1f, 1f)
            val m = 1f / st.cropMargin
            Matrix.scaleM(out, 0, m, m, 1f)
        }
        val ez = extraDigitalZoom.coerceAtLeast(1f)
        Matrix.scaleM(out, 0, fillSx / ez, fillSy / ez, 1f)
        Matrix.translateM(out, 0, -0.5f, -0.5f, 0f)
    }

    private fun blur(src: GlFramebuffer, spread: Float, iterations: Int): Int {
        val a = blurA!!
        val b = blurB!!
        GLES30.glUseProgram(blurProgram)
        GLES30.glUniformMatrix4fv(blurU["uUvMatrix"], 1, false, GradeBinder.IDENTITY, 0)
        GLES30.glUniform1i(blurU["uInput"], 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        var input = src.texture
        var inputW = src.width.toFloat()
        var inputH = src.height.toFloat()
        repeat(iterations) { i ->
            val k = spread * (1f + i * 0.75f)
            // horizontal (downsampling on the first iteration: step measured in target texels)
            a.bind()
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, input)
            GLES30.glUniform2f(blurU["uStep"], k * (inputW / a.width) / inputW, 0f)
            GlUtil.drawQuad()
            // vertical
            b.bind()
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, a.texture)
            GLES30.glUniform2f(blurU["uStep"], 0f, k / a.height)
            GlUtil.drawQuad()
            input = b.texture
            inputW = b.width.toFloat()
            inputH = b.height.toFloat()
        }
        return b.texture
    }

    private fun composite(scene: GlFramebuffer, backdrop: Int, rect: PreviewRect, q: QualityProfile) {
        GLES30.glUseProgram(compositeProgram)
        val u = compositeU
        GLES30.glUniformMatrix4fv(u["uUvMatrix"], 1, false, GradeBinder.IDENTITY, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, scene.texture)
        GLES30.glUniform1i(u["uScene"], 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, backdrop)
        GLES30.glUniform1i(u["uBlur"], 1)
        GLES30.glUniform2f(u["uResolution"], windowW.toFloat(), windowH.toFloat())
        GLES30.glUniform4f(u["uPreviewRect"], rect.left, rect.top, rect.width, rect.height)

        val regions = glassRegions
        val n = minOf(regions.size, 10)
        for (i in 0 until n) {
            val g = regions[i]
            rectData[i * 4] = g.left
            rectData[i * 4 + 1] = g.top
            rectData[i * 4 + 2] = g.width
            rectData[i * 4 + 3] = g.height
            radiiData[i] = g.cornerRadius
        }
        if (n > 0) {
            GLES30.glUniform4fv(u["uRects"], n, rectData, 0)
            GLES30.glUniform1fv(u["uRadii"], n, radiiData, 0)
        }
        GLES30.glUniform1i(u["uRectCount"], n)
        GLES30.glUniform1f(u["uRefraction"], if (q.glassRefraction) 1f else 0f)
        // COHESION.reachMax = 6 CSS px (bilalgursen/liquid-glass v3.2): crisp liquid bridge when controls touch.
        GLES30.glUniform1f(u["uMerge"], 6f * displayDensity)
        val tint = glassTint
        GLES30.glUniform4f(u["uGlassTint"], tint.r, tint.g, tint.b, tint.amount)
        GLES30.glUniform1f(u["uReflectivity"], glassReflectivity)
        GLES30.glUniform1f(u["uDensity"], displayDensity)
        GLES30.glUniform1f(u["uAmbientDim"], 0.42f)
        GLES30.glUniform1f(u["uPeaking"], if (peaking && q.focusPeaking) 1f else 0f)
        GLES30.glUniform1f(u["uZebra"], if (zebra) 1f else 0f)
        GLES30.glUniform2f(u["uSceneTexel"], 1f / sceneW, 1f / sceneH)
        val flashAge = (System.nanoTime() - flashStartNs) / 1e6f
        val flash = if (flashStartNs != 0L && flashAge < 140f) (1f - flashAge / 140f) * 0.85f else 0f
        GLES30.glUniform1f(u["uFlash"], flash)
        GLES30.glUniform1f(u["uTime"], ((System.nanoTime() - startNs) / 1e9f) % 1000f)
        GlUtil.drawQuad()
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
    }

    private fun copy(texture: Int, rotated90: Boolean = false, prevTexture: Int = texture, blend: Float = 1f) {
        GLES30.glUseProgram(copyProgram)
        GLES30.glUniformMatrix4fv(copyU["uUvMatrix"], 1, false, if (rotated90) ROTATE_90_UV else GradeBinder.IDENTITY, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        GLES30.glUniform1i(copyU["uInput"], 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, prevTexture)
        GLES30.glUniform1i(copyU["uPrev"], 1)
        GLES30.glUniform1f(copyU["uBlend"], blend)
        GlUtil.drawQuad()
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
    }

    private fun readHistogram(scene: GlFramebuffer) {
        val fbo = histFbo ?: GlFramebuffer(64, 64).also { histFbo = it }
        fbo.bind()
        copy(scene.texture)
        histBuffer.clear()
        GLES30.glReadPixels(0, 0, 64, 64, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, histBuffer)
        val bins = IntArray(64)
        for (i in 0 until 64 * 64) {
            val r = histBuffer.get(i * 4).toInt() and 0xFF
            val g = histBuffer.get(i * 4 + 1).toInt() and 0xFF
            val b = histBuffer.get(i * 4 + 2).toInt() and 0xFF
            val l = (r * 54 + g * 183 + b * 19) shr 8
            bins[(l shr 2).coerceIn(0, 63)]++
        }
        _histogram.value = bins
    }

    // ------------------------------------------------------------- resources

    private fun ensurePrograms(heavy: Boolean) {
        if (programsHeavy == heavy) return
        deletePrograms()
        val defines = if (heavy) listOf("HEAVY") else emptyList()
        gradeProgram = shaders.program("camera.vert", "grade.frag", defines, oes = true)
        gradeU = Uniforms(gradeProgram)
        blurProgram = shaders.program("quad.vert", "blur.frag")
        blurU = Uniforms(blurProgram)
        portraitProgram = shaders.program("quad.vert", "portrait.frag")
        portraitU = Uniforms(portraitProgram)
        compositeProgram = shaders.program("quad.vert", "composite.frag")
        compositeU = Uniforms(compositeProgram)
        copyProgram = shaders.program("quad.vert", "copy.frag")
        copyU = Uniforms(copyProgram)
        programsHeavy = heavy
    }

    private fun deletePrograms() {
        listOf(gradeProgram, blurProgram, portraitProgram, compositeProgram, copyProgram)
            .filter { it != 0 }
            .forEach { GLES30.glDeleteProgram(it) }
        gradeProgram = 0; blurProgram = 0; portraitProgram = 0; compositeProgram = 0; copyProgram = 0
        programsHeavy = null
    }

    /** Computes the crop "fill" and (re)allocates FBOs when the scene size changes. */
    private fun ensureScene(input: Input, targetAspect: Float, q: QualityProfile) {
        val swap = rotationDeg == 90 || rotationDeg == 270
        val upW = if (swap) input.h else input.w
        val upH = if (swap) input.w else input.h
        val camAspect = upW.toFloat() / upH
        var w: Float
        var h: Float
        if (camAspect > targetAspect) {
            fillSx = targetAspect / camAspect; fillSy = 1f
            h = upH.toFloat(); w = h * targetAspect
        } else {
            fillSx = 1f; fillSy = camAspect / targetAspect
            w = upW.toFloat(); h = w / targetAspect
        }
        val long = maxOf(w, h)
        val capLong = if (maxSceneLongEdge > 0) maxSceneLongEdge else q.previewMaxLongEdge
        if (long > capLong) {
            val s = capLong / long
            w *= s; h *= s
        }
        val newW = (w.roundToInt() / 2 * 2).coerceAtLeast(2)
        val newH = (h.roundToInt() / 2 * 2).coerceAtLeast(2)
        if (newW == sceneW && newH == sceneH && gradedFbo != null && blurDs == q.blurDownsample) return
        releaseFbos()
        sceneW = newW
        sceneH = newH
        blurDs = q.blurDownsample
        gradedFbo = GlFramebuffer(sceneW, sceneH)
        prevGradedFbo = GlFramebuffer(sceneW, sceneH)
        hasPrevGraded = false
        // Allocate the full-size portrait target only when bokeh is enabled.
        val bw = (sceneW / blurDs).coerceAtLeast(8)
        val bh = (sceneH / blurDs).coerceAtLeast(8)
        blurA = GlFramebuffer(bw, bh)
        blurB = GlFramebuffer(bw, bh)
        sceneSize = sceneW to sceneH
    }

    private fun releaseFbos() {
        listOfNotNull(gradedFbo, prevGradedFbo, sinkRawFbo, portraitFbo, blurA, blurB, histFbo).forEach { it.release() }
        gradedFbo = null; prevGradedFbo = null; sinkRawFbo = null; hasPrevGraded = false; portraitFbo = null; blurA = null; blurB = null; cachedBackdropTex = 0; histFbo = null
    }

    private fun uploadLook() {
        val l = look
        lutTex = luts.get(l.filter.lutAsset)
        curveTex = GlUtil.uploadCurveTexture(curveTex, l.curve.bakeRgba())
        lookDirty = false
    }

    private fun releaseInputGl(input: Input) {
        input.st.setOnFrameAvailableListener(null)
        input.st.release()
        input.surface.release()
        GlUtil.deleteTexture(input.tex)
    }

    private fun updateStats(cpuNs: Long, input: Input) {
        statFrames++
        statCpuNs += cpuNs
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - statStartMs
        if (elapsed >= 1000) {
            _stats.value = RenderStats(
                fps = statFrames * 1000f / elapsed,
                frameCpuMs = statCpuNs / 1e6f / statFrames,
                sceneWidth = sceneW,
                sceneHeight = sceneH,
                cameraWidth = input.w,
                cameraHeight = input.h,
                tierLabel = quality.tier.name,
            )
            statFrames = 0
            statCpuNs = 0
            statStartMs = now
        }
    }

    private companion object {
        /**
         * UV transform `T(0.5, 0.5) * Rz(-90°) * T(-0.5, -0.5)` mapping a landscape buffer
         * `(u, v)` to an upright portrait scene `(v, 1 - u)`. Paired with `orientationHint + 90`
         * in MP4 muxer so portrait 4K encodes cleanly on landscape-only MediaCodec hardware.
         */
        val ROTATE_90_UV: FloatArray = FloatArray(16).also { m ->
            Matrix.setIdentityM(m, 0)
            Matrix.translateM(m, 0, 0.5f, 0.5f, 0f)
            Matrix.rotateM(m, 0, -90f, 0f, 0f, 1f)
            Matrix.translateM(m, 0, -0.5f, -0.5f, 0f)
        }
    }
}
