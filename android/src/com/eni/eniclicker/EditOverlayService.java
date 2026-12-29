package com.eni.eniclicker;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.Icon;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.ArrayList;

/**
 * 悬浮编辑模式：
 * 工具条（加点/循环/保存）+ 屏幕上可拖动的编号点 + 双击编辑点的属性。
 */
public class EditOverlayService extends Service {
    public static final String ACTION_START = "com.eni.eniclicker.action.EDIT_START";
    public static final String ACTION_CLOSE = "com.eni.eniclicker.action.EDIT_CLOSE";
    public static final String ACTION_SAVED = "com.eni.eniclicker.action.SCHEME_SAVED";
    public static final String EXTRA_SCRIPT_ID = "script_id";
    public static final String EXTRA_SCHEME_JSON = "scheme_json";

    private static final String CHANNEL_ID = "eni_edit";
    private static final int NOTIFICATION_ID = 4302;
    private static final int MAX_MARKERS = 200;

    private WindowManager windowManager;
    private DisplayMetrics metrics;

    private Script script;

    private View barView;
    private WindowManager.LayoutParams barParams;
    private TextView barName;
    private TextView barLoop;
    private TextView barMode;
    private TextView barAdd;
    private boolean editing;
    private DisplayManager displayManager;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private int lastWidth;
    private int lastHeight;

    private final ArrayList<Marker> markers = new ArrayList<>();

    private View pointPanel;
    private WindowManager.LayoutParams pointPanelParams;
    private EditText pointX;
    private EditText pointY;
    private EditText pointDuration;
    private EditText pointDelay;
    private TextView pointTitle;
    private int editingIndex = -1;

    private View schemePanel;
    private EditText schemeName;
    private EditText schemeLoops;
    private EditText schemeInterval;
    private CheckBox schemeOffsetEnable;
    private EditText schemeOffsetPx;

    private View confirmPanel;

    private static class Marker {
        View view;
        WindowManager.LayoutParams params;
        TextView label;
    }

    private final Runnable displayRefreshRunnable = () -> {
        if (windowManager == null) return;
        refreshMetrics();
        if (metrics.widthPixels == lastWidth && metrics.heightPixels == lastHeight) return;
        lastWidth = metrics.widthPixels;
        lastHeight = metrics.heightPixels;
        clampBarToScreen();
        if (editing) {
            closePointPanel();
            closeSchemePanel();
            rebuildMarkers();
        }
    };

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override
        public void onDisplayAdded(int displayId) {
        }

        @Override
        public void onDisplayRemoved(int displayId) {
        }

        @Override
        public void onDisplayChanged(int displayId) {
            // 旋转发生时 DisplayMetrics 可能还没切换，延迟两次读取再重建
            mainHandler.removeCallbacks(displayRefreshRunnable);
            mainHandler.postDelayed(displayRefreshRunnable, 350);
            mainHandler.postDelayed(displayRefreshRunnable, 1000);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        metrics = new DisplayMetrics();
        if (windowManager != null) {
            windowManager.getDefaultDisplay().getRealMetrics(metrics);
        }
        lastWidth = metrics.widthPixels;
        lastHeight = metrics.heightPixels;
        displayManager = (DisplayManager) getSystemService(DisplayManager.class);
        if (displayManager != null) {
            displayManager.registerDisplayListener(displayListener, null);
        }
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "点位编辑", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("在屏幕上布置点击点位时的常驻通知");
            channel.setShowBadge(false);
            manager.createNotificationChannel(channel);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_CLOSE.equals(intent.getAction())) {
            finishSession();
            return START_NOT_STICKY;
        }

        startForegroundCompat();
        refreshMetrics();

        Script loaded = null;
        if (intent != null) {
            String json = intent.getStringExtra(EXTRA_SCHEME_JSON);
            String id = intent.getStringExtra(EXTRA_SCRIPT_ID);
            if (json != null) {
                try {
                    loaded = Script.fromJson(new JSONObject(json));
                } catch (Exception ignored) {
                }
            } else if (id != null) {
                loaded = ScriptStore.get(this).get(id);
            }
        }
        if (loaded == null) {
            toast("方案读取失败");
            finishSession();
            return START_NOT_STICKY;
        }

        clearSession();
        script = loaded;
        if (script.name == null || script.name.trim().isEmpty()) script.name = "未命名方案";
        if (script.loops < 0) script.loops = 1;

        editing = false;
        if (!showBar()) {
            finishSession();
            return START_NOT_STICKY;
        }
        updateEditModeUi();
        return START_NOT_STICKY;
    }

    private void startForegroundCompat() {
        Notification notification = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (Exception e) {
            try {
                startForeground(NOTIFICATION_ID, notification);
            } catch (Exception ignored) {
                stopSelf();
            }
        }
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent openIntent = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent close = new Intent(this, EditOverlayService.class).setAction(ACTION_CLOSE);
        PendingIntent closeIntent = PendingIntent.getService(this, 1, close,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("EniClicker 编辑点位")
                .setContentText("点“保存”写入方案，或打开应用返回列表")
                .setContentIntent(openIntent)
                .setOngoing(true)
                .setShowWhen(false)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_notification),
                        "放弃编辑", closeIntent).build())
                .build();
    }

    /** @return 是否成功显示工具条。 */
    private boolean showBar() {
        removeBar();
        barView = LayoutInflater.from(this).inflate(R.layout.overlay_editor_bar, null);
        barName = barView.findViewById(R.id.ed_name);
        barLoop = barView.findViewById(R.id.ed_loop);
        barMode = barView.findViewById(R.id.ed_mode);
        barAdd = barView.findViewById(R.id.ed_add);
        updateBarLabels();

        View dragRow = barView.findViewById(R.id.ed_drag);
        dragRow.setOnTouchListener(new DragTapTouch(() -> showSchemePanel(false)));
        barView.findViewById(R.id.ed_close).setOnClickListener(v -> showDiscardConfirm());
        barMode.setOnClickListener(v -> {
            if (editing) {
                exitEditMode();
            } else {
                enterEditMode();
            }
        });
        barAdd.setOnClickListener(v -> addPoint());
        barView.findViewById(R.id.ed_loop).setOnClickListener(v -> showSchemePanel(true));
        barView.findViewById(R.id.ed_save).setOnClickListener(v -> saveAll());

        barParams = new WindowManager.LayoutParams(
                dp(300),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        barParams.gravity = Gravity.TOP | Gravity.START;
        barParams.x = dp(16);
        barParams.y = statusBarHeight() + dp(16);
        try {
            windowManager.addView(barView, barParams);
            updateEditModeUi();
            return true;
        } catch (Exception e) {
            barView = null;
            toast("无法显示悬浮工具条，请检查悬浮窗权限");
            return false;
        }
    }

    private void enterEditMode() {
        if (script == null) return;
        refreshMetrics();
        editing = true;
        updateEditModeUi();
        clampBarToScreen();
        rebuildMarkers();
    }

    private void exitEditMode() {
        closePointPanel();
        closeSchemePanel();
        closeConfirm();
        removeAllMarkers();
        editing = false;
        updateEditModeUi();
    }

    private void updateEditModeUi() {
        if (barMode != null) {
            barMode.setText(editing ? "完成" : "编辑");
            barMode.setBackgroundResource(editing ? R.drawable.bg_secondary : R.drawable.bg_run);
            barMode.setTextColor(editing ? getColor(R.color.text) : getColor(R.color.white));
        }
        if (barAdd != null) {
            barAdd.setVisibility(editing ? View.VISIBLE : View.GONE);
        }
    }

    private void clampBarToScreen() {
        if (barView == null || barParams == null) return;
        int w = barView.getWidth() > 0 ? barView.getWidth() : dp(300);
        int h = barView.getHeight() > 0 ? barView.getHeight() : dp(86);
        barParams.x = clamp(barParams.x, 0, Math.max(0, metrics.widthPixels - w));
        barParams.y = clamp(barParams.y, 0, Math.max(0, metrics.heightPixels - h));
        try {
            windowManager.updateViewLayout(barView, barParams);
        } catch (Exception ignored) {
        }
    }

    /** 重新读取当前屏幕尺寸，避免编辑服务启动后方向/窗口尺寸变化导致坐标被错误限制。 */
    private void refreshMetrics() {
        if (windowManager == null) return;
        try {
            DisplayMetrics dm = new DisplayMetrics();
            windowManager.getDefaultDisplay().getRealMetrics(dm);
            metrics.setTo(dm);
        } catch (Exception ignored) {
        }
    }

    private void updateBarLabels() {
        if (script == null) return;
        if (barName != null) barName.setText(script.name);
        if (barLoop != null) {
            barLoop.setText(script.loops == 0 ? "循环 无限" : "循环 ×" + script.loops);
        }
    }

    private class DragTapTouch implements View.OnTouchListener {
        private final Runnable onTap;
        private float downRawX;
        private float downRawY;
        private int startX;
        private int startY;
        private boolean moved;

        DragTapTouch(Runnable onTap) {
            this.onTap = onTap;
        }

        @Override
        public boolean onTouch(View v, MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    refreshMetrics();
                    downRawX = event.getRawX();
                    downRawY = event.getRawY();
                    startX = barParams.x;
                    startY = barParams.y;
                    moved = false;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = event.getRawX() - downRawX;
                    float dy = event.getRawY() - downRawY;
                    if (!moved && (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6))) {
                        moved = true;
                    }
                    if (moved && barView != null) {
                        int w = barView.getWidth() > 0 ? barView.getWidth() : dp(300);
                        int h = barView.getHeight() > 0 ? barView.getHeight() : dp(86);
                        barParams.x = clamp(startX + Math.round(dx), 0,
                                Math.max(0, metrics.widthPixels - w));
                        barParams.y = clamp(startY + Math.round(dy), 0,
                                Math.max(0, metrics.heightPixels - h));
                        try {
                            windowManager.updateViewLayout(barView, barParams);
                        } catch (Exception ignored) {
                        }
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    if (!moved) onTap.run();
                    return true;
                default:
                    return true;
            }
        }
    }

    // ---------------- 点位 ----------------

    private void addPoint() {
        if (!editing) return;
        refreshMetrics();
        closeConfirm();
        if (!commitPointPanel()) return;
        if (!commitSchemePanel()) return;
        if (script.steps.size() >= MAX_MARKERS) {
            toast("点位数量已达上限");
            return;
        }
        int[] position = nextFreePosition();
        script.steps.add(new Script.Step(position[0], position[1], 50, 300));
        addMarkerView(script.steps.size() - 1);
    }

    /** 找一个不与现有点位重叠的默认位置。 */
    private int[] nextFreePosition() {
        int size = dp(40);
        int centerX = metrics.widthPixels / 2;
        int centerY = metrics.heightPixels / 2;
        int step = dp(56);
        int minX = size / 2;
        int maxX = metrics.widthPixels - size / 2;
        int minY = size / 2;
        int maxY = metrics.heightPixels - size / 2;
        int[][] offsets = {
                {0, 0}, {1, 1}, {-1, 1}, {1, -1}, {-1, -1},
                {2, 0}, {-2, 0}, {0, 2}, {0, -2},
                {2, 2}, {-2, 2}, {2, -2}, {-2, -2},
                {3, 0}, {-3, 0}, {0, 3}, {0, -3}
        };
        int[] last = {centerX, centerY};
        for (int[] offset : offsets) {
            int x = clamp(centerX + offset[0] * step, minX, maxX);
            int y = clamp(centerY + offset[1] * step, minY, maxY);
            last = new int[]{x, y};
            if (isFree(x, y)) return last;
        }
        return last;
    }

    private boolean isFree(int x, int y) {
        long limit = dp(52);
        for (Script.Step step : script.steps) {
            long dx = step.x - x;
            long dy = step.y - y;
            if (dx * dx + dy * dy < limit * limit) return false;
        }
        return true;
    }

    private void rebuildMarkers() {
        refreshMetrics();
        removeAllMarkers();
        for (int i = 0; i < script.steps.size(); i++) {
            addMarkerView(i);
        }
    }

    private void addMarkerView(final int index) {
        if (index < 0 || index >= script.steps.size()) return;
        Script.Step step = script.steps.get(index);
        int size = dp(40);
        int half = size / 2;

        TextView marker = new TextView(this);
        marker.setText(String.valueOf(index + 1));
        marker.setTextColor(0xFFFFFFFF);
        marker.setTextSize(12);
        marker.setTypeface(Typeface.DEFAULT_BOLD);
        marker.setGravity(Gravity.CENTER);
        marker.setBackgroundResource(R.drawable.bg_marker);

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                size,
                size,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;

        params.x = clamp(step.x - half, -half, metrics.widthPixels - half);
        params.y = clamp(step.y - half, -half, metrics.heightPixels - half);

        marker.setOnTouchListener(new MarkerTouch(index, marker, params, half));

        try {
            windowManager.addView(marker, params);
        } catch (Exception e) {
            return;
        }

        Marker info = new Marker();
        info.view = marker;
        info.params = params;
        info.label = marker;
        markers.add(info);
    }

    private class MarkerTouch implements View.OnTouchListener {
        private final int index;
        private final View view;
        private final WindowManager.LayoutParams params;
        private final int half;
        private float downRawX;
        private float downRawY;
        private int startX;
        private int startY;
        private boolean moved;
        private long lastTapUp;

        MarkerTouch(int index, View view, WindowManager.LayoutParams params, int half) {
            this.index = index;
            this.view = view;
            this.params = params;
            this.half = half;
        }

        @Override
        public boolean onTouch(View v, MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    refreshMetrics();
                    downRawX = event.getRawX();
                    downRawY = event.getRawY();
                    startX = params.x;
                    startY = params.y;
                    moved = false;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = event.getRawX() - downRawX;
                    float dy = event.getRawY() - downRawY;
                    if (!moved && (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6))) {
                        moved = true;
                    }
                    if (moved && index < script.steps.size()) {
                        params.x = clamp(startX + Math.round(dx), -half,
                                metrics.widthPixels - half);
                        params.y = clamp(startY + Math.round(dy), -half,
                                metrics.heightPixels - half);
                        try {
                            windowManager.updateViewLayout(view, params);
                        } catch (Exception ignored) {
                        }
                        Script.Step step = script.steps.get(index);
                        step.x = clamp(params.x + half, 0, metrics.widthPixels);
                        step.y = clamp(params.y + half, 0, metrics.heightPixels);
                        if (pointPanel != null && editingIndex == index) {
                            pointX.setText(String.valueOf(step.x));
                            pointY.setText(String.valueOf(step.y));
                        }
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    if (!moved) {
                        long now = SystemClock.uptimeMillis();
                        if (now - lastTapUp <= 350) {
                            lastTapUp = 0;
                            openPointPanel(index);
                        } else {
                            lastTapUp = now;
                        }
                    }
                    return true;
                default:
                    return true;
            }
        }
    }

    private void moveMarker(int index, Script.Step step) {
        if (index < 0 || index >= markers.size()) return;
        Marker marker = markers.get(index);
        if (marker == null) return;
        int half = dp(20);
        marker.params.x = clamp(step.x - half, -half, metrics.widthPixels - half);
        marker.params.y = clamp(step.y - half, -half, metrics.heightPixels - half);
        try {
            windowManager.updateViewLayout(marker.view, marker.params);
        } catch (Exception ignored) {
        }
    }

    private void removeAllMarkers() {
        for (Marker marker : markers) {
            if (marker.view != null) {
                try {
                    windowManager.removeView(marker.view);
                } catch (Exception ignored) {
                }
            }
        }
        markers.clear();
    }

    private void renumberMarkers() {
        for (int i = 0; i < markers.size(); i++) {
            Marker marker = markers.get(i);
            if (marker.label != null) marker.label.setText(String.valueOf(i + 1));
        }
    }

    // ---------------- 点位编辑面板 ----------------

    private void openPointPanel(int index) {
        if (script == null || index < 0 || index >= script.steps.size()) return;
        refreshMetrics();
        if (!commitPointPanel()) return;
        if (!commitSchemePanel()) return;
        closeConfirm();

        editingIndex = index;
        pointPanel = LayoutInflater.from(this).inflate(R.layout.overlay_point_edit, null);
        pointTitle = pointPanel.findViewById(R.id.pe_title);
        pointX = pointPanel.findViewById(R.id.pe_x);
        pointY = pointPanel.findViewById(R.id.pe_y);
        pointDuration = pointPanel.findViewById(R.id.pe_duration);
        pointDelay = pointPanel.findViewById(R.id.pe_delay);

        Script.Step step = script.steps.get(index);
        pointTitle.setText("点 " + (index + 1));
        pointX.setText(String.valueOf(step.x));
        pointY.setText(String.valueOf(step.y));
        pointDuration.setText(String.valueOf(step.duration));
        pointDelay.setText(String.valueOf(step.delay));
        TextView range = pointPanel.findViewById(R.id.pe_range);
        range.setText("屏幕范围 X 0-" + metrics.widthPixels + " · Y 0-" + metrics.heightPixels);

        pointPanel.findViewById(R.id.pe_close).setOnClickListener(v -> closePointPanel());
        pointPanel.findViewById(R.id.pe_cancel).setOnClickListener(v -> closePointPanel());
        pointPanel.findViewById(R.id.pe_apply).setOnClickListener(v -> applyPointPanel(true));
        pointPanel.findViewById(R.id.pe_delete).setOnClickListener(v -> deletePoint(index));

        pointPanelParams = new WindowManager.LayoutParams(
                dp(300),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        pointPanelParams.gravity = Gravity.TOP | Gravity.START;
        pointPanelParams.x = Math.max(0, (metrics.widthPixels - dp(300)) / 2);
        pointPanelParams.y = statusBarHeight() + dp(110);
        pointPanelParams.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING;

        pointPanel.setFocusableInTouchMode(true);
        pointPanel.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() == MotionEvent.ACTION_UP
                    && keyCode == android.view.KeyEvent.KEYCODE_BACK) {
                closePointPanel();
                return true;
            }
            return false;
        });

        try {
            windowManager.addView(pointPanel, pointPanelParams);
        } catch (Exception e) {
            pointPanel = null;
            editingIndex = -1;
            toast("无法打开编辑面板");
        }
    }

    private boolean applyPointPanel(boolean close) {
        if (pointPanel == null || editingIndex < 0 || editingIndex >= script.steps.size()) {
            return true;
        }
        refreshMetrics();
        int x = parseInt(pointX);
        int y = parseInt(pointY);
        long duration = parseLong(pointDuration);
        long delay = parseLong(pointDelay);
        if (x < 0 || x > 20000 || y < 0 || y > 20000) {
            toast("请填写有效的 X / Y 坐标");
            return false;
        }
        if (duration < 1 || duration > 60000) {
            toast("点击时长需在 1 - 60000 毫秒之间");
            return false;
        }
        if (delay < 0 || delay > 3600000) {
            toast("间隔需在 0 - 3600000 毫秒之间");
            return false;
        }
        Script.Step step = script.steps.get(editingIndex);
        step.x = x;
        step.y = y;
        step.duration = duration;
        step.delay = delay;
        moveMarker(editingIndex, step);
        if (close) closePointPanel();
        return true;
    }

    private boolean commitPointPanel() {
        return pointPanel == null || applyPointPanel(true);
    }

    private void closePointPanel() {
        if (pointPanel != null) {
            hideKeyboard(pointPanel);
            try {
                windowManager.removeView(pointPanel);
            } catch (Exception ignored) {
            }
            pointPanel = null;
        }
        pointPanelParams = null;
        pointX = null;
        pointY = null;
        pointDuration = null;
        pointDelay = null;
        pointTitle = null;
        editingIndex = -1;
    }

    private void deletePoint(int index) {
        if (index < 0 || index >= script.steps.size()) return;
        closePointPanel();
        script.steps.remove(index);
        rebuildMarkers();
    }

    // ---------------- 方案设置面板 ----------------

    private void showSchemePanel(boolean focusLoops) {
        refreshMetrics();
        closeConfirm();
        if (!commitPointPanel()) return;
        if (schemePanel != null) {
            if (focusLoops) schemeLoops.requestFocus();
            return;
        }
        schemePanel = LayoutInflater.from(this).inflate(R.layout.overlay_scheme_edit, null);
        schemeName = schemePanel.findViewById(R.id.se_name);
        schemeLoops = schemePanel.findViewById(R.id.se_loops);
        schemeInterval = schemePanel.findViewById(R.id.se_interval);
        schemeOffsetEnable = schemePanel.findViewById(R.id.se_offset_enable);
        schemeOffsetPx = schemePanel.findViewById(R.id.se_offset_px);
        schemeName.setText(script.name);
        schemeLoops.setText(String.valueOf(script.loops));
        schemeInterval.setText(String.valueOf(script.loopInterval));
        schemeOffsetEnable.setChecked(script.randomOffset > 0);
        schemeOffsetPx.setText(String.valueOf(script.randomOffset > 0 ? script.randomOffset : 5));
        updateOffsetField();
        schemeOffsetEnable.setOnCheckedChangeListener((buttonView, isChecked) -> updateOffsetField());

        schemePanel.findViewById(R.id.se_close).setOnClickListener(v -> closeSchemePanel());
        schemePanel.findViewById(R.id.se_cancel).setOnClickListener(v -> closeSchemePanel());
        schemePanel.findViewById(R.id.se_apply).setOnClickListener(v -> {
            if (commitSchemePanel()) {
            }
        });

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                dp(300),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        params.x = Math.max(0, (metrics.widthPixels - dp(300)) / 2);
        params.y = statusBarHeight() + dp(110);
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING;

        schemePanel.setFocusableInTouchMode(true);
        schemePanel.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() == MotionEvent.ACTION_UP
                    && keyCode == android.view.KeyEvent.KEYCODE_BACK) {
                closeSchemePanel();
                return true;
            }
            return false;
        });

        try {
            windowManager.addView(schemePanel, params);
            if (focusLoops) schemeLoops.requestFocus();
        } catch (Exception e) {
            schemePanel = null;
            toast("无法打开方案设置");
        }
    }

    private void updateOffsetField() {
        if (schemeOffsetPx == null || schemeOffsetEnable == null) return;
        boolean enabled = schemeOffsetEnable.isChecked();
        schemeOffsetPx.setEnabled(enabled);
        schemeOffsetPx.setAlpha(enabled ? 1f : 0.5f);
        if (enabled && schemeOffsetPx.getText().toString().trim().isEmpty()) {
            schemeOffsetPx.setText("5");
        }
    }

    /** 应用设置并关闭。随机偏移无效时保持面板打开。 */
    private boolean commitSchemePanel() {
        if (schemePanel == null) return true;
        String name = schemeName.getText().toString().trim();
        script.name = name.isEmpty() ? "未命名方案" : name;

        int loops = script.loops;
        String text = schemeLoops.getText().toString().trim();
        if (!text.isEmpty()) {
            try {
                loops = Integer.parseInt(text);
            } catch (NumberFormatException ignored) {
            }
        }
        script.loops = clamp(loops, 0, 1000000);

        int interval = script.loopInterval;
        String intervalText = schemeInterval.getText().toString().trim();
        if (!intervalText.isEmpty()) {
            try {
                interval = Integer.parseInt(intervalText);
            } catch (NumberFormatException ignored) {
            }
        }
        script.loopInterval = clamp(interval, 0, 3600000);

        int offset = 0;
        if (schemeOffsetEnable.isChecked()) {
            int value = 5;
            String offsetText = schemeOffsetPx.getText().toString().trim();
            if (!offsetText.isEmpty()) {
                try {
                    value = Integer.parseInt(offsetText);
                } catch (NumberFormatException ignored) {
                }
            }
            if (value < 1 || value > 500) {
                toast("随机偏移需在 1 - 500 像素之间");
                return false;
            }
            offset = value;
        }
        script.randomOffset = offset;

        updateBarLabels();
        closeSchemePanel();
        return true;
    }

    private void closeSchemePanel() {
        if (schemePanel != null) {
            hideKeyboard(schemePanel);
            try {
                windowManager.removeView(schemePanel);
            } catch (Exception ignored) {
            }
            schemePanel = null;
        }
        schemeName = null;
        schemeLoops = null;
        schemeInterval = null;
        schemeOffsetEnable = null;
        schemeOffsetPx = null;
    }

    // ---------------- 放弃确认 ----------------

    private void showDiscardConfirm() {
        if (confirmPanel != null) return;
        refreshMetrics();
        confirmPanel = LayoutInflater.from(this).inflate(R.layout.overlay_confirm, null);
        confirmPanel.findViewById(R.id.cf_cancel).setOnClickListener(v -> closeConfirm());
        confirmPanel.findViewById(R.id.cf_discard).setOnClickListener(v -> finishSession());

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                dp(280),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        params.x = Math.max(0, (metrics.widthPixels - dp(280)) / 2);
        params.y = Math.max(dp(120), metrics.heightPixels / 2 - dp(110));
        try {
            windowManager.addView(confirmPanel, params);
        } catch (Exception e) {
            confirmPanel = null;
        }
    }

    private void closeConfirm() {
        if (confirmPanel != null) {
            try {
                windowManager.removeView(confirmPanel);
            } catch (Exception ignored) {
            }
            confirmPanel = null;
        }
    }

    // ---------------- 保存与结束 ----------------

    private void saveAll() {
        closeConfirm();
        if (!commitPointPanel()) return;
        if (!commitSchemePanel()) return;
        try {
            script.updatedAt = System.currentTimeMillis();
            ScriptStore.get(this).upsert(script);
            sendBroadcast(new Intent(ACTION_SAVED).setPackage(getPackageName()));
            toast("已保存");
        } catch (Exception e) {
            toast("保存失败");
            return;
        }
        finishSession();
    }

    private void finishSession() {
        clearSession();
        try {
            stopForeground(true);
        } catch (Exception ignored) {
        }
        stopSelf();
    }

    private void clearSession() {
        editing = false;
        closePointPanel();
        closeSchemePanel();
        closeConfirm();
        removeAllMarkers();
        removeBar();
        script = null;
    }

    private void removeBar() {
        if (barView != null) {
            try {
                windowManager.removeView(barView);
            } catch (Exception ignored) {
            }
            barView = null;
        }
        barName = null;
        barLoop = null;
        barMode = null;
        barAdd = null;
    }

    private void hideKeyboard(View view) {
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null && view != null && view.getWindowToken() != null) {
                imm.hideSoftInputFromWindow(view.getWindowToken(), 0);
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onDestroy() {
        mainHandler.removeCallbacksAndMessages(null);
        if (displayManager != null) {
            displayManager.unregisterDisplayListener(displayListener);
            displayManager = null;
        }
        clearSession();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private int statusBarHeight() {
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (id > 0) {
            return getResources().getDimensionPixelSize(id);
        }
        return dp(24);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private int parseInt(EditText input) {
        if (input == null) return -1;
        try {
            return Integer.parseInt(input.getText().toString().trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private long parseLong(EditText input) {
        if (input == null) return -1;
        try {
            return Long.parseLong(input.getText().toString().trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }
}
