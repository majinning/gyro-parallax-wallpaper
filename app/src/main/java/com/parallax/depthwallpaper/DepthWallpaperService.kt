package com.parallax.depthwallpaper

import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.service.wallpaper.WallpaperService
import android.util.Log
import android.view.MotionEvent
import android.view.SurfaceHolder
import kotlin.math.sqrt

/**
 * 标准 Android 动态壁纸服务。
 *
 * Engine 内部持有独立的渲染 HandlerThread + EGL 上下文：
 * - onVisibilityChanged(true)：启动传感器与 60fps 渲染循环；
 * - onVisibilityChanged(false)：停止传感器、移除渲染回调、释放 EGL，彻底省电。
 */
class DepthWallpaperService : WallpaperService() {

    override fun onCreateEngine(): Engine = ParallaxEngine()

    inner class ParallaxEngine : Engine() {

        private val thread = HandlerThread("depth-parallax-render").apply { start() }
        private val renderHandler = Handler(thread.looper)
        private var eglRenderer: ParallaxEglRenderer? = null
        private val sensor: TiltSensor by lazy {
            TiltSensor(this@DepthWallpaperService, object : TiltSensor.Listener {
                override fun onTilt(x: Float, y: Float) {
                    tiltX = x
                    tiltY = y
                }
            })
        }

        @Volatile private var tiltX = 0f
        @Volatile private var tiltY = 0f
        @Volatile private var visible = false
        @Volatile private var renderRunning = false

        private var lastTouchX = 0f
        private var lastTouchY = 0f

        private val renderTask = object : Runnable {
            override fun run() {
                if (!renderRunning || !visible) return
                try {
                    val ok = eglRenderer?.draw(tiltX, tiltY) ?: false
                    if (!ok) {
                        Log.w(TAG, "EGL draw failed, stop loop")
                        stopLoop()
                        return
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "render error", e)
                    stopLoop()
                    return
                }
                renderHandler.postDelayed(this, FRAME_INTERVAL_MS)
            }
        }

        override fun onCreate(holder: SurfaceHolder) {
            super.onCreate(holder)
            setTouchEventsEnabled(true)
            renderHandler.post { loadContent() }
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            renderHandler.post {
                if (visible) ensureRenderer(width, height)
            }
        }

        override fun onVisibilityChanged(isVisible: Boolean) {
            super.onVisibilityChanged(isVisible)
            visible = isVisible
            renderHandler.post {
                if (isVisible) {
                    val frame = surfaceHolder.surfaceFrame
                    ensureRenderer(frame.width(), frame.height())
                    sensor.start()
                    startLoop()
                } else {
                    stopLoop()
                    sensor.stop()
                    eglRenderer?.release()
                    eglRenderer = null
                }
            }
        }

        /** 无传感器时的手指拖动回退（Engine.onTouchEvent 返回 void，不是 boolean）。 */
        override fun onTouchEvent(event: MotionEvent) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastTouchX = event.x
                    lastTouchY = event.y
                }
                MotionEvent.ACTION_MOVE -> {
                    tiltX = (tiltX + (event.x - lastTouchX) * 0.004f).coerceIn(-1f, 1f)
                    tiltY = (tiltY + (event.y - lastTouchY) * 0.004f).coerceIn(-1f, 1f)
                    lastTouchX = event.x
                    lastTouchY = event.y
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    tiltX = 0f
                    tiltY = 0f
                }
            }
        }

        override fun onDestroy() {
            visible = false
            renderHandler.post {
                stopLoop()
                sensor.stop()
                eglRenderer?.release()
                eglRenderer = null
            }
            thread.quitSafely()
            super.onDestroy()
        }

        private fun ensureRenderer(width: Int, height: Int) {
            if (eglRenderer != null) {
                eglRenderer?.resize(width, height)
                return
            }
            try {
                val renderer = ParallaxEglRenderer(surfaceHolder.surface)
                renderer.create()
                renderer.setParams(
                    WallpaperPrefs.getStrength(this@DepthWallpaperService),
                    WallpaperPrefs.isInverted(this@DepthWallpaperService)
                )
                loadContentInto(renderer)
                renderer.resize(width, height)
                eglRenderer = renderer
            } catch (e: Exception) {
                Log.e(TAG, "EGL 初始化失败", e)
            }
        }

        /** 读取已保存的壁纸图与深度图；均在本地文件，不触发任何网络请求。 */
        private fun loadContent() {
            val renderer = eglRenderer ?: return
            loadContentInto(renderer)
        }

        private fun loadContentInto(renderer: ParallaxEglRenderer) {
            val bmp: Bitmap = ImagePreprocessor.loadSource(this@DepthWallpaperService) ?: return
            val depthBytes = ImagePreprocessor.loadDepth(this@DepthWallpaperService)
                ?: ByteArray(64 * 64) { 128.toByte() }
            val side = sqrt(depthBytes.size.toDouble()).toInt().coerceAtLeast(1)
            renderer.setImage(bmp, depthBytes, side, side)
        }

        private fun startLoop() {
            if (renderRunning) return
            renderRunning = true
            renderHandler.removeCallbacks(renderTask)
            renderHandler.post(renderTask)
        }

        private fun stopLoop() {
            renderRunning = false
            renderHandler.removeCallbacks(renderTask)
        }
    }

    companion object {
        private const val TAG = "DepthWallpaperService"
        private const val FRAME_INTERVAL_MS = 16L
    }
}
