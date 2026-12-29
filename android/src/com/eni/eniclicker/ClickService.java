package com.eni.eniclicker;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.Path;
import android.net.Uri;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** 无障碍服务：负责真正在屏幕上执行点击手势。 */
public class ClickService extends AccessibilityService {
    private static volatile ClickService instance;

    public static boolean isReady() {
        return instance != null;
    }

    /** 系统设置里是否已勾选本服务（即使当前尚未连接）。 */
    public static boolean isEnabled(Context context) {
        try {
            String enabled = Settings.Secure.getString(context.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled == null) return false;
            String full = context.getPackageName() + "/" + ClickService.class.getName();
            String shortName = context.getPackageName() + "/.ClickService";
            for (String item : enabled.split(":")) {
                if (item.equalsIgnoreCase(full) || item.equalsIgnoreCase(shortName)) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
    }

    @Override
    public void onInterrupt() {
    }

    /**
     * 同步执行一次点击，返回手势是否完成。
     * 在任意线程调用即可，内部等待回调。
     */
    public static boolean tap(int x, int y, long durationMs) {
        final ClickService service = instance;
        if (service == null) return false;

        long duration = Math.max(1, Math.min(durationMs, GestureDescription.getMaxGestureDuration()));
        Path path = new Path();
        path.moveTo(x, y);
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0, duration);
        GestureDescription gesture = new GestureDescription.Builder().addStroke(stroke).build();

        final CountDownLatch latch = new CountDownLatch(1);
        final boolean[] completed = {false};
        boolean dispatched;
        try {
            dispatched = service.dispatchGesture(gesture, new GestureResultCallback() {
                @Override
                public void onCompleted(GestureDescription gestureDescription) {
                    completed[0] = true;
                    latch.countDown();
                }

                @Override
                public void onCancelled(GestureDescription gestureDescription) {
                    latch.countDown();
                }
            }, null);
        } catch (Exception e) {
            return false;
        }
        if (!dispatched) return false;

        try {
            if (!latch.await(duration + 3000, TimeUnit.MILLISECONDS)) return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return completed[0];
    }

    /** 跳到本应用的辅助功能详情页，失败时退回无障碍总列表。 */
    public static void openAccessibilitySettings(Context context) {
        // 该 action 没有公开常量，但自 Android 8 起系统设置支持直接跳到本应用详情
        Intent intent = new Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS");
        intent.setData(Uri.parse("package:" + context.getPackageName()));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            PendingIntent.getActivity(context, 200, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE).send();
        } catch (Exception e) {
            try {
                Intent fallback = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
                fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(fallback);
            } catch (Exception ignored) {
            }
        }
    }
}
