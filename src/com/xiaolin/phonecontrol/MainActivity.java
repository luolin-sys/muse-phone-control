package com.xiaolin.phonecontrol;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.List;

public class MainActivity extends Activity {
    private TextView statusView;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable autoRefresh = new Runnable() {
        @Override public void run() {
            refreshStatus();
            handler.postDelayed(this, 2000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
        }
        buildUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // HTTP 没跑就进界面自动拉起，不用手动点（不要求无障碍先开，ping 先通）
        if (!HttpControlService.isRunning() && Util.desiredRunning(this)) {
            Util.startHttp(this);
        }
        handler.removeCallbacks(autoRefresh);
        handler.post(autoRefresh);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(autoRefresh);
        super.onPause();
    }

    private TextView label(String text, float size, boolean bold) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(size);
        if (bold) t.setTypeface(null, android.graphics.Typeface.BOLD);
        t.setPadding(0, 14, 0, 6);
        return t;
    }

    private Button button(String text, ViewGroup parent, Runnable action) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 6, 0, 6);
        b.setLayoutParams(lp);
        b.setOnClickListener(v -> action.run());
        parent.addView(b);
        return b;
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(48, 48, 48, 48);
        scroll.addView(root);

        TextView title = label("Muse 备用机控制", 26, true);
        root.addView(title);
        TextView sub = label("这台手机插电连 WiFi 放家里，Muse 通过 Tailscale 私人网络远程操作。银行/支付/购物类应用会被屏蔽。", 15, false);
        sub.setTextColor(Color.DKGRAY);
        root.addView(sub);

        statusView = label("", 16, false);
        root.addView(statusView);

        button("① 打开无障碍设置（找到 Muse备用机控制 并开启）", root, () -> {
            try {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            } catch (Exception e) {
                try { startActivity(new Intent(Settings.ACTION_SETTINGS)); }
                catch (Exception ignored) { toast("打不开设置，手动到系统设置-无障碍里开启"); }
            }
        });
        button("② 启动服务", root, () -> {
            Util.startHttpExplicit(this);
            toast("服务启动中");
            root.postDelayed(this::refreshStatus, 600);
        });
        button("停止服务（真的停，不自动重启）", root, () -> {
            Util.setDesiredRunning(this, false);
            stopService(new Intent(this, HttpControlService.class));
            toast("服务已停止");
            root.postDelayed(this::refreshStatus, 600);
        });
        button("③ 关闭电池优化（允许后台运行）", root, () -> {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
                toast("已经关闭电池优化了");
                return;
            }
            try {
                Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception e) {
                try {
                    startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                } catch (Exception e2) {
                    toast("打不开电池优化设置，手动到系统设置-电池里找本应用");
                }
            }
        });
        button("④ 打开自启动/后台设置（vivo/iQOO 允许自启动和后台运行）", root, this::openAutoStartSettings);
        button("⑤ 允许悬浮窗（后台打开应用、息屏亮屏需要，不开可能打不开闲鱼）", root, () -> {
            try {
                if (Settings.canDrawOverlays(this)) { toast("已经允许悬浮窗了"); return; }
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception e) { toast("打不开悬浮窗设置，手动到系统设置-应用-特殊权限里开"); }
        });
        button("打开应用详情（权限/电池/通知都在这里）", root, () -> {
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception e) { toast("打不开应用详情"); }
        });
        TextView keepAlive = label("保活三件事（不做就会被系统杀、无障碍要重开）：\n"
                + "1. 点③关闭电池优化，选允许/无限制；\n"
                + "2. 点④允许自启动、允许后台高耗电，点⑤允许悬浮窗；\n"
                + "3. 在最近任务里把这个 App 锁定（下拉卡片或长按选锁定），平时别划掉、别一键清理它。\n"
                + "插电放家里、连 WiFi、Tailscale 保持连接即可。息屏没关系，Muse 操作时会自动亮屏；但锁屏别设密码/PIN，不然亮屏也解不开。", 15, false);
        keepAlive.setTextColor(Color.rgb(180, 60, 0));
        root.addView(keepAlive);
        button("复制 Tailscale IP + 口令（发给 Muse）", root, () -> {
            String ip = "";
            for (String s : Util.localIpv4List()) {
                if (Util.isTailscaleIp(s)) { ip = s.split(" ")[0]; break; }
            }
            String text = "备用机IP: " + (ip.isEmpty() ? "(未检测到Tailscale IP)" : ip)
                    + "\n口令: " + Util.getToken(this)
                    + "\n端口: " + Util.PORT;
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("muse-phone", text));
            toast("已复制，粘贴发给 Muse 就行");
        });
        button("重置口令（旧口令作废）", root, () -> {
            Util.resetToken(this);
            toast("口令已重置，记得把新口令发给 Muse");
            refreshStatus();
        });
        button("刷新状态", root, this::refreshStatus);

        setContentView(scroll);
    }

    private void refreshStatus() {
        if (statusView == null || isFinishing() || isDestroyed()) return;
        boolean acc = ControlAccessibilityService.isAlive();
        boolean http = HttpControlService.isRunning();
        StringBuilder sb = new StringBuilder();
        sb.append("无障碍服务：").append(acc ? "✅ 已开启" : "❌ 未开启（点按钮①开启）").append("\n");
        sb.append("HTTP 服务：").append(http ? "✅ 运行中，端口 " + Util.PORT : "❌ 未运行（点按钮②启动）").append("\n");
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        boolean battOk = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        sb.append("悬浮窗：").append(Settings.canDrawOverlays(this)
                ? "✅ 已允许" : "❌ 未允许（点按钮⑤，不然后台可能打不开应用）").append("\n");
        sb.append("电池优化：").append(battOk ? "✅ 已关闭（允许后台）" : "❌ 还开着（点按钮③关闭，不然会被杀）").append("\n");
        if (!HttpControlService.lastError.isEmpty()) {
            sb.append("最近错误：").append(HttpControlService.lastError).append("\n");
        }
        sb.append("\n");
        sb.append("本机 IP 地址：\n");
        List<String> ips = Util.localIpv4List();
        boolean foundTs = false;
        if (ips.isEmpty()) sb.append("（没检测到，先连 WiFi 和 Tailscale）\n");
        for (String ip : ips) {
            if (Util.isTailscaleIp(ip)) {
                sb.append("⭐ Tailscale IP：").append(ip).append("\n");
                foundTs = true;
            } else {
                sb.append("　 ").append(ip).append("\n");
            }
        }
        if (!foundTs) sb.append("（还没有 Tailscale IP：先装 Tailscale 并登录同一账号）\n");
        sb.append("\n配对口令：").append(Util.getToken(this)).append("\n");
        sb.append("把上面的 Tailscale IP 和口令发给 Muse，就能连上了。");
        statusView.setText(sb.toString());
    }

    private void openAutoStartSettings() {
        // vivo / iQOO 自启动与后台管理常见入口，逐个试，最后兜底应用详情
        String[][] candidates = {
            {"com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"},
            {"com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"},
            {"com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.PurviewTabActivity"},
            {"com.iqoo.secure", "com.iqoo.secure.MainActivity"},
        };
        for (String[] c : candidates) {
            try {
                Intent i = new Intent();
                i.setComponent(new ComponentName(c[0], c[1]));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                toast("找到 Muse备用机控制，允许自启动和后台运行");
                return;
            } catch (Exception ignored) {}
        }
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())));
            toast("在应用详情里找电池/自启动，设为允许");
        } catch (Exception e) {
            toast("打不开设置，手动到系统设置-应用里找本应用");
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }
}
