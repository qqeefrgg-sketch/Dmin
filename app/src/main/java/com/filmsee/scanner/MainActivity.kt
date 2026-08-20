package com.filmsee.scanner

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.DngCreator
import android.media.Image
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.os.SystemClock
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(), SensorEventListener {

    private lateinit var glView: GLSurfaceView
    private lateinit var overlay: OverlayView
    private lateinit var leftRail: LinearLayout
    private lateinit var panel: LinearLayout
    private lateinit var panelCols: LinearLayout
    private lateinit var thumbBtn: ImageButton
    private lateinit var panelBtn: TextView

    private val renderer = FilmRenderer()
    private lateinit var camera: CameraController

    private val adjust = Adjust()
    private var filmType = FilmType.C41
    private var profile = FilmProfile.of(FilmType.C41)

    private var lenses: List<LensInfo> = emptyList()
    private var lensIndex = 0

    private var aspectIndex = 0
    private var wantDng = false
    private var saveNegative = false
    private var maxQuality = false
    private var autoBaseExposure = true
    private var busy = false
    private var glReady = false

    private var rotationOffset = 0
    private val prefs by lazy { getSharedPreferences("filmsee", MODE_PRIVATE) }

    private var lastUri: Uri? = null
    private val saveExec = Executors.newSingleThreadExecutor()

    private val chipRefreshers = ArrayList<() -> Unit>()
    private val rows = ArrayList<Row>()

    private var sensorManager: SensorManager? = null
    private var lastEvAdjust = 0L
    private var lastGainAdjust = 0L
    private var gainSettled = false
    private var evErrSign = 0
    private var lastMeterPush = 0L
    private var pendingMeter: FloatArray? = null

    // ---------------------------------------------------------------- 生命周期

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        glView = findViewById(R.id.glView)
        overlay = findViewById(R.id.overlay)
        leftRail = findViewById(R.id.leftRail)
        panel = findViewById(R.id.panel)
        panelCols = findViewById(R.id.panelCols)
        thumbBtn = findViewById(R.id.thumbBtn)
        panelBtn = findViewById(R.id.panelBtn)

        adjust.resetTo(profile)
        renderer.profile = profile
        renderer.adjust = adjust

        glView.setEGLContextClientVersion(3)
        glView.setRenderer(renderer)
        glView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY

        camera = CameraController(this)
        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager

        rotationOffset = prefs.getInt(KEY_ROT_OFFSET, 0)
        renderer.rotationOffset = rotationOffset

        wireRenderer()
        wireOverlay()
        buildRails()
        buildPanel()
        watchRotation()

        findViewById<View>(R.id.shutterBtn).setOnClickListener { shoot() }
        findViewById<View>(R.id.autoBtn).setOnClickListener { reAnalyze() }
        panelBtn.setOnClickListener { togglePanel() }
        findViewById<View>(R.id.panelCloseBtn).setOnClickListener { togglePanel() }
        thumbBtn.setOnClickListener {
            lastUri?.let {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(it, "image/*")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    })
                } catch (_: Exception) { toast("没有可用的看图应用") }
            }
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) openCamera()
            else toast("没有相机权限，没法扫底片")
        }
    }

    override fun onResume() {
        super.onResume()
        glView.onResume()
        sensorManager?.let { sm ->
            val s = sm.getDefaultSensor(Sensor.TYPE_GRAVITY)
                ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            if (s != null) sm.registerListener(this, s, SensorManager.SENSOR_DELAY_UI)
        }
        // 相机不在这里开：GLSurfaceView 每次 onResume 都会重建 EGL 上下文并回调
        // onGlReady，统一由那条路径开，避免重复打开。
    }

    override fun onPause() {
        camera.close()
        sensorManager?.unregisterListener(this)
        glView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        renderer.release()
        saveExec.shutdown()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 接线

    private fun wireRenderer() {
        renderer.onGlReady = {
            runOnUiThread {
                glReady = true
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                    == PackageManager.PERMISSION_GRANTED
                ) openCamera()
            }
        }
        renderer.onFatal = { msg -> runOnUiThread { toast(msg) } }
        renderer.onPreviewRect = { r: RectF ->
            runOnUiThread {
                overlay.previewRect = r
                overlay.pushCrop()
            }
        }
        renderer.onAnalysis = { a, _ ->
            runOnUiThread { onAnalysis(a) }
        }
        renderer.onSharpness = { v ->
            runOnUiThread {
                overlay.sharpness = v
                if (v > overlay.sharpPeak) overlay.sharpPeak = v else overlay.sharpPeak *= 0.998f
                overlay.invalidate()
            }
        }
    }

    private fun wireOverlay() {
        overlay.onCropChanged = { l, t, r, b ->
            renderer.cropL = l; renderer.cropT = t; renderer.cropR = r; renderer.cropB = b
            // 测光区跟着框走，但重设 repeating request 很贵，节流一下
            pendingMeter = Geometry.displayRectToBuffer(l, t, r, b, renderer.effectiveRotation)
            val now = SystemClock.uptimeMillis()
            if (now - lastMeterPush > 250) {
                lastMeterPush = now
                pendingMeter?.let { camera.setMeterRect(it) }
                pendingMeter = null
            } else {
                overlay.postDelayed({
                    pendingMeter?.let { camera.setMeterRect(it); pendingMeter = null }
                }, 280)
            }
        }
        overlay.onTapFocus = { u, v ->
            // 满屏模式下屏幕铺的是框内那一块，先映射回整幅画面的坐标
            val du: Float
            val dv: Float
            if (renderer.cropFill) {
                du = renderer.cropL + u * (renderer.cropR - renderer.cropL)
                dv = renderer.cropT + v * (renderer.cropB - renderer.cropT)
            } else {
                du = u; dv = v
            }
            val t = Geometry.displayPointToBuffer(du, dv, renderer.effectiveRotation)
            camera.focusAt(t[0], t[1])
            refreshChips()
        }
        overlay.onPinchZoom = { f -> camera.setZoom(camera.zoom * f); refreshChips() }
    }

    private fun openCamera() {
        // 预览 Surface 来自 GL 线程建的 SurfaceTexture，没建好就开相机会直接崩
        if (!glReady) return
        lenses = camera.listBackLenses()
        if (lenses.isEmpty()) { toast("没找到后置摄像头"); return }
        lensIndex = lensIndex.coerceIn(0, lenses.size - 1)

        camera.onError = { runOnUiThread { toast(it) } }
        camera.onReady = {
            runOnUiThread {
                renderer.desiredRotation = computeRotation()
                overlay.pushCrop()
                refreshChips()
                // 长焦挡最近对焦距离更短，翻拍 135 底片基本靠它
                val l = lenses[lensIndex]
                if (l.closestCm > 0f) {
                    toast("${l.label}  最近对焦 ${l.closestCm.roundToInt()}cm")
                }
            }
        }
        camera.onState = { _, _, afState, _ ->
            overlay.afLocked = afState == android.hardware.camera2.CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
        }
        camera.open(lenses[lensIndex], maxQuality) { size: Size -> renderer.createCameraSurface(size) }
    }

    /**
     * 设备方向随时可能变（sensorLandscape 左右横都合法），而且 App 刚起来时
     * display.rotation 可能还停在竖屏。所以每次布局变化都重算一遍，不能只在开相机时算。
     */
    private fun watchRotation() {
        val root = findViewById<View>(R.id.root)
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            renderer.desiredRotation = computeRotation()
        }
    }

    private fun computeRotation(): Int {
        val d = when (display?.rotation ?: Surface.ROTATION_0) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return ((camera.sensorOrientation - d) + 360) % 360
    }

    // ---------------------------------------------------------------- 自动分析

    private fun onAnalysis(a: Analysis) {
        // 死区：小于这个幅度就不动。开环解算已经不会漂了，
        // 这一层只是挡住传感器噪声带来的末位跳动。
        if (adjust.autoExposure && abs(a.exposure - adjust.exposure) > 0.03f)
            adjust.exposure = a.exposure
        if (adjust.autoContrast && abs(a.contrast - adjust.contrast) > 0.015f)
            adjust.contrast = a.contrast
        if (adjust.autoTemp && abs(a.tempK - adjust.tempK) > 40f)
            adjust.tempK = a.tempK
        if (adjust.autoTint && abs(a.tint - adjust.tint) > 1.0f)
            adjust.tint = a.tint
        if (adjust.autoSaturation && abs(a.saturation - adjust.saturation) > 0.015f)
            adjust.saturation = a.saturation

        overlay.analysis = a
        overlay.debugText = renderer.debugInfo()
        overlay.invalidate()

        driveBaseExposure(a)
        driveBaseCalibration(a)
        if (panel.visibility == View.VISIBLE) refreshRows()
    }

    /**
     * 片基校准闭环：慢慢推 ISP 的 Bayer 增益，直到片基三通道等亮。
     * 收敛后蓝通道能多拿两三档信噪比，暗部不再发脏。
     * 比曝光环快一倍，是标准的内外环串级，两边都带阻尼，不会打架。
     */
    private fun driveBaseCalibration(a: Analysis) {
        if (!camera.baseCalibration || renderer.freezeAnalysis) return
        val now = SystemClock.uptimeMillis()
        if (now - lastGainAdjust < 700) return
        val mx = max(a.baseLinearMax, 1e-4f)
        val r = mx / max(a.baseLinear[0], 1e-4f)
        val g = mx / max(a.baseLinear[1], 1e-4f)
        val b = mx / max(a.baseLinear[2], 1e-4f)
        val worst = maxOf(abs(r - 1f), abs(g - 1f), abs(b - 1f))
        // 收敛后就停手。带迟滞：偏离超过 18% 才重新介入，
        // 否则这个环会和曝光环互相追着跑。
        if (gainSettled && worst < 0.18f) return
        if (worst < 0.06f) { gainSettled = true; return }
        gainSettled = false
        lastGainAdjust = now
        camera.nudgeGains(r, g, b)
        refreshChips()
    }

    /**
     * 让相机曝光把片基（画面里最亮的部分）稳定在接近溢出但不溢出的位置。
     * 片基一旦过曝，画面的黑场信息就永久丢了，后期怎么调都救不回来；
     * 曝光不足则暗部撞噪点底，颜色会发脏。这是扫描质量的地基。
     */
    private fun driveBaseExposure(a: Analysis) {
        if (!autoBaseExposure || renderer.freezeAnalysis || camera.aeLocked) return
        val now = SystemClock.uptimeMillis()
        if (now - lastEvAdjust < 1200) return

        val step = camera.evStepValue()
        if (step <= 0f) return
        val err = AutoAnalyzer.log2(TARGET_BASE / max(a.baseLinearMax, 1e-4f))

        // 关键：死区必须比一个步进大。EV 补偿最小只能走 1/3 档，
        // 早先死区只有 0.12 档——永远跨不过去，于是每次都过冲再回来，
        // 画面就周期性地一亮一暗，颜色跟着色阶一起来回变。
        if (abs(err) < step * 1.2f) { evErrSign = 0; return }

        // 再要求连续两次同号，挡掉手抖和对焦造成的瞬时误差
        val sign = if (err > 0f) 1 else -1
        if (evErrSign != sign) { evErrSign = sign; lastEvAdjust = now; return }

        val delta = (err / step).roundToInt().coerceIn(-3, 3)
        if (delta == 0) return
        camera.setEvSteps(camera.evSteps + delta)
        evErrSign = 0
        lastEvAdjust = now
    }

    private fun reAnalyze() {
        adjust.allAuto(true)
        renderer.freezeAnalysis = false
        renderer.requestSnap()
        gainSettled = false
        evErrSign = 0
        overlay.sharpPeak = 0f
        refreshChips(); refreshRows()
        toast("已重新自动分析")
    }

    // ---------------------------------------------------------------- 左侧功能栏

    private fun buildRails() {
        val colA = column(); val colB = column()
        leftRail.removeAllViews()
        leftRail.addView(colA); leftRail.addView(colB)

        chip(colA, { "片型 ${filmType.short}" }) {
            filmType = FilmType.values()[(filmType.ordinal + 1) % FilmType.values().size]
            profile = FilmProfile.of(filmType)
            adjust.resetTo(profile)
            renderer.profile = profile
            renderer.requestSnap()
            renderer.freezeAnalysis = false
            refreshRows()
        }
        chip(colA, { if (lenses.isEmpty()) "镜头 —" else lenses[lensIndex].label }) {
            if (lenses.size > 1) {
                lensIndex = (lensIndex + 1) % lenses.size
                camera.close()
                openCamera()
            } else toast("这台设备只暴露了一颗后置镜头")
        }
        chip(colA, { camera.wbMode.label }) {
            val v = WbMode.values()
            camera.setWbMode(v[(camera.wbMode.ordinal + 1) % v.size])
            renderer.requestSnap()
        }
        chip(colA, {
            when (camera.focusMode) {
                FocusMode.CONTINUOUS -> "对焦 连续"
                FocusMode.TAP -> "对焦 单次"
                FocusMode.MANUAL -> "对焦 手动"
            }
        }) {
            val v = FocusMode.values()
            camera.setFocusMode(v[(camera.focusMode.ordinal + 1) % v.size])
            refreshRows()
        }
        chip(colA, { "变焦 %.1f×".format(camera.zoom) }) {
            val maxZ = camera.lens?.maxDigitalZoom ?: 4f
            val next = when {
                camera.zoom < 1.45f -> 1.5f
                camera.zoom < 1.95f -> 2f
                camera.zoom < 2.95f -> 3f
                else -> 1f
            }
            camera.setZoom(next.coerceAtMost(max(1f, maxZ)))
        }

        chip(colA, { if (saveNegative) "存原片 开" else "存原片 关" }) {
            saveNegative = !saveNegative
        }

        chip(colB, { "画幅 ${ASPECTS[aspectIndex].second}" }) {
            aspectIndex = (aspectIndex + 1) % ASPECTS.size
            overlay.frameAspect = ASPECTS[aspectIndex].first
            renderer.requestSnap()
        }
        chip(colB, { if (renderer.cropFill) "预览 满屏" else "预览 取景" }) {
            renderer.cropFill = !renderer.cropFill
            overlay.cropFill = renderer.cropFill
        }
        chip(colB, { if (renderer.peaking) "峰值 开" else "峰值 关" }) {
            renderer.peaking = !renderer.peaking
        }
        chip(colB, { if (renderer.freezeAnalysis) "色阶 冻结" else "色阶 实时" }) {
            renderer.freezeAnalysis = !renderer.freezeAnalysis
            if (renderer.freezeAnalysis) toast("色阶已冻结，构图微调不会再改颜色")
        }
        chip(colB, { if (wantDng) "DNG 存" else "DNG 关" }) {
            val ok = camera.lens?.hasRaw == true
            if (!ok) { toast("这颗镜头不支持 RAW"); return@chip }
            wantDng = !wantDng
        }
        chip(colA, { if (rotationOffset == 0) "旋转 自动" else "旋转 +$rotationOffset°" }) {
            rotationOffset = (rotationOffset + 90) % 360
            renderer.rotationOffset = rotationOffset
            prefs.edit().putInt(KEY_ROT_OFFSET, rotationOffset).apply()
        }

        chip(colB, { if (maxQuality) "画质 最高" else "画质 标准" }) {
            maxQuality = !maxQuality
            camera.close(); openCamera()
        }
        chip(colB, { if (overlay.showDebug) "诊断 开" else "诊断 关" }) {
            overlay.showDebug = !overlay.showDebug
        }
        chip(colB, {
            if (camera.baseCalibration) "片基 ${camera.gainsText()}" else "片基校准 关"
        }) {
            if (camera.baseCalibration) {
                camera.setBaseCalibration(false)
                toast("已关闭片基校准，白平衡交回 ISP")
            } else if (camera.setBaseCalibration(true)) {
                toast("片基校准中，对准空白片基处，两三秒后收敛")
            } else {
                toast("这颗镜头不支持手动白平衡")
            }
            renderer.requestSnap()
        }
        refreshChips()
    }

    private fun column(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(6) }
    }

    private fun chip(parent: LinearLayout, render: () -> String, onTap: () -> Unit) {
        val tv = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_round)
            setPadding(dp(8), dp(5), dp(8), dp(5))
            layoutParams = LinearLayout.LayoutParams(dp(92), ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = dp(5) }
            setOnClickListener { onTap(); refreshChips() }
        }
        parent.addView(tv)
        chipRefreshers.add { tv.text = render() }
    }

    private fun refreshChips() { for (r in chipRefreshers) r() }

    // ---------------------------------------------------------------- 调色面板

    private fun buildPanel() {
        val colA = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = dp(10) }
        }
        val colB = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        panelCols.addView(colA); panelCols.addView(colB)

        rows += Row(colA, "曝光", -3f, 3f, { "%+.2f".format(it) },
            { adjust.exposure }, { adjust.exposure = it },
            { adjust.autoExposure }, { adjust.autoExposure = it })
        rows += Row(colA, "反差", 0.55f, 2f, { "%.2f".format(it) },
            { adjust.contrast }, { adjust.contrast = it },
            { adjust.autoContrast }, { adjust.autoContrast = it })
        rows += Row(colA, "色温", 2000f, 12000f, { "%dK".format(it.toInt()) },
            { adjust.tempK }, { adjust.tempK = it },
            { adjust.autoTemp }, { adjust.autoTemp = it })
        rows += Row(colA, "色调", -100f, 100f, { "%+.0f".format(it) },
            { adjust.tint }, { adjust.tint = it },
            { adjust.autoTint }, { adjust.autoTint = it })
        rows += Row(colA, "饱和", 0f, 2f, { "%.2f".format(it) },
            { adjust.saturation }, { adjust.saturation = it },
            { adjust.autoSaturation }, { adjust.autoSaturation = it })

        rows += Row(colB, "黑场", 0f, 0.35f, { "%.2f".format(it) },
            { adjust.lift }, { adjust.lift = it }, null, null)
        rows += Row(colB, "高光", 0f, 1f, { "%.2f".format(it) },
            { adjust.roll }, { adjust.roll = it }, null, null)
        rows += Row(colB, "相机EV", -6f, 6f,
            { "%+.1f".format(it) },
            { camera.evSteps * camera.evStepValue() },
            { v ->
                autoBaseExposure = false
                camera.setEvSteps((v / max(camera.evStepValue(), 1e-3f)).roundToInt())
            },
            { autoBaseExposure }, { autoBaseExposure = it })
        rows += Row(colB, "对焦", 0f, 12f,
            { if (it < 0.05f) "无穷远" else "%.0fcm".format(100f / it) },
            { camera.manualDiopter },
            { v ->
                if (camera.focusMode != FocusMode.MANUAL) camera.setFocusMode(FocusMode.MANUAL)
                camera.setManualDiopter(v)
            }, null, null)
        rows += Row(colB, "峰值", 0.05f, 0.6f, { "%.2f".format(it) },
            { renderer.peakThreshold }, { renderer.peakThreshold = it }, null, null)

        refreshRows()
    }

    private fun refreshRows() { for (r in rows) r.refresh() }

    /** 一行滑块：名称 / 拖动条 / 数值 / 「自」开关。 */
    private inner class Row(
        parent: LinearLayout,
        name: String,
        private val lo: Float,
        private val hi: Float,
        private val fmt: (Float) -> String,
        private val get: () -> Float,
        private val set: (Float) -> Unit,
        private val getAuto: (() -> Boolean)?,
        private val setAuto: ((Boolean) -> Unit)?,
    ) {
        private val bar: SeekBar
        private val value: TextView
        private val autoChip: TextView?
        private var touching = false

        init {
            val rowView = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(34)
                )
            }
            rowView.addView(TextView(this@MainActivity).apply {
                text = name
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(0xCCFFFFFF.toInt())
                layoutParams = LinearLayout.LayoutParams(dp(42), ViewGroup.LayoutParams.WRAP_CONTENT)
            })
            bar = SeekBar(this@MainActivity).apply {
                max = 1000
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            rowView.addView(bar)
            value = TextView(this@MainActivity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(0xFFFFD27A.toInt())
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(dp(54), ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            rowView.addView(value)

            autoChip = if (getAuto != null) TextView(this@MainActivity).apply {
                text = "自"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                gravity = Gravity.CENTER
                setBackgroundResource(R.drawable.bg_chip)
                setTextColor(0xFF000000.toInt())
                layoutParams = LinearLayout.LayoutParams(dp(26), dp(22))
                    .apply { marginStart = dp(6) }
                val read = getAuto
                val write = setAuto
                setOnClickListener {
                    if (write != null) write(!read())
                    refresh()
                }
            } else null
            autoChip?.let { rowView.addView(it) }

            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    // 一动手就锁住，别再让自动分析把它抢回去
                    setAuto?.invoke(false)
                    val v = lo + (hi - lo) * p / 1000f
                    set(v)
                    value.text = fmt(v)
                    autoChip?.isSelected = false
                    autoChip?.setTextColor(0xFFFFFFFF.toInt())
                }
                override fun onStartTrackingTouch(sb: SeekBar) { touching = true }
                override fun onStopTrackingTouch(sb: SeekBar) { touching = false }
            })
            parent.addView(rowView)
        }

        fun refresh() {
            if (touching) return
            val v = get()
            bar.progress = (((v - lo) / (hi - lo)) * 1000f).toInt().coerceIn(0, 1000)
            value.text = fmt(v)
            val a = getAuto?.invoke() ?: false
            autoChip?.isSelected = a
            autoChip?.setTextColor(if (a) 0xFF201A12.toInt() else 0xFFFFFFFF.toInt())
        }
    }

    // ---------------------------------------------------------------- 拍摄

    private fun shoot() {
        if (busy) { toast("还在处理上一张"); return }
        if (camera.lens == null) { toast("相机还没准备好"); return }
        busy = true
        // 用实测的旋转角：JPEG 是缓冲朝向的，不经过 SurfaceTexture 的变换矩阵
        val rot = renderer.effectiveRotation
        val bufRect = Geometry.displayRectToBuffer(
            renderer.cropL, renderer.cropT, renderer.cropR, renderer.cropB, rot
        )
        val stamp = ImageSaver.timestamp()

        // DngCreator 用完这一帧相机就会把 Image 关掉，回调里必须同步写完
        val dngCb: (DngCreator, Image) -> Unit = { dng, img ->
            ImageSaver.saveDng(this, dng, img, "Dmin_${stamp}_raw")
        }

        camera.capture(
            wantRaw = wantDng,
            onJpeg = { bytes -> handleJpeg(bytes, bufRect, rot, stamp) },
            onDng = if (wantDng) dngCb else null,
            onFail = { msg -> runOnUiThread { toast(msg); busy = false } }
        )
    }

    /** 相机线程：只解码裁切框那一块，全图解码一张 5000 万像素 JPEG 会直接 OOM。 */
    private fun handleJpeg(bytes: ByteArray, bufRect: FloatArray, rot: Int, stamp: String) {
        val crop: Bitmap?
        try {
            val dec = BitmapRegionDecoder.newInstance(bytes, 0, bytes.size)
            val px = Geometry.bufferRectToPixels(bufRect, dec.width, dec.height)
            val area = (px[2] - px[0]).toLong() * (px[3] - px[1])
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inSampleSize = if (area > 34_000_000L) 2 else 1
            }
            crop = dec.decodeRegion(Rect(px[0], px[1], px[2], px[3]), opts)
            dec.recycle()
        } catch (e: Exception) {
            runOnUiThread { toast("裁切失败: ${e.message}"); busy = false }
            return
        }
        if (crop == null) {
            runOnUiThread { toast("裁切失败"); busy = false }
            return
        }

        val src = crop
        // 冻结状态下沿用当前色阶；否则用真正拍下来的这一帧重算，吸收预览流和成片流的差异
        renderer.enqueueStill(src, reAnalyze = !renderer.freezeAnalysis) { out ->
            src.recycle()
            if (out == null) {
                runOnUiThread { toast("处理失败"); busy = false }
                return@enqueueStill
            }
            saveExec.execute {
                val rotated = ImageSaver.rotate(out, rot)
                val name = "Dmin_$stamp"
                val uri = ImageSaver.saveJpeg(this, rotated, name)
                if (saveNegative) ImageSaver.saveRawJpeg(this, bytes, "${name}_neg")
                val w = rotated.width; val h = rotated.height
                rotated.recycle()
                runOnUiThread {
                    busy = false
                    if (uri != null) {
                        lastUri = uri
                        updateThumb(uri)
                        toast("已存 Pictures/Dmin  ${w}×${h}")
                    } else toast("保存失败")
                }
            }
        }
    }

    private fun updateThumb(uri: Uri) {
        saveExec.execute {
            try {
                val bmp = contentResolver.loadThumbnail(uri, Size(dp(92), dp(92)), null)
                runOnUiThread { thumbBtn.setImageBitmap(bmp) }
            } catch (_: Exception) { }
        }
    }

    // ---------------------------------------------------------------- 水平仪

    override fun onSensorChanged(event: SensorEvent) {
        val g = event.values
        if (g.size < 3) return
        val gx = g[0] / 9.81f
        val gy = g[1] / 9.81f
        // 传感器坐标系是相对机身的，屏幕转了要跟着转回来
        val (sx, sy) = when (display?.rotation ?: Surface.ROTATION_0) {
            Surface.ROTATION_90 -> Pair(-gy, gx)
            Surface.ROTATION_180 -> Pair(-gx, -gy)
            Surface.ROTATION_270 -> Pair(gy, -gx)
            else -> Pair(gx, gy)
        }
        overlay.tiltX = (-sx * LEVEL_GAIN).coerceIn(-1f, 1f)
        overlay.tiltY = (-sy * LEVEL_GAIN).coerceIn(-1f, 1f)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    // ---------------------------------------------------------------- 杂项

    private fun togglePanel() {
        val open = panel.visibility != View.VISIBLE
        panel.visibility = if (open) View.VISIBLE else View.GONE
        panelBtn.text = if (open) "收起" else "调色"
        if (open) refreshRows()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    companion object {
        private const val REQ_CAMERA = 11
        private const val KEY_ROT_OFFSET = "rot_offset"
        /** 片基目标线性亮度。留一点余量，别让最亮的通道贴到 1.0。 */
        private const val TARGET_BASE = 0.78f
        private const val LEVEL_GAIN = 6f

        private val ASPECTS = listOf(
            1.5f to "3:2 横",
            2f / 3f to "3:2 竖",
            1f to "1:1 (6×6)",
            4f / 3f to "4:3",
            7f / 6f to "6×7 横",
        )
    }
}
