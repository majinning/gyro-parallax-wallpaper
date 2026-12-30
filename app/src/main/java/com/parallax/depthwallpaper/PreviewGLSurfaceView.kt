package com.parallax.depthwallpaper

import android.content.Context
import android.graphics.Bitmap
import android.opengl.GLSurfaceView
import android.util.AttributeSet
import kotlin.math.abs
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * 预览页 GLSurfaceView，复用与动态壁纸完全相同的 ParallaxScene / GLSL。
 * 使用 RENDERMODE_WHEN_DIRTY：仅在倾斜变化或内容/参数更新时提交帧，
 * 静止时零 GPU 负载，避免持续 60fps 抢占系统合成导致转动掉帧。
 */
class PreviewGLSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : GLSurfaceView(context, attrs) {

    private val scene = ParallaxScene()
    private var pendingTiltX = 0f
    private var pendingTiltY = 0f
    private var hasTilt = false

    init {
        setEGLContextClientVersion(2)
        setRenderer(object : Renderer {
            override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) = scene.init()
            override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
                scene.resize(width, height)
                requestRender()
            }
            override fun onDrawFrame(gl: GL10?) = scene.draw(pendingTiltX, pendingTiltY)
        })
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    fun setTilt(x: Float, y: Float) {
        if (hasTilt && abs(x - pendingTiltX) < 0.0005f && abs(y - pendingTiltY) < 0.0005f) return
        hasTilt = true
        pendingTiltX = x
        pendingTiltY = y
        requestRender()
    }

    fun setImage(bitmap: Bitmap, depth: ByteArray, depthW: Int, depthH: Int) {
        queueEvent {
            scene.setImage(bitmap, depth, depthW, depthH)
            requestRender()
        }
    }

    fun setParams(strength: Float, invert: Boolean) {
        queueEvent {
            scene.setParams(strength, invert)
            requestRender()
        }
    }
}
