package com.parallax.depthwallpaper

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 基于 ROTATION_VECTOR 四元数的倾斜检测：
 * - 四元数球面线性插值（SLERP）低通平滑，避免抖动，且不受欧拉角万向锁影响；
 * - 首次读数自动校准为零点，重置按钮可重新校准；
 * - 幅度限制在 ±MAX_TILT_DEG，输出归一化到 [-1, 1]，与 GLSL 位移系数配合防溢出。
 */
class TiltSensor(context: Context, private val listener: Listener) : SensorEventListener {

    fun interface Listener {
        fun onTilt(x: Float, y: Float)
    }

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private var sensor: Sensor? = null
    private var running = false

    // 平滑后的四元数 [w, x, y, z]
    private var smoothQuat: FloatArray? = null
    private var zeroRoll = Float.NaN
    private var zeroPitch = Float.NaN
    private val rotationMatrix = FloatArray(9)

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
        smoothQuat = null
        zeroRoll = Float.NaN
        zeroPitch = Float.NaN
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
    fun reset() {
        zeroRoll = Float.NaN
        zeroPitch = Float.NaN
        smoothQuat = null
    }

    override fun onSensorChanged(event: SensorEvent) {
        val q = FloatArray(4)
        if (event.sensor.type == Sensor.TYPE_ROTATION_VECTOR ||
            event.sensor.type == Sensor.TYPE_GAME_ROTATION_VECTOR
        ) {
            // 由旋转向量得到单位四元数 [w, x, y, z]
            SensorManager.getQuaternionFromVector(q, event.values)
        } else {
            // 降级：加速度计/重力向量 → 近似四元数（无磁力计，仅用于倾斜角度）
            val (x, y, z) = normalize3(event.values[0], event.values[1], event.values[2])
            val pitch = atan2(-x, sqrt(y * y + z * z)) * 0.5f
            val roll = atan2(y, z) * 0.5f
            q[0] = cos(pitch) * cos(roll)
            q[1] = sin(pitch) * cos(roll)
            q[2] = cos(pitch) * sin(roll)
            q[3] = sin(pitch) * sin(roll)
        }
        normalizeQuat(q)

        val prev = smoothQuat
        smoothQuat = if (prev == null) q.copyOf() else slerp(prev, q, SMOOTH_ALPHA)

        // 由平滑四元数构造旋转矩阵，第三行即世界 Z 轴在设备坐标系中的投影
        SensorManager.getRotationMatrixFromVector(rotationMatrix, smoothQuat)
        val roll = atan2(rotationMatrix[6], rotationMatrix[8])
        val pitch = atan2(-rotationMatrix[7], rotationMatrix[8])

        if (zeroRoll.isNaN()) {
            zeroRoll = roll
            zeroPitch = pitch
        }
        // 角度差做环绕归一化到 [-π, π]
        val dRoll = wrapAngle(roll - zeroRoll)
        val dPitch = wrapAngle(pitch - zeroPitch)
        val maxRad = Math.toRadians(MAX_TILT_DEG.toDouble()).toFloat()
        val nx = clamp(dRoll / maxRad, -1f, 1f)
        val ny = clamp(dPitch / maxRad, -1f, 1f)
        listener.onTilt(nx, ny)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        private const val TAG = "TiltSensor"
        private const val SMOOTH_ALPHA = 0.18f
        private const val MAX_TILT_DEG = 22f

        private fun clamp(v: Float, lo: Float, hi: Float): Float = max(lo, min(hi, v))

        private fun wrapAngle(a: Float): Float {
            var r = a
            while (r > Math.PI) r -= (2 * Math.PI).toFloat()
            while (r < -Math.PI) r += (2 * Math.PI).toFloat()
            return r
        }

        private fun normalize3(x: Float, y: Float, z: Float): Triple<Float, Float, Float> {
            val len = sqrt(x * x + y * y + z * z)
            return if (len < 1e-6f) Triple(0f, 0f, 1f) else Triple(x / len, y / len, z / len)
        }

        private fun normalizeQuat(q: FloatArray) {
            val len = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
            if (len > 1e-6f) {
                q[0] /= len; q[1] /= len; q[2] /= len; q[3] /= len
            } else {
                q[0] = 1f; q[1] = 0f; q[2] = 0f; q[3] = 0f
            }
        }

        /** 四元数球面线性插值（取最短弧）。 */
        private fun slerp(a: FloatArray, b: FloatArray, t: Float): FloatArray {
            var bw = b[0]; var bx = b[1]; var by = b[2]; var bz = b[3]
            var dot = a[0] * bw + a[1] * bx + a[2] * by + a[3] * bz
            if (dot < 0f) {
                dot = -dot; bw = -bw; bx = -bx; by = -by; bz = -bz
            }
            val out = FloatArray(4)
            if (dot > 0.9995f) {
                // 夹角极小时用线性插值，避免除以接近 0 的 sin(theta)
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
            return out
        }
    }
}
