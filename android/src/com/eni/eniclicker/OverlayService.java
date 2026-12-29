package com.eni.eniclicker;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

/** 悬浮控制条：承载运行/停止按钮，并按脚本循环执行点击。 */
public class OverlayService extends Service {
    public static final String ACTION_START = "com.eni.eniclicker.action.START";
    public static final String ACTION_CLOSE = "com.eni.eniclicker.action.CLOSE";
    public static final String EXTRA_SCRIPT_ID = "script_id";

    private static final String CHANNEL_ID = "eni_overlay";
    private static final int NOTIFICATION_ID = 4301;
    private static final int MAX_LOG_LINES = 200;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private WindowManager windowManager;
    private View barView;
    private WindowManager.LayoutParams barParams;
    private TextView nameView;
    private TextView progressView;
    private TextView toggleView;
    private View handleView;
    private WindowManager.LayoutParams handleParams;
    private boolean collapsed;
    private View logView;
    private WindowManager.LayoutParams logParams;
    private TextView logText;
    private ScrollView logScroll;
    private final ArrayDeque<String> logLines = new ArrayDeque<>();
    private String lastProgress = "待运行";
    private View runSettingsPanel;
    private WindowManager.LayoutParams runSettingsParams;
    private EditText runLoops;
    private EditText runInterval;
    private CheckBox runOffsetEnable;
    private EditText runOffsetPx;
    private Script script;
    private volatile boolean running;
    private volatile int runToken;
    private Thread worker;
    private int connectRetries;
    private boolean connectRetryPending;
    private volatile boolean destroyed;

    @Override
    public void onCreate() {
        super.onCreate();
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "悬浮控制", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("运行点击方案时的常驻通知");
            channel.setShowBadge(false);
            manager.createNotificationChannel(channel);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_CLOSE.equals(intent.getAction())) {
            shutdown();
            return START_NOT_STICKY;
        }

        startForegroundCompat();

        String id = intent != null ? intent.getStringExtra(EXTRA_SCRIPT_ID) : null;
        if (id != null) {
            Script loaded = ScriptStore.get(this).get(id);
            if (loaded != null) {
                if (running) stopRun();
                closeRunSettings();
                script = loaded;
                lastProgress = "待运行";
                clearLog();
                log("方案：" + script.name + " · 循环 "
                        + (script.loops == 0 ? "无限" : script.loops + " 次")
                        + " · 点位 " + script.steps.size());
                showBar();
                if (!running) {
                    setProgress("待运行");
                    setRunningUi(false);
                }
            }
        }
        if (script == null) {
            shutdown();
        }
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

        Intent close = new Intent(this, OverlayService.class).setAction(ACTION_CLOSE);
        PendingIntent closeIntent = PendingIntent.getService(this, 1, close,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("EniClicker 悬浮控制")
                .setContentText(script != null ? script.name : "点击返回应用")
                .setContentIntent(openIntent)
                .setOngoing(true)
                .setShowWhen(false)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_notification),
                        "关闭悬浮窗", closeIntent).build());
        return builder.build();
    }

    private void showBar() {
        int keepX = barParams != null ? barParams.x : -1;
        int keepY = barParams != null ? barParams.y : -1;
        removeBar();
        try {
            barView = LayoutInflater.from(this).inflate(R.layout.overlay_control, null);
        } catch (Exception e) {
            stopSelf();
            return;
        }
        nameView = barView.findViewById(R.id.ov_name);
        progressView = barView.findViewById(R.id.ov_progress);
        toggleView = barView.findViewById(R.id.btn_toggle);

        toggleView.setOnClickListener(v -> {
            if (running) {
                stopRun();
            } else {
                startRun();
            }
        });
        barView.findViewById(R.id.btn_log).setOnClickListener(v -> toggleLogWindow());
        barView.findViewById(R.id.btn_settings).setOnClickListener(v -> showRunSettings());
        barView.findViewById(R.id.btn_collapse).setOnClickListener(v -> collapseBar());
        barView.findViewById(R.id.btn_close).setOnClickListener(v -> shutdown());

        View dragArea = barView.findViewById(R.id.drag_area);
        dragArea.setOnTouchListener(new View.OnTouchListener() {
            private float downRawX;
            private float downRawY;
            private int startX;
            private int startY;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (barParams == null) return false;
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downRawX = event.getRawX();
                        downRawY = event.getRawY();
                        startX = barParams.x;
                        startY = barParams.y;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        barParams.x = startX + Math.round(event.getRawX() - downRawX);
                        barParams.y = startY + Math.round(event.getRawY() - downRawY);
                        try {
                            windowManager.updateViewLayout(barView, barParams);
                        } catch (Exception ignored) {
                        }
                        return true;
                    default:
                        return false;
                }
            }
        });

        DisplayMetrics metrics = new DisplayMetrics();
        windowManager.getDefaultDisplay().getRealMetrics(metrics);

        barParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        barParams.gravity = Gravity.TOP | Gravity.START;
        barParams.x = keepX >= 0 ? keepX : dp(16);
        barParams.y = keepY >= 0 ? keepY : Math.max(dp(96), metrics.heightPixels / 6);

        try {
            windowManager.addView(barView, barParams);
        } catch (Exception e) {
            barView = null;
            toast("无法显示悬浮窗，请检查悬浮窗权限");
            shutdown();
            return;
        }
        updateName();
        setRunningUi(running);
        setProgress(lastProgress);
    }

    private void updateName() {
        if (nameView != null) {
            nameView.setText(script != null ? script.name : "EniClicker");
        }
    }

    private void startRun() {
        if (destroyed) return;
        final Script s = script;
        if (s == null) return;
        if (s.steps.isEmpty()) {
            log("方案里没有点位");
            toast("方案里还没有点击步骤");
            return;
        }
        if (!Settings.canDrawOverlays(this)) {
            log("缺少悬浮窗权限");
            toast("请先授予悬浮窗权限");
            return;
        }
        if (!ClickService.isReady()) {
            boolean enabled = ClickService.isEnabled(this);
            if (enabled && connectRetries < 3) {
                connectRetries++;
                if (connectRetries == 1) log("等待无障碍服务连接…");
                setProgress("正在连接无障碍服务…");
                if (!connectRetryPending) {
                    connectRetryPending = true;
                    mainHandler.postDelayed(() -> {
                        connectRetryPending = false;
                        if (!running) startRun();
                    }, 600);
                }
                return;
            }
            connectRetries = 0;
            if (!enabled) {
                log("无障碍服务未开启，已跳转设置");
                setProgress("需要开启无障碍服务");
                toast("请在无障碍设置中开启 EniClicker，返回后再点运行");
                ClickService.openAccessibilitySettings(this);
            } else {
                log("无障碍服务尚未连接");
                setProgress("无障碍服务尚未就绪");
                toast("无障碍服务已开启但尚未连接，请稍后重试");
            }
            return;
        }

        connectRetries = 0;
        final int token = ++runToken;
        running = true;
        setRunningUi(true);
        setProgress("启动中…");
        log("开始运行");
        worker = new Thread(() -> runLoop(token), "eni-clicker-run");
        worker.start();
    }

    private boolean isActive(int token) {
        return running && runToken == token && !destroyed;
    }

    private void runLoop(final int token) {
        final Script s = script;
        if (s == null) {
            finishRun("方案不存在", token);
            return;
        }
        final int stepCount = s.steps.size();
        int loop = 0;

        while (isActive(token) && (s.loops == 0 || loop < s.loops)) {
            if (!ClickService.isReady()) {
                finishRun("无障碍服务已断开", token);
                return;
            }
            loop++;
            for (int i = 0; i < stepCount && isActive(token); i++) {
                Script.Step step = s.steps.get(i);
                final String text = "第 " + loop
                        + (s.loops == 0 ? " 轮" : "/" + s.loops + " 轮")
                        + " · 第 " + (i + 1) + "/" + stepCount + " 步";
                postProgress(text, token);
                if (!waitWhileRunning(step.delay, token)) return;
                if (!isActive(token)) return;
                if (!ClickService.isReady()) {
                    finishRun("无障碍服务已断开", token);
                    return;
                }

                int tapX = step.x;
                int tapY = step.y;
                int offset = Math.max(0, Math.min(500, s.randomOffset));
                String offsetText = "";
                if (offset > 0) {
                    int dx = ThreadLocalRandom.current().nextInt(-offset, offset + 1);
                    int dy = ThreadLocalRandom.current().nextInt(-offset, offset + 1);
                    tapX += dx;
                    tapY += dy;
                    DisplayMetrics dm = new DisplayMetrics();
                    windowManager.getDefaultDisplay().getRealMetrics(dm);
                    tapX = clamp(tapX, 0, Math.max(0, dm.widthPixels - 1));
                    tapY = clamp(tapY, 0, Math.max(0, dm.heightPixels - 1));
                    offsetText = " 偏移 " + dx + "," + dy;
                }
                log("第 " + loop + (s.loops == 0 ? " 轮" : "/" + s.loops + " 轮")
                        + " · 第 " + (i + 1) + "/" + stepCount + " 步 → ("
                        + tapX + ", " + tapY + ") " + step.duration + "ms" + offsetText);

                boolean ok = ClickService.tap(tapX, tapY, step.duration);
                if (!isActive(token)) return;
                if (!ok) {
                    finishRun("点击执行失败，已停止", token);
                    return;
                }
            }
            if (isActive(token) && (s.loops == 0 || loop < s.loops) && s.loopInterval > 0) {
                postProgress("第 " + loop + " 轮完成 · 等待 " + s.loopInterval + "ms", token);
                log("第 " + loop + " 轮结束，等待 " + s.loopInterval + "ms");
                if (!waitWhileRunning(s.loopInterval, token)) return;
            }
        }
        if (isActive(token)) {
            finishRun(s.loops == 0 ? "已停止" : "已完成 · 循环 " + loop + " 次", token);
        }
    }

    private boolean waitWhileRunning(long millis, int token) {
        long end = System.currentTimeMillis() + millis;
        while (isActive(token)) {
            long left = end - System.currentTimeMillis();
            if (left <= 0) return true;
            try {
                Thread.sleep(Math.min(50, left));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    private void stopRun() {
        runToken++;
        running = false;
        Thread t = worker;
        worker = null;
        if (t != null) t.interrupt();
        setRunningUi(false);
        setProgress("已停止");
        log("已停止");
    }

    private void finishRun(final String message, final int token) {
        if (runToken != token) return;
        running = false;
        log(message);
        if (destroyed) return;
        mainHandler.post(() -> {
            if (destroyed || runToken != token) return;
            setRunningUi(false);
            setProgress(message);
        });
    }

    private void postProgress(final String text, final int token) {
        if (destroyed || runToken != token) return;
        mainHandler.post(() -> {
            if (!destroyed && runToken == token) {
                setProgress(text);
            }
        });
    }

    private void setProgress(String text) {
        lastProgress = text;
        if (progressView != null) progressView.setText(text);
    }

    private void setRunningUi(boolean run) {
        if (toggleView == null) return;
        toggleView.setText(run ? "停止" : "运行");
        toggleView.setBackgroundResource(run ? R.drawable.bg_stop : R.drawable.bg_run);
    }

    // ---------------- 显隐与日志 ----------------

    private void collapseBar() {
        if (collapsed || barView == null) return;
        int x = barParams != null ? barParams.x : dp(16);
        int y = barParams != null ? barParams.y : dp(96);
        removeBarView();
        collapsed = true;
        showHandle(x, y);
    }

    private void expandBar() {
        if (!collapsed) return;
        int x = handleParams != null ? handleParams.x : dp(16);
        int y = handleParams != null ? handleParams.y : dp(96);
        removeHandle();
        collapsed = false;
        showBar();
        if (barView != null && barParams != null) {
            DisplayMetrics dm = new DisplayMetrics();
            windowManager.getDefaultDisplay().getRealMetrics(dm);
            int w = barView.getWidth() > 0 ? barView.getWidth() : dp(300);
            int h = barView.getHeight() > 0 ? barView.getHeight() : dp(56);
            barParams.x = clamp(x, 0, Math.max(0, dm.widthPixels - w));
            barParams.y = clamp(y, 0, Math.max(0, dm.heightPixels - h));
            try {
                windowManager.updateViewLayout(barView, barParams);
            } catch (Exception ignored) {
            }
        }
    }

    private void removeBarView() {
        if (barView != null && windowManager != null) {
            try {
                windowManager.removeView(barView);
            } catch (Exception ignored) {
            }
        }
        barView = null;
        nameView = null;
        progressView = null;
        toggleView = null;
    }

    private void showHandle(int x, int y) {
        DisplayMetrics dm = new DisplayMetrics();
        windowManager.getDefaultDisplay().getRealMetrics(dm);
        try {
            handleView = LayoutInflater.from(this).inflate(R.layout.overlay_handle, null);
        } catch (Exception e) {
            collapsed = false;
            showBar();
            return;
        }
        handleParams = new WindowManager.LayoutParams(
                dp(64),
                dp(40),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        handleParams.gravity = Gravity.TOP | Gravity.START;
        handleParams.x = clamp(x, 0, Math.max(0, dm.widthPixels - dp(64)));
        handleParams.y = clamp(y, 0, Math.max(0, dm.heightPixels - dp(40)));
        handleView.setOnTouchListener(new HandleTouch());
        try {
            windowManager.addView(handleView, handleParams);
        } catch (Exception e) {
            handleView = null;
            handleParams = null;
            collapsed = false;
            showBar();
        }
    }

    private class HandleTouch implements View.OnTouchListener {
        private float downRawX;
        private float downRawY;
        private int startX;
        private int startY;
        private boolean moved;

        @Override
        public boolean onTouch(View v, MotionEvent event) {
            if (handleParams == null) return false;
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downRawX = event.getRawX();
                    downRawY = event.getRawY();
                    startX = handleParams.x;
                    startY = handleParams.y;
                    moved = false;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = event.getRawX() - downRawX;
                    float dy = event.getRawY() - downRawY;
                    if (!moved && (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6))) {
                        moved = true;
                    }
                    if (moved) {
                        DisplayMetrics dm = new DisplayMetrics();
                        windowManager.getDefaultDisplay().getRealMetrics(dm);
                        handleParams.x = clamp(startX + Math.round(dx), 0,
                                Math.max(0, dm.widthPixels - dp(64)));
                        handleParams.y = clamp(startY + Math.round(dy), 0,
                                Math.max(0, dm.heightPixels - dp(40)));
                        try {
                            windowManager.updateViewLayout(handleView, handleParams);
                        } catch (Exception ignored) {
                        }
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    if (!moved) expandBar();
                    return true;
                default:
                    return true;
            }
        }
    }

    private void removeHandle() {
        if (handleView != null && windowManager != null) {
            try {
                windowManager.removeView(handleView);
            } catch (Exception ignored) {
            }
        }
        handleView = null;
        handleParams = null;
    }

    private void removeBar() {
        removeBarView();
        removeHandle();
        barParams = null;
        collapsed = false;
        nameView = null;
        progressView = null;
        toggleView = null;
    }

    private void toggleLogWindow() {
        if (logView != null) {
            removeLogWindow();
        } else {
            showLogWindow();
        }
    }

    private void showLogWindow() {
        if (logView != null) return;
        DisplayMetrics dm = new DisplayMetrics();
        windowManager.getDefaultDisplay().getRealMetrics(dm);
        try {
            logView = LayoutInflater.from(this).inflate(R.layout.overlay_log, null);
        } catch (Exception e) {
            return;
        }
        logText = logView.findViewById(R.id.log_text);
        logScroll = logView.findViewById(R.id.log_scroll);
        logView.findViewById(R.id.log_close).setOnClickListener(v -> removeLogWindow());
        View header = logView.findViewById(R.id.log_drag);
        header.setOnTouchListener(new LogDragTouch());

        logParams = new WindowManager.LayoutParams(
                dp(300),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        logParams.gravity = Gravity.TOP | Gravity.START;
        logParams.x = dp(16);
        logParams.y = Math.max(0, dm.heightPixels - dp(280));
        try {
            windowManager.addView(logView, logParams);
        } catch (Exception e) {
            logView = null;
            logText = null;
            logScroll = null;
            logParams = null;
            toast("无法显示日志窗口");
            return;
        }
        renderLog();
    }

    private void removeLogWindow() {
        if (logView != null && windowManager != null) {
            try {
                windowManager.removeView(logView);
            } catch (Exception ignored) {
            }
        }
        logView = null;
        logText = null;
        logScroll = null;
        logParams = null;
    }

    private class LogDragTouch implements View.OnTouchListener {
        private float downRawX;
        private float downRawY;
        private int startX;
        private int startY;

        @Override
        public boolean onTouch(View v, MotionEvent event) {
            if (logParams == null || logView == null) return false;
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downRawX = event.getRawX();
                    downRawY = event.getRawY();
                    startX = logParams.x;
                    startY = logParams.y;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    DisplayMetrics dm = new DisplayMetrics();
                    windowManager.getDefaultDisplay().getRealMetrics(dm);
                    int w = logView.getWidth() > 0 ? logView.getWidth() : dp(300);
                    int h = logView.getHeight() > 0 ? logView.getHeight() : dp(260);
                    logParams.x = clamp(startX + Math.round(event.getRawX() - downRawX), 0,
                            Math.max(0, dm.widthPixels - w));
                    logParams.y = clamp(startY + Math.round(event.getRawY() - downRawY), 0,
                            Math.max(0, dm.heightPixels - h));
                    try {
                        windowManager.updateViewLayout(logView, logParams);
                    } catch (Exception ignored) {
                    }
                    return true;
                }
                default:
                    return true;
            }
        }
    }

    private void showRunSettings() {
        if (runSettingsPanel != null || script == null) return;
        try {
            runSettingsPanel = LayoutInflater.from(this).inflate(R.layout.overlay_run_settings, null);
        } catch (Exception e) {
            return;
        }
        runLoops = runSettingsPanel.findViewById(R.id.rs_loops);
        runInterval = runSettingsPanel.findViewById(R.id.rs_interval);
        runOffsetEnable = runSettingsPanel.findViewById(R.id.rs_offset_enable);
        runOffsetPx = runSettingsPanel.findViewById(R.id.rs_offset_px);
        runLoops.setText(String.valueOf(script.loops));
        runInterval.setText(String.valueOf(script.loopInterval));
        runOffsetEnable.setChecked(script.randomOffset > 0);
        runOffsetPx.setText(String.valueOf(script.randomOffset > 0 ? script.randomOffset : 5));
        updateRunOffsetField();
        runOffsetEnable.setOnCheckedChangeListener((buttonView, isChecked) -> updateRunOffsetField());
        runSettingsPanel.findViewById(R.id.rs_close).setOnClickListener(v -> closeRunSettings());
        runSettingsPanel.findViewById(R.id.rs_cancel).setOnClickListener(v -> closeRunSettings());
        runSettingsPanel.findViewById(R.id.rs_apply).setOnClickListener(v -> applyRunSettings());

        runSettingsParams = new WindowManager.LayoutParams(
                dp(300),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        runSettingsParams.gravity = Gravity.TOP | Gravity.START;
        runSettingsParams.x = Math.max(0, (getScreenWidth() - dp(300)) / 2);
        runSettingsParams.y = statusBarHeight() + dp(110);
        runSettingsParams.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING;
        runSettingsPanel.setFocusableInTouchMode(true);
        runSettingsPanel.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() == MotionEvent.ACTION_UP
                    && keyCode == android.view.KeyEvent.KEYCODE_BACK) {
                closeRunSettings();
                return true;
            }
            return false;
        });
        try {
            windowManager.addView(runSettingsPanel, runSettingsParams);
        } catch (Exception e) {
            runSettingsPanel = null;
            runLoops = null;
            runInterval = null;
            runOffsetEnable = null;
            runOffsetPx = null;
            toast("无法打开运行设置");
        }
    }

    private void updateRunOffsetField() {
        if (runOffsetEnable == null || runOffsetPx == null) return;
        boolean enabled = runOffsetEnable.isChecked();
        runOffsetPx.setEnabled(enabled);
        runOffsetPx.setAlpha(enabled ? 1f : 0.5f);
        if (enabled && runOffsetPx.getText().toString().trim().isEmpty()) {
            runOffsetPx.setText("5");
        }
    }

    private void applyRunSettings() {
        if (runSettingsPanel == null || script == null) return;
        int loops = script.loops;
        String loopsText = runLoops.getText().toString().trim();
        if (!loopsText.isEmpty()) {
            try {
                loops = Integer.parseInt(loopsText);
            } catch (NumberFormatException ignored) {
            }
        }
        int interval = 0;
        String intervalText = runInterval.getText().toString().trim();
        if (!intervalText.isEmpty()) {
            try {
                interval = Integer.parseInt(intervalText);
            } catch (NumberFormatException ignored) {
            }
        }
        int offset = 0;
        if (runOffsetEnable.isChecked()) {
            int value = 5;
            String offsetText = runOffsetPx.getText().toString().trim();
            if (!offsetText.isEmpty()) {
                try {
                    value = Integer.parseInt(offsetText);
                } catch (NumberFormatException ignored) {
                }
            }
            if (value < 1 || value > 500) {
                toast("随机偏移需在 1 - 500 像素之间");
                return;
            }
            offset = value;
        }
        script.loops = clamp(loops, 0, 1000000);
        script.loopInterval = clamp(interval, 0, 3600000);
        script.randomOffset = offset;
        try {
            script.updatedAt = System.currentTimeMillis();
            ScriptStore.get(this).upsert(script);
            sendBroadcast(new Intent(EditOverlayService.ACTION_SAVED).setPackage(getPackageName()));
        } catch (Exception ignored) {
        }
        log("运行设置已更新：循环 " + (script.loops == 0 ? "无限" : script.loops + " 次")
                + " · 轮间隔 " + script.loopInterval + "ms · 随机偏移 "
                + (script.randomOffset == 0 ? "关闭" : "±" + script.randomOffset + "px"));
        closeRunSettings();
    }

    private void closeRunSettings() {
        if (runSettingsPanel != null) {
            hideKeyboard(runSettingsPanel);
            try {
                windowManager.removeView(runSettingsPanel);
            } catch (Exception ignored) {
            }
        }
        runSettingsPanel = null;
        runSettingsParams = null;
        runLoops = null;
        runInterval = null;
        runOffsetEnable = null;
        runOffsetPx = null;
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

    private int getScreenWidth() {
        DisplayMetrics dm = new DisplayMetrics();
        windowManager.getDefaultDisplay().getRealMetrics(dm);
        return dm.widthPixels;
    }

    private int statusBarHeight() {
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (id > 0) {
            return getResources().getDimensionPixelSize(id);
        }
        return dp(24);
    }

    private void log(String message) {
        String line = new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date())
                + "  " + message;
        synchronized (logLines) {
            logLines.addLast(line);
            while (logLines.size() > MAX_LOG_LINES) {
                logLines.removeFirst();
            }
        }
        if (logText != null) {
            mainHandler.post(this::renderLog);
        }
    }

    private void clearLog() {
        synchronized (logLines) {
            logLines.clear();
        }
        if (logText != null) {
            renderLog();
        }
    }

    private void renderLog() {
        if (logText == null) return;
        StringBuilder builder = new StringBuilder();
        synchronized (logLines) {
            for (String line : logLines) {
                builder.append(line).append('\n');
            }
        }
        if (builder.length() == 0) {
            builder.append("还没有日志");
        }
        logText.setText(builder.toString());
        if (logScroll != null) {
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private void shutdown() {
        destroyed = true;
        mainHandler.removeCallbacksAndMessages(null);
        running = false;
        if (worker != null) {
            worker.interrupt();
            worker = null;
        }
        removeBar();
        removeLogWindow();
        closeRunSettings();
        try {
            stopForeground(true);
        } catch (Exception ignored) {
        }
        stopSelf();
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        mainHandler.removeCallbacksAndMessages(null);
        running = false;
        if (worker != null) {
            worker.interrupt();
            worker = null;
        }
        removeBar();
        removeLogWindow();
        closeRunSettings();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }
}
