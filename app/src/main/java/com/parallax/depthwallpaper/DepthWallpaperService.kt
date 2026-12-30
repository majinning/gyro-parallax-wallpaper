package com.parallax.depthwallpaper

import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.service.wallpaper.WallpaperService
import android.util.Log
import android.view.MotionEvent
import android.view.SurfaceHolder

/**
 * 标准 Android 动态壁纸服务。
 *
 * Engine 内部持有独立的渲染 HandlerThread + EGL 上下文：
 * - 事件驱动渲染：传感器/触摸产生新姿态时才合并提交一帧，静止时零 GPU 负载，
 *   避免持续 60fps 与系统桌面合成器争抢资源导致转动掉帧；
 * - onVisibilityChanged(false)：停止传感器、释放 EGL，彻底省电。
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
                    requestDraw()
                }
            })
        }

        @Volatile private var tiltX = 0f
        @Volatile private var tiltY = 0f
        @Volatile private var visible = false
        @Volatile private var running = false
        @Volatile private var drawPending = false

        private var lastTouchX = 0f
        private var lastTouchY = 0f

        /** 合并同一帧内的多次传感器事件，只提交一次绘制。 */
        private val drawTask = Runnable {
            drawPending = false
            if (!running || !visible) return@Runnable
            try {
                val ok = eglRenderer?.draw(tiltX, tiltY) ?: false
                if (!ok) {
                    Log.w(TAG, "EGL draw failed, stop loop")
                    stopLoop()
                }
            } catch (e: Exception) {
                Log.w(TAG, "render error", e)
                stopLoop()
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
                if (visible) {
                    ensureRenderer(width, height)
                    requestDraw()
                }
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
                    requestDraw()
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
                    requestDraw()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    tiltX = 0f
                    tiltY = 0f
                    requestDraw()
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
            requestDraw()
        }

        private fun loadContentInto(renderer: ParallaxEglRenderer) {
            val bmp: Bitmap = ImagePreprocessor.loadSource(this@DepthWallpaperService) ?: return
            val depth = ImagePreprocessor.loadDepth(this@DepthWallpaperService)
                ?: ImagePreprocessor.DepthData(ByteArray(64 * 64) { 128.toByte() }, 64, 64)
            renderer.setImage(bmp, depth.data, depth.width, depth.height)
        }

        private fun startLoop() {
            running = true
        }

        private fun stopLoop() {
            running = false
            drawPending = false
            renderHandler.removeCallbacks(drawTask)
        }

        private fun requestDraw() {
            if (!running || !visible || drawPending) return
            drawPending = true
            renderHandler.post(drawTask)
        }
    }

    companion object {
        private const val TAG = "DepthWallpaperService"
    }
}
