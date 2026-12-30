package com.parallax.depthwallpaper

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log
import kotlin.math.acos
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 基于 ROTATION_VECTOR 四元数的倾斜检测（零分配、按时间常数自适应平滑）：
 * - 所有中间缓冲区复用，传感器回调路径不创建临时对象，避免 GC 造成转动卡顿；
 * - SLERP 平滑系数按事件真实间隔 dt 计算（alpha = 1 - exp(-dt / TAU)），
 *   采样率波动或降频时手感一致；
 * - 直接由平滑四元数手算重力方向（世界 Z 轴在设备坐标系的投影），
 *   避免四元数分量顺序错位，并用 asin 提取倾角，±90° 内单调、无 wrap 跳变；
 * - 软饱和（u / sqrt(1+u²)）替代硬 clamp：接近极限时平滑趋近 ±1 而永不完全冻结，
 *   转到尽头不再「撞墙停帧」，回程也无脱饱和顿挫；
 * - 输出变化小于阈值时不回调，静止时零渲染。
 */
class TiltSensor(context: Context, private val listener: Listener) : SensorEventListener {

    fun interface Listener {
        fun onTilt(x: Float, y: Float)
    }

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private var sensor: Sensor? = null
    private var running = false

    // 复用缓冲区：回调路径零对象分配
    private val q = FloatArray(4)
    private val slerpOut = FloatArray(4)
    private val smoothQuat = FloatArray(4)
    private var hasQuat = false
    private var lastEventNs = 0L
    private var lastX = Float.NaN
    private var lastY = Float.NaN
    private var zeroRoll = Float.NaN
    private var zeroPitch = Float.NaN

    fun start(): Boolean {
        if (running) return true
        sensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val s = sensor ?: run {
            Log.w(TAG, "设备无可用姿态传感器")
            return false
        }
        resetState()
        running = sensorManager.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME)
        return running
    }

    fun stop() {
        if (running) {
            sensorManager.unregisterListener(this)
            running = false
        }
    }

    /** 重置按钮：以当前握持姿态作为新的零点。 */
    fun reset() = resetState()

    private fun resetState() {
        hasQuat = false
        lastEventNs = 0L
        lastX = Float.NaN
        lastY = Float.NaN
        zeroRoll = Float.NaN
        zeroPitch = Float.NaN
    }

    override fun onSensorChanged(event: SensorEvent) {
        val v = event.values
        if (event.sensor.type == Sensor.TYPE_ROTATION_VECTOR ||
            event.sensor.type == Sensor.TYPE_GAME_ROTATION_VECTOR
        ) {
            // 由旋转向量得到单位四元数 [w, x, y, z]，写入复用缓冲 q
            SensorManager.getQuaternionFromVector(q, v)
        } else {
            // 降级：加速度计/重力向量 → 近似四元数（无磁力计，仅用于倾斜角度）
            val len = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
            val ax = if (len > 1e-6f) v[0] / len else 0f
            val ay = if (len > 1e-6f) v[1] / len else 0f
            val az = if (len > 1e-6f) v[2] / len else 1f
            val pitch = atan2(-ax, sqrt(ay * ay + az * az)) * 0.5f
            val roll = atan2(ay, az) * 0.5f
            q[0] = cos(pitch) * cos(roll)
            q[1] = sin(pitch) * cos(roll)
            q[2] = cos(pitch) * sin(roll)
            q[3] = sin(pitch) * sin(roll)
        }
        normalizeQuat(q)

        // 按真实时间间隔计算平滑系数：采样越快单步越小，整体时间常数恒定
        val dtSec = if (lastEventNs == 0L) {
            1f
        } else {
            max(0.001f, min(0.2f, (event.timestamp - lastEventNs) / 1e9f))
        }
        lastEventNs = event.timestamp
        val alpha = if (!hasQuat) 1f else clamp(1f - exp(-dtSec / TAU_SEC), 0.08f, 0.85f)

        if (!hasQuat) {
            System.arraycopy(q, 0, smoothQuat, 0, 4)
            hasQuat = true
        } else {
            slerpInto(smoothQuat, q, alpha, slerpOut)
            System.arraycopy(slerpOut, 0, smoothQuat, 0, 4)
        }

        // 由平滑四元数 [w,x,y,z] 直接手算旋转矩阵第三行：
        // g = 世界 Z 轴在设备坐标系中的投影
        // R20 = 2(xz - wy)，R21 = 2(yz + wx)，R22 = 1 - 2(x² + y²)
        val w = smoothQuat[0]
        val x = smoothQuat[1]
        val y = smoothQuat[2]
        val z = smoothQuat[3]
        val gx = 2f * (x * z - w * y)
        val gy = 2f * (y * z + w * x)
        // asin 在 ±90° 内严格单调，超过 90° 平滑回折而非 wrap 跳变
        val roll = asin(clamp(gx, -0.9999f, 0.9999f))
        val pitch = asin(clamp(-gy, -0.9999f, 0.9999f))

        if (zeroRoll.isNaN()) {
            zeroRoll = roll
            zeroPitch = pitch
        }
        val dRoll = wrapAngle(roll - zeroRoll)
        val dPitch = wrapAngle(pitch - zeroPitch)
        val maxRad = Math.toRadians(MAX_TILT_DEG.toDouble()).toFloat()
        // 软饱和：增益让常用角度内保持线性响应，极限处 tanh 式平滑收敛到 ±1，
        // 导数连续且永不为 0，转到尽头仍持续跟随、不冻结
        val nx = softSat(dRoll / maxRad * SATURATION_GAIN)
        val ny = softSat(dPitch / maxRad * SATURATION_GAIN)

        // 静止时抑制微小抖动，避免无意义重绘
        if (!lastX.isNaN() && abs(nx - lastX) < OUTPUT_EPS && abs(ny - lastY) < OUTPUT_EPS) return
        lastX = nx
        lastY = ny
        listener.onTilt(nx, ny)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        private const val TAG = "TiltSensor"
        /** 平滑时间常数（秒）：越小越跟手，越大越稳。 */
        private const val TAU_SEC = 0.048f
        /** 软饱和参考角：到该角度时输出约 0.78，继续倾斜平滑趋于 ±1。 */
        private const val MAX_TILT_DEG = 26f
        private const val SATURATION_GAIN = 1.35f
        private const val OUTPUT_EPS = 0.0005f

        private fun clamp(v: Float, lo: Float, hi: Float): Float = max(lo, min(hi, v))

        /** 软饱和到 (-1, 1)：u/√(1+u²) 单调、导数连续、渐近 ±1 而永不到达。 */
        private fun softSat(u: Float): Float = u / sqrt(1f + u * u)

        private fun wrapAngle(a: Float): Float {
            var r = a
            while (r > Math.PI) r -= (2 * Math.PI).toFloat()
            while (r < -Math.PI) r += (2 * Math.PI).toFloat()
            return r
        }

        private fun normalizeQuat(q: FloatArray) {
            val len = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
            if (len > 1e-6f) {
                q[0] /= len; q[1] /= len; q[2] /= len; q[3] /= len
            } else {
                q[0] = 1f; q[1] = 0f; q[2] = 0f; q[3] = 0f
            }
        }

        /** 四元数球面线性插值（取最短弧），结果写入 out，不分配对象。 */
        private fun slerpInto(a: FloatArray, b: FloatArray, t: Float, out: FloatArray) {
            var bw = b[0]; var bx = b[1]; var by = b[2]; var bz = b[3]
            var dot = a[0] * bw + a[1] * bx + a[2] * by + a[3] * bz
            if (dot < 0f) {
                dot = -dot; bw = -bw; bx = -bx; by = -by; bz = -bz
            }
            if (dot > 0.9995f) {
                out[0] = a[0] + (bw - a[0]) * t
                out[1] = a[1] + (bx - a[1]) * t
                out[2] = a[2] + (by - a[2]) * t
                out[3] = a[3] + (bz - a[3]) * t
            } else {
                val theta = acos(clamp(dot, -1f, 1f))
                val sinTheta = sin(theta)
                val s0 = sin((1f - t) * theta) / sinTheta
                val s1 = sin(t * theta) / sinTheta
                out[0] = a[0] * s0 + bw * s1
                out[1] = a[1] * s0 + bx * s1
                out[2] = a[2] * s0 + by * s1
                out[3] = a[3] * s0 + bz * s1
            }
            normalizeQuat(out)
        }
    }
}
