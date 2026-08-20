package com.filmsee.scanner

/**
 * 全部 GLSL ES 3.0。反相的数学都在 [CONVERT] 里，预览和成片用的是同一段代码，
 * 所以你在屏幕上看到的就是最后存下来的。
 */
object Shaders {

    const val VERT = """#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aTex;
uniform mat4 uTexMatrix;
uniform vec4 uSrcRect;          // 取样子区域 x,y,w,h（纹理归一化坐标，矩阵变换前）
out vec2 vTex;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vec2 t = uSrcRect.xy + aTex * uSrcRect.zw;
    vTex = (uTexMatrix * vec4(t, 0.0, 1.0)).xy;
}
"""

    /** 采样器声明：预览走 OES 外部纹理，成片走普通 2D 纹理。 */
    private fun samplerHead(external: Boolean) = if (external)
        """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform samplerExternalOES uTex;
"""
    else
        """#version 300 es
precision highp float;
uniform sampler2D uTex;
"""

    private const val COLOR_UTILS = """
const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);

vec3 srgbToLinear(vec3 c) {
    return mix(c / 12.92, pow(max(c + 0.055, 0.0) / 1.055, vec3(2.4)), step(vec3(0.04045), c));
}
vec3 linearToSrgb(vec3 c) {
    c = max(c, vec3(0.0));
    return mix(c * 12.92, 1.055 * pow(c, vec3(1.0 / 2.4)) - 0.055, step(vec3(0.0031308), c));
}
uniform float uLinearInput;     // 1 = 相机已经输出线性数据，不用解伽马
vec3 toLinear(vec3 raw) {
    return mix(srgbToLinear(clamp(raw, 0.0, 1.0)), max(raw, 0.0), uLinearInput);
}
"""

    /**
     * 反相管线本体。
     *
     *  1. 解伽马回线性光——不做这步，后面所有对数运算都是错的，这是多数 App 偏色的第一个原因。
     *  2. 取自然对数进密度域。
     *  3. 按 R/G/B 各自的黑白场归一化。橙色片基在这一步被彻底消掉：
     *     片基只是每个通道上的一个固定偏移，减掉 uLogBase 就没了。
     *     三通道各自除以自己的 uLogRange，顺带补掉三层乳剂的反差差异。
     *  4. uChanGamma 对齐三通道中间调，消掉残留的交叉色偏（cross-over）。
     *  5. 解回场景线性，再做曝光 / 白平衡 / 饱和度 / 反差 / 高光滚降。
     */
    private const val CONVERT = """
uniform vec3  uLogBase;         // 片基（最亮处）的 ln(线性值)，逐通道
uniform vec3  uLogRange;        // 从片基到最暗处的 ln 跨度，逐通道
uniform vec3  uChanGamma;       // 中间调交叉校正
uniform float uInvert;          // 1 = 负片
uniform float uMono;            // 1 = 强制单色
uniform float uPrintGamma;
uniform float uExposure;
uniform vec3  uWbGain;
uniform float uSaturation;
uniform float uContrast;
uniform float uLift;
uniform float uRoll;

vec3 convert(vec3 raw) {
    vec3 lin = max(toLinear(raw), vec3(1e-5));
    vec3 lg  = log(lin);

    // 密度归一化：片基处 = 0，最暗处 = 1
    vec3 nNeg = (uLogBase - lg) / max(uLogRange, vec3(0.05));
    vec3 n = mix(1.0 - nNeg, nNeg, uInvert);
    n = clamp(n, 0.0, 1.0);

    if (uMono > 0.5) {
        // 黑白片三通道密度本来就一样，按信噪比加权合成一路
        n = vec3(dot(n, vec3(0.25, 0.5, 0.25)));
    }
    n = pow(max(n, 1e-4), uChanGamma);

    // 密度是对数量，解回场景线性再做后面的调整
    vec3 c = pow(n, vec3(uPrintGamma));
    c *= exp2(uExposure) * uWbGain;

    // 反差 = 对数域斜率，绕 0.18 中灰旋转
    c = 0.18 * pow(max(c, 1e-6) / 0.18, vec3(uContrast));

    float l = dot(c, LUMA);
    c = mix(vec3(l), c, uSaturation);

    // 高光软肩：uRoll=0 硬切，=1 渐近到 1.0 永不溢出
    const float knee = 0.72;
    vec3 over = max(c - knee, vec3(0.0));
    vec3 soft = (1.0 - knee) * (1.0 - exp(-over / (1.0 - knee)));
    c = min(c, vec3(knee)) + mix(over, soft, uRoll);

    vec3 o = clamp(linearToSrgb(c), 0.0, 1.0);
    o = o + uLift * pow(1.0 - o, vec3(3.0));    // 黑场提亮，只抬暗部
    return clamp(o, 0.0, 1.0);
}
"""

    /** 屏幕预览：转换 + 可选峰值对焦标记。 */
    fun fragDisplay(external: Boolean) = samplerHead(external) + COLOR_UTILS + CONVERT + """
in vec2 vTex;
out vec4 fragColor;
uniform float uPeak;            // >0.5 开启峰值对焦
uniform float uPeakThresh;
uniform vec2  uTexel;

float rawLuma(vec2 t) { return dot(texture(uTex, t).rgb, LUMA); }

void main() {
    vec3 col = convert(texture(uTex, vTex).rgb);
    if (uPeak > 0.5) {
        // 在原始负片上找边缘。暗部（画面高光）本身反差低，除以局部亮度做归一化。
        float c  = rawLuma(vTex);
        float gx = abs(rawLuma(vTex + vec2(uTexel.x, 0.0)) - rawLuma(vTex - vec2(uTexel.x, 0.0)));
        float gy = abs(rawLuma(vTex + vec2(0.0, uTexel.y)) - rawLuma(vTex - vec2(0.0, uTexel.y)));
        float e  = (gx + gy) / (c + 0.06);
        if (e > uPeakThresh) col = mix(col, vec3(1.0, 0.12, 0.05), 0.88);
    }
    fragColor = vec4(col, 1.0);
}
"""

    /** 成片离屏处理：不要峰值标记。 */
    fun fragStill() = samplerHead(false) + COLOR_UTILS + CONVERT + """
in vec2 vTex;
out vec4 fragColor;
void main() {
    fragColor = vec4(convert(texture(uTex, vTex).rgb), 1.0);
}
"""

    /**
     * 统计降采样：输出**线性光**原始值（未反相），3x3 盒式平均压掉颗粒和灰尘。
     * 目标是 RGBA16F，所以线性值不会被 8bit 量化毁掉。
     */
    fun fragStats(external: Boolean) = samplerHead(external) + COLOR_UTILS + """
in vec2 vTex;
out vec4 fragColor;
uniform vec2 uTexel;
uniform float uOutSrgb;         // 1 = 缓冲只有 8bit，写回 sRGB 编码保精度，CPU 侧再解
void main() {
    vec3 acc = vec3(0.0);
    for (int j = -1; j <= 1; j++) {
        for (int i = -1; i <= 1; i++) {
            acc += toLinear(texture(uTex, vTex + vec2(float(i), float(j)) * uTexel).rgb);
        }
    }
    vec3 v = acc / 9.0;
    fragColor = vec4(mix(v, linearToSrgb(v), uOutSrgb), 1.0);
}
"""

    /**
     * 清晰度：每个输出像素在**全分辨率**上取 6x6 邻域算梯度能量。
     * 直接对降采样图求梯度是测不出虚焦的，必须回到原始像素。
     */
    fun fragSharp(external: Boolean) = samplerHead(external) + COLOR_UTILS + """
in vec2 vTex;
out vec4 fragColor;
uniform vec2 uTexel;
float lum(vec2 t) { return dot(texture(uTex, t).rgb, LUMA); }
void main() {
    float acc = 0.0;
    for (int j = 0; j < 6; j++) {
        for (int i = 0; i < 6; i++) {
            vec2 t = vTex + (vec2(float(i), float(j)) - 2.5) * uTexel;
            float a = lum(t);
            acc += abs(lum(t + vec2(uTexel.x, 0.0)) - a) + abs(lum(t + vec2(0.0, uTexel.y)) - a);
        }
    }
    fragColor = vec4(acc / 72.0, 0.0, 0.0, 1.0);
}
"""
}
