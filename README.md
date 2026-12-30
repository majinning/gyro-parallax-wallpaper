# 景深视差壁纸（Depth Parallax Wallpaper）

Kotlin + Android 原生的 **2D 图片 → 3D 景深视差动态壁纸** App。
Depth-Anything V2 Small 通过 LiteRT 在端侧本地推理，**不上传云端、不请求网络权限**；
OpenGL ES 2.0 + GLSL 按逐像素深度做视差位移，`ROTATION_VECTOR` 四元数驱动。

## 工程结构

```
app/src/main/java/com/parallax/depthwallpaper/
├── MainActivity.kt           # 图片选择 → 预览 → 参数控件 → 设为动态壁纸
├── PreviewGLSurfaceView.kt   # 预览页 GLSurfaceView（复用同一套 GLSL）
├── ImagePreprocessor.kt      # 降采样 / EXIF 旋转 / 9:16 裁切 / 落盘
├── DepthEstimator.kt         # LiteRT 2.4.1 CompiledModel 推理 + 深度平滑降噪
├── TiltSensor.kt             # ROTATION_VECTOR 四元数 SLERP 滤波 + 限幅 + 校准
├── ParallaxScene.kt          # GLES 2.0 + GLSL 视差着色器核心
├── ParallaxEglRenderer.kt    # WallpaperService 用的 EGL 上下文封装
├── DepthWallpaperService.kt  # WallpaperService.Engine + onVisibilityChanged 省电
└── WallpaperPrefs.kt         # 视差强度 / 深度反转 / 文件路径持久化
```

## 一、下载 Depth-Anything V2 Small 模型

### 推荐模型（预处理最简单，已内置 ImageNet 归一化）

| 项 | 值 |
|---|---|
| 仓库 | `Kardiac-PulsR/PulsR-Depth`（Apache-2.0，基于 `depth-anything/Depth-Anything-V2-Small-hf`） |
| 文件 | `depth_anything_v2_small_518_int8.tflite` |
| 大小 | 27,688,576 bytes（约 27.7 MB） |
| SHA-256 | `82ef5863d3ba7bddde1d8d1245f18c49b33d6f6c23df92505104924cf6970ccd` |
| 输入 | `float32 [1, 518, 518, 3]`，NHWC、RGB、0..1；mean/std 已固化在图内 |
| 输出 | `float32 [1, 518, 518]`，相对逆深度（越大越近） |
| 算子 | 标准 TFLite builtin，无 Flex / 自定义算子，CPU 可跑 |

直接下载：

```bash
curl -L -o depth_anything_v2_small_518_int8.tflite \
  "https://huggingface.co/Kardiac-PulsR/PulsR-Depth/resolve/main/depth_anything_v2_small_518_int8.tflite"
sha256sum depth_anything_v2_small_518_int8.tflite
```

### 备选模型（官方 litert-community 导出）

`https://huggingface.co/litert-community/depth-anything-v2-small/resolve/main/tflite/depth_anything_v2_small_wi8_afp32.tflite`

注意其输入契约不同：`float32 [1, 3, 518, 686]` **NCHW**，需要外部按
mean `[0.485, 0.456, 0.406]` / std `[0.229, 0.224, 0.225]` 归一化并转置通道。
若改用此文件，需同步修改 `DepthEstimator.estimate()` 的预处理与张量尺寸。

## 二、把模型放到 assets

1. 将下载好的 `depth_anything_v2_small_518_int8.tflite` 复制到：

   ```
   app/src/main/assets/depth_anything_v2_small_518_int8.tflite
   ```

2. 文件名必须与 `DepthEstimator.MODEL_NAME` 完全一致。
3. 本工程 `.gitignore` 默认忽略 `*.tflite`（避免 27 MB 二进制入库）；若使用 Git 需 `git add -f app/src/main/assets/depth_anything_v2_small_518_int8.tflite`。
4. `build.gradle` 已配置 `androidResources { noCompress += 'tflite' }`，安装时不二次压缩；
   首次运行会把 asset 复制到 `noBackupFilesDir` 再按路径映射加载，避免原生堆常驻 27 MB。
5. **未放模型也能编译运行**：`DepthEstimator` 会退化为均匀深度（界面提示「未找到深度模型」），
   便于先验证相册选择、预览、视差与动态壁纸链路；放好模型后重装 APK 即启用真实 AI 深度。

## 三、编译与运行

- **Android Studio**：用 Android Studio 打开本目录，JDK 17，Sync Gradle 后运行 `:app`；
  或命令行 `gradle :app:assembleDebug`（Gradle 8.9 + AGP 8.7.3 + Kotlin 2.4.21；
  LiteRT 2.4.1 的 Kotlin 元数据为 2.4.0，编译器需 2.4.x 才能读取）。
- **GitHub Actions**：`.github/workflows/build.yml` 会在 push 后自动下载上述模型（校验 SHA-256）并打进 APK，产出 `depth-parallax-apk` artifact；因此 CI 出的 APK 开箱即带真实 AI 深度。

## 四、使用流程

1. 打开 App →「从相册选择图片」（Android 13+ 使用 Photo Picker，无需存储授权）；
2. 后台本地降采样 → 9:16 裁切 → Depth-Anything V2 推理 → 分位数归一化 + 边缘感知平滑 → 保存深度图；
3. 预览页可倾斜手机实时看视差（或手指拖动），调节**视差强度**、**深度反转**、**重置**；
4. 点「设为动态壁纸」→ 在系统预览页确认应用（若 OEM 屏蔽跳转，会回退到壁纸设置列表）。

## 五、关键实现说明

- **防溢出**：着色器先以 `OVERSCAN = 1.08` 放大采样区域，最大位移系数 `0.032 × strength`，
  再对 UV 做 `clamp(0.002, 0.998)`；倾斜限幅 ±22°，三重保险避免画面拉伸或露黑边。
- **深度对齐与抗毛边**：输入图等比缩放后居中 padding 到 518×518 送模型，推理后裁掉 padding，
  得到与原图宽高比严格一致的深度图（尺寸随图存于 `depth_map.bin` 的 8 字节头）；
  再经「彩色亮度引导的联合双边滤波 + 4 次可分离高斯模糊」，把深度阶跃软化成连续过渡带，
  从根源消除逐像素位移在物体轮廓处产生的拉丝/毛边。
  上传深度纹理时设置 `GL_UNPACK_ALIGNMENT = 1`（深度图宽度不一定是 4 的倍数，否则会行错位）。
- **流畅与省电**：`TiltSensor` 回调路径复用全部缓冲区（零对象分配、无 GC 抖动），
  按事件真实间隔计算 SLERP 系数（时间常数 45ms，采样率波动时手感一致），输出变化小于阈值不回调；
  预览页 `RENDERMODE_WHEN_DIRTY` 与壁纸 Engine 的事件驱动渲染都只在姿态/参数变化时提交帧，
  静止时零 GPU 负载，避免持续 60fps 与桌面合成器争抢导致转动掉帧；
  `onVisibilityChanged(false)` 时停传感器并释放 EGL 上下文与纹理，不可见时零 GPU 与传感器开销。
  壁纸图最大边限制 1280，降低纹理带宽，兼顾中低端机。
- **权限**：`READ_MEDIA_IMAGES`（maxSdk 34）与 `READ_EXTERNAL_STORAGE`（maxSdk 32）为兼容声明，
  Photo Picker 路径下不弹权限；`TYPE_ROTATION_VECTOR` 属普通传感器，Android 无需运行时权限，
  清单用 `<uses-feature required="false">` 声明陀螺仪/加速度计依赖，无陀螺仪时自动降级。
- **局限**：这是 2.5D 单图视差，不是 3DGS / 真 3D 网格；动态壁纸绘制在系统时钟之下，
  无法让前景遮挡锁屏数字。HarmonyOS 4.2 是否开放第三方 `WallpaperService` 取决于系统策略。
