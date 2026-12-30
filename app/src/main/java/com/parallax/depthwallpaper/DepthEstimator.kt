package com.parallax.depthwallpaper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Log
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import java.io.File
import java.io.FileOutputStream
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Depth-Anything V2 Small 端侧深度估计（LiteRT 2.4.1 CompiledModel API）。
 *
 * 默认模型：depth_anything_v2_small_518_int8.tflite（27.7 MB，Apache-2.0）
 * - 输入：float32 [1, 518, 518, 3]，NHWC、RGB、0..1，ImageNet 归一化已固化在图内
 * - 输出：float32 [1, 518, 518]，相对逆深度（数值越大越近）
 *
 * 关键后处理（针对逐像素位移产生的边缘撕裂/拉伸）：
 * 1. 等比缩放 + 边缘延展 padding 到 518×518，推理后裁回有效区域，
 *    保证深度图与原图宽高比严格一致、不拉伸错位；
 * 2. 2%~98% 分位数归一化 + 彩色图引导的联合双边滤波；
 * 3. 多次可分离高斯模糊后降采样为低分辨率「视差场」（约 96 宽），
 *    再用 GL_LINEAR 双线性插值，从源头消除像素级深度阶跃；
 * 4. 显式梯度限制：相邻视差场像素差 ≤ MAX_DEPTH_STEP，保证反向映射
 *    f(v) = v/OVERSCAN + shift(d(v)) 严格单调递增，数学上杜绝折叠撕裂。
 *
 * 若 assets 中尚未放入模型，返回均匀深度并标记 hasModel=false，保证工程仍可编译运行。
 */
class DepthEstimator(context: Context) : AutoCloseable {

    data class DepthResult(
        val width: Int,
        val height: Int,
        val data: ByteArray,   // 0..255，值越大越近（与 uInvert 配合）
        val hasModel: Boolean
    )

    private val appContext = context.applicationContext
    private var model: CompiledModel? = null
    private var inputs: MutableList<TensorBuffer> = mutableListOf()
    private var outputs: MutableList<TensorBuffer> = mutableListOf()

    /** 模型是否存在于 assets/ 中。 */
    fun hasModelAsset(): Boolean =
        appContext.assets.list("")?.contains(MODEL_NAME) == true

    init {
        if (hasModelAsset()) {
            try {
                // 将 asset 复制到 noBackupFilesDir 后按路径加载：
                // 相比 CompiledModel.create(assets, ...) 可避免原生堆常驻 27MB 模型字节
                val staged = stageModelAsset(appContext)
                val options = CompiledModel.Options(Accelerator.CPU).apply {
                    cpuOptions = CompiledModel.CpuOptions(numThreads = 4)
                }
                model = CompiledModel.create(staged.absolutePath, options, environment)
                inputs = model!!.createInputBuffers().toMutableList()
                outputs = model!!.createOutputBuffers().toMutableList()
                Log.i(TAG, "LiteRT model loaded: ${staged.absolutePath}")
            } catch (e: Exception) {
                Log.e(TAG, "模型加载失败，退化为均匀深度", e)
                close()
            }
        } else {
            Log.w(TAG, "assets/$MODEL_NAME 不存在，使用均匀深度预览")
        }
    }

    /** 推理入口：必须在后台线程调用（典型耗时 1~3 秒，取决于 SoC）。 */
    fun estimate(bitmap: Bitmap): DepthResult {
        val m = model
        if (m == null || inputs.isEmpty() || outputs.isEmpty()) {
            return uniformDepth(64)
        }

        // 1) 等比缩放到“长边 = 518”，居中放入 518×518；
        //    padding 区用拉伸底图填充，避免黑边在模型边缘产生伪深度。
        val scale = MODEL_SIZE.toFloat() / max(bitmap.width, bitmap.height)
        val validW = max(1, (bitmap.width * scale).roundToInt()).coerceAtMost(MODEL_SIZE)
        val validH = max(1, (bitmap.height * scale).roundToInt()).coerceAtMost(MODEL_SIZE)
        val offsetX = (MODEL_SIZE - validW) / 2
        val offsetY = (MODEL_SIZE - validH) / 2

        val padded = Bitmap.createBitmap(MODEL_SIZE, MODEL_SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(padded)
        val filler = Bitmap.createScaledBitmap(bitmap, MODEL_SIZE, MODEL_SIZE, true)
        canvas.drawBitmap(filler, 0f, 0f, null)
        filler.recycle()
        val resized = Bitmap.createScaledBitmap(bitmap, validW, validH, true)
        canvas.drawBitmap(resized, offsetX.toFloat(), offsetY.toFloat(), null)
        resized.recycle()

        val pixels = IntArray(MODEL_SIZE * MODEL_SIZE)
        padded.getPixels(pixels, 0, MODEL_SIZE, 0, 0, MODEL_SIZE, MODEL_SIZE)

        // NHWC RGB 0..1；mean/std 已内置于图，无需在此再做 ImageNet 归一化
        val input = FloatArray(MODEL_SIZE * MODEL_SIZE * 3)
        val guide = FloatArray(MODEL_SIZE * MODEL_SIZE)
        var k = 0
        var g = 0
        for (p in pixels) {
            val r = ((p ushr 16) and 0xFF) / 255f
            val gr = ((p ushr 8) and 0xFF) / 255f
            val b = (p and 0xFF) / 255f
            input[k++] = r
            input[k++] = gr
            input[k++] = b
            // 亮度作为联合双边滤波的引导，与深度图同像素对齐
            guide[g++] = 0.299f * r + 0.587f * gr + 0.114f * b
        }
        inputs[0].writeFloat(input)
        m.run(inputs, outputs)
        val raw = outputs[0].readFloat()
        if (raw.size != MODEL_SIZE * MODEL_SIZE) {
            Log.w(TAG, "输出尺寸异常 ${raw.size}，退化为均匀深度")
            return uniformDepth(64)
        }

        // 2) 归一化 → 3) 引导联合双边 → 4) 多次高斯软化阶跃
        val norm = normalize(raw)
        val bilateral = jointBilateral(norm, guide, MODEL_SIZE, MODEL_SIZE)
        val softened = gaussianBlur(bilateral, MODEL_SIZE, MODEL_SIZE, BLUR_PASSES)

        // 5) 裁掉 padding，只保留与原图同宽高比的有效区域，UV 与彩色图一一对应
        val cropped = FloatArray(validW * validH)
        for (y in 0 until validH) {
            val srcRow = (offsetY + y) * MODEL_SIZE + offsetX
            val dstRow = y * validW
            System.arraycopy(softened, srcRow, cropped, dstRow, validW)
        }

        // 6) 区域均值降采样为低分辨率视差场 + 平滑 + 梯度限制，
        //    使 GPU 双线性采样得到连续、低梯度、严格单调的位移场
        val fieldW = PARALLAX_FIELD_W
        val fieldH = max(1, (fieldW * validH.toFloat() / validW).roundToInt())
            .coerceAtMost(512)
        var field = downsampleBox(cropped, validW, validH, fieldW, fieldH)
        field = gaussianBlur(field, fieldW, fieldH, FIELD_BLUR_PASSES)
        field = limitGradient(field, fieldW, fieldH, MAX_DEPTH_STEP)

        val out = ByteArray(fieldW * fieldH)
        for (i in field.indices) {
            out[i] = (field[i] * 255f).toInt().coerceIn(0, 255).toByte()
        }
        return DepthResult(fieldW, fieldH, out, true)
    }

    /** 2%~98% 分位数归一化，抑制极亮/极暗像素对动态范围的挤压。 */
    private fun normalize(raw: FloatArray): FloatArray {
        val sorted = raw.copyOf()
        sorted.sort()
        val n = sorted.size
        val lo = sorted[(n * 0.02).toInt()]
        val hi = sorted[(n * 0.98).toInt()]
        val range = max(1e-5f, hi - lo)
        val out = FloatArray(n)
        for (i in 0 until n) {
            out[i] = ((raw[i] - lo) / range).coerceIn(0f, 1f)
        }
        return out
    }

    /**
     * 彩色图引导的联合双边滤波：空间邻近且亮度相近的像素才互相平均。
     * 这样既能压掉深度图内部噪点，又不会让深度边界跨过物体真实轮廓乱糊。
     */
    private fun jointBilateral(
        src: FloatArray, guide: FloatArray, w: Int, h: Int,
        radius: Int = 2, sigmaSpatial: Float = 1.6f, sigmaRange: Float = 0.10f
    ): FloatArray {
        val side = 2 * radius + 1
        val spatial = FloatArray(side * side)
        val inv2Spatial = 1f / (2f * sigmaSpatial * sigmaSpatial)
        for (ky in -radius..radius) {
            for (kx in -radius..radius) {
                spatial[(ky + radius) * side + (kx + radius)] =
                    exp(-(kx * kx + ky * ky).toFloat() * inv2Spatial)
            }
        }
        val inv2Range = 1f / (2f * sigmaRange * sigmaRange)
        val dst = FloatArray(src.size)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                val gc = guide[idx]
                var sum = 0f
                var weightSum = 0f
                for (ky in -radius..radius) {
                    val yy = (y + ky).coerceIn(0, h - 1)
                    val srow = yy * w
                    for (kx in -radius..radius) {
                        val xx = (x + kx).coerceIn(0, w - 1)
                        val j = srow + xx
                        val diff = guide[j] - gc
                        val wt = spatial[(ky + radius) * side + (kx + radius)] *
                            exp(-(diff * diff) * inv2Range)
                        sum += src[j] * wt
                        weightSum += wt
                    }
                }
                dst[idx] = sum / weightSum
            }
        }
        return dst
    }

    /**
     * 可分离 3×3 高斯模糊，重复 passes 次。
     * 作用是把深度阶跃摊成 8~10 像素的连续过渡带，使逐像素位移场连续，
     * 从根本上消除前景轮廓处的拉丝/毛边；同时保留大尺度远近层次。
     */
    private fun gaussianBlur(src: FloatArray, w: Int, h: Int, passes: Int): FloatArray {
        var cur = src
        repeat(passes) {
            val tmp = FloatArray(cur.size)
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    tmp[row + x] = (
                        cur[row + max(0, x - 1)] +
                        2f * cur[row + x] +
                        cur[row + min(w - 1, x + 1)]
                        ) * 0.25f
                }
            }
            val dst = FloatArray(cur.size)
            for (x in 0 until w) {
                for (y in 0 until h) {
                    dst[y * w + x] = (
                        tmp[max(0, y - 1) * w + x] +
                        2f * tmp[y * w + x] +
                        tmp[min(h - 1, y + 1) * w + x]
                        ) * 0.25f
                }
            }
            cur = dst
        }
        return cur
    }

    /**
     * 区域均值降采样（box filter）：每个目标像素取对应源矩形内所有像素的平均值。
     * 这是天然的低通滤波，可避免最近邻采样引入的锯齿型深度阶跃。
     */
    private fun downsampleBox(src: FloatArray, sw: Int, sh: Int, dw: Int, dh: Int): FloatArray {
        val dst = FloatArray(dw * dh)
        for (y in 0 until dh) {
            val y0 = (y * sh) / dh
            val y1 = max(y0 + 1, ((y + 1) * sh) / dh)
            for (x in 0 until dw) {
                val x0 = (x * sw) / dw
                val x1 = max(x0 + 1, ((x + 1) * sw) / dw)
                var sum = 0f
                var count = 0
                for (yy in y0 until min(y1, sh)) {
                    val row = yy * sw
                    for (xx in x0 until min(x1, sw)) {
                        sum += src[row + xx]
                        count++
                    }
                }
                dst[y * dw + x] = if (count > 0) sum / count else 0.5f
            }
        }
        return dst
    }

    /**
     * 显式梯度限制：迭代做前向 / 后向双方向钳制，保证任意相邻像素差 ≤ maxStep。
     *
     * 视差映射为 f(v) = v / OVERSCAN + shift(d(v))，
     * 只要 |d'(v)| · |ds/dd| < 1 / OVERSCAN，映射导数恒正、严格单调，屏幕像素
     * 不会出现多对一折叠，从而在数学上消除边缘撕裂与拉伸条纹。
     */
    private fun limitGradient(src: FloatArray, w: Int, h: Int, maxStep: Float): FloatArray {
        val dst = src.copyOf()
        repeat(GRADIENT_ITERATIONS) {
            // 前向（左→右、上→下）
            for (y in 0 until h) {
                val row = y * w
                for (x in 1 until w) {
                    val i = row + x
                    val prev = dst[i - 1]
                    if (dst[i] - prev > maxStep) dst[i] = prev + maxStep
                    else if (prev - dst[i] > maxStep) dst[i] = prev - maxStep
                }
            }
            for (x in 0 until w) {
                for (y in 1 until h) {
                    val i = y * w + x
                    val prev = dst[i - w]
                    if (dst[i] - prev > maxStep) dst[i] = prev + maxStep
                    else if (prev - dst[i] > maxStep) dst[i] = prev - maxStep
                }
            }
            // 后向（右→左、下→上），抵消单向偏移
            for (y in h - 1 downTo 0) {
                val row = y * w
                for (x in w - 2 downTo 0) {
                    val i = row + x
                    val next = dst[i + 1]
                    if (dst[i] - next > maxStep) dst[i] = next + maxStep
                    else if (next - dst[i] > maxStep) dst[i] = next - maxStep
                }
            }
            for (x in 0 until w) {
                for (y in h - 2 downTo 0) {
                    val i = y * w + x
                    val next = dst[i + w]
                    if (dst[i] - next > maxStep) dst[i] = next + maxStep
                    else if (next - dst[i] > maxStep) dst[i] = next - maxStep
                }
            }
        }
        return dst
    }

    private fun uniformDepth(size: Int): DepthResult =
        DepthResult(size, size, ByteArray(size * size) { 128.toByte() }, false)

    override fun close() {
        try {
            (inputs + outputs).forEach { it.close() }
        } catch (e: Exception) {
            Log.w(TAG, "buffer close: ${e.message}")
        }
        inputs = mutableListOf()
        outputs = mutableListOf()
        try {
            model?.close()
        } catch (e: Exception) {
            Log.w(TAG, "model close: ${e.message}")
        }
        model = null
    }

    companion object {
        private const val TAG = "DepthEstimator"
        const val MODEL_NAME = "depth_anything_v2_small_518_int8.tflite"
        const val MODEL_SIZE = 518
        private const val STAGE_VERSION = "v1"
        private const val BLUR_PASSES = 8
        /** 视差场宽度：低分辨率 + GL_LINEAR 双线性插值，天然抹平像素级阶跃。 */
        private const val PARALLAX_FIELD_W = 96
        private const val FIELD_BLUR_PASSES = 2
        /**
         * 相邻视差场像素允许的最大深度差。
         * 96 宽时 d'(v) ≤ 0.07 × 96 = 6.72；配合 shader 的 |ds/dd| ≤ 0.088：
         * |ds/dv| ≤ 0.59 < 1/1.14 = 0.877，映射严格单调，绝不折叠撕裂。
         */
        private const val MAX_DEPTH_STEP = 0.07f
        private const val GRADIENT_ITERATIONS = 3

        /** 进程级 Environment：只初始化一次，避免重复加载 LiteRT 运行时。 */
        val environment: Environment by lazy { Environment.create() }

        private fun stageModelAsset(context: Context): File {
            val target = File(context.noBackupFilesDir, "$STAGE_VERSION-$MODEL_NAME")
            if (target.isFile && target.length() > 0) return target
            // 先写临时文件再重命名，防止进程被杀时留下半截模型
            val tmp = File("${target.path}.tmp")
            context.assets.open(MODEL_NAME).use { input ->
                FileOutputStream(tmp).use { output -> input.copyTo(output) }
            }
            check(tmp.renameTo(target)) { "模型文件重命名失败" }
            // 清理旧版本缓存
            context.noBackupFilesDir.listFiles()?.forEach { f ->
                if (f.name.endsWith("-$MODEL_NAME") && f != target) f.delete()
            }
            return target
        }
    }
}
