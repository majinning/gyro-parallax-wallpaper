package com.parallax.depthwallpaper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 相册图片预处理：
 * 1. 按 inSampleSize 降采样，避免 4000×3000 原图直接解码造成 OOM（中低端机关键）；
 * 2. 按 EXIF 方向纠正旋转；
 * 3. 按目标宽高比居中裁切（默认 9:16 竖屏壁纸）；
 * 4. 限制最大边 1600，保存为 JPEG 供壁纸服务读取。
 */
object ImagePreprocessor {
    private const val TAG = "ImagePreprocessor"
    private const val MAX_SIDE = 1600
    private const val SOURCE_NAME = "wallpaper_source.jpg"
    private const val DEPTH_NAME = "depth_map.bin"

    fun sourceFile(context: Context): File = File(context.noBackupFilesDir, SOURCE_NAME)
    fun depthFile(context: Context): File = File(context.noBackupFilesDir, DEPTH_NAME)

    /** 从相册 Uri 加载并预处理为壁纸位图，同时落盘。 */
    fun prepare(context: Context, uri: Uri, aspectRatio: Float = 9f / 16f): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri).use { input ->
            BitmapFactory.decodeStream(input, null, bounds)
        }
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        require(srcW > 0 && srcH > 0) { "无法读取图片尺寸" }

        val sample = computeSampleSize(min(srcW, srcH), max(srcW, srcH), MAX_SIDE)
        val decoded = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = context.contentResolver.openInputStream(uri).use { input ->
            BitmapFactory.decodeStream(input, null, decoded)
        } ?: throw IllegalStateException("图片解码失败")

        // EXIF 方向纠正（使用平台自带 ExifInterface，避免额外依赖）
        val oriented = rotateByExif(context, uri, raw)
        val cropped = centerCrop(oriented, aspectRatio)

        // 落盘：覆盖同一文件，SharedPreferences 只存路径
        val out = sourceFile(context)
        FileOutputStream(out).use { fos ->
            cropped.compress(Bitmap.CompressFormat.JPEG, 92, fos)
        }
        Log.i(TAG, "prepared=${cropped.width}x${cropped.height}, sample=$sample, file=${out.length()}B")
        return cropped
    }

    /** 读取已保存的壁纸图（供 WallpaperService 使用）。 */
    fun loadSource(context: Context): Bitmap? {
        val file = sourceFile(context)
        if (!file.isFile) return null
        return BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        })
    }

    fun saveDepth(context: Context, depth: ByteArray) {
        FileOutputStream(depthFile(context)).use { it.write(depth) }
    }

    fun loadDepth(context: Context): ByteArray? {
        val file = depthFile(context)
        return if (file.isFile && file.length() > 0) file.readBytes() else null
    }

    private fun computeSampleSize(srcMin: Int, srcMax: Int, maxSide: Int): Int {
        var sample = 1
        while (srcMax / sample > maxSide) sample *= 2
        // 兼顾解码后内存：保证总像素不超过约 1600×1600
        while ((srcMin / sample) * (srcMax / sample) > MAX_SIDE * MAX_SIDE) sample *= 2
        return max(1, sample)
    }

    private fun centerCrop(bitmap: Bitmap, aspectRatio: Float): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val targetRatio = aspectRatio
        val currentRatio = w.toFloat() / h.toFloat()
        val (newW, newH) = if (currentRatio > targetRatio) {
            val nw = (h * targetRatio).roundToInt().coerceAtLeast(1)
            nw to h
        } else {
            val nh = (w / targetRatio).roundToInt().coerceAtLeast(1)
            w to nh
        }
        val left = (w - newW) / 2
        val top = (h - newH) / 2
        val cropped = Bitmap.createBitmap(bitmap, left, top, newW, newH)
        // 防止大图常驻两份
        if (cropped != bitmap) bitmap.recycle()
        return cropped
    }

    @Suppress("DEPRECATION")
    private fun rotateByExif(context: Context, uri: Uri, bitmap: Bitmap): Bitmap {
        return try {
            val exif = context.contentResolver.openInputStream(uri).use { input ->
                android.media.ExifInterface(input!!)
            }
            val orientation = exif.getAttributeInt(
                android.media.ExifInterface.TAG_ORIENTATION,
                android.media.ExifInterface.ORIENTATION_NORMAL
            )
            val degrees = when (orientation) {
                android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> return bitmap
            }
            val matrix = Matrix().apply { postRotate(degrees) }
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            if (rotated != bitmap) bitmap.recycle()
            rotated
        } catch (e: Exception) {
            Log.w(TAG, "EXIF read failed, keep original orientation: ${e.message}")
            bitmap
        }
    }

    /** 供预览页读取系统屏幕宽高比。 */
    fun screenAspectRatio(context: Context): Float {
        val dm = context.resources.displayMetrics
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = context.resources.configuration.windowBounds
            if (bounds.width() > 0 && bounds.height() > 0) {
                return bounds.width().toFloat() / bounds.height().toFloat()
            }
        }
        return dm.widthPixels.toFloat() / dm.heightPixels.toFloat().coerceAtLeast(1)
    }
}
