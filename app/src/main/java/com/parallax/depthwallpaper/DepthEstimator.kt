package com.parallax.depthwallpaper

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.max

/**
 * Depth-Anything V2 Small 端侧深度估计（LiteRT 2.4.1 CompiledModel API）。
 *
 * 默认模型：depth_anything_v2_small_518_int8.tflite（27.7 MB，Apache-2.0）
 * - 输入：float32 [1, 518, 518, 3]，NHWC、RGB、0..1，ImageNet 归一化已固化在图内
 * - 输出：float32 [1, 518, 518]，相对逆深度（数值越大越近）
 * - 后处理：2%~98% 分位数归一化 + 边缘感知平滑降噪 → 单通道 8-bit 深度纹理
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
        val scaled = Bitmap.createScaledBitmap(bitmap, MODEL_SIZE, MODEL_SIZE, true)
            .copy(Bitmap.Config.ARGB_8888, false)
        val pixels = IntArray(MODEL_SIZE * MODEL_SIZE)
        scaled.getPixels(pixels, 0, MODEL_SIZE, 0, 0, MODEL_SIZE, MODEL_SIZE)
        scaled.recycle()

        // NHWC RGB 0..1；mean/std 已内置于图，无需在此再做 ImageNet 归一化
        val input = FloatArray(MODEL_SIZE * MODEL_SIZE * 3)
        var k = 0
        for (p in pixels) {
            input[k++] = ((p ushr 16) and 0xFF) / 255f
            input[k++] = ((p ushr 8) and 0xFF) / 255f
            input[k++] = (p and 0xFF) / 255f
        }
        inputs[0].writeFloat(input)
        m.run(inputs, outputs)
        val raw = outputs[0].readFloat()
        if (raw.size != MODEL_SIZE * MODEL_SIZE) {
            Log.w(TAG, "输出尺寸异常 ${raw.size}，退化为均匀深度")
            return uniformDepth(64)
        }
        return DepthResult(MODEL_SIZE, MODEL_SIZE, smooth(normalize(raw)), true)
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

    /** 边缘感知平滑：压掉深度图高频噪点，同时保住前景轮廓（4 邻域权重）。 */
    private fun smooth(src: FloatArray): ByteArray {
        val w = MODEL_SIZE
        val h = MODEL_SIZE
        val dst = FloatArray(src.size)
        val edgeThreshold = 0.08f
        val edgeWeight = 0.15f
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                val c = src[idx]
                var sum = c * 2f
                var weight = 2f
                if (x > 0) {
                    val v = src[idx - 1]
                    val ew = if (abs(v - c) < edgeThreshold) 1f else edgeWeight
                    sum += v * ew; weight += ew
                }
                if (x < w - 1) {
                    val v = src[idx + 1]
                    val ew = if (abs(v - c) < edgeThreshold) 1f else edgeWeight
                    sum += v * ew; weight += ew
                }
                if (y > 0) {
                    val v = src[idx - w]
                    val ew = if (abs(v - c) < edgeThreshold) 1f else edgeWeight
                    sum += v * ew; weight += ew
                }
                if (y < h - 1) {
                    val v = src[idx + w]
                    val ew = if (abs(v - c) < edgeThreshold) 1f else edgeWeight
                    sum += v * ew; weight += ew
                }
                dst[idx] = sum / weight
            }
        }
        val out = ByteArray(dst.size)
        for (i in dst.indices) {
            out[i] = (dst[i] * 255f).toInt().coerceIn(0, 255).toByte()
        }
        return out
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
