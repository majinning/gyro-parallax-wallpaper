package com.parallax.depthwallpaper

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.view.Surface
import android.util.Log

/**
 * 供 WallpaperService.Engine 使用的 EGL 2.0 上下文包装器。
 *
 * 动态壁纸的 SurfaceHolder 不提供 GLSurfaceView，因此直接在 Engine 的 Surface 上
 * 建立 EGL 上下文；不可见时整体 release()，彻底释放 GPU 资源与渲染线程。
 */
class ParallaxEglRenderer(private val surface: Surface) {

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private val scene = ParallaxScene()
    private var released = true

    fun create() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        require(display != EGL14.EGL_NO_DISPLAY) { "无法获取 EGL Display" }
        val version = IntArray(2)
        require(EGL14.eglInitialize(display, version, 0, version, 1)) { "EGL 初始化失败" }

        val configAttribs = intArrayOf(
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        require(EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0) &&
            numConfigs[0] > 0) { "找不到合适的 EGL 配置" }

        val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        require(context != EGL14.EGL_NO_CONTEXT) { "创建 GLES2 上下文失败" }

        eglSurface = EGL14.eglCreateWindowSurface(display, configs[0], surface, intArrayOf(EGL14.EGL_NONE), 0)
        require(eglSurface != EGL14.EGL_NO_SURFACE) { "创建 EGL WindowSurface 失败" }

        require(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) { "eglMakeCurrent 失败" }
        scene.init()
        released = false
        Log.i(TAG, "EGL GLES2 context ready")
    }

    fun setImage(bitmap: Bitmap, depth: ByteArray, depthW: Int, depthH: Int) {
        if (!released) scene.setImage(bitmap, depth, depthW, depthH)
    }

    fun setParams(strength: Float, invert: Boolean) {
        scene.setParams(strength, invert)
    }

    fun resize(width: Int, height: Int) {
        if (!released) scene.resize(width, height)
    }

    fun draw(tiltX: Float, tiltY: Float): Boolean {
        if (released || eglSurface == EGL14.EGL_NO_SURFACE) return false
        scene.draw(tiltX, tiltY)
        val ok = EGL14.eglSwapBuffers(display, eglSurface)
        if (!ok) Log.w(TAG, "eglSwapBuffers error=${EGL14.eglGetError()}")
        return ok
    }

    fun release() {
        if (released) return
        released = true
        try {
            scene.dispose()
            EGL14.eglMakeCurrent(
                display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
            )
            EGL14.eglDestroySurface(display, eglSurface)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        } catch (e: Exception) {
            Log.w(TAG, "EGL release: ${e.message}")
        } finally {
            display = EGL14.EGL_NO_DISPLAY
            context = EGL14.EGL_NO_CONTEXT
            eglSurface = EGL14.EGL_NO_SURFACE
        }
    }

    companion object {
        private const val TAG = "ParallaxEglRenderer"
    }
}
