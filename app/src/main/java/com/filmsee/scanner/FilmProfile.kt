package com.filmsee.scanner

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * 片型。决定反相管线怎么分支。
 */
enum class FilmType(val label: String, val short: String) {
    C41("C41 彩色负片", "C41"),
    BW("黑白负片", "B&W"),
    E6("E6 反转片 / 正片", "E6"),
    ECN2("ECN-2 电影卷", "ECN2");
}

/**
 * 每种片型的固定参数。
 *
 * 关键点：[perChannelLevels] 打开时，R/G/B 三个通道在对数密度空间各自做黑白场归一化。
 * 这一步同时完成三件事——去橙色片基、通道间白平衡、补偿三层乳剂反差差异。
 * 大部分手机反相 App 偏色，就是因为只做了整体反相 + 一个全局白平衡。
 */
data class FilmProfile(
    /** 是否反相。负片 true，正片 false。 */
    val invert: Boolean,
    /** 强制单色（黑白片）。 */
    val mono: Boolean,
    /** 分通道归一化（去色罩）。 */
    val perChannelLevels: Boolean,
    /** 中间调交叉校正：按通道中位数对齐，消除中间调残留色偏。 */
    val midtoneBalance: Boolean,
    /** 归一化后的密度值当作伽马编码值，用这个指数解回场景线性。 */
    val printGamma: Float,
    /** 取黑场的百分位（%）。太小会被噪点/划痕带跑。 */
    val loPercentile: Float,
    /** 取白场的百分位（%）。 */
    val hiPercentile: Float,
    /** 默认反差。电影卷伽马低，需要更高。 */
    val defaultContrast: Float,
    /** 默认饱和度。 */
    val defaultSaturation: Float,
    /** 默认高光滚降强度。 */
    val defaultRoll: Float,
    /** 自动色温校正的强度（1.0 = 完全拉到中性灰）。 */
    val wbCorrectStrength: Float,
) {
    companion object {
        fun of(t: FilmType): FilmProfile = when (t) {
            // 彩负：片基橙、密度范围大，分通道归一化 + 中间调校正全开。
            FilmType.C41 -> FilmProfile(
                invert = true, mono = false,
                perChannelLevels = true, midtoneBalance = true,
                printGamma = 2.2f,
                loPercentile = 0.15f, hiPercentile = 99.85f,
                defaultContrast = 1.10f, defaultSaturation = 1.18f,
                defaultRoll = 0.65f, wbCorrectStrength = 0.85f,
            )
            // 黑白：无色罩，走单通道，饱和度强制 0。
            FilmType.BW -> FilmProfile(
                invert = true, mono = true,
                perChannelLevels = false, midtoneBalance = false,
                printGamma = 2.2f,
                loPercentile = 0.10f, hiPercentile = 99.90f,
                defaultContrast = 1.15f, defaultSaturation = 0f,
                defaultRoll = 0.55f, wbCorrectStrength = 0f,
            )
            // 正片：不反相，只校正光源色偏和色阶。
            FilmType.E6 -> FilmProfile(
                invert = false, mono = false,
                perChannelLevels = true, midtoneBalance = false,
                printGamma = 2.2f,
                loPercentile = 0.05f, hiPercentile = 99.95f,
                defaultContrast = 1.00f, defaultSaturation = 1.02f,
                defaultRoll = 0.75f, wbCorrectStrength = 0.55f,
            )
            // 电影卷：片基更厚更暗，暗部容易撞相机噪点底，黑场百分位抬高一点；
            // 原片伽马约 0.5，比 C41 平，默认反差调高。
            FilmType.ECN2 -> FilmProfile(
                invert = true, mono = false,
                perChannelLevels = true, midtoneBalance = true,
                printGamma = 2.2f,
                loPercentile = 0.30f, hiPercentile = 99.80f,
                defaultContrast = 1.26f, defaultSaturation = 1.12f,
                defaultRoll = 0.70f, wbCorrectStrength = 0.85f,
            )
        }
    }
}

/**
 * 用户可调参数。每一项都有 auto 标志：
 * auto = true 时跟随自动分析实时更新，用户一动滑块就自动置 false（锁住）。
 */
class Adjust {
    var exposure = 0f          // EV, -3..+3
    var contrast = 1.10f       // 0.55..2.0，对数域斜率
    var tempK = 5500f          // 2000..12000 K
    var tint = 0f              // -100(绿) .. +100(品红)
    var saturation = 1.18f     // 0..2
    var lift = 0f              // 0..0.35 黑场提亮
    var roll = 0.65f           // 0..1 高光滚降

    var autoExposure = true
    var autoContrast = true
    var autoTemp = true
    var autoTint = true
    var autoSaturation = true

    fun resetTo(p: FilmProfile) {
        exposure = 0f
        contrast = p.defaultContrast
        tempK = 5500f
        tint = 0f
        saturation = p.defaultSaturation
        lift = 0f
        roll = p.defaultRoll
        autoExposure = true; autoContrast = true
        autoTemp = true; autoTint = true; autoSaturation = true
    }

    fun allAuto(on: Boolean) {
        autoExposure = on; autoContrast = on
        autoTemp = on; autoTint = on; autoSaturation = on
    }

    val anyAuto: Boolean
        get() = autoExposure || autoContrast || autoTemp || autoTint || autoSaturation
}

/**
 * 色温 / 色调 → 线性 RGB 增益。
 *
 * 语义和 Lightroom 一致：滑块上的开尔文是"我声明拍摄光源的色温"。
 * 声明得越高（越蓝的光源），校正后画面越暖。
 */
object WhiteBalance {

    private const val REF_K = 5500f

    /** Planck 黑体在 sRGB 原色下的近似线性 RGB（Tanner Helland 拟合，转回线性域）。 */
    fun kelvinToLinearRgb(kelvin: Float): FloatArray {
        val t = (kelvin.coerceIn(1000f, 40000f)) / 100f
        val r: Float
        val g: Float
        val b: Float
        if (t <= 66f) {
            r = 255f
            g = (99.4708025861 * ln(t.toDouble()) - 161.1195681661).toFloat()
            b = if (t <= 19f) 0f
            else (138.5177312231 * ln((t - 10f).toDouble()) - 305.0447927307).toFloat()
        } else {
            r = (329.698727446 * (t - 60f).toDouble().pow(-0.1332047592)).toFloat()
            g = (288.1221695283 * (t - 60f).toDouble().pow(-0.0755148492)).toFloat()
            b = 255f
        }
        // 8bit sRGB 拟合值 -> 线性
        return floatArrayOf(
            srgbToLinear(r.coerceIn(0f, 255f) / 255f),
            srgbToLinear(g.coerceIn(0f, 255f) / 255f),
            srgbToLinear(b.coerceIn(0f, 255f) / 255f),
        )
    }

    private fun srgbToLinear(c: Float): Float =
        if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).toDouble().pow(2.4).toFloat()

    /**
     * 返回一个亮度归一化的线性 RGB 增益向量。
     * tint 正 = 品红，负 = 绿。
     */
    fun gain(kelvin: Float, tint: Float): FloatArray {
        val ref = kelvinToLinearRgb(REF_K)
        val cur = kelvinToLinearRgb(kelvin)
        val g = floatArrayOf(
            ref[0] / max(cur[0], 1e-4f),
            ref[1] / max(cur[1], 1e-4f),
            ref[2] / max(cur[2], 1e-4f),
        )
        val tt = (tint / 100f).coerceIn(-1f, 1f)
        g[0] *= 1f + 0.20f * tt
        g[1] *= 1f - 0.32f * tt
        g[2] *= 1f + 0.20f * tt
        // 保持亮度不变，滑白平衡不该顺带改曝光
        val y = 0.2126f * g[0] + 0.7152f * g[1] + 0.0722f * g[2]
        if (y > 1e-5f) { g[0] /= y; g[1] /= y; g[2] /= y }
        return g
    }

    /**
     * 反解：给定一组"想要的"线性 RGB 增益，找最接近的 (色温, 色调)。
     * 色温靠 R/B 比值在 log 域扫描匹配，色调再解残留的绿量。
     */
    fun solve(want: FloatArray): Pair<Float, Float> {
        val targetRb = ln(max(want[0], 1e-5f) / max(want[2], 1e-5f))
        var bestK = REF_K
        var bestErr = Float.MAX_VALUE
        var k = 2000f
        while (k <= 12000f) {
            val g = gain(k, 0f)
            val rb = ln(max(g[0], 1e-5f) / max(g[2], 1e-5f))
            val e = kotlin.math.abs(rb - targetRb)
            if (e < bestErr) { bestErr = e; bestK = k }
            k *= 1.02f
        }
        // 用 bestK 的增益抵掉 R/B，剩下的绿量差就是 tint
        val base = gain(bestK, 0f)
        val nb = normalizeLuma(floatArrayOf(
            want[0] / max(base[0], 1e-5f),
            want[1] / max(base[1], 1e-5f),
            want[2] / max(base[2], 1e-5f),
        ))
        // nb[1] = 1 - 0.32*tt  (归一化后近似)
        val tt = ((1f - nb[1]) / 0.32f).coerceIn(-1f, 1f)
        return Pair(bestK.coerceIn(2000f, 12000f), tt * 100f)
    }

    private fun normalizeLuma(g: FloatArray): FloatArray {
        val y = 0.2126f * g[0] + 0.7152f * g[1] + 0.0722f * g[2]
        if (y > 1e-5f) { g[0] /= y; g[1] /= y; g[2] /= y }
        return g
    }
}

internal fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
internal fun clampf(v: Float, lo: Float, hi: Float) = max(lo, min(hi, v))
internal fun expf(v: Float) = exp(v.toDouble()).toFloat()
