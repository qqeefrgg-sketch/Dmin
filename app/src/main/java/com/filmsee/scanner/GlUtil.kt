package com.filmsee.scanner

import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.util.Half
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

private const val TAG = "DminGL"

object GlUtil {

    fun checkGl(where: String) {
        var e = GLES30.glGetError()
        while (e != GLES30.GL_NO_ERROR) {
            Log.e(TAG, "GL error 0x" + Integer.toHexString(e) + " at " + where)
            e = GLES30.glGetError()
        }
    }

    fun compile(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(s)
            GLES30.glDeleteShader(s)
            throw RuntimeException("着色器编译失败: " + log + "\n---\n" + src)
        }
        return s
    }

    fun createOesTexture(): Int {
        val t = IntArray(1)
        GLES30.glGenTextures(1, t, 0)
        val target = GLES11Ext.GL_TEXTURE_EXTERNAL_OES
        GLES30.glBindTexture(target, t[0])
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        return t[0]
    }

    fun floatBuf(n: Int): FloatBuffer =
        ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    fun halfToFloat(bits: Short): Float = Half.toFloat(bits)
}

/** 一个编译好的着色器程序 + uniform 位置缓存。 */
class Program(vert: String, frag: String) {
    val id: Int

    init {
        val v = GlUtil.compile(GLES30.GL_VERTEX_SHADER, vert)
        val f = GlUtil.compile(GLES30.GL_FRAGMENT_SHADER, frag)
        id = GLES30.glCreateProgram()
        GLES30.glAttachShader(id, v)
        GLES30.glAttachShader(id, f)
        GLES30.glLinkProgram(id)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(id, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(id)
            throw RuntimeException("程序链接失败: " + log)
        }
        GLES30.glDeleteShader(v)
        GLES30.glDeleteShader(f)
    }

    private val locs = HashMap<String, Int>()

    fun loc(name: String): Int = locs.getOrPut(name) { GLES30.glGetUniformLocation(id, name) }

    fun use() = GLES30.glUseProgram(id)

    fun f(name: String, v: Float) {
        val l = loc(name); if (l >= 0) GLES30.glUniform1f(l, v)
    }

    fun i(name: String, v: Int) {
        val l = loc(name); if (l >= 0) GLES30.glUniform1i(l, v)
    }

    fun v2(name: String, x: Float, y: Float) {
        val l = loc(name); if (l >= 0) GLES30.glUniform2f(l, x, y)
    }

    fun v3(name: String, a: FloatArray) {
        val l = loc(name); if (l >= 0) GLES30.glUniform3f(l, a[0], a[1], a[2])
    }

    fun v4(name: String, x: Float, y: Float, z: Float, w: Float) {
        val l = loc(name); if (l >= 0) GLES30.glUniform4f(l, x, y, z, w)
    }

    fun mat4(name: String, m: FloatArray) {
        val l = loc(name); if (l >= 0) GLES30.glUniformMatrix4fv(l, 1, false, m, 0)
    }

    fun release() = GLES30.glDeleteProgram(id)
}

/** 回读像素的实际排布。驱动说了算，不能想当然。 */
enum class PixelKind(val bytesPerPixel: Int) { F32(16), F16(8), U8(4) }

/**
 * 离屏渲染目标。优先 RGBA16F —— 统计要在对数域算，8bit 精度不够，
 * 暗部的量化台阶会让黑场百分位来回跳，颜色就会飘。
 * 设备不支持浮点渲染时退回 RGBA8，此时着色器写 sRGB 编码值，CPU 侧再解回线性。
 */
class OffscreenTarget(val w: Int, val h: Int, private val preferFloat: Boolean = true) {
    var tex = 0
        private set
    var fbo = 0
        private set

    /** true = 缓冲是线性浮点; false = 退化成 8bit sRGB。 */
    var isFloat = true
        private set

    /**
     * glReadPixels 的格式。GLES 3.0 对浮点颜色缓冲只保证 RGBA/FLOAT 可读，
     * HALF_FLOAT 要看驱动脸色——直接问它要哪一种，别赌。
     */
    var readFormat = GLES30.GL_RGBA
        private set
    var readType = GLES30.GL_UNSIGNED_BYTE
        private set
    var kind = PixelKind.U8
        private set

    val readBytes: Int get() = w * h * kind.bytesPerPixel

    fun create() {
        val t = IntArray(1); GLES30.glGenTextures(1, t, 0); tex = t[0]
        val f = IntArray(1); GLES30.glGenFramebuffers(1, f, 0); fbo = f[0]

        if (!preferFloat || !alloc(GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT)) {
            if (preferFloat) Log.w(TAG, "RGBA16F 不可渲染，退回 RGBA8")
            isFloat = false
            if (!alloc(GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE)) {
                throw RuntimeException("离屏缓冲创建失败")
            }
        }
        resolveReadFormat()
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    /** FBO 还绑着的时候问驱动它愿意用什么格式吐数据。 */
    private fun resolveReadFormat() {
        if (!isFloat) {
            readFormat = GLES30.GL_RGBA; readType = GLES30.GL_UNSIGNED_BYTE; kind = PixelKind.U8
            return
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        val f = IntArray(1); val t = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_IMPLEMENTATION_COLOR_READ_FORMAT, f, 0)
        GLES30.glGetIntegerv(GLES30.GL_IMPLEMENTATION_COLOR_READ_TYPE, t, 0)
        while (GLES30.glGetError() != GLES30.GL_NO_ERROR) {
            // 有些驱动在这里会吐错误，清掉
        }
        if (f[0] == GLES30.GL_RGBA && t[0] == GLES30.GL_HALF_FLOAT) {
            readFormat = GLES30.GL_RGBA; readType = GLES30.GL_HALF_FLOAT; kind = PixelKind.F16
        } else {
            // RGBA/FLOAT 是浮点颜色缓冲唯一被规范担保的组合
            readFormat = GLES30.GL_RGBA; readType = GLES30.GL_FLOAT; kind = PixelKind.F32
        }
        Log.i(TAG, "离屏缓冲 ${w}x$h 回读格式 = $kind")
    }

    private fun alloc(internalFmt: Int, fmt: Int, type: Int): Boolean {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, internalFmt, w, h, 0, fmt, type, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0
        )
        val st = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        while (GLES30.glGetError() != GLES30.GL_NO_ERROR) {
            // 清掉试探过程中产生的错误
        }
        return st == GLES30.GL_FRAMEBUFFER_COMPLETE
    }

    fun bind() {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glViewport(0, 0, w, h)
    }

    fun release() {
        if (fbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
        if (tex != 0) GLES30.glDeleteTextures(1, intArrayOf(tex), 0)
        fbo = 0; tex = 0
    }
}

/**
 * 双缓冲 PBO 异步回读。同步 glReadPixels 会让 GPU 管线停下来等，预览会明显掉帧;
 * 这里拿到的是上一轮的数据，晚一拍但不卡。
 */
class PboRing(private val byteSize: Int) {
    private val ids = IntArray(2)
    private var index = 0
    private var primed = false
    private val scratch: ByteBuffer =
        ByteBuffer.allocateDirect(byteSize).order(ByteOrder.nativeOrder())

    fun create() {
        GLES30.glGenBuffers(2, ids, 0)
        for (b in ids) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, b)
            GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, byteSize, null, GLES30.GL_STREAM_READ)
        }
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
    }

    /** 发起本轮回读，同时返回上一轮的数据（首轮返回 null）。调用前需已绑定对应 FBO。 */
    fun cycle(w: Int, h: Int, format: Int, type: Int): ByteBuffer? {
        var out: ByteBuffer? = null
        if (primed) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, ids[1 - index])
            val mapped = GLES30.glMapBufferRange(
                GLES30.GL_PIXEL_PACK_BUFFER, 0, byteSize, GLES30.GL_MAP_READ_BIT
            ) as? ByteBuffer
            if (mapped != null) {
                mapped.order(ByteOrder.nativeOrder())
                scratch.clear()
                scratch.put(mapped)
                scratch.flip()
                out = scratch
                GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
            }
        }
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, ids[index])
        GLES30.glReadPixels(0, 0, w, h, format, type, 0)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        index = 1 - index
        primed = true
        return out
    }

    fun release() {
        GLES30.glDeleteBuffers(2, ids, 0)
        primed = false
    }
}

/**
 * 一个 TRIANGLE_STRIP 四边形。顶点顺序固定为 左下 / 右下 / 左上 / 右上。
 * 纹理坐标按传感器旋转角度做置换，旋转就不用再乘一个矩阵。
 */
class Quad {
    val pos: FloatBuffer = GlUtil.floatBuf(8)
    val tex: FloatBuffer = GlUtil.floatBuf(8)

    init {
        setClipRect(-1f, -1f, 1f, 1f)
        setRotation(0)
    }

    fun setClipRect(l: Float, b: Float, r: Float, t: Float) {
        pos.clear()
        pos.put(floatArrayOf(l, b, r, b, l, t, r, t))
        pos.position(0)
    }

    /** deg = 把传感器画面顺时针转多少度才是正的。 */
    fun setRotation(deg: Int) {
        val v = when (((deg % 360) + 360) % 360) {
            90 -> floatArrayOf(1f, 0f, 1f, 1f, 0f, 0f, 0f, 1f)
            180 -> floatArrayOf(1f, 1f, 0f, 1f, 1f, 0f, 0f, 0f)
            270 -> floatArrayOf(0f, 1f, 0f, 0f, 1f, 1f, 1f, 0f)
            else -> floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
        }
        tex.clear(); tex.put(v); tex.position(0)
    }

    fun draw() {
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, pos)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 0, tex)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
    }
}

/**
 * 显示坐标（左上原点、y 向下、0..1）和纹理坐标（左下原点、y 向上）之间的换算。
 * 裁切框定义在显示坐标里，但统计和成片裁切都发生在传感器坐标里。
 */
object Geometry {

    /** 显示归一化矩形 -> 纹理归一化矩形 (x, y, w, h)。 */
    fun displayRectToTex(
        dx0: Float, dy0: Float, dx1: Float, dy1: Float, rot: Int
    ): FloatArray {
        val p0 = mapPoint(dx0, dy0, rot)
        val p1 = mapPoint(dx1, dy1, rot)
        val x0 = minOf(p0[0], p1[0]); val x1 = maxOf(p0[0], p1[0])
        val y0 = minOf(p0[1], p1[1]); val y1 = maxOf(p0[1], p1[1])
        return floatArrayOf(x0, y0, x1 - x0, y1 - y0)
    }

    /** 显示点 (x 向右, y 向下, 0..1) -> 纹理点 (u 向右, v 向上, 0..1)。 */
    private fun mapPoint(dx: Float, dyDown: Float, rot: Int): FloatArray {
        val dyu = 1f - dyDown
        return when (((rot % 360) + 360) % 360) {
            90 -> floatArrayOf(1f - dyu, dx)
            180 -> floatArrayOf(1f - dx, 1f - dyu)
            270 -> floatArrayOf(dyu, 1f - dx)
            else -> floatArrayOf(dx, dyu)
        }
    }

    /**
     * 显示归一化矩形 -> 缓冲归一化矩形（左上原点、y 向下，和 JPEG 行序、
     * 传感器 active array 坐标系一致）。
     *
     * @param rot 把缓冲画面顺时针转多少度得到屏幕画面
     */
    fun displayRectToBuffer(
        dx0: Float, dy0: Float, dx1: Float, dy1: Float, rot: Int
    ): FloatArray {
        val p0 = displayPointToBuffer(dx0, dy0, rot)
        val p1 = displayPointToBuffer(dx1, dy1, rot)
        val x0 = minOf(p0[0], p1[0]); val x1 = maxOf(p0[0], p1[0])
        val y0 = minOf(p0[1], p1[1]); val y1 = maxOf(p0[1], p1[1])
        return floatArrayOf(x0, y0, x1 - x0, y1 - y0)
    }

    /** 显示点（左上原点、y 下）-> 缓冲点（左上原点、y 下）。上面那个映射的逆。 */
    fun displayPointToBuffer(dx: Float, dy: Float, rot: Int): FloatArray =
        when (((rot % 360) + 360) % 360) {
            90 -> floatArrayOf(dy, 1f - dx)
            180 -> floatArrayOf(1f - dx, 1f - dy)
            270 -> floatArrayOf(1f - dy, dx)
            else -> floatArrayOf(dx, dy)
        }

    /** 缓冲归一化矩形 -> 像素矩形。 */
    fun bufferRectToPixels(b: FloatArray, w: Int, h: Int): IntArray {
        val x0 = (b[0] * w).toInt().coerceIn(0, w - 2)
        val x1 = ((b[0] + b[2]) * w).toInt().coerceIn(x0 + 1, w)
        val y0 = (b[1] * h).toInt().coerceIn(0, h - 2)
        val y1 = ((b[1] + b[3]) * h).toInt().coerceIn(y0 + 1, h)
        return intArrayOf(x0, y0, x1, y1)
    }

    /**
     * 屏幕水平向右方向在缓冲里指向哪儿（y 向下坐标），反推缓冲画面被转了多少度。
     * 这是"实测"而不是"假设"——不管相机 HAL 在变换矩阵里塞了什么都能量出来。
     */
    fun directionToRotation(x: Float, y: Float): Int =
        if (kotlin.math.abs(x) >= kotlin.math.abs(y)) {
            if (x >= 0f) 0 else 180
        } else {
            if (y >= 0f) 270 else 90
        }
}
