package com.parallax.gyrowallpaper;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.service.wallpaper.WallpaperService;
import android.util.Log;
import android.view.MotionEvent;
import android.view.SurfaceHolder;

import java.io.IOException;
import java.io.InputStream;

/**
 * 陀螺仪 2.5D 视差动态壁纸。
 *
 * 素材分两层：background（背景）+ foreground（透明底前景，金元宝/金币/福袋）。
 * 通过 ROTATION_VECTOR（陀螺仪+加速度计融合）得到重力方向，换算为手机的左右倾斜(roll)与前后倾斜(pitch)，
 * 再让两层朝相反方向、以不同幅度平移 —— 前景移动大、背景移动小，形成「前景悬浮在画面之外」的纵深错觉。
 */
public class GyroWallpaperService extends WallpaperService {

    private static final String TAG = "GyroWallpaper";

    @Override
    public Engine onCreateEngine() {
        return new GyroEngine();
    }

    private class GyroEngine extends Engine implements SensorEventListener {

        /** 素材放大倍数：为平移预留边距，避免位移露出黑边 */
        private static final float OVERSCAN = 1.16f;
        /** 倾斜多少度达到最大位移（±1） */
        private static final float MAX_TILT_DEG = 18f;
        /** 视觉跟随的时间常数（秒），越小越跟手 */
        private static final float FOLLOW_TAU = 0.11f;
        /** 零点自动回中的时间常数（秒）：保持某个姿势久了会缓慢回到中心，避免一直顶到边界 */
        private static final float BASELINE_TAU = 9f;
        /** 无陀螺仪数据时的待机漂浮幅度 */
        private static final float IDLE_AMP_X = 0.16f;
        private static final float IDLE_AMP_Y = 0.09f;
        /** 多久没有传感器数据就算「无陀螺仪」，改用待机动画 */
        private static final long SENSOR_FRESH_NS = 400_000_000L;

        // 每层最大位移（相对屏幕宽高），前景明显大于背景
        private static final float BG_SHIFT_X = 0.018f;
        private static final float BG_SHIFT_Y = 0.010f;
        private static final float FG_SHIFT_X = 0.068f;
        private static final float FG_SHIFT_Y = 0.040f;

        private final Object lock = new Object();
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        private final Handler mainHandler = new Handler(Looper.getMainLooper());
        private final float[] rotMatrix = new float[9];

        private Bitmap bgSrc;
        private Bitmap fgSrc;
        private Bitmap bgScaled;
        private Bitmap fgScaled;

        private int viewW;
        private int viewH;
        private float maxBgX, maxBgY, maxFgX, maxFgY;

        private volatile boolean surfaceReady;
        private volatile boolean running;
        private Thread renderThread;
        private volatile long lastFrameNs;

        // ---- 传感器状态 ----
        private SensorManager sensorManager;
        private Sensor rotationSensor;
        private boolean sensorRegistered;
        private volatile float rawRoll;
        private volatile float rawPitch;
        private volatile long lastSensorNs;
        private float baseRoll;
        private float basePitch;

        // ---- 运动状态 ----
        private float curDx;
        private float curDy;
        private final long startNs = System.nanoTime();
        private volatile float launcherOffset = 0.5f;

        // ---- 触摸状态（陀螺仪不可用时的兜底：手指按住的位置决定倾斜量）----
        private volatile boolean touching;
        private volatile float touchX = 0.5f;
        private volatile float touchY = 0.5f;

        @Override
        public void onCreate(SurfaceHolder surfaceHolder) {
            super.onCreate(surfaceHolder);
            setTouchEventsEnabled(true);
            setOffsetNotificationsEnabled(true);

            sensorManager = (SensorManager) GyroWallpaperService.this.getSystemService(Context.SENSOR_SERVICE);
            if (sensorManager != null) {
                rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
                if (rotationSensor == null) {
                    rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
                }
                if (rotationSensor == null) {
                    rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY);
                }
                if (rotationSensor == null) {
                    rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
                }
            }
            Log.i(TAG, "engine created, sensor=" + (rotationSensor == null ? "none" : rotationSensor.getName()));
        }

        // ------------------------------------------------------------------ 生命周期

        @Override
        public void onVisibilityChanged(boolean visible) {
            if (visible) {
                startSensor();
                startRenderLoop();
            } else {
                stopSensor();
                stopRenderLoop();
            }
        }

        @Override
        public void onSurfaceCreated(SurfaceHolder holder) {
            super.onSurfaceCreated(holder);
            surfaceReady = true;
            startRenderLoop();
        }

        @Override
        public void onSurfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            super.onSurfaceChanged(holder, format, width, height);
            synchronized (lock) {
                viewW = width;
                viewH = height;
                maxBgX = width * BG_SHIFT_X;
                maxBgY = height * BG_SHIFT_Y;
                maxFgX = width * FG_SHIFT_X;
                maxFgY = height * FG_SHIFT_Y;
                prepareBitmaps();
            }
        }

        @Override
        public void onSurfaceDestroyed(SurfaceHolder holder) {
            surfaceReady = false;
            stopRenderLoop();
            releaseScaledDelayed();
            super.onSurfaceDestroyed(holder);
        }

        @Override
        public void onDestroy() {
            surfaceReady = false;
            stopRenderLoop();
            stopSensor();
            releaseScaledDelayed();
            super.onDestroy();
        }

        // ------------------------------------------------------------------ 传感器

        private void startSensor() {
            if (sensorManager == null || rotationSensor == null || sensorRegistered) return;
            sensorRegistered = sensorManager.registerListener(this, rotationSensor, SensorManager.SENSOR_DELAY_GAME);
            if (!sensorRegistered) {
                Log.w(TAG, "registerListener failed, fallback to touch/idle animation");
            }
        }

        private void stopSensor() {
            if (sensorManager == null || !sensorRegistered) return;
            try {
                sensorManager.unregisterListener(this);
            } catch (Throwable ignored) {
            }
            sensorRegistered = false;
        }

        @Override
        public void onSensorChanged(SensorEvent event) {
            float ux, uy, uz;
            int type = event.sensor.getType();
            if (type == Sensor.TYPE_ROTATION_VECTOR || type == Sensor.TYPE_GAME_ROTATION_VECTOR) {
                if (event.values.length < 3) return;
                SensorManager.getRotationMatrixFromVector(rotMatrix, event.values);
                // 世界坐标的「上」方向在设备坐标系中的分量 = 旋转矩阵第三行
                ux = rotMatrix[6];
                uy = rotMatrix[7];
                uz = rotMatrix[8];
            } else {
                // GRAVITY / ACCELEROMETER：静止时读数方向即「上」
                ux = event.values[0];
                uy = event.values[1];
                uz = event.values[2];
            }
            // 竖屏正对使用者时 uy≈9.8 → roll=pitch=0
            rawRoll = (float) Math.atan2(ux, Math.max(0.05f, uy));
            rawPitch = (float) Math.atan2(uz, Math.max(0.05f, uy));
            lastSensorNs = System.nanoTime();
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {
        }

        // ------------------------------------------------------------------ 交互

        @Override
        public void onOffsetsChanged(float xOffset, float yOffset, float xOffsetStep, float yOffsetStep,
                                     int xPixelOffset, int yPixelOffset) {
            launcherOffset = clamp(xOffset, 0f, 1f);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) {
                if (viewW > 0 && viewH > 0) {
                    touchX = clamp(event.getX() / (float) viewW, 0f, 1f);
                    touchY = clamp(event.getY() / (float) viewH, 0f, 1f);
                    touching = true;
                    return true;
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                touching = false;
                return true;
            }
            return false;
        }

        // ------------------------------------------------------------------ 素材

        private Bitmap decode(String name, boolean withAlpha) {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inPreferredConfig = withAlpha ? Bitmap.Config.ARGB_8888 : Bitmap.Config.RGB_565;
            opts.inDither = true;
            try (InputStream in = GyroWallpaperService.this.getAssets().open(name)) {
                return BitmapFactory.decodeStream(in, null, opts);
            } catch (IOException e) {
                Log.e(TAG, "decode failed: " + name, e);
                return null;
            }
        }

        private Bitmap coverScale(Bitmap src, int w, int h) {
            float sx = (w * OVERSCAN) / (float) src.getWidth();
            float sy = (h * OVERSCAN) / (float) src.getHeight();
            float s = Math.max(sx, sy);
            int tw = Math.max(1, Math.round(src.getWidth() * s));
            int th = Math.max(1, Math.round(src.getHeight() * s));
            return Bitmap.createScaledBitmap(src, tw, th, true);
        }

        private void prepareBitmaps() {
            if (viewW <= 0 || viewH <= 0) return;
            if (bgSrc == null) bgSrc = decode("background.webp", false);
            if (fgSrc == null) fgSrc = decode("foreground.webp", true);
            if (bgSrc == null || fgSrc == null) {
                Log.e(TAG, "assets missing, cannot render");
                return;
            }
            Bitmap nb = coverScale(bgSrc, viewW, viewH);
            Bitmap nf = coverScale(fgSrc, viewW, viewH);

            Bitmap oldBg = bgScaled;
            Bitmap oldFg = fgScaled;
            bgScaled = nb;
            fgScaled = nf;
            recycleLater(oldBg, oldFg);
        }

        /** 旧贴图延后回收：硬件加速画布可能还在引用上一帧的纹理 */
        private void recycleLater(final Bitmap a, final Bitmap b) {
            if (a == null && b == null) return;
            mainHandler.postDelayed(() -> {
                synchronized (lock) {
                    if (a != null && !a.isRecycled()) a.recycle();
                    if (b != null && !b.isRecycled()) b.recycle();
                }
            }, 800);
        }

        private void releaseScaledDelayed() {
            Bitmap a, b;
            synchronized (lock) {
                a = bgScaled;
                b = fgScaled;
                bgScaled = null;
                fgScaled = null;
            }
            recycleLater(a, b);
        }

        // ------------------------------------------------------------------ 渲染循环

        private void startRenderLoop() {
            if (renderThread != null) return;
            final Thread[] self = new Thread[1];
            Thread t = new Thread(() -> {
                while (running && renderThread == self[0]) {
                    long t0 = System.nanoTime();
                    try {
                        drawFrame();
                    } catch (Throwable e) {
                        Log.w(TAG, "draw error", e);
                    }
                    // 有倾斜输入时 60fps；纯待机漂浮时降到 33fps 省电
                    boolean active = touching || isSensorFresh();
                    long frameNs = active ? 16_666_667L : 33_333_333L;
                    long rest = frameNs - (System.nanoTime() - t0);
                    if (rest > 1_000_000L) {
                        try {
                            Thread.sleep(rest / 1_000_000L, (int) (rest % 1_000_000L));
                        } catch (InterruptedException e) {
                            break;
                        }
                    }
                }
            }, "gyro-parallax-render");
            t.setDaemon(true);
            self[0] = t;
            renderThread = t;
            running = true;
            lastFrameNs = System.nanoTime();
            t.start();
        }

        private void stopRenderLoop() {
            running = false;
            Thread t = renderThread;
            renderThread = null;
            if (t != null) {
                t.interrupt();
                if (t != Thread.currentThread()) {
                    try {
                        t.join(500);
                    } catch (InterruptedException ignored) {
                    }
                }
            }
        }

        private boolean isSensorFresh() {
            return lastSensorNs != 0 && (System.nanoTime() - lastSensorNs) < SENSOR_FRESH_NS;
        }

        private void updateMotion(float dt) {
            if (dt <= 0f) dt = 0.016f;
            if (dt > 0.1f) dt = 0.1f;

            float tdx;
            float tdy;
            if (touching) {
                tdx = clamp((touchX - 0.5f) * 2f, -1f, 1f);
                tdy = clamp((touchY - 0.5f) * 2f, -1f, 1f);
                baseRoll = rawRoll;
                basePitch = rawPitch;
            } else if (isSensorFresh()) {
                float kb = 1f - (float) Math.exp(-dt / BASELINE_TAU);
                baseRoll += (rawRoll - baseRoll) * kb;
                basePitch += (rawPitch - basePitch) * kb;
                float maxRad = (float) Math.toRadians(MAX_TILT_DEG);
                tdx = clamp((rawRoll - baseRoll) / maxRad, -1f, 1f);
                tdy = clamp((rawPitch - basePitch) / maxRad, -1f, 1f);
            } else {
                float t = (System.nanoTime() - startNs) / 1e9f;
                tdx = IDLE_AMP_X * (float) Math.sin(t * 0.55f) + (launcherOffset - 0.5f) * 0.55f;
                tdy = IDLE_AMP_Y * (float) Math.sin(t * 0.37f + 0.9f);
                // 传感器恢复时从当前姿态重新起步，避免跳变
                baseRoll = rawRoll;
                basePitch = rawPitch;
            }

            float k = 1f - (float) Math.exp(-dt / FOLLOW_TAU);
            curDx += (clamp(tdx, -1f, 1f) - curDx) * k;
            curDy += (clamp(tdy, -1f, 1f) - curDy) * k;
        }

        private void drawFrame() {
            long now = System.nanoTime();
            float dt = (now - lastFrameNs) / 1e9f;
            lastFrameNs = now;
            updateMotion(dt);

            if (!surfaceReady || viewW <= 0 || viewH <= 0) return;

            SurfaceHolder holder = getSurfaceHolder();
            Canvas canvas = null;
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    canvas = holder.lockHardwareCanvas();
                }
            } catch (Throwable t) {
                canvas = null;
            }
            if (canvas == null) {
                try {
                    canvas = holder.lockCanvas();
                } catch (Throwable t) {
                    return;
                }
            }
            if (canvas == null) return;

            try {
                synchronized (lock) {
                    Bitmap bg = bgScaled;
                    Bitmap fg = fgScaled;
                    canvas.drawColor(Color.BLACK);
                    if (bg == null || fg == null || bg.isRecycled() || fg.isRecycled()) return;

                    float w = viewW;
                    float h = viewH;

                    // 背景：小幅同向位移
                    float bx = (w - bg.getWidth()) * 0.5f + curDx * maxBgX;
                    float by = (h - bg.getHeight()) * 0.5f + curDy * maxBgY;
                    canvas.drawBitmap(bg, bx, by, paint);

                    // 前景：反向、更大位移 + 极轻微的呼吸缩放，强化「悬浮在外」的层次
                    float fx = (w - fg.getWidth()) * 0.5f - curDx * maxFgX;
                    float fy = (h - fg.getHeight()) * 0.5f - curDy * maxFgY;
                    float breath = 1f + 0.006f * (float) Math.sin((now - startNs) / 1e9f * 0.9f);
                    canvas.save();
                    canvas.scale(breath, breath, w * 0.5f, h * 0.5f);
                    canvas.drawBitmap(fg, fx, fy, paint);
                    canvas.restore();
                }
            } finally {
                try {
                    holder.unlockCanvasAndPost(canvas);
                } catch (Throwable ignored) {
                    // surface 已销毁
                }
            }
        }

        private float clamp(float v, float lo, float hi) {
            return v < lo ? lo : (v > hi ? hi : v);
        }
    }
}
