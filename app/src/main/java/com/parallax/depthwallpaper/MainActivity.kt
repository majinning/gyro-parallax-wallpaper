package com.parallax.depthwallpaper

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Button
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 主页面：图片选择 → 本地深度推理 → 预览与参数调节 → 设为动态壁纸。
 * 全程端侧处理，无任何网络请求与上传逻辑。
 */
class MainActivity : ComponentActivity() {

    private lateinit var preview: PreviewGLSurfaceView
    private lateinit var tvStatus: TextView
    private lateinit var seekStrength: SeekBar
    private lateinit var switchInvert: Switch
    private lateinit var sensor: TiltSensor

    private var estimatorCreated = false

    /** 懒加载 LiteRT 模型：首次选图时在后台线程初始化，避免启动卡顿。 */
    private val estimator: DepthEstimator by lazy {
        estimatorCreated = true
        DepthEstimator(this)
    }

    private val pickMedia = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) processImage(uri) else Unit
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        preview = findViewById(R.id.preview)
        tvStatus = findViewById(R.id.tvStatus)
        seekStrength = findViewById(R.id.seekStrength)
        switchInvert = findViewById(R.id.switchInvert)
        sensor = TiltSensor(this) { x, y -> preview.setTilt(x, y) }

        // 恢复上一次的参数与图片
        val strength = WallpaperPrefs.getStrength(this)
        val invert = WallpaperPrefs.isInverted(this)
        seekStrength.progress = (strength * 100).toInt()
        switchInvert.isChecked = invert
        preview.setParams(strength, invert)

        restoreSavedContent()

        findViewById<Button>(R.id.btnPick).setOnClickListener {
            pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }

        seekStrength.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val v = progress / 100f
                WallpaperPrefs.setStrength(this@MainActivity, v)
                preview.setParams(v, WallpaperPrefs.isInverted(this@MainActivity))
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        switchInvert.setOnCheckedChangeListener { _, checked ->
            WallpaperPrefs.setInverted(this, checked)
            preview.setParams(WallpaperPrefs.getStrength(this), checked)
        }

        findViewById<Button>(R.id.btnReset).setOnClickListener {
            WallpaperPrefs.resetParams(this)
            seekStrength.progress = (WallpaperPrefs.DEFAULT_STRENGTH * 100).toInt()
            switchInvert.isChecked = WallpaperPrefs.DEFAULT_INVERT
            preview.setParams(WallpaperPrefs.DEFAULT_STRENGTH, WallpaperPrefs.DEFAULT_INVERT)
            sensor.reset()
            Toast.makeText(this, "已重置视差参数", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnSetWallpaper).setOnClickListener { requestSetWallpaper() }
    }

    override fun onResume() {
        super.onResume()
        preview.onResume()
        sensor.start()
    }

    override fun onPause() {
        sensor.stop()
        preview.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        sensor.stop()
        if (estimatorCreated) estimator.close()
        super.onDestroy()
    }

    /** 恢复已保存的壁纸图与深度图；旧格式深度图自动按新流水线重建。 */
    private fun restoreSavedContent() {
        val bitmap = ImagePreprocessor.loadSource(this)
        val depth = ImagePreprocessor.loadDepth(this)
        if (bitmap != null && depth != null) {
            if (depth.width == DepthEstimator.PARALLAX_FIELD_W) {
                preview.setImage(bitmap, depth.data, depth.width, depth.height)
                tvStatus.text = getString(R.string.status_ready)
            } else {
                // 旧版本保存的是高分辨率深度图，直接用于新着色器仍可能边缘撕裂，
                // 这里沿用已保存的原图自动重建为「低分辨率梯度受限视差场」
                rebuildDepth(bitmap)
            }
        }
    }

    /** 旧深度图迁移：用当前流水线重新推理并覆盖落盘，无需用户重新选图。 */
    private fun rebuildDepth(bmp: Bitmap) {
        lifecycleScope.launch {
            tvStatus.text = getString(R.string.status_processing)
            try {
                val depth = withContext(Dispatchers.Default) {
                    val d = estimator.estimate(bmp)
                    ImagePreprocessor.saveDepth(this@MainActivity, d.data, d.width, d.height)
                    d
                }
                preview.setImage(bmp, depth.data, depth.width, depth.height)
                tvStatus.text = "视差场已升级为平滑格式，可设为动态壁纸"
                Log.i(TAG, "migrated depth field to ${depth.width}x${depth.height}")
            } catch (e: Exception) {
                Log.e(TAG, "rebuildDepth failed", e)
                tvStatus.text = "旧深度重建失败，请重新选图"
            }
        }
    }

    /** 预处理 + Depth-Anything V2 推理 + 深度图落盘，全部在后台线程。 */
    private fun processImage(uri: Uri) {
        lifecycleScope.launch {
            tvStatus.text = getString(R.string.status_processing)
            try {
                val result = withContext(Dispatchers.Default) {
                    val bmp = ImagePreprocessor.prepare(
                        this@MainActivity, uri, ImagePreprocessor.screenAspectRatio(this@MainActivity)
                    )
                    val t0 = System.currentTimeMillis()
                    val depth = estimator.estimate(bmp)
                    val elapsed = System.currentTimeMillis() - t0
                    ImagePreprocessor.saveDepth(
                        this@MainActivity, depth.data, depth.width, depth.height
                    )
                    WallpaperPrefs.setImagePath(
                        this@MainActivity, ImagePreprocessor.sourceFile(this@MainActivity).absolutePath
                    )
                    WallpaperPrefs.setDepthPath(
                        this@MainActivity, ImagePreprocessor.depthFile(this@MainActivity).absolutePath
                    )
                    Triple(bmp, depth, elapsed)
                }
                preview.setImage(result.first, result.second.data, result.second.width, result.second.height)
                tvStatus.text = if (result.second.hasModel) {
                    "深度图已生成（端侧 ${result.third} ms），可设为动态壁纸"
                } else {
                    getString(R.string.status_no_model)
                }
                Log.i(TAG, "depth inference done in ${result.third}ms, model=${result.second.hasModel}")
            } catch (e: Exception) {
                Log.e(TAG, "processImage failed", e)
                tvStatus.text = "处理失败：${e.message}"
                Toast.makeText(this@MainActivity, "图片处理失败：${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** 跳转系统动态壁纸预览/确认页；部分 OEM 无该 action 时回退到壁纸设置列表。 */
    private fun requestSetWallpaper() {
        if (!ImagePreprocessor.sourceFile(this).isFile) {
            Toast.makeText(this, "请先选择一张图片", Toast.LENGTH_SHORT).show()
            return
        }
        val component = ComponentName(this, DepthWallpaperService::class.java)
        val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)
            .putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT, component)
        try {
            startActivity(intent)
        } catch (e: Exception) {
            try {
                startActivity(Intent("android.settings.LIVE_WALLPAPER_SETTINGS"))
            } catch (e2: Exception) {
                Toast.makeText(this, "请到「设置 → 壁纸 → 动态壁纸」手动选择本应用", Toast.LENGTH_LONG).show()
            }
        }
    }

    companion object {
        private const val TAG = "MainActivity"
    }
}
