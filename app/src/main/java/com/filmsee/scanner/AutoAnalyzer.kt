package com.filmsee.scanner

import java.nio.ByteBuffer
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * 反相所需的逐通道色阶。这三组数就是"去色罩"的全部内容：
 * 橙色片基在对数密度域里只是每个通道上的一个常数偏移，减掉 [logBase] 就没了；
 * 再各自除以 [logRange]，三层乳剂的反差差异也一起补平。
 */
class Levels {
    val logBase = floatArrayOf(0f, 0f, 0f)
    val logRange = floatArrayOf(4f, 4f, 4f)
    val chanGamma = floatArrayOf(1f, 1f, 1f)
    var valid = false

    fun copyFrom(o: Levels) {
        System.arraycopy(o.logBase, 0, logBase, 0, 3)
        System.arraycopy(o.logRange, 0, logRange, 0, 3)
        System.arraycopy(o.chanGamma, 0, chanGamma, 0, 3)
        valid = o.valid
    }
}

/** 一轮分析的产出。滑块初值就是这里算出来的。 */
class Analysis {
    var exposure = 0f
    var contrast = 1.1f
    var tempK = 5500f
    var tint = 0f
    var saturation = 1.15f

    var medianLuma = 0.5f
    var spread = 0.6f
    var chroma = 0.15f
    var clipLow = 0f          // 死黑像素占比 %
    var clipHigh = 0f         // 过曝像素占比 %
    var baseDensityRange = 0f // 三通道平均密度跨度，太小说明光源太暗或没对准
    /** 片基（画面最亮处）的线性值，三通道取最大。相机曝光就是照着这个数去卡的。 */
    var baseLinearMax = 0.5f
    /** 片基逐通道线性值。橙色片基下 R 远大于 B，片基校准就是照着这个把三路拉平。 */
    val baseLinear = floatArrayOf(0.5f, 0.5f, 0.5f)
    val histR = IntArray(HIST_BINS)
    val histG = IntArray(HIST_BINS)
    val histB = IntArray(HIST_BINS)
    var histMax = 1

    companion object { const val HIST_BINS = 64 }
}

/**
 * 只吃裁切框内的像素。框外的东西（灯箱边缘、桌面、手指）一律不参与，
 * 否则黑白场会被拉飞，这是手机反相 App 最常见的翻车原因。
 *
 * 这里没有神经网络。用的是密度直方图 + 百分位 + 中间调对齐，
 * 对负片这种物理成因很确定的信号，统计方法比学出来的模型更稳、也不会瞎猜。
 *
 * **滑块初值是开环解出来的**：先用一组中性参数跑一遍画面，量出统计量，
 * 再直接反解出该给多少。结果只取决于画面，不取决于上一次的输出——
 * 早先那版拿当前滑块值当起点去迭代，等于一个高增益积分器，必然周期性自激。
 */
class AutoAnalyzer(private val w: Int, private val h: Int) {

    private val pixels = w * h
    private val lin = FloatArray(pixels * 3)

    private val hist = Array(3) { IntArray(BINS) }
    private val histLuma = IntArray(BINS)

    /** 平滑后的色阶，实际喂给着色器的就是它。 */
    val levels = Levels()
    private val target = Levels()

    val analysis = Analysis()

    private val lumaSamples = FloatArray(pixels / 4 + 8)
    private val tmp = FloatArray(3)
    private val tmpLin = FloatArray(3)

    // 一次扫描的产出
    private var sMedian = 0.5f
    private var sP10 = 0.2f
    private var sP90 = 0.8f
    private var sChroma = 0.15f
    private var sMeanR = 0.0
    private var sMeanG = 0.0
    private var sMeanB = 0.0
    private var sMidCount = 0
    private var sClipLo = 0f
    private var sClipHi = 0f

    private val neutralWb = floatArrayOf(1f, 1f, 1f)
    private var settled = false

    /**
     * @param buf  统计 FBO 回读的原始字节
     * @param kind 像素排布，由驱动决定
     * @param snap true = 不做平滑，直接吸附（用户按"重算"）
     */
    fun submit(
        buf: ByteBuffer,
        kind: PixelKind,
        profile: FilmProfile,
        adjust: Adjust,
        snap: Boolean,
    ) {
        decode(buf, kind)
        buildDensityHistogram()
        solveLevels(profile)

        val a = if (snap || !settled) 1f else LEVEL_ALPHA
        for (c in 0..2) {
            levels.logBase[c] = lerp(levels.logBase[c], target.logBase[c], a)
            levels.logRange[c] = lerp(levels.logRange[c], target.logRange[c], a)
            levels.chanGamma[c] = lerp(levels.chanGamma[c], target.chanGamma[c], a)
        }
        levels.valid = true

        evaluate(profile, adjust, snap || !settled)
        settled = true
    }

    /** 片型或镜头换了，下一轮直接吸附，不要慢慢爬过去。 */
    fun reset() { settled = false }

    // ---------- 第一步：解码到线性 RGB ----------

    private fun decode(buf: ByteBuffer, kind: PixelKind) {
        buf.rewind()
        var p = 0
        when (kind) {
            PixelKind.F32 -> {
                val fb = buf.asFloatBuffer()
                for (i in 0 until pixels) {
                    val o = i * 4
                    lin[p++] = fb.get(o); lin[p++] = fb.get(o + 1); lin[p++] = fb.get(o + 2)
                }
            }
            PixelKind.F16 -> {
                val sb = buf.asShortBuffer()
                for (i in 0 until pixels) {
                    val o = i * 4
                    lin[p++] = GlUtil.halfToFloat(sb.get(o))
                    lin[p++] = GlUtil.halfToFloat(sb.get(o + 1))
                    lin[p++] = GlUtil.halfToFloat(sb.get(o + 2))
                }
            }
            // 退化路径：缓冲只有 8bit，着色器写的是 sRGB 编码值，这里解回线性
            PixelKind.U8 -> {
                for (i in 0 until pixels) {
                    val o = i * 4
                    lin[p++] = srgbToLinear((buf.get(o).toInt() and 0xFF) / 255f)
                    lin[p++] = srgbToLinear((buf.get(o + 1).toInt() and 0xFF) / 255f)
                    lin[p++] = srgbToLinear((buf.get(o + 2).toInt() and 0xFF) / 255f)
                }
            }
        }
    }

    // ---------- 第二步：对数密度直方图 ----------

    private fun buildDensityHistogram() {
        for (c in 0..2) java.util.Arrays.fill(hist[c], 0)
        java.util.Arrays.fill(histLuma, 0)

        var i = 0
        while (i < pixels) {
            val o = i * 3
            val r = lin[o]; val g = lin[o + 1]; val b = lin[o + 2]
            hist[0][bin(r)]++
            hist[1][bin(g)]++
            hist[2][bin(b)]++
            histLuma[bin(0.25f * r + 0.5f * g + 0.25f * b)]++
            i++
        }
    }

    private fun bin(v: Float): Int {
        val lg = ln(max(v, MIN_LIN).toDouble()).toFloat()
        val t = (lg - LOG_MIN) / (LOG_MAX - LOG_MIN)
        return (t * (BINS - 1)).toInt().coerceIn(0, BINS - 1)
    }

    private fun binToLog(b: Int): Float =
        LOG_MIN + (b + 0.5f) / (BINS - 1) * (LOG_MAX - LOG_MIN)

    private fun percentile(hgram: IntArray, pct: Float): Float {
        val want = (pixels * pct / 100f).toInt().coerceAtLeast(1)
        var acc = 0
        for (b in hgram.indices) {
            acc += hgram[b]
            if (acc >= want) return binToLog(b)
        }
        return binToLog(BINS - 1)
    }

    // ---------- 第三步：解算色阶 ----------

    private fun solveLevels(p: FilmProfile) {
        if (p.perChannelLevels) {
            for (c in 0..2) fitChannel(c, hist[c], p)
        } else {
            // 黑白片：三通道共用一套，避免把彩色噪点当成信号
            fitChannel(0, histLuma, p)
            for (c in 1..2) {
                target.logBase[c] = target.logBase[0]
                target.logRange[c] = target.logRange[0]
                target.chanGamma[c] = 1f
            }
        }
        analysis.baseDensityRange =
            (target.logRange[0] + target.logRange[1] + target.logRange[2]) / 3f
        for (c in 0..2) {
            analysis.baseLinear[c] = exp(target.logBase[c].toDouble()).toFloat()
        }
        analysis.baseLinearMax = max(
            analysis.baseLinear[0], max(analysis.baseLinear[1], analysis.baseLinear[2])
        )

        if (p.midtoneBalance && p.perChannelLevels) solveMidtones(p) else {
            target.chanGamma[0] = 1f; target.chanGamma[1] = 1f; target.chanGamma[2] = 1f
        }
    }

    private fun fitChannel(c: Int, hgram: IntArray, p: FilmProfile) {
        val lo = percentile(hgram, p.loPercentile)     // 最暗 = 画面高光（负片）
        val hi = percentile(hgram, p.hiPercentile)     // 最亮 = 片基 = 画面黑场
        target.logBase[c] = hi
        target.logRange[c] = max(hi - lo, MIN_RANGE)
    }

    /**
     * 中间调交叉校正。三层乳剂的特性曲线不完全平行，光靠黑白场对齐，
     * 中间调仍会留下偏色（典型是暗部偏青、亮部偏黄）。
     * 这里让三个通道的中位数落到同一个位置上。
     */
    private fun solveMidtones(p: FilmProfile) {
        val n = FloatArray(3)
        for (c in 0..2) {
            val med = percentile(hist[c], 50f)
            val raw = (target.logBase[c] - med) / target.logRange[c]
            n[c] = clampf(if (p.invert) raw else 1f - raw, 0.02f, 0.98f)
        }
        val geo = ((n[0].toDouble() * n[1] * n[2]).pow(1.0 / 3.0)).toFloat()
        for (c in 0..2) {
            val g = (ln(geo.toDouble()) / ln(n[c].toDouble())).toFloat()
            target.chanGamma[c] = if (g.isFinite()) clampf(g, 0.65f, 1.55f) else 1f
        }
    }

    // ---------- 第四步：开环反解滑块该给多少 ----------

    /**
     * 两遍扫描：
     *  第一遍用中性参数（曝光 0、白平衡 1:1:1、饱和 1、反差取片型默认），
     *  从统计量直接解出曝光和白平衡；
     *  第二遍带上刚解出来的值，量出反差和饱和该给多少。
     *
     * 全程不读上一次的输出，所以是开环的，画面不变结果就不变。
     */
    private fun evaluate(p: FilmProfile, adj: Adjust, snap: Boolean) {
        val c0 = p.defaultContrast

        scan(p, 0f, neutralWb, 1f, c0, adj, collectHist = false)

        // 曝光：反差是绕 0.18 的幂运算，所以线性中位数随曝光按 k^c 变化，
        // 反过来解 k 就要开 c 次方根。
        val evWant = clampf(
            (2.2f / max(c0, 0.2f)) * log2(TARGET_LUMA / max(sMedian, 0.012f)), -3f, 3f
        )

        // 白平衡：中性增益下量到的中间调线性均值，倒数就是想要的绝对增益
        var kWant = 5500f
        var tWant = 0f
        if (p.wbCorrectStrength > 0f && sMidCount > 32) {
            val mr = (sMeanR / sMidCount).toFloat()
            val mg = (sMeanG / sMidCount).toFloat()
            val mb = (sMeanB / sMidCount).toFloat()
            if (mr > 1e-5f && mg > 1e-5f && mb > 1e-5f) {
                val s = p.wbCorrectStrength
                val want = floatArrayOf((mg / mr).pow(s), 1f, (mg / mb).pow(s))
                val sol = WhiteBalance.solve(want)
                kWant = sol.first
                tWant = sol.second
            }
        }

        // 第二遍：用锁住的值（用户手动改过的）或刚解出来的值
        val evUse = if (adj.autoExposure) evWant else adj.exposure
        val wbUse = if (adj.autoTemp || adj.autoTint) {
            WhiteBalance.gain(
                if (adj.autoTemp) kWant else adj.tempK,
                if (adj.autoTint) tWant else adj.tint
            )
        } else WhiteBalance.gain(adj.tempK, adj.tint)

        scan(p, evUse, wbUse, 1f, c0, adj, collectHist = false)

        val contrastWant = solveContrast(sP10, sP90, c0)
        val satWant = if (p.mono) 0f else solveSaturation(sChroma)

        // 第三遍：用真正会生效的那一组（自动的取解算值，锁住的取用户值）
        // 画直方图和溢出提示。不然滑块一锁，读数就和屏幕对不上了。
        scan(
            p,
            evUse,
            wbUse,
            if (p.mono) 0f else if (adj.autoSaturation) satWant else adj.saturation,
            if (adj.autoContrast) contrastWant else adj.contrast,
            adj,
            collectHist = true,
        )

        analysis.medianLuma = sMedian
        analysis.spread = sP90 - sP10
        analysis.chroma = sChroma
        analysis.clipLow = sClipLo
        analysis.clipHigh = sClipHi
        analysis.histMax = maxOf(
            peak(analysis.histR), peak(analysis.histG), peak(analysis.histB), 1
        )

        // 轻度平滑只为压掉传感器噪声。开环的量，平不平滑都不会跑掉。
        val a = if (snap) 1f else SUGGEST_ALPHA
        analysis.exposure = lerp(analysis.exposure, evWant, a)
        analysis.contrast = lerp(analysis.contrast, contrastWant, a)
        analysis.tempK = lerp(analysis.tempK, kWant, a)
        analysis.tint = lerp(analysis.tint, tWant, a)
        analysis.saturation = lerp(analysis.saturation, satWant, a)
    }

    /** 用给定参数把框内画面跑一遍，收集统计量。隔行隔列取样。 */
    private fun scan(
        p: FilmProfile, ev: Float, wb: FloatArray, sat: Float, contrast: Float,
        adj: Adjust, collectHist: Boolean,
    ) {
        sMeanR = 0.0; sMeanG = 0.0; sMeanB = 0.0; sMidCount = 0
        var chromaSum = 0.0
        var lowClip = 0; var highClip = 0
        var count = 0

        if (collectHist) {
            java.util.Arrays.fill(analysis.histR, 0)
            java.util.Arrays.fill(analysis.histG, 0)
            java.util.Arrays.fill(analysis.histB, 0)
        }

        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val o = (y * w + x) * 3
                convert(lin[o], lin[o + 1], lin[o + 2], p, ev, wb, sat, contrast, adj)
                val r = tmp[0]; val g = tmp[1]; val b = tmp[2]

                val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
                if (count < lumaSamples.size) lumaSamples[count] = l
                count++

                if (l < 0.006f) lowClip++
                if (l > 0.994f) highClip++

                if (collectHist) {
                    val n = Analysis.HIST_BINS - 1
                    analysis.histR[(r * n).toInt().coerceIn(0, n)]++
                    analysis.histG[(g * n).toInt().coerceIn(0, n)]++
                    analysis.histB[(b * n).toInt().coerceIn(0, n)]++
                }

                if (l in 0.18f..0.85f) {
                    // 白平衡要在线性域上算比值，用 sRGB 值算出来的增益是错的
                    sMeanR += tmpLin[0]; sMeanG += tmpLin[1]; sMeanB += tmpLin[2]
                    chromaSum += (max(r, max(g, b)) - min(r, min(g, b))).toDouble()
                    sMidCount++
                }
                x += 2
            }
            y += 2
        }
        if (count == 0) return

        val n = min(count, lumaSamples.size)
        java.util.Arrays.sort(lumaSamples, 0, n)
        sMedian = lumaSamples[n / 2]
        sP10 = lumaSamples[(n * 0.10f).toInt().coerceIn(0, n - 1)]
        sP90 = lumaSamples[(n * 0.90f).toInt().coerceIn(0, n - 1)]
        sChroma = if (sMidCount > 0) (chromaSum / sMidCount).toFloat() else 0f
        sClipLo = 100f * lowClip / count
        sClipHi = 100f * highClip / count
    }

    /**
     * 在 c0 基础上找一个乘数，让 sRGB 的 p10~p90 跨度落到目标值。
     * 反差是单调的（越大越把值推离 0.18 中灰），二分十几次就够精确。
     */
    private fun solveContrast(l10: Float, l90: Float, c0: Float): Float {
        val lin10 = max(l10, 0f).pow(2.2f)
        val lin90 = max(l90, 0f).pow(2.2f)
        if (lin90 - lin10 < 1e-6f) return c0
        var lo = 0.45f
        var hi = 2.2f
        repeat(16) {
            val m = (lo + hi) * 0.5f
            val a = linearToSrgb(0.18f * (max(lin10, 1e-6f) / 0.18f).pow(m))
            val b = linearToSrgb(0.18f * (max(lin90, 1e-6f) / 0.18f).pow(m))
            if (b - a < TARGET_SPREAD) lo = m else hi = m
        }
        return clampf(c0 * (lo + hi) * 0.5f, 0.55f, 2.0f)
    }

    /** 在 sat=1 下量到的彩度，直接反解该给多少饱和度。 */
    private fun solveSaturation(chroma0: Float): Float =
        clampf((TARGET_CHROMA / max(chroma0, 0.02f)).pow(0.8f), 0.75f, 1.7f)

    /**
     * 着色器 convert() 的 CPU 镜像。两边必须一致，否则屏幕上看到的和存下来的会不一样。
     * 结果写进 [tmp]（sRGB 显示值）和 [tmpLin]（编码前的线性值）。
     */
    private fun convert(
        r0: Float, g0: Float, b0: Float, p: FilmProfile,
        ev: Float, wb: FloatArray, sat: Float, contrast: Float, adj: Adjust,
    ) {
        val src = tmp
        src[0] = r0; src[1] = g0; src[2] = b0

        for (c in 0..2) {
            val v = max(src[c], MIN_LIN)
            val lg = ln(v.toDouble()).toFloat()
            val nNeg = (levels.logBase[c] - lg) / max(levels.logRange[c], 0.05f)
            src[c] = clampf(if (p.invert) nNeg else 1f - nNeg, 0f, 1f)
        }
        if (p.mono) {
            val m = 0.25f * src[0] + 0.5f * src[1] + 0.25f * src[2]
            src[0] = m; src[1] = m; src[2] = m
        }
        for (c in 0..2) {
            src[c] = max(src[c], 1e-4f).pow(levels.chanGamma[c])
            src[c] = src[c].pow(p.printGamma)
        }

        val eg = 2f.pow(ev)
        for (c in 0..2) src[c] *= eg * wb[c]

        for (c in 0..2) src[c] = 0.18f * (max(src[c], 1e-6f) / 0.18f).pow(contrast)

        val l = 0.2126f * src[0] + 0.7152f * src[1] + 0.0722f * src[2]
        for (c in 0..2) src[c] = l + (src[c] - l) * sat

        val knee = 0.72f
        for (c in 0..2) {
            val over = max(src[c] - knee, 0f)
            val soft = (1f - knee) * (1f - exp((-over / (1f - knee)).toDouble()).toFloat())
            src[c] = min(src[c], knee) + (over + (soft - over) * adj.roll)
        }

        tmpLin[0] = src[0]; tmpLin[1] = src[1]; tmpLin[2] = src[2]

        for (c in 0..2) {
            var o = linearToSrgb(src[c])
            o = clampf(o, 0f, 1f)
            o += adj.lift * (1f - o).pow(3f)
            src[c] = clampf(o, 0f, 1f)
        }
    }

    companion object {
        private const val BINS = 512
        private const val MIN_LIN = 1e-5f
        private val LOG_MIN = ln(MIN_LIN.toDouble()).toFloat()
        private const val LOG_MAX = 0.18f
        private const val MIN_RANGE = 0.30f

        // 分析降到 3Hz 之后，这两个系数对应大约 1.5 秒和 0.7 秒的稳定时间
        private const val LEVEL_ALPHA = 0.22f
        private const val SUGGEST_ALPHA = 0.40f

        private const val TARGET_LUMA = 0.46f
        private const val TARGET_SPREAD = 0.62f
        private const val TARGET_CHROMA = 0.155f

        fun srgbToLinear(c: Float): Float =
            if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)

        fun linearToSrgb(c: Float): Float {
            val v = max(c, 0f)
            return if (v <= 0.0031308f) v * 12.92f else 1.055f * v.pow(1f / 2.4f) - 0.055f
        }

        fun log2(v: Float): Float = (ln(max(v, 1e-9f).toDouble()) / ln(2.0)).toFloat()
    }
}

/** 清晰度缓冲求均值，用来驱动对焦条。 */
object SharpMeter {
    fun average(buf: ByteBuffer, count: Int, kind: PixelKind): Float {
        buf.rewind()
        var sum = 0.0
        when (kind) {
            PixelKind.F32 -> {
                val fb = buf.asFloatBuffer()
                for (i in 0 until count) sum += fb.get(i * 4)
            }
            PixelKind.F16 -> {
                val sb = buf.asShortBuffer()
                for (i in 0 until count) sum += GlUtil.halfToFloat(sb.get(i * 4))
            }
            PixelKind.U8 -> for (i in 0 until count) sum += (buf.get(i * 4).toInt() and 0xFF) / 255.0
        }
        return (sum / max(count, 1)).toFloat()
    }
}

private fun peak(a: IntArray): Int {
    var m = 0
    for (v in a) if (v > m) m = v
    return m
}
