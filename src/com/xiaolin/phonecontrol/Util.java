package com.xiaolin.phonecontrol;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.os.Build;
import android.os.SystemClock;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class Util {
    public static final int PORT = 8765;
    private static final String PREFS = "phone_control";
    private static final String KEY_TOKEN = "token";
    private static final String KEY_DESIRED = "desired_running";

    /** 用户是否希望服务常驻。手动点停止后为 false，自动重启尊重这个开关。 */
    public static boolean desiredRunning(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_DESIRED, true);
    }

    public static void setDesiredRunning(Context ctx, boolean v) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_DESIRED, v).commit();
    }

    /** 统一启动入口（尊重手动停止：desired=false 时不拉起）。 */
    public static boolean startHttp(Context ctx) {
        if (!desiredRunning(ctx)) return false;
        return startHttpExplicit(ctx);
    }

    /** 用户在界面点「启动服务」时用：标记希望常驻 + 启动。 */
    public static boolean startHttpExplicit(Context ctx) {
        setDesiredRunning(ctx, true);
        try {
            Intent i = new Intent(ctx, HttpControlService.class);
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
            else ctx.startService(i);
            return true;
        } catch (Throwable t) {
            HttpControlService.lastError = "start_failed:" + t.getClass().getSimpleName();
            return false;
        }
    }

    /** 延迟重启闹钟：setAndAllowWhileIdle 是非精确闹钟，Android 12 不需要 SCHEDULE_EXACT_ALARM，不会崩。 */
    public static void scheduleRestart(Context ctx, long delayMs) {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Intent i = new Intent(ctx, RestartReceiver.class);
            PendingIntent pi = PendingIntent.getBroadcast(ctx, 7, i,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + delayMs, pi);
        } catch (Throwable ignored) {}
    }

    // 银行 / 支付 / 购物类黑名单：当前窗口是这些包时拒绝 tap/text/open
    private static final Set<String> BLOCKED = new HashSet<>();
    static {
        // 支付
        BLOCKED.add("com.eg.android.AlipayGphone");       // 支付宝
        BLOCKED.add("com.tencent.mm");                    // 微信（含微信支付）
        BLOCKED.add("com.unionpay");                      // 云闪付
        BLOCKED.add("com.paypal.android.p2pmobile");      // PayPal
        BLOCKED.add("com.sankuai.meituan");               // 美团（含支付）
        // 银行
        BLOCKED.add("com.icbc");                          // 工商银行
        BLOCKED.add("com.chinamworld.bocmbci");           // 中国银行
        BLOCKED.add("com.ccb.longjiLife");                // 建设银行
        BLOCKED.add("com.android.bankabc");               // 农业银行
        BLOCKED.add("com.bankcomm.Bankcomm");             // 交通银行
        BLOCKED.add("cmb.pb");                            // 招商银行
        BLOCKED.add("com.psbc.pbank");                    // 邮储银行
        BLOCKED.add("com.ecitic.bank.mobile");            // 中信银行
        BLOCKED.add("com.spdbccc.app");                   // 浦发银行
        BLOCKED.add("cn.com.spdb.mobilebank.per");        // 浦发银行
        BLOCKED.add("com.cmbc.cc.mbank");                 // 民生银行
        BLOCKED.add("com.cebbank.mobile.cemb");           // 光大银行
        BLOCKED.add("com.hxb.mobilebank");                // 华夏银行
        BLOCKED.add("com.pingan.paces.ccms");             // 平安银行
        BLOCKED.add("com.pingan.bank");                   // 平安口袋银行
        BLOCKED.add("com.cib.cibmb");                     // 兴业银行
        BLOCKED.add("com.cgbchina.xpt");                  // 广发银行
        BLOCKED.add("com.bankofbeijing.mobilebanking");   // 北京银行
        BLOCKED.add("com.webank.wemoney");                // 微众银行
        BLOCKED.add("com.mybank.android.phone");          // 网商银行
        // 购物
        BLOCKED.add("com.taobao.taobao");                 // 淘宝
        BLOCKED.add("com.tmall.wireless");                // 天猫
        BLOCKED.add("com.jingdong.app.mall");             // 京东
        BLOCKED.add("com.xunmeng.pinduoduo");             // 拼多多
        BLOCKED.add("com.suning.mobile.ebuy");            // 苏宁易购
        BLOCKED.add("com.vip.vipshop");                   // 唯品会
        BLOCKED.add("com.amazon.mShop.android.shopping"); // Amazon
        BLOCKED.add("com.kaola");                         // 考拉海购
        BLOCKED.add("com.yangkeduo");                     // 拼多多旧包名
    }

    public static boolean isBlocked(String pkg) {
        return pkg != null && BLOCKED.contains(pkg);
    }

    public static synchronized String getToken(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String t = sp.getString(KEY_TOKEN, null);
        if (t == null || t.length() < 8) {
            t = generateToken();
            sp.edit().putString(KEY_TOKEN, t).commit(); // commit 同步落盘，进程被杀口令不丢
        }
        return t;
    }

    public static synchronized String resetToken(Context ctx) {
        String t = generateToken();
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_TOKEN, t).commit();
        return t;
    }

    private static String generateToken() {
        String chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789";
        SecureRandom r = new SecureRandom();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 16; i++) sb.append(chars.charAt(r.nextInt(chars.length())));
        return sb.toString();
    }

    public static List<String> localIpv4List() {
        List<String> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        out.add(a.getHostAddress() + " (" + ni.getDisplayName() + ")");
                    }
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    public static boolean isTailscaleIp(String ipWithName) {
        // Tailscale CGNAT 段 100.64.0.0/10，即 100.64.x.x - 100.127.x.x
        try {
            String ip = ipWithName.split(" ")[0];
            String[] p = ip.split("\\.");
            if (p.length != 4) return false;
            int a = Integer.parseInt(p[0]);
            int b = Integer.parseInt(p[1]);
            return a == 100 && b >= 64 && b <= 127;
        } catch (Exception e) {
            return false;
        }
    }

    public static String jsonEscape(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.toString();
    }
}
