package com.parallax.depthwallpaper

import android.content.Context
import android.graphics.Bitmap
import android.opengl.GLSurfaceView
import android.util.AttributeSet
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/** 预览页 GLSurfaceView，复用与动态壁纸完全相同的 ParallaxScene / GLSL。 */
class PreviewGLSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : GLSurfaceView(context, attrs) {

    private val scene = ParallaxScene()
    private var pendingTiltX = 0f
    private var pendingTiltY = 0f

    init {
        setEGLContextClientVersion(2)
        setRenderer(object : Renderer {
            override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) = scene.init()
            override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) = scene.resize(width, height)
            override fun onDrawFrame(gl: GL10?) = scene.draw(pendingTiltX, pendingTiltY)
        })
        renderMode = RENDERMODE_CONTINUOUSLY
    }

    fun setTilt(x: Float, y: Float) {
        pendingTiltX = x
        pendingTiltY = y
    }

    fun setImage(bitmap: Bitmap, depth: ByteArray, depthW: Int, depthH: Int) {
        queueEvent { scene.setImage(bitmap, depth, depthW, depthH) }
    }

    fun setParams(strength: Float, invert: Boolean) {
        queueEvent { scene.setParams(strength, invert) }
    }
}
