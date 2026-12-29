package com.parallax.gyrowallpaper;

import android.app.Activity;
import android.app.WallpaperManager;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Toast;

/**
 * 启动器入口：点开即跳到系统的「动态壁纸预览/确认」页。
 * 若系统不提供该入口，则退回到动态壁纸选择器，再不行就提示手动路径。
 */
public class MainActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        try {
            Intent intent = new Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER);
            intent.putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                    new ComponentName(this, GyroWallpaperService.class));
            startActivity(intent);
            finish();
            return;
        } catch (Throwable ignored) {
            // 部分机型/鸿蒙定制系统屏蔽了直接预览入口
        }

        try {
            startActivity(new Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER));
        } catch (Throwable ignored) {
            Toast.makeText(this, R.string.manual_hint, Toast.LENGTH_LONG).show();
        }
        finish();
    }
}
