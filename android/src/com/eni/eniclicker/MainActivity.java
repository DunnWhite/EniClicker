package com.eni.eniclicker;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;

public class MainActivity extends Activity {
    private ScriptStore store;
    private LinearLayout scriptList;
    private TextView emptyView;
    private final ArrayList<Script> scripts = new ArrayList<>();

    private final BroadcastReceiver saveReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refresh();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        store = ScriptStore.get(this);
        scriptList = findViewById(R.id.script_list);
        emptyView = findViewById(R.id.empty_view);

        findViewById(R.id.btn_new).setOnClickListener(v -> createScript());
        findViewById(R.id.btn_import).setOnClickListener(v -> showImportDialog());
        requestNotificationPermission();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
        IntentFilter filter = new IntentFilter(EditOverlayService.ACTION_SAVED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(saveReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(saveReceiver, filter);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        try {
            unregisterReceiver(saveReceiver);
        } catch (Exception ignored) {
        }
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 7);
        }
    }

    private void refresh() {
        scripts.clear();
        scripts.addAll(store.load());

        scriptList.removeAllViews();
        scriptList.addView(emptyView);
        emptyView.setVisibility(scripts.isEmpty() ? View.VISIBLE : View.GONE);

        LayoutInflater inflater = getLayoutInflater();
        for (Script script : scripts) {
            View row = inflater.inflate(R.layout.item_script, scriptList, false);
            ((TextView) row.findViewById(R.id.script_name)).setText(script.name);
            String loopText = script.loops == 0 ? "无限循环" : "循环 " + script.loops + " 次";
            ((TextView) row.findViewById(R.id.script_meta))
                    .setText(script.steps.size() + " 个点击 · " + loopText);

            row.findViewById(R.id.btn_run).setOnClickListener(v -> runScript(script));
            row.findViewById(R.id.btn_edit).setOnClickListener(v -> startEditOverlay(script, false));
            row.findViewById(R.id.btn_export).setOnClickListener(v -> showExportDialog(script));
            row.findViewById(R.id.btn_delete).setOnClickListener(v -> confirmDelete(script));
            scriptList.addView(row);
        }
    }

    private void createScript() {
        if (!Settings.canDrawOverlays(this)) {
            showOverlayPermissionDialog();
            return;
        }
        Script script = new Script();
        script.id = String.valueOf(System.currentTimeMillis());
        script.name = "方案 " + (scripts.size() + 1);
        script.loops = 1;
        script.updatedAt = System.currentTimeMillis();
        startEditOverlay(script, true);
    }

    private void startEditOverlay(Script script, boolean isNew) {
        if (!Settings.canDrawOverlays(this)) {
            showOverlayPermissionDialog();
            return;
        }
        Intent intent = new Intent(this, EditOverlayService.class)
                .setAction(EditOverlayService.ACTION_START);
        if (isNew) {
            try {
                intent.putExtra(EditOverlayService.EXTRA_SCHEME_JSON, script.toJson().toString());
            } catch (Exception e) {
                toast("创建方案失败");
                return;
            }
        } else {
            intent.putExtra(EditOverlayService.EXTRA_SCRIPT_ID, script.id);
        }
        try {
            startForegroundService(intent);
        } catch (Exception e) {
            toast("无法启动悬浮编辑：" + e.getMessage());
        }
    }

    private void runScript(Script script) {
        if (script.steps.isEmpty()) {
            toast("方案里还没有点击步骤");
            return;
        }
        if (!Settings.canDrawOverlays(this)) {
            showOverlayPermissionDialog();
            return;
        }
        Intent intent = new Intent(this, OverlayService.class)
                .setAction(OverlayService.ACTION_START)
                .putExtra(OverlayService.EXTRA_SCRIPT_ID, script.id);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(intent);
            } else {
                startService(intent);
            }
        } catch (Exception e) {
            toast("无法启动悬浮窗：" + e.getMessage());
            return;
        }
        moveTaskToBack(true);
    }

    private void showExportDialog(Script script) {
        if (script.steps.isEmpty()) {
            toast("方案里还没有点击步骤");
            return;
        }
        String code = ScriptCodec.encode(script);
        if (code.isEmpty()) {
            toast("生成脚本码失败");
            return;
        }
        View view = getLayoutInflater().inflate(R.layout.dialog_export, null);
        ((TextView) view.findViewById(R.id.tv_code)).setText(code);
        new AlertDialog.Builder(this)
                .setTitle("导出脚本码 · " + script.name)
                .setView(view)
                .setPositiveButton("复制", (d, w) -> copyCode(code))
                .setNegativeButton("关闭", null)
                .show();
    }

    private void copyCode(String code) {
        ClipboardManager manager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (manager != null) {
            manager.setPrimaryClip(ClipData.newPlainText("EniClicker 脚本码", code));
            toast("脚本码已复制");
        }
    }

    private void showImportDialog() {
        View view = getLayoutInflater().inflate(R.layout.dialog_import, null);
        EditText input = view.findViewById(R.id.et_code);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("导入脚本码")
                .setView(view)
                .setPositiveButton("导入", null)
                .setNegativeButton("取消", null)
                .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String code = input.getText().toString().trim();
                    if (code.isEmpty()) {
                        toast("请先粘贴脚本码");
                        return;
                    }
                    try {
                        Script script = ScriptCodec.decode(code);
                        script.id = String.valueOf(System.currentTimeMillis());
                        script.updatedAt = System.currentTimeMillis();
                        store.upsert(script);
                        dialog.dismiss();
                        refresh();
                        toast("已导入：" + script.name);
                    } catch (Exception e) {
                        String message = e.getMessage();
                        toast("导入失败：" + (message == null || message.isEmpty() ? "脚本码无效" : message));
                    }
                }));
        dialog.show();
    }

    private void confirmDelete(Script script) {
        new AlertDialog.Builder(this)
                .setTitle("删除方案")
                .setMessage("确定删除“" + script.name + "”？")
                .setPositiveButton("删除", (d, w) -> {
                    store.delete(script.id);
                    refresh();
                    toast("已删除");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showOverlayPermissionDialog() {
        new AlertDialog.Builder(this)
                .setTitle("需要悬浮窗权限")
                .setMessage("编辑点位和运行脚本都需要悬浮窗。请在设置中允许 EniClicker 显示在其他应用上层。")
                .setPositiveButton("去开启", (d, w) -> {
                    try {
                        startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:" + getPackageName())));
                    } catch (Exception e) {
                        toast("无法打开设置");
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }
}
