package com.parallax.depthwallpaper

import android.graphics.Bitmap
import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.max

/**
 * OpenGL ES 2.0 视差渲染核心（与 EGL / GLSurfaceView 解耦）。
 *
 * GLSL 片元着色器按逐像素深度图做位移：
 * 近处（depth 大）位移量大，远处位移量小；OVERSCAN 预留边缘余量，
 * 并对采样 UV 做 clamp，保证倾斜到极限也不会拉伸溢出或露黑边。
 */
class ParallaxScene {

    private var program = 0
    private var positionBuffer: FloatBuffer? = null
    private val textures = IntArray(2)

    private var aPos = -1
    private var uImage = -1
    private var uDepth = -1
    private var uTilt = -1
    private var uStrength = -1
    private var uInvert = -1
    private var uOverscan = -1

    private var pendingBitmap: Bitmap? = null
    private var pendingDepth: ByteArray? = null
    private var pendingDepthW = 0
    private var pendingDepthH = 0
    private var hasTextures = false

    private var strength = WallpaperPrefs.DEFAULT_STRENGTH
    private var invert = WallpaperPrefs.DEFAULT_INVERT

    fun init() {
        program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        uImage = GLES20.glGetUniformLocation(program, "uImage")
        uDepth = GLES20.glGetUniformLocation(program, "uDepth")
        uTilt = GLES20.glGetUniformLocation(program, "uTilt")
        uStrength = GLES20.glGetUniformLocation(program, "uStrength")
        uInvert = GLES20.glGetUniformLocation(program, "uInvert")
        uOverscan = GLES20.glGetUniformLocation(program, "uOverscan")

        // 全屏四边形（triangle strip）
        val quad = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        positionBuffer = ByteBuffer.allocateDirect(quad.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(quad); position(0)
            }

        GLES20.glGenTextures(2, textures, 0)
        for (id in textures) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }
        // 深度图宽度 518 非 4 的倍数，必须按 1 字节对齐，否则行数据错位
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        hasTextures = true
        uploadPending()
    }

    /** 上传图片与深度图；若 GL 上下文尚未创建则暂存，init() 后再上传。 */
    fun setImage(bitmap: Bitmap, depth: ByteArray, depthW: Int, depthH: Int) {
        pendingBitmap = bitmap
        pendingDepth = depth
        pendingDepthW = depthW
        pendingDepthH = depthH
        uploadPending()
    }

    fun setParams(strength: Float, invert: Boolean) {
        this.strength = strength.coerceIn(0f, 1f)
        this.invert = invert
    }

    fun resize(width: Int, height: Int) {
        GLES20.glViewport(0, 0, max(1, width), max(1, height))
    }

    fun draw(tiltX: Float, tiltY: Float) {
        if (!hasTextures || program == 0) return
        GLES20.glClearColor(0.06f, 0.07f, 0.10f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(program)
        GLES20.glEnableVertexAttribArray(aPos)
        positionBuffer?.let {
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, it)
        }

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[0])
        GLES20.glUniform1i(uImage, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[1])
        GLES20.glUniform1i(uDepth, 1)

        GLES20.glUniform2f(uTilt, tiltX, tiltY)
        GLES20.glUniform1f(uStrength, strength)
        GLES20.glUniform1f(uInvert, if (invert) 1f else 0f)
        GLES20.glUniform1f(uOverscan, OVERSCAN)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
    }

    fun dispose() {
        if (hasTextures) GLES20.glDeleteTextures(2, textures, 0)
        if (program != 0) GLES20.glDeleteProgram(program)
        hasTextures = false
        program = 0
    }

    private fun uploadPending() {
        if (!hasTextures) return
        val bmp = pendingBitmap ?: return
        val depth = pendingDepth ?: return

        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[0])
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
            bmp.width, bmp.height, 0, GLES20.GL_RGBA,
            GLES20.GL_UNSIGNED_BYTE, bitmapToBuffer(bmp)
        )

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[1])
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE,
            pendingDepthW, pendingDepthH, 0, GLES20.GL_LUMINANCE,
            GLES20.GL_UNSIGNED_BYTE, ByteBuffer.wrap(depth)
        )
    }

    private fun bitmapToBuffer(bitmap: Bitmap): ByteBuffer {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        // 交换 R/B，将 ARGB_8888 转成 GL_RGBA 所需字节序
        val buf = ByteBuffer.allocateDirect(pixels.size * 4).order(ByteOrder.nativeOrder())
        for (p in pixels) {
            buf.put(((p ushr 16) and 0xFF).toByte())
            buf.put(((p ushr 8) and 0xFF).toByte())
            buf.put((p and 0xFF).toByte())
            buf.put(((p ushr 24) and 0xFF).toByte())
        }
        buf.position(0)
        return buf
    }

    companion object {
        private const val OVERSCAN = 1.12f   // 预留 12% 边缘，配合 shader 中的 clamp 防溢出

        private const val VERTEX_SHADER = """
            attribute vec2 aPos;
            varying vec2 vUv;
            void main() {
                // 屏幕顶部(aPos.y=+1) 对应纹理首行(v=0)，避免上下颠倒
                vUv = vec2(aPos.x * 0.5 + 0.5, 0.5 - aPos.y * 0.5);
                gl_Position = vec4(aPos, 0.0, 1.0);
            }
        """.trimIndent()

        private const val FRAGMENT_SHADER = """
            precision mediump float;
            uniform sampler2D uImage;
            uniform sampler2D uDepth;
            uniform vec2 uTilt;
            uniform float uStrength;
            uniform float uInvert;
            uniform float uOverscan;
            varying vec2 vUv;

            void main() {
                // 1) 放大采样区域，留出视差位移安全边
                vec2 uv = (vUv - 0.5) / uOverscan + 0.5;
                // 2) 深度值越大越近；开关可整体反转
                float d = texture2D(uDepth, uv).r;
                if (uInvert > 0.5) d = 1.0 - d;
                // 3) 近处位移大、远处位移小，方向与倾斜相反
                float near = clamp(d, 0.0, 1.0);
                vec2 shift = -uTilt * uStrength * 0.048 * (near - 0.35);
                vec2 sampleUv = clamp(uv + shift, vec2(0.002), vec2(0.998));
                gl_FragColor = texture2D(uImage, sampleUv);
            }
        """.trimIndent()

        private fun compile(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            val status = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                val log = GLES20.glGetShaderInfoLog(shader)
                GLES20.glDeleteShader(shader)
                throw IllegalStateException("GLSL 编译失败: $log")
            }
            return shader
        }

        private fun createProgram(vs: String, fs: String): Int {
            val v = compile(GLES20.GL_VERTEX_SHADER, vs)
            val f = compile(GLES20.GL_FRAGMENT_SHADER, fs)
            val p = GLES20.glCreateProgram()
            GLES20.glAttachShader(p, v)
            GLES20.glAttachShader(p, f)
            GLES20.glLinkProgram(p)
            val status = IntArray(1)
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0)
            GLES20.glDeleteShader(v)
            GLES20.glDeleteShader(f)
            if (status[0] == 0) {
                val log = GLES20.glGetProgramInfoLog(p)
                GLES20.glDeleteProgram(p)
                throw IllegalStateException("GLSL 链接失败: $log")
            }
            return p
        }
    }
}
