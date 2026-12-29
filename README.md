# 陀螺仪视差壁纸（Gyro Parallax Wallpaper）

把两张分层素材（背景 + 透明底前景）做成一个**陀螺仪驱动的 2.5D 视差动态壁纸**：
倾斜手机时，前景层（金元宝 / 金币 / 福袋）相对背景层反向、更大位移，形成「悬浮在画面之外」的纵深错觉，
并叠加极轻微的呼吸缩放与待机漂浮动画。

- 纯 Java，无第三方依赖，APK 约 200 KB
- 读取 `TYPE_ROTATION_VECTOR`（陀螺仪 + 加速度计融合，无漂移）；若无此传感器依次回退 `GAME_ROTATION_VECTOR` → `GRAVITY` → `ACCELEROMETER`
- 全部传感器失效时降级为「待机漂浮 + 桌面滑动联动(`onOffsetsChanged`) + 手指拖动跟随」，仍然可用
- 通过 `lockHardwareCanvas()`（GPU）绘制，60fps；待机时自动降到 30fps，不可见时停掉渲染与传感器

## 一、怎么拿到 APK（不用装 Android Studio）

1. 仓库已包含 GitHub Actions 工作流 `.github/workflows/build.yml`，push 后自动构建；
2. 打开仓库的 **Actions** 页 → 最新一次绿色运行的 **Build APK** → 页面底部 **Artifacts** → 下载 `gyro-parallax-wallpaper-apk`（zip，里面是 `gyro-parallax-wallpaper-debug.apk`）；
3. 解压后把 APK 传到手机安装（需要允许「安装未知来源应用」）。

也可手动触发：Actions → Build APK → `Run workflow`。

本地构建（可选）：

```bash
# 需要 JDK 17 + Android SDK（或直接装 Android Studio / gradle 8.9）
mkdir -p app/src/main/assets app/src/main/res/drawable
base64 -d design/background.webp.b64  > app/src/main/assets/background.webp
base64 -d design/foreground.webp.b64  > app/src/main/assets/foreground.webp
base64 -d design/ic_launcher.png.b64  > app/src/main/res/drawable/ic_launcher.png
gradle :app:assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

## 二、怎么设成壁纸

1. 安装后桌面出现「陀螺仪视差壁纸」图标，点它 → 会直接跳到系统的动态壁纸预览/确认页；
2. 若系统把该入口屏蔽了，脚本会回退到动态壁纸选择器，仍不行请手动走：
   `设置 → 桌面和个性化 → 壁纸 → 动态壁纸 → 陀螺仪视差壁纸`；
3. 预览里应当能看到轻微漂浮，点「设为壁纸 / 应用」，选择用于「主屏幕」或「主屏幕+锁屏」；
4. 回到桌面后**左右倾斜手机**，前景应明显比背景移动更多、方向相反。

> 鸿蒙 4.2 对第三方 `WallpaperService` 有权限限制的机型，可能在第 3 步无法被系统接受（点了没反应 / 列表里不出现）。
> 这不是代码问题，而是系统未开放动态壁纸能力（4.2 的景深 / 运镜也同属缺失项）。

## 三、可调参数

都在 `app/src/main/java/com/parallax/gyrowallpaper/GyroWallpaperService.java` 顶部：

| 常量 | 默认 | 说明 |
|---|---|---|
| `OVERSCAN` | `1.16` | 素材放大倍数，为位移留边距。调大位移量时要同步调大，否则露黑边 |
| `MAX_TILT_DEG` | `18` | 倾斜多少度达到最大位移。调小更灵敏，调大更沉稳 |
| `FOLLOW_TAU` | `0.11` | 视觉跟随时间常数（秒） |
| `BASELINE_TAU` | `9` | 零点回中时间常数（秒），保持同一姿势久了会缓慢回中，避免顶到边界 |
| `IDLE_AMP_X / _Y` | `0.16 / 0.09` | 无传感器时的待机漂浮幅度 |
| `BG_SHIFT_X/_Y` | `0.018 / 0.010` | 背景层最大位移（相对屏幕宽 / 高） |
| `FG_SHIFT_X/_Y` | `0.068 / 0.040` | 前景层最大位移（相对屏幕宽 / 高），约为背景的 4 倍，这就是「纵深」的来源 |

想更夸张的悬浮感：把 `FG_SHIFT_X` 提到 `0.09`、`OVERSCAN` 提到 `1.22`；
想要更「厚」的前景：把前景素材拆成 2~3 层不同深度分别用不同位移（照 `foreground.webp` 再加一层即可）。

## 四、换素材

`design/background.webp.b64` 与 `design/foreground.webp.b64` 是 base64 文本，替换方式：

```bash
base64 -d design/background.webp.b64 > x.webp   # 取出
# 修改/重绘后重新编码
base64 -w 100 new.webp > design/background.webp.b64
```

要求：两图层**同尺寸**、竖屏 9:16 ~ 9:20；前景层带透明通道（WebP/PNG 均可，代码里改 `decode()` 的文件名即可）；
前景主体放在画面中上部、边缘锐利，效果最好。

## 五、已知限制

- 动态壁纸只能作为**背景层**存在，锁屏时钟永远画在壁纸之上——鸿蒙 4.2 没有景深/空间壁纸能力，所以做不到「主体挡住时间数字」；本方案用视差 + 悬浮来营造空间感。
- 首次进入某个启动器/锁屏时可能有一瞬间黑屏（贴图缩放），属正常。
- Release 构建用了 debug 签名，仅便于自己侧载；要发布请换自己的 keystore。
