package com.parallax.depthwallpaper

import android.content.Context
import android.content.SharedPreferences

/**
 * 轻量设置持久化：壁纸服务与预览页共享同一份参数。
 * 大图与深度图不写入 SharedPreferences，只保存文件路径。
 */
object WallpaperPrefs {
    private const val NAME = "depth_parallax_prefs"
    private const val KEY_STRENGTH = "strength"
    private const val KEY_INVERT = "invert_depth"
    private const val KEY_IMAGE_PATH = "image_path"
    private const val KEY_DEPTH_PATH = "depth_path"

    const val DEFAULT_STRENGTH = 0.65f
    const val DEFAULT_INVERT = false

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun getStrength(context: Context): Float =
        prefs(context).getFloat(KEY_STRENGTH, DEFAULT_STRENGTH)

    fun setStrength(context: Context, value: Float) {
        prefs(context).edit().putFloat(KEY_STRENGTH, value.coerceIn(0f, 1f)).apply()
    }

    fun isInverted(context: Context): Boolean =
        prefs(context).getBoolean(KEY_INVERT, DEFAULT_INVERT)

    fun setInverted(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_INVERT, value).apply()
    }

    fun getImagePath(context: Context): String? =
        prefs(context).getString(KEY_IMAGE_PATH, null)

    fun setImagePath(context: Context, path: String?) {
        prefs(context).edit().putString(KEY_IMAGE_PATH, path).apply()
    }

    fun getDepthPath(context: Context): String? =
        prefs(context).getString(KEY_DEPTH_PATH, null)

    fun setDepthPath(context: Context, path: String?) {
        prefs(context).edit().putString(KEY_DEPTH_PATH, path).apply()
    }

    /** 重置按钮：恢复默认参数，但保留当前图片与深度图 */
    fun resetParams(context: Context) {
        prefs(context).edit()
            .putFloat(KEY_STRENGTH, DEFAULT_STRENGTH)
            .putBoolean(KEY_INVERT, DEFAULT_INVERT)
            .apply()
    }
}
