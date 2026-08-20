package com.filmsee.scanner

import android.graphics.Bitmap
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import android.util.Log
import android.util.Size
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.max
import kotlin.math.min

private const val TAG = "DminRender"

class FilmRenderer : GLSurfaceView.Renderer {

    // ---- 外部注入的状态 ----
    @Volatile var profile: FilmProfile = FilmProfile.of(FilmType.C41)
    @Volatile var adjust: Adjust = Adjust()

    /** 裁切框，显示归一化坐标（左上原点，y 向下）。 */
    @Volatile var cropL = 0.10f
    @Volatile var cropT = 0.16f
    @Volatile var cropR = 0.90f
    @Volatile var cropB = 0.84f

    /**
     * 期望的旋转：把相机缓冲画面顺时针转多少度，屏幕上才是正的。
     * 由设备方向和传感器安装角算出来，见 MainActivity.computeRotation()。
     */
    @Volatile var desiredRotation = 0
    /** 用户手动修正量，0/90/180/270。实在自动判断不对时的兜底。 */
    @Volatile var rotationOffset = 0

    /**
     * 纹理坐标置换实际用的角度。它不等于 desiredRotation——
     * 有些机型的相机 HAL 会往 SurfaceTexture 的变换矩阵里塞旋转，
     * 这里每帧实测再补偿掉。
     */
    @Volatile var permRotation = 0
        private set
    /** 实测：当前管线把缓冲画面转了多少度。收敛后等于 desiredRotation。 */
    @Volatile var effectiveRotation = 0
        private set
    /** 实测：屏幕上应该按多大的宽高比画，才不会单方向拉伸。 */
    @Volatile var contentAspect = 1.3333f
        private set
    /** true = 只显示框内并铺满屏幕。 */
    @Volatile var cropFill = false
    @Volatile var peaking = false
    @Volatile var peakThreshold = 0.22f
    /** 冻结后不再更新色阶，构好图就该冻结，颜色才不会跟着手抖变。 */
    @Volatile var freezeAnalysis = false
    @Volatile var autoAnalysisOn = true

    // ---- 回调（在 GL 线程触发，调用方自行切线程）----
    var onGlReady: (() -> Unit)? = null
    var onFatal: ((String) -> Unit)? = null
    var onPreviewRect: ((RectF) -> Unit)? = null
    var onAnalysis: ((Analysis, Float) -> Unit)? = null
    /** 清晰度比颜色更新得快，单独走一条，手动对焦时才跟手。 */
    var onSharpness: ((Float) -> Unit)? = null

    // ---- GL 资源 ----
    private var oesTex = 0
    private var surfaceTexture: SurfaceTexture? = null
    private val texMatrix = FloatArray(16)
    private val identity = FloatArray(16)

    private var progDisplay: Program? = null
    private var progStatsOes: Program? = null
    private var progSharp: Program? = null
    private var progStill: Program? = null
    private var progStats2d: Program? = null

    private val quad = Quad()
    private val fullQuad = Quad()

    private var statsTarget: OffscreenTarget? = null
    private var sharpTarget: OffscreenTarget? = null
    private var statsPbo: PboRing? = null
    private var sharpPbo: PboRing? = null

    private var viewW = 1
    private var viewH = 1
    private var previewSize = Size(1920, 1440)
    private var frameCount = 0L
    private var lastFitW = -1f
    private var lastFitH = -1f
    private val cBL = FloatArray(2)
    private val cBR = FloatArray(2)
    private val cTL = FloatArray(2)
    private var correctTries = 0
    private var lastWant = -1
    private var lastStatsAt = 0L
    private var lastSharpAt = 0L

    // ---- 分析 ----
    private val analyzer = AutoAnalyzer(STATS_W, STATS_H)
    private val analysisExec = Executors.newSingleThreadExecutor()
    private val analysisBusy = AtomicBoolean(false)
    @Volatile private var snapRequested = false
    @Volatile var sharpness = 0f
        private set

    private val liveLevels = Levels()
    private var statsBytes = ByteArray(STATS_W * STATS_H * 16)
    private var statsCopy: ByteBuffer =
        ByteBuffer.allocateDirect(statsBytes.size).order(ByteOrder.nativeOrder())

    // ---- 成片任务 ----
    private class StillJob(val src: Bitmap, val reAnalyze: Boolean, val cb: (Bitmap?) -> Unit)
    @Volatile private var pendingStill: StillJob? = null

    // ---------------------------------------------------------------- 生命周期

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        try {
            initGl()
        } catch (e: Exception) {
            Log.e(TAG, "GL 初始化失败", e)
            onFatal?.invoke("GL 初始化失败: " + (e.message ?: e.toString()))
            return
        }
        onGlReady?.invoke()
    }

    private fun initGl() {
        Matrix.setIdentityM(identity, 0)
        Matrix.setIdentityM(texMatrix, 0)

        oesTex = GlUtil.createOesTexture()
        surfaceTexture = SurfaceTexture(oesTex)

        progDisplay = Program(Shaders.VERT, Shaders.fragDisplay(true))
        progStatsOes = Program(Shaders.VERT, Shaders.fragStats(true))
        progSharp = Program(Shaders.VERT, Shaders.fragSharp(true))
        progStill = Program(Shaders.VERT, Shaders.fragStill())
        progStats2d = Program(Shaders.VERT, Shaders.fragStats(false))

        statsTarget = OffscreenTarget(STATS_W, STATS_H).also { it.create() }
        sharpTarget = OffscreenTarget(SHARP_W, SHARP_H).also { it.create() }
        statsPbo = PboRing(statsTarget!!.readBytes).also { it.create() }
        sharpPbo = PboRing(sharpTarget!!.readBytes).also { it.create() }
        statsBytes = ByteArray(statsTarget!!.readBytes)
        statsCopy = ByteBuffer.allocateDirect(statsBytes.size).order(ByteOrder.nativeOrder())

        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_BLEND)
        GlUtil.checkGl("onSurfaceCreated")
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewW = max(1, width); viewH = max(1, height)
    }

    /** 相机线程调用，拿到预览 Surface。 */
    fun createCameraSurface(size: Size): Surface {
        previewSize = size
        val st = surfaceTexture!!
        st.setDefaultBufferSize(size.width, size.height)
        return Surface(st)
    }

    fun release() {
        analysisExec.shutdownNow()
        surfaceTexture?.release()
    }

    // ---------------------------------------------------------------- 绘制

    override fun onDrawFrame(gl: GL10?) {
        val st = surfaceTexture ?: return
        try {
            st.updateTexImage()
            st.getTransformMatrix(texMatrix)
        } catch (e: Exception) {
            return
        }
        frameCount++

        pendingStill?.let {
            pendingStill = null
            runStill(it)
        }

        drawPreview()

        // 按时间节流，不按帧数——帧率会变，用帧数控制速率不靠谱
        val now = android.os.SystemClock.uptimeMillis()
        if (autoAnalysisOn && !freezeAnalysis && now - lastStatsAt >= STATS_PERIOD_MS) {
            lastStatsAt = now
            runStatsPass()
        }
        if (now - lastSharpAt >= SHARP_PERIOD_MS) {
            lastSharpAt = now
            runSharpPass()
        }
    }

    /**
     * 实测当前采样几何：把四边形的三个角穿过 uSrcRect 和变换矩阵算到缓冲坐标里，
     * 量出屏幕水平/垂直方向在缓冲里各自跨了多少**像素**。
     *
     * 之所以不能靠"预览分辨率 + 假定的旋转角"去算，是因为相机 HAL 可能在变换矩阵里
     * 塞了旋转。那样一来四边形按 4:3 布局、里面装的却是 3:4 的内容，就会单方向拉伸。
     * 量出来的东西不会骗人。
     */
    private fun measureGeometry(srcRect: FloatArray) {
        val bw = previewSize.width.toFloat()
        val bh = previewSize.height.toFloat()
        mapCorner(0, srcRect, cBL)   // 左下
        mapCorner(1, srcRect, cBR)   // 右下
        mapCorner(2, srcRect, cTL)   // 左上

        // 变换后是原始纹理坐标：t=0 就是缓冲第一行，所以这已经是 y 向下了
        val hx = (cBR[0] - cBL[0]) * bw
        val hy = (cBR[1] - cBL[1]) * bh
        val vx = (cTL[0] - cBL[0]) * bw
        val vy = (cTL[1] - cBL[1]) * bh

        val hLen = kotlin.math.hypot(hx, hy)
        val vLen = kotlin.math.hypot(vx, vy)
        if (hLen > 1f && vLen > 1f) {
            contentAspect = hLen / vLen
            effectiveRotation = Geometry.directionToRotation(hx, hy)
        }
    }

    /** 复刻顶点着色器：uSrcRect 缩放偏移，再乘变换矩阵。 */
    private fun mapCorner(i: Int, src: FloatArray, out: FloatArray) {
        val u = quad.tex.get(i * 2)
        val v = quad.tex.get(i * 2 + 1)
        val tx = src[0] + u * src[2]
        val ty = src[1] + v * src[3]
        out[0] = texMatrix[0] * tx + texMatrix[4] * ty + texMatrix[12]
        out[1] = texMatrix[1] * tx + texMatrix[5] * ty + texMatrix[13]
    }

    private fun drawPreview() {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, viewW, viewH)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        val want = (((desiredRotation + rotationOffset) % 360) + 360) % 360

        // 闭环：量出当前实际转了多少，差多少就补多少。一帧收敛。
        // 不管矩阵里有没有旋转、是多少度，都能自己找回来。
        var srcRect = currentSrcRect()
        quad.setRotation(permRotation)
        measureGeometry(srcRect)
        if (effectiveRotation != want) {
            if (want != lastWant) { correctTries = 0; lastWant = want }
            // 正常一帧就收敛。要是矩阵里带镜像，补偿量永远对不上，
            // 那就别再改了——宁可方向不对，也不能每帧翻来翻去闪。
            if (correctTries < MAX_CORRECT_TRIES) {
                correctTries++
                permRotation = ((permRotation + want - effectiveRotation) % 360 + 360) % 360
                srcRect = currentSrcRect()
                quad.setRotation(permRotation)
                measureGeometry(srcRect)
            }
        } else {
            correctTries = 0
            lastWant = want
        }

        // 等比缩放塞进视口，不裁切——翻拍时需要看到整个画面才好对位
        val drawAspect = contentAspect
        val viewAspect = viewW.toFloat() / viewH
        var w = 1f; var h = 1f
        if (drawAspect > viewAspect) h = viewAspect / drawAspect else w = drawAspect / viewAspect
        quad.setClipRect(-w, -h, w, h)

        // 只在实际变化时上报，别每帧新建一个 RectF 喂给 GC
        if (kotlin.math.abs(w - lastFitW) > 1e-4f || kotlin.math.abs(h - lastFitH) > 1e-4f) {
            lastFitW = w; lastFitH = h
            onPreviewRect?.invoke(
                RectF(
                    (1f - w) * 0.5f * viewW, (1f - h) * 0.5f * viewH,
                    (1f + w) * 0.5f * viewW, (1f + h) * 0.5f * viewH
                )
            )
        }

        val p = progDisplay ?: return
        p.use()
        bindOes(p)
        p.mat4("uTexMatrix", texMatrix)
        p.v4("uSrcRect", srcRect[0], srcRect[1], srcRect[2], srcRect[3])
        p.v2("uTexel", 1f / previewSize.width, 1f / previewSize.height)
        p.f("uPeak", if (peaking) 1f else 0f)
        p.f("uPeakThresh", peakThreshold)
        applyConvert(p)
        quad.draw()
    }

    /** 裁切框在逻辑纹理空间里的矩形。置换角度用 permRotation，两者必须配套。 */
    private fun currentSrcRect(): FloatArray =
        if (cropFill) Geometry.displayRectToTex(cropL, cropT, cropR, cropB, permRotation)
        else FULL_RECT

    /** 统计和清晰度永远只看框内，和预览是不是满屏无关。 */
    private fun statsSrcRect(): FloatArray =
        Geometry.displayRectToTex(cropL, cropT, cropR, cropB, permRotation)

    private fun bindOes(p: Program) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        p.i("uTex", 0)
    }

    private fun applyConvert(p: Program) {
        val a = adjust
        val pr = profile
        synchronized(analyzer) {
            p.v3("uLogBase", liveLevels.logBase)
            p.v3("uLogRange", liveLevels.logRange)
            p.v3("uChanGamma", liveLevels.chanGamma)
        }
        p.f("uLinearInput", 0f)
        p.f("uInvert", if (pr.invert) 1f else 0f)
        p.f("uMono", if (pr.mono) 1f else 0f)
        p.f("uPrintGamma", pr.printGamma)
        p.f("uExposure", a.exposure)
        p.v3("uWbGain", WhiteBalance.gain(a.tempK, a.tint))
        p.f("uSaturation", a.saturation)
        p.f("uContrast", a.contrast)
        p.f("uLift", a.lift)
        p.f("uRoll", a.roll)
    }

    // ---------------------------------------------------------------- 统计

    /**
     * 只把裁切框内的画面渲进一张 128x86 的浮点小图，再异步读回来。
     * 框外的像素从来没进过这个缓冲，所以完全不影响色阶。
     */
    private fun runStatsPass() {
        val t = statsTarget ?: return
        val p = progStatsOes ?: return
        val pbo = statsPbo ?: return

        val src = statsSrcRect()
        t.bind()
        p.use()
        bindOes(p)
        p.mat4("uTexMatrix", texMatrix)
        p.v4("uSrcRect", src[0], src[1], src[2], src[3])
        p.f("uLinearInput", 0f)
        p.f("uOutSrgb", if (t.isFloat) 0f else 1f)
        // 3x3 取样铺开覆盖整个降采样块，避免只采到块中间几个像素
        p.v2("uTexel", src[2] / STATS_W / 3f, src[3] / STATS_H / 3f)
        fullQuad.setClipRect(-1f, -1f, 1f, 1f)
        fullQuad.setRotation(permRotation)
        fullQuad.draw()

        val data = pbo.cycle(STATS_W, STATS_H, t.readFormat, t.readType)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        if (data == null) return

        if (!analysisBusy.compareAndSet(false, true)) return
        val n = data.remaining()
        data.get(statsBytes, 0, min(n, statsBytes.size))
        statsCopy.clear(); statsCopy.put(statsBytes, 0, min(n, statsBytes.size)); statsCopy.flip()

        val kind = t.kind
        val snap = snapRequested
        snapRequested = false
        val prof = profile
        val adj = adjust

        analysisExec.execute {
            try {
                synchronized(analyzer) {
                    analyzer.submit(statsCopy, kind, prof, adj, snap)
                    liveLevels.copyFrom(analyzer.levels)
                }
                onAnalysis?.invoke(analyzer.analysis, sharpness)
            } catch (e: Exception) {
                Log.e(TAG, "分析失败", e)
            } finally {
                analysisBusy.set(false)
            }
        }
    }

    private fun runSharpPass() {
        val t = sharpTarget ?: return
        val p = progSharp ?: return
        val pbo = sharpPbo ?: return

        val src = statsSrcRect()
        t.bind()
        p.use()
        bindOes(p)
        p.mat4("uTexMatrix", texMatrix)
        p.v4("uSrcRect", src[0], src[1], src[2], src[3])
        p.f("uLinearInput", 0f)
        // 清晰度必须在原始分辨率上量，降采样图看不出虚焦
        p.v2("uTexel", 1f / previewSize.width, 1f / previewSize.height)
        fullQuad.setClipRect(-1f, -1f, 1f, 1f)
        fullQuad.setRotation(permRotation)
        fullQuad.draw()

        val data = pbo.cycle(SHARP_W, SHARP_H, t.readFormat, t.readType)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        if (data != null) {
            sharpness = SharpMeter.average(data, SHARP_W * SHARP_H, t.kind)
            onSharpness?.invoke(sharpness)
        }
    }

    /** 让下一轮分析直接吸附到结果，不做平滑。 */
    fun requestSnap() {
        snapRequested = true
        synchronized(analyzer) { analyzer.reset() }
    }

    fun currentLevels(): Levels {
        val out = Levels()
        synchronized(analyzer) { out.copyFrom(liveLevels) }
        return out
    }

    fun currentAnalysis(): Analysis = analyzer.analysis

    // ---------------------------------------------------------------- 成片

    /** 把已经裁好的全分辨率位图跑一遍同样的管线。会在 GL 线程执行。 */
    fun enqueueStill(src: Bitmap, reAnalyze: Boolean, cb: (Bitmap?) -> Unit) {
        pendingStill = StillJob(src, reAnalyze, cb)
    }

    private fun runStill(job: StillJob) {
        var tex = 0
        var target: OffscreenTarget? = null
        try {
            val w = job.src.width
            val h = job.src.height

            val t = IntArray(1); GLES30.glGenTextures(1, t, 0); tex = t[0]
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, job.src, 0)

            if (job.reAnalyze) reAnalyzeStill(tex)

            // 输出是给人看的 8bit 图，不用浮点缓冲——1200 万像素开 RGBA16F 要多吃近百兆显存
            target = OffscreenTarget(w, h, preferFloat = false)
            target.create()
            target.bind()

            val p = progStill!!
            p.use()
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
            p.i("uTex", 0)
            p.mat4("uTexMatrix", identity)
            p.v4("uSrcRect", 0f, 0f, 1f, 1f)
            applyConvert(p)

            // 用默认纹理坐标，不要额外翻转：
            // 位图上传是自上而下（纹理 v=0 是首行），glReadPixels 是自下而上，
            // 两次翻转正好抵消，回来的位图方向和输入一致。多翻一次成片就是倒的。
            val q = Quad()
            q.setClipRect(-1f, -1f, 1f, 1f)
            q.draw()

            val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
            GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
            buf.rewind()

            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            out.copyPixelsFromBuffer(buf)
            job.cb(out)
        } catch (e: Exception) {
            Log.e(TAG, "成片处理失败", e)
            job.cb(null)
        } finally {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            target?.release()
            if (tex != 0) GLES30.glDeleteTextures(1, intArrayOf(tex), 0)
        }
    }

    /**
     * 用真正拍下来的那一帧重算色阶。ISP 给预览流和成片流的曝光/色调映射可能有细微差别，
     * 重算一次能把这个差别吸收掉；滑块值保持用户看到的那一组，所见即所得。
     */
    private fun reAnalyzeStill(tex: Int) {
        val t = statsTarget ?: return
        val p = progStats2d ?: return
        t.bind()
        p.use()
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        p.i("uTex", 0)
        p.mat4("uTexMatrix", identity)
        p.v4("uSrcRect", 0f, 0f, 1f, 1f)
        p.f("uLinearInput", 0f)
        p.f("uOutSrgb", if (t.isFloat) 0f else 1f)
        p.v2("uTexel", 1f / STATS_W / 3f, 1f / STATS_H / 3f)

        val q = Quad()
        q.setClipRect(-1f, -1f, 1f, 1f)
        q.draw()

        val buf = ByteBuffer.allocateDirect(t.readBytes).order(ByteOrder.nativeOrder())
        GLES30.glReadPixels(0, 0, STATS_W, STATS_H, t.readFormat, t.readType, buf)
        buf.rewind()

        synchronized(analyzer) {
            analyzer.submit(buf, t.kind, profile, adjust, true)
            liveLevels.copyFrom(analyzer.levels)
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    /** 出问题时贴到界面上，一眼能看出是哪一环不对。 */
    fun debugInfo(): String =
        "buf ${previewSize.width}x${previewSize.height} view ${viewW}x$viewH " +
            "want=${(((desiredRotation + rotationOffset) % 360) + 360) % 360} " +
            "perm=$permRotation meas=$effectiveRotation asp=%.3f".format(contentAspect)

    companion object {
        private const val MAX_CORRECT_TRIES = 4
        private val FULL_RECT = floatArrayOf(0f, 0f, 1f, 1f)
        const val STATS_W = 128
        const val STATS_H = 86
        const val SHARP_W = 48
        const val SHARP_H = 32
        /** 自动分析每秒 3 次。再快人眼只会觉得数字在乱跳，对准确度没有帮助。 */
        private const val STATS_PERIOD_MS = 333L
        /** 清晰度不影响颜色，跑快点，手动对焦时找极值更跟手。 */
        private const val SHARP_PERIOD_MS = 120L
    }
}
