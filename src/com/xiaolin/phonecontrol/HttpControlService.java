package com.xiaolin.phonecontrol;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.app.KeyguardManager;
import android.os.PowerManager;
import android.provider.Settings;
import android.os.SystemClock;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class HttpControlService extends Service {
    /** 真实状态：ServerSocket 正在监听才为 true（见 isRunning）。此字段仅作快速标记。 */
    public static volatile boolean running = false;
    public static volatile String lastError = "";
    private static volatile ServerSocket activeSocket;

    private volatile boolean destroyed = false;
    private volatile ServerSocket mySocket;
    private ExecutorService pool;
    private Thread supervisorThread;
    /** 并发连接上限，防慢连接把线程池和内存吃光。 */
    private static final Semaphore CONN_PERMITS = new Semaphore(16);
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    public static boolean isRunning() {
        // 只以 socket 真实状态为准：旧实例 supervisor 的 finally 可能把 running
        // 写回 false 覆盖新实例，running 字段不可靠，不能参与判断。
        ServerSocket s = activeSocket;
        return s != null && !s.isClosed() && s.isBound();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        destroyed = false;
        acquireLocks();
        goForeground();
        startSupervisor();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 每次被拉起都确保前台 + 监听线程活着（进程被杀后系统以 null intent 重启也走这里）
        goForeground();
        if (supervisorThread == null || !supervisorThread.isAlive()) startSupervisor();
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // 用户从最近任务划掉 App 时不跟着死，并安排延迟拉起
        if (Util.desiredRunning(this)) scheduleRestart(2000);
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        running = false;
        // 只关自己实例的 socket，别把新实例刚绑好的监听关掉
        ServerSocket s = mySocket;
        if (activeSocket == s) activeSocket = null;
        try { if (s != null) s.close(); } catch (Exception ignored) {}
        if (pool != null) pool.shutdownNow();
        releaseLocks();
        if (Util.desiredRunning(this)) scheduleRestart(3000);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    // ---------- 保活 ----------

    private void acquireLocks() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                        "phonecontrol:http");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire();
            }
        } catch (Throwable t) { lastError = "wakelock:" + t.getClass().getSimpleName(); }
        try {
            WifiManager wm = (WifiManager) getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL,
                        "phonecontrol:wifi");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        } catch (Throwable ignored) {}
    }

    private void releaseLocks() {
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); }
        catch (Throwable ignored) {}
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); }
        catch (Throwable ignored) {}
    }

    private void scheduleRestart(long delayMs) {
        Util.scheduleRestart(this, delayMs);
    }

    private void goForeground() {
        try {
            Notification n = buildNotification();
            if (Build.VERSION.SDK_INT >= 29) {
                // dataSync 类型 Android 10+ 都有，12 上兼容；specialUse 是 14 才有的，不能用
                startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(1, n);
            }
        } catch (Throwable t) {
            lastError = "fg:" + t.getClass().getSimpleName();
            try { startForeground(1, buildNotification()); }
            catch (Throwable ignored) {}
        }
    }

    private Notification buildNotification() {
        String channelId = "phone_control";
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    channelId, "备用机控制服务", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, channelId)
                : new Notification.Builder(this);
        return b.setContentTitle("Muse备用机控制运行中")
                .setContentText("端口 " + Util.PORT + "，通过 Tailscale 私人网络连接，别划掉别杀后台")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    // ---------- HTTP 监听：异常自动重绑，accept 出错不退出 ----------

    private synchronized void startSupervisor() {
        if (supervisorThread != null && supervisorThread.isAlive()) return;
        if (pool == null || pool.isShutdown()) {
            pool = Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "http-handler");
                t.setDaemon(true);
                return t;
            });
        }
        supervisorThread = new Thread(() -> {
            while (!destroyed) {
                ServerSocket server = null;
                try {
                    server = new ServerSocket();
                    server.setReuseAddress(true);
                    server.bind(new InetSocketAddress(Util.PORT));
                    mySocket = server;
                    activeSocket = server;
                    running = true;
                    lastError = "";
                    while (!destroyed && !server.isClosed()) {
                        Socket s;
                        try {
                            s = server.accept();
                        } catch (Throwable t) {
                            if (destroyed || server.isClosed()) break;
                            // 单次 accept 异常不退出，稍等继续
                            lastError = "accept:" + t.getClass().getSimpleName();
                            sleepQuiet(500);
                            continue;
                        }
                        ExecutorService p = pool;
                        if (p == null || p.isShutdown()) { closeQuiet(s); continue; }
                        if (!CONN_PERMITS.tryAcquire()) { closeQuiet(s); continue; }
                        try { p.execute(() -> { try { handle(s); } finally { CONN_PERMITS.release(); } }); }
                        catch (Throwable t) { CONN_PERMITS.release(); closeQuiet(s); }
                    }
                } catch (Throwable t) {
                    lastError = "bind:" + t.getClass().getSimpleName()
                            + ":" + String.valueOf(t.getMessage());
                } finally {
                    running = false;
                    if (activeSocket == server) activeSocket = null;
                    try { if (server != null) server.close(); } catch (Exception ignored) {}
                }
                if (!destroyed) sleepQuiet(2000); // 端口被占/异常后自动重绑
            }
        }, "http-supervisor");
        supervisorThread.setDaemon(true);
        supervisorThread.start();
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }

    private static void closeQuiet(Socket s) {
        try { s.close(); } catch (Exception ignored) {}
    }

    /** 带超时执行无障碍调用，卡住就返回 null，不挂连接。 */
    private <T> T withTimeout(Callable<T> c, long seconds) {
        Future<T> f = null;
        try {
            ExecutorService p = pool;
            if (p == null || p.isShutdown()) return null;
            f = p.submit(c);
            return f.get(seconds, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            if (f != null) f.cancel(true);
            lastError = "timeout";
            return null;
        } catch (Throwable t) {
            lastError = "call:" + t.getClass().getSimpleName();
            return null;
        }
    }

    /** 息屏/锁屏时点亮屏幕（无密码锁屏顺带解除）；已亮屏则什么都不做。 */
    private void wakeScreen() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
            boolean screenOn = pm != null && pm.isInteractive();
            boolean locked = km != null && km.isKeyguardLocked();
            if (screenOn && !locked) return;
            if (pm != null) {
                PowerManager.WakeLock wl = pm.newWakeLock(
                        PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                                | PowerManager.ACQUIRE_CAUSES_WAKEUP
                                | PowerManager.ON_AFTER_RELEASE,
                        "phonecontrol:wake");
                wl.setReferenceCounted(false);
                wl.acquire(15000);
            }
            try {
                Intent i = new Intent(this, WakeActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Throwable ignored) {}
            sleepQuiet(900); // 等亮屏/解锁动画完再操作
        } catch (Throwable ignored) {}
    }

    private boolean screenOn() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            return pm != null && pm.isInteractive();
        } catch (Throwable t) { return false; }
    }

    private boolean keyguardLocked() {
        try {
            KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
            return km != null && km.isKeyguardLocked();
        } catch (Throwable t) { return false; }
    }

    // ---------- 请求处理 ----------

    private void handle(Socket socket) {
        OutputStream out = null;
        try {
            socket.setSoTimeout(10000);
            socket.setTcpNoDelay(true);
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            String head = readHead(in); // 请求行+头，上限 16KB
            if (head == null) { socket.close(); return; }
            String[] headLines = head.split("\r\n|\n");
            String[] parts = headLines[0].split(" ");
            if (parts.length < 2) { socket.close(); return; }
            String path = parts[1];

            Map<String, String> headers = new HashMap<>();
            for (int i = 1; i < headLines.length; i++) {
                int idx = headLines[i].indexOf(':');
                if (idx > 0) {
                    headers.put(headLines[i].substring(0, idx).trim().toLowerCase(),
                            headLines[i].substring(idx + 1).trim());
                }
            }

            String token = headers.get("x-token");
            String route = path;
            if (path.contains("?")) {
                route = path.substring(0, path.indexOf('?'));
                String query = path.substring(path.indexOf('?') + 1);
                for (String kv : query.split("&")) {
                    String[] p = kv.split("=", 2);
                    if (p.length == 2 && p[0].equals("token")) token = p[1];
                }
            }
            out = socket.getOutputStream();
            if (token == null || !token.equals(Util.getToken(this))) {
                sendJson(out, 403, "{\"ok\":false,\"error\":\"bad_token\"}");
                socket.close();
                return;
            }
            String expect = headers.get("expect");
            if (expect != null && expect.toLowerCase().contains("100-continue")) {
                out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            String body = readBody(in, headers); // 按字节读再 UTF-8 解码，中文不卡

            ControlAccessibilityService svc = ControlAccessibilityService.isAlive()
                    ? ControlAccessibilityService.instance : null;
            switch (route) {
                case "/ping":
                    sendJson(out, 200, "{\"ok\":true,\"service\":\"muse-phone-control\",\"port\":"
                            + Util.PORT + ",\"accessibility\":" + (svc != null)
                            + ",\"http\":" + isRunning()
                            + ",\"screenOn\":" + screenOn()
                            + ",\"locked\":" + keyguardLocked()
                            + ",\"overlay\":" + Settings.canDrawOverlays(this)
                            + ",\"lastError\":\"" + Util.jsonEscape(lastError) + "\"}");
                    break;
                case "/wake":
                    wakeScreen();
                    sendJson(out, 200, "{\"ok\":true,\"screenOn\":" + screenOn()
                            + ",\"locked\":" + keyguardLocked() + "}");
                    break;
                case "/current": {
                    if (svc == null) { sendJson(out, 200, "{\"ok\":false,\"error\":\"accessibility_off\"}"); break; }
                    String[] cur = withTimeout(() -> new String[]{
                            svc.currentPackage(), svc.currentTitle()}, 5);
                    if (cur == null) {
                        sendJson(out, 200, "{\"ok\":false,\"error\":\"timeout\"}");
                    } else if (cur[0].isEmpty()) {
                        // 包名读不到时标题也可能是敏感窗口的，不回传
                        sendJson(out, 200, "{\"ok\":false,\"error\":\"no_current_package\"}");
                    } else if (Util.isBlocked(cur[0])) {
                        // 黑名单应用连标题也不回传，只报 blocked
                        sendJson(out, 200, "{\"ok\":false,\"blocked\":true,\"package\":\""
                                + Util.jsonEscape(cur[0]) + "\"}");
                    } else {
                        sendJson(out, 200, "{\"ok\":true,\"package\":\""
                                + Util.jsonEscape(cur[0]) + "\",\"title\":\""
                                + Util.jsonEscape(cur[1]) + "\"}");
                    }
                    break;
                }
                case "/screen": {
                    if (!checkNotBlocked(out, svc)) break;
                    String json = withTimeout(svc::screenJson, 8);
                    // 执行后复查：检查与读屏之间切到黑名单应用则丢弃结果
                    if (json != null && !stillNotBlocked(svc)) json = null;
                    if (json == null) sendJson(out, 200, "{\"ok\":false,\"error\":\"timeout_or_no_root_or_blocked\"}");
                    else sendJson(out, 200, json);
                    break;
                }
                case "/screenshot": {
                    if (!checkNotBlocked(out, svc)) break;
                    byte[] jpg = withTimeout(svc::screenshotJpeg, 10);
                    if (jpg != null && !stillNotBlocked(svc)) jpg = null;
                    if (jpg == null) {
                        sendJson(out, 200, "{\"ok\":false,\"error\":\"screenshot_failed\",\"code\":"
                                + ControlAccessibilityService.lastScreenshotError + "}");
                    } else {
                        sendBytes(out, 200, "image/jpeg", jpg);
                    }
                    break;
                }
                case "/tap": {
                    if (!checkNotBlocked(out, svc)) break;
                    int x = jsonInt(body, "x", -1), y = jsonInt(body, "y", -1);
                    Boolean ok = (x >= 0 && y >= 0)
                            ? withTimeout(() -> svc.tap(x, y), 8) : Boolean.FALSE;
                    sendJson(out, 200, "{\"ok\":" + Boolean.TRUE.equals(ok) + "}");
                    break;
                }
                case "/swipe": {
                    if (!checkNotBlocked(out, svc)) break;
                    int x1 = jsonInt(body, "x1", -1), y1 = jsonInt(body, "y1", -1);
                    int x2 = jsonInt(body, "x2", -1), y2 = jsonInt(body, "y2", -1);
                    int dur = jsonInt(body, "duration", 300);
                    Boolean ok = (x1 >= 0 && y1 >= 0 && x2 >= 0 && y2 >= 0)
                            ? withTimeout(() -> svc.swipe(x1, y1, x2, y2, dur), 10)
                            : Boolean.FALSE;
                    sendJson(out, 200, "{\"ok\":" + Boolean.TRUE.equals(ok) + "}");
                    break;
                }
                case "/text": {
                    if (!checkNotBlocked(out, svc)) break;
                    String text = jsonString(body, "text");
                    String r = withTimeout(
                            () -> svc.inputText(text == null ? "" : text), 8);
                    if (r == null) r = "timeout";
                    sendJson(out, 200, "{\"ok\":" + "ok".equals(r)
                            + ",\"result\":\"" + r + "\"}");
                    break;
                }
                case "/key": {
                    if (svc == null) { sendJson(out, 200, "{\"ok\":false,\"error\":\"accessibility_off\"}"); break; }
                    wakeScreen();
                    String action = jsonString(body, "action");
                    Boolean ok = action != null
                            ? withTimeout(() -> svc.key(action), 5) : Boolean.FALSE;
                    sendJson(out, 200, "{\"ok\":" + Boolean.TRUE.equals(ok) + "}");
                    break;
                }
                case "/open": {
                    String pkg = jsonString(body, "package");
                    if (pkg == null || pkg.isEmpty()) {
                        sendJson(out, 200, "{\"ok\":false,\"error\":\"no_package\"}");
                        break;
                    }
                    if (Util.isBlocked(pkg)) {
                        sendJson(out, 200, "{\"ok\":false,\"blocked\":true,\"package\":\""
                                + Util.jsonEscape(pkg) + "\"}");
                        break;
                    }
                    PackageManager pm = getPackageManager();
                    Intent launch = pm.getLaunchIntentForPackage(pkg);
                    if (launch == null) {
                        sendJson(out, 200, "{\"ok\":false,\"error\":\"app_not_found\"}");
                        break;
                    }
                    wakeScreen();
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(launch);
                    sendJson(out, 200, "{\"ok\":true,\"package\":\"" + Util.jsonEscape(pkg) + "\"}");
                    break;
                }
                default:
                    sendJson(out, 404, "{\"ok\":false,\"error\":\"not_found\",\"route\":\""
                            + Util.jsonEscape(route) + "\"}");
            }
            socket.close();
        } catch (Throwable t) {
            // 任何异常都尝试回一个 JSON，绝不挂着连接
            lastError = "handle:" + t.getClass().getSimpleName();
            try {
                if (out == null) out = socket.getOutputStream();
                sendJson(out, 200, "{\"ok\":false,\"error\":\"internal\","
                        + "\"detail\":\"" + Util.jsonEscape(
                                t.getClass().getSimpleName()) + "\"}");
            } catch (Throwable ignored) {}
            closeQuiet(socket);
        }
    }

    private boolean checkNotBlocked(OutputStream out, ControlAccessibilityService svc) throws Exception {
        wakeScreen(); // 息屏/锁屏先亮屏，不然读不到包名、点不动
        if (svc == null) {
            sendJson(out, 200, "{\"ok\":false,\"error\":\"accessibility_off\"}");
            return false;
        }
        String pkg = withTimeout(svc::currentPackage, 5);
        if (pkg == null) {
            sendJson(out, 200, "{\"ok\":false,\"error\":\"timeout\"}");
            return false;
        }
        if (pkg.isEmpty()) {
            // 读不到当前包名（息屏/安全窗口）：拒绝盲操作，先亮屏解锁再试
            sendJson(out, 200, "{\"ok\":false,\"error\":\"no_current_package\"}");
            return false;
        }
        if (Util.isBlocked(pkg)) {
            sendJson(out, 200, "{\"ok\":false,\"blocked\":true,\"package\":\""
                    + Util.jsonEscape(pkg) + "\"}");
            return false;
        }
        return true;
    }

    /** 结果回传前复查当前包名，防检查后切到黑名单应用。 */
    private boolean stillNotBlocked(ControlAccessibilityService svc) {
        String pkg = withTimeout(svc::currentPackage, 5);
        return pkg != null && !pkg.isEmpty() && !Util.isBlocked(pkg);
    }

    /** 读请求头直到空行，上限 16KB，超限/断开返回 null。 */
    private String readHead(BufferedInputStream in) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int[] last = {-1, -1, -1, -1}; // 最近 4 字节，识别各种换行结尾
        int b;
        while ((b = in.read()) >= 0) {
            buf.write(b);
            if (buf.size() > 16 * 1024) return null;
            last[0] = last[1]; last[1] = last[2]; last[2] = last[3]; last[3] = b;
            // \r\n\r\n 或 \n\n 或混合 \r\n\n / \n\r\n 都算头结束
            if (b == '\n' && (last[2] == '\n'
                    || (last[2] == '\r' && last[1] == '\n'))) break;
        }
        if (buf.size() == 0) return null;
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    /** 按字节读 body：Content-Length 或 chunked，上限 1MB，UTF-8 解码。 */
    private String readBody(BufferedInputStream in, Map<String, String> headers) throws Exception {
        String te = headers.get("transfer-encoding");
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        if (te != null && te.toLowerCase().contains("chunked")) {
            while (true) {
                String sizeLine = readLineRaw(in);
                if (sizeLine == null) break;
                int size;
                try { size = Integer.parseInt(sizeLine.trim().split(";")[0], 16); }
                catch (NumberFormatException e) { break; }
                if (size <= 0) { readLineRaw(in); break; }
                if (buf.size() + size > 1024 * 1024) break;
                copyExact(in, buf, size);
                readLineRaw(in); // chunk 尾 CRLF
            }
        } else {
            int len = 0;
            String cl = headers.get("content-length");
            if (cl != null) {
                try { len = Integer.parseInt(cl.trim()); } catch (NumberFormatException ignored) {}
            }
            if (len < 0) len = 0;
            if (len > 1024 * 1024) len = 1024 * 1024;
            copyExact(in, buf, len);
        }
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    private void copyExact(BufferedInputStream in, ByteArrayOutputStream buf, int len) throws Exception {
        byte[] tmp = new byte[8192];
        int remain = len;
        while (remain > 0) {
            int n = in.read(tmp, 0, Math.min(tmp.length, remain));
            if (n < 0) break;
            buf.write(tmp, 0, n);
            remain -= n;
        }
    }

    private String readLineRaw(BufferedInputStream in) throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) >= 0) {
            if (b == '\n') break;
            if (b != '\r') buf.write(b);
            if (buf.size() > 1024) break;
        }
        if (b < 0 && buf.size() == 0) return null;
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    private int jsonInt(String body, String key, int def) {
        try {
            Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(-?\\d+)").matcher(body);
            return m.find() ? Integer.parseInt(m.group(1)) : def;
        } catch (Throwable t) { return def; }
    }

    private String jsonString(String body, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
                .matcher(body);
        if (!m.find()) return null;
        String s = m.group(1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                switch (n) {
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u':
                        if (i + 4 < s.length()) {
                            try {
                                sb.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                            } catch (NumberFormatException ignored) {}
                            i += 4;
                        }
                        break;
                    default: sb.append(n);
                }
            } else sb.append(c);
        }
        return sb.toString();
    }

    private void sendJson(OutputStream out, int code, String json) throws Exception {
        sendBytes(out, code, "application/json; charset=utf-8",
                json.getBytes(StandardCharsets.UTF_8));
    }

    private void sendBytes(OutputStream out, int code, String type, byte[] data) throws Exception {
        String status = code == 200 ? "OK" : code == 403 ? "Forbidden" : "Not Found";
        String head = "HTTP/1.1 " + code + " " + status + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + data.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(data);
        out.flush();
    }
}
