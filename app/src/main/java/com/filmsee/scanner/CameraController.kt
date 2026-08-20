package com.filmsee.scanner

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

private const val TAG = "DminCam"

/** 一颗物理镜头的能力。翻拍底片最关心最近对焦距离。 */
data class LensInfo(
    val id: String,
    val focalMm: Float,
    val equivMm: Int,
    val minFocusDiopter: Float,
    val hasRaw: Boolean,
    val maxDigitalZoom: Float,
    val activeArray: Rect,
) {
    /** 最近对焦距离，厘米。0 表示定焦镜头。 */
    val closestCm: Float get() = if (minFocusDiopter > 0.01f) 100f / minFocusDiopter else 0f

    val label: String
        get() {
            val name = when {
                equivMm <= 20 -> "超广"
                equivMm >= 60 -> "长焦"
                else -> "主摄"
            }
            val d = if (closestCm > 0f) "·${closestCm.roundToInt()}cm" else ""
            return "$name ${equivMm}mm$d"
        }
}

enum class FocusMode { CONTINUOUS, TAP, MANUAL }
enum class WbMode(val label: String) { AUTO("自动白平衡"), DAYLIGHT("日光固定"), LOCKED("锁定当前") }

class CameraController(private val context: Context) {

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var builder: CaptureRequest.Builder? = null

    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null

    var characteristics: CameraCharacteristics? = null
        private set
    var lens: LensInfo? = null
        private set
    var previewSize: Size = Size(1920, 1440)
        private set
    var jpegSize: Size = Size(4096, 3072)
        private set
    var sensorOrientation = 90
        private set

    // ---- 可调状态 ----
    var zoom = 1f
        private set
    var focusMode = FocusMode.CONTINUOUS
        private set
    var manualDiopter = 0f
        private set
    var wbMode = WbMode.DAYLIGHT
        private set
    var aeLocked = false
        private set
    var evSteps = 0
        private set

    /** 测光区，缓冲归一化坐标 (x, y, w, h)，y 向下——和 active array 同一套坐标系。 */
    private var meterRect = floatArrayOf(0.2f, 0.2f, 0.6f, 0.6f)

    // ---- 回调 ----
    var onState: ((iso: Int, exposureNs: Long, afState: Int, focusDiopter: Float) -> Unit)? = null
    var onError: ((String) -> Unit)? = null
    var onReady: (() -> Unit)? = null

    private var lastResult: TotalCaptureResult? = null

    // ---------------------------------------------------------------- 枚举

    fun listBackLenses(): List<LensInfo> {
        val out = ArrayList<LensInfo>()
        try {
            for (id in manager.cameraIdList) {
                val c = manager.getCameraCharacteristics(id)
                if (c.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
                val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
                val sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                val equiv = if (sensor != null && sensor.width > 0f) {
                    // 按对角线折算 35mm 等效
                    val diag = Math.hypot(sensor.width.toDouble(), sensor.height.toDouble())
                    (focal * 43.27 / diag).roundToInt()
                } else 26
                val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
                val hasRaw = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
                out.add(
                    LensInfo(
                        id = id,
                        focalMm = focal,
                        equivMm = equiv,
                        minFocusDiopter = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
                        hasRaw = hasRaw,
                        maxDigitalZoom = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4f,
                        activeArray = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, 4000, 3000),
                    )
                )
            }
        } catch (e: CameraAccessException) {
            Log.e(TAG, "枚举镜头失败", e)
        }
        // 主摄排前面，其余按等效焦距
        return out.sortedWith(compareBy({ abs(it.equivMm - 26) }, { it.equivMm }))
    }

    // ---------------------------------------------------------------- 打开

    @SuppressLint("MissingPermission")
    fun open(info: LensInfo, wantMaxJpeg: Boolean, previewSurfaceProvider: (Size) -> Surface) {
        close()
        thread = HandlerThread("DminCam").also { it.start() }
        handler = Handler(thread!!.looper)

        val c = manager.getCameraCharacteristics(info.id)
        characteristics = c
        lens = info
        sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val aa = info.activeArray
        val targetAspect = aa.width().toFloat() / aa.height()

        previewSize = pickSize(map.getOutputSizes(android.graphics.SurfaceTexture::class.java), targetAspect, 2_100_000, 3_000_000)
        val jpegCap = if (wantMaxJpeg) 60_000_000 else 13_500_000
        jpegSize = pickSize(map.getOutputSizes(ImageFormat.JPEG), targetAspect, jpegCap, jpegCap)

        Log.i(TAG, "镜头 ${info.label} 预览 $previewSize 成片 $jpegSize")

        jpegReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2)

        if (info.hasRaw) {
            val rawSizes = map.getOutputSizes(ImageFormat.RAW_SENSOR)
            if (rawSizes != null && rawSizes.isNotEmpty()) {
                val rs = rawSizes.maxByOrNull { it.width.toLong() * it.height }!!
                rawReader = ImageReader.newInstance(rs.width, rs.height, ImageFormat.RAW_SENSOR, 2)
            }
        }

        val previewSurface = previewSurfaceProvider(previewSize)

        manager.openCamera(info.id, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                device = camera
                createSession(previewSurface)
            }

            override fun onDisconnected(camera: CameraDevice) {
                camera.close(); device = null
            }

            override fun onError(camera: CameraDevice, error: Int) {
                camera.close(); device = null
                onError?.invoke("相机打开失败，错误码 $error")
            }
        }, handler)
    }

    private fun pickSize(sizes: Array<Size>?, aspect: Float, prefer: Int, cap: Int): Size {
        if (sizes == null || sizes.isEmpty()) return Size(1920, 1440)
        val matching = sizes.filter {
            abs(it.width.toFloat() / it.height - aspect) < 0.03f && it.width.toLong() * it.height <= cap
        }
        val pool = if (matching.isNotEmpty()) matching else sizes.filter { it.width.toLong() * it.height <= cap }
        if (pool.isEmpty()) return sizes.minByOrNull { it.width.toLong() * it.height }!!
        return pool.minByOrNull { abs(it.width.toLong() * it.height - prefer) }!!
    }

    private fun createSession(preview: Surface) {
        val dev = device ?: return
        val surfaces = ArrayList<Surface>()
        surfaces.add(preview)
        jpegReader?.let { surfaces.add(it.surface) }
        rawReader?.let { surfaces.add(it.surface) }

        try {
            @Suppress("DEPRECATION")
            dev.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    builder = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(preview)
                    }
                    applyAll()
                    startRepeating()
                    onReady?.invoke()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    onError?.invoke("相机会话配置失败")
                }
            }, handler)
        } catch (e: Exception) {
            onError?.invoke("创建会话异常: ${e.message}")
        }
    }

    // ---------------------------------------------------------------- 参数

    private fun applyAll() {
        val b = builder ?: return
        val c = characteristics ?: return

        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_CAPTURE_INTENT, CameraMetadata.CONTROL_CAPTURE_INTENT_PREVIEW)

        // 翻拍是静物，防抖只会让画面漂，关掉；光学防抖留着，手持有用
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        if (c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
        ) {
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
        }
        // 锐化会在颗粒边缘造假，关掉
        if (c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)?.contains(CameraMetadata.EDGE_MODE_OFF) == true) {
            b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
        }

        applyFocus()
        applyWb()
        applyZoomAndMetering()
        applyAe()
    }

    private fun applyFocus() {
        val b = builder ?: return
        when (focusMode) {
            FocusMode.CONTINUOUS ->
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            FocusMode.TAP ->
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
            FocusMode.MANUAL -> {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, manualDiopter)
            }
        }
    }

    private fun applyWb() {
        val b = builder ?: return
        if (baseCalibration) { applyGains(); return }
        when (wbMode) {
            // 自动白平衡在橙色片基上会疯跑，每移动一下手机颜色就变。
            // 日光固定给出可复现的一组增益，后面的分通道归一化会把剩下的偏色吃掉。
            WbMode.AUTO -> {
                b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
                b.set(CaptureRequest.CONTROL_AWB_LOCK, false)
            }
            WbMode.DAYLIGHT -> {
                b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT)
                b.set(CaptureRequest.CONTROL_AWB_LOCK, false)
            }
            WbMode.LOCKED -> {
                b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
            }
        }
    }

    private fun applyAe() {
        val b = builder ?: return
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
        b.set(CaptureRequest.CONTROL_AE_LOCK, aeLocked)
        b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evSteps)
    }

    /** 变焦用 SCALER_CROP_REGION，测光区坐标系跟它一致，不会算错。 */
    private fun applyZoomAndMetering() {
        val b = builder ?: return
        val aa = lens?.activeArray ?: return

        val z = zoom.coerceAtLeast(1f)
        val cw = (aa.width() / z).roundToInt()
        val ch = (aa.height() / z).roundToInt()
        val cx = aa.centerX(); val cy = aa.centerY()
        val crop = Rect(cx - cw / 2, cy - ch / 2, cx + cw / 2, cy + ch / 2)
        b.set(CaptureRequest.SCALER_CROP_REGION, crop)

        // 测光只看裁切框内。框外的灯箱亮边会把测光整个带偏。
        val mx0 = crop.left + (meterRect[0] * crop.width()).toInt()
        val my0 = crop.top + (meterRect[1] * crop.height()).toInt()
        val mx1 = crop.left + ((meterRect[0] + meterRect[2]) * crop.width()).toInt()
        val my1 = crop.top + ((meterRect[1] + meterRect[3]) * crop.height()).toInt()
        val mr = arrayOf(
            MeteringRectangle(
                Rect(
                    mx0.coerceIn(crop.left, crop.right - 2),
                    my0.coerceIn(crop.top, crop.bottom - 2),
                    mx1.coerceIn(crop.left + 1, crop.right),
                    my1.coerceIn(crop.top + 1, crop.bottom),
                ),
                MeteringRectangle.METERING_WEIGHT_MAX
            )
        )
        val c = characteristics
        if ((c?.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) > 0) {
            b.set(CaptureRequest.CONTROL_AE_REGIONS, mr)
        }
        if ((c?.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AWB) ?: 0) > 0) {
            b.set(CaptureRequest.CONTROL_AWB_REGIONS, mr)
        }
        if (focusMode != FocusMode.MANUAL &&
            (c?.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0
        ) {
            b.set(CaptureRequest.CONTROL_AF_REGIONS, mr)
        }
    }

    private val repeatingCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult
        ) {
            lastResult = result
            onState?.invoke(
                result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
                result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
                result.get(CaptureResult.CONTROL_AF_STATE) ?: -1,
                result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f,
            )
        }
    }

    private fun startRepeating() {
        val s = session ?: return
        val b = builder ?: return
        try {
            s.setRepeatingRequest(b.build(), repeatingCallback, handler)
        } catch (e: Exception) {
            Log.e(TAG, "启动预览失败", e)
        }
    }

    private fun refresh() {
        if (session == null || builder == null) return
        startRepeating()
    }

    // ---------------------------------------------------------------- 对外操作

    fun setZoom(z: Float) {
        val maxZ = lens?.maxDigitalZoom ?: 4f
        zoom = z.coerceIn(1f, max(1f, maxZ))
        applyZoomAndMetering(); refresh()
    }

    fun setMeterRect(bufRect: FloatArray) {
        meterRect = bufRect.copyOf()
        applyZoomAndMetering(); refresh()
    }

    fun setFocusMode(m: FocusMode) {
        focusMode = m
        applyFocus(); applyZoomAndMetering(); refresh()
        if (m == FocusMode.TAP) triggerAf()
    }

    fun setManualDiopter(d: Float) {
        manualDiopter = d.coerceIn(0f, lens?.minFocusDiopter ?: 10f)
        if (focusMode == FocusMode.MANUAL) { applyFocus(); refresh() }
    }

    fun setWbMode(m: WbMode) {
        if (baseCalibration) return   // 片基校准接管了白平衡
        wbMode = m; applyWb(); refresh()
    }

    // ------------------------------------------------ 片基白平衡校准

    /**
     * 橙色片基让传感器三个通道的信号量差出好几倍：R 快撑满时 B 可能只用了不到两成码值。
     * 反相时 B 要被大幅拉伸，噪点跟着放大，画面就"脏"、就"怪"。
     *
     * 这里直接改 ISP 的 Bayer 增益，让片基本身在采集阶段就接近中性，
     * 三个通道都用满动态范围。等价于在镜头前压了一片校色滤镜，但不用真买。
     */
    var baseCalibration = false
        private set

    private val gains = floatArrayOf(1f, 1f, 1f)   // R, G, B

    fun supportsManualWb(): Boolean {
        val modes = characteristics?.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
            ?: return false
        return modes.contains(CameraMetadata.CONTROL_AWB_MODE_OFF)
    }

    fun setBaseCalibration(on: Boolean): Boolean {
        if (on && !supportsManualWb()) return false
        baseCalibration = on
        if (on) {
            // 拿 ISP 自己标定的色彩变换矩阵当起点，只接管增益，别自己瞎编矩阵
            val res = lastResult
            gains[0] = 1f; gains[1] = 1f; gains[2] = 1f
            res?.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let {
                gains[0] = it.red; gains[1] = it.greenEven; gains[2] = it.blue
                normalizeGains()
            }
            applyGains()
        } else {
            builder?.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_FAST)
            applyWb()
        }
        refresh()
        return true
    }

    /** 按目标比例慢慢推增益。ratio > 1 表示该通道要变亮。 */
    fun nudgeGains(rRatio: Float, gRatio: Float, bRatio: Float, damping: Float = 0.35f) {
        if (!baseCalibration) return
        gains[0] *= rRatio.coerceIn(0.5f, 2f).pow(damping)
        gains[1] *= gRatio.coerceIn(0.5f, 2f).pow(damping)
        gains[2] *= bRatio.coerceIn(0.5f, 2f).pow(damping)
        normalizeGains()
        applyGains()
        refresh()
    }

    /** 增益下限是 1.0，整组按最小值归一化，剩下的亮度差交给曝光补偿。 */
    private fun normalizeGains() {
        val mn = min(gains[0], min(gains[1], gains[2]))
        if (mn > 1e-3f) for (i in 0..2) gains[i] /= mn
        for (i in 0..2) gains[i] = gains[i].coerceIn(1f, 8f)
    }

    private fun applyGains() {
        val b = builder ?: return
        b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
        b.set(CaptureRequest.CONTROL_AWB_LOCK, false)
        b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
        lastResult?.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let {
            b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, it)
        }
        b.set(
            CaptureRequest.COLOR_CORRECTION_GAINS,
            android.hardware.camera2.params.RggbChannelVector(
                gains[0], gains[1], gains[1], gains[2]
            )
        )
    }

    fun gainsText(): String = "%.2f/%.2f/%.2f".format(gains[0], gains[1], gains[2])

    fun setAeLock(on: Boolean) {
        aeLocked = on; applyAe(); refresh()
    }

    fun setEvSteps(steps: Int) {
        val range = characteristics?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        evSteps = if (range != null) steps.coerceIn(range.lower, range.upper) else steps
        applyAe(); refresh()
    }

    /** 一格 EV 补偿等于多少档曝光。 */
    fun evStepValue(): Float {
        val r = characteristics?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP) ?: return 1f / 3f
        return r.numerator.toFloat() / r.denominator
    }

    fun evRange(): Pair<Int, Int> {
        val r = characteristics?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        return if (r != null) Pair(r.lower, r.upper) else Pair(-12, 12)
    }

    /** 点一下屏幕对焦。缓冲归一化坐标，y 向下。 */
    fun focusAt(u: Float, v: Float) {
        val s = session ?: return
        val b = builder ?: return
        val aa = lens?.activeArray ?: return
        val crop = b.get(CaptureRequest.SCALER_CROP_REGION) ?: aa

        val px = crop.left + (u * crop.width()).toInt()
        val py = crop.top + (v * crop.height()).toInt()
        val half = (min(crop.width(), crop.height()) * 0.08f).toInt().coerceAtLeast(24)
        val rect = Rect(
            (px - half).coerceIn(crop.left, crop.right - 2),
            (py - half).coerceIn(crop.top, crop.bottom - 2),
            (px + half).coerceIn(crop.left + 1, crop.right),
            (py + half).coerceIn(crop.top + 1, crop.bottom),
        )
        val mr = arrayOf(MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX))

        if (focusMode == FocusMode.MANUAL) return
        b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AF_REGIONS, mr)
        focusMode = FocusMode.TAP
        try {
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
            s.capture(b.build(), null, handler)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            s.capture(b.build(), repeatingCallback, handler)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            s.setRepeatingRequest(b.build(), repeatingCallback, handler)
        } catch (e: Exception) {
            Log.e(TAG, "对焦触发失败", e)
        }
    }

    fun triggerAf() {
        focusAt(meterRect[0] + meterRect[2] / 2f, meterRect[1] + meterRect[3] / 2f)
    }

    /** 把预览请求里的一项原样搬到成片请求，保证所见即所得。 */
    private fun <T> copyKey(
        from: CaptureRequest.Builder, to: CaptureRequest.Builder, key: CaptureRequest.Key<T>
    ) {
        from.get(key)?.let { to.set(key, it) }
    }

    // ---------------------------------------------------------------- 拍摄

    fun capture(
        wantRaw: Boolean,
        onJpeg: (ByteArray) -> Unit,
        onDng: ((DngCreator, Image) -> Unit)?,
        onFail: (String) -> Unit,
    ) {
        val s = session ?: return onFail("会话未就绪")
        val dev = device ?: return onFail("相机未就绪")
        val jr = jpegReader ?: return onFail("成片缓冲未就绪")
        val useRaw = wantRaw && rawReader != null && onDng != null

        jr.setOnImageAvailableListener({ reader ->
            val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
            try {
                val buf = img.planes[0].buffer
                val bytes = ByteArray(buf.remaining())
                buf.get(bytes)
                onJpeg(bytes)
            } finally {
                img.close()
            }
        }, handler)

        var pendingRaw: Image? = null
        if (useRaw) {
            rawReader!!.setOnImageAvailableListener({ reader ->
                pendingRaw = reader.acquireNextImage()
            }, handler)
        }

        try {
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            // 把预览用的控制项原样搬过来，保证所见即所得
            builder?.let { pb ->
                copyKey(pb, b, CaptureRequest.SCALER_CROP_REGION)
                copyKey(pb, b, CaptureRequest.CONTROL_AF_MODE)
                copyKey(pb, b, CaptureRequest.CONTROL_AF_REGIONS)
                copyKey(pb, b, CaptureRequest.CONTROL_AE_REGIONS)
                copyKey(pb, b, CaptureRequest.CONTROL_AWB_REGIONS)
                copyKey(pb, b, CaptureRequest.CONTROL_AWB_MODE)
                copyKey(pb, b, CaptureRequest.CONTROL_AWB_LOCK)
                copyKey(pb, b, CaptureRequest.CONTROL_AE_LOCK)
                copyKey(pb, b, CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION)
                copyKey(pb, b, CaptureRequest.LENS_FOCUS_DISTANCE)
                copyKey(pb, b, CaptureRequest.EDGE_MODE)
            }
            b.set(CaptureRequest.JPEG_QUALITY, 100.toByte())
            b.set(CaptureRequest.JPEG_ORIENTATION, 0)   // 旋转我们自己做，避免 EXIF 和裁切坐标打架
            b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            b.addTarget(jr.surface)
            if (useRaw) b.addTarget(rawReader!!.surface)

            s.stopRepeating()
            s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    cs: CameraCaptureSession, req: CaptureRequest, result: TotalCaptureResult
                ) {
                    if (useRaw) {
                        handler?.postDelayed({
                            val img = pendingRaw
                            if (img != null) {
                                try {
                                    val dng = DngCreator(characteristics!!, result)
                                    onDng!!(dng, img)
                                } catch (e: Exception) {
                                    Log.e(TAG, "DNG 失败", e)
                                } finally {
                                    img.close(); pendingRaw = null
                                }
                            }
                        }, 250)
                    }
                    startRepeating()
                }

                override fun onCaptureFailed(
                    cs: CameraCaptureSession, req: CaptureRequest, f: android.hardware.camera2.CaptureFailure
                ) {
                    onFail("拍摄失败 reason=${f.reason}")
                    startRepeating()
                }
            }, handler)
        } catch (e: Exception) {
            onFail("拍摄异常: ${e.message}")
            startRepeating()
        }
    }

    // ---------------------------------------------------------------- 关闭

    fun close() {
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { device?.close() } catch (_: Exception) {}
        device = null
        jpegReader?.close(); jpegReader = null
        rawReader?.close(); rawReader = null
        builder = null
        thread?.quitSafely()
        thread = null; handler = null
    }
}
