package com.xiaolin.phonecontrol;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class ControlAccessibilityService extends AccessibilityService {
    public static volatile ControlAccessibilityService instance;
    public static volatile int lastScreenshotError = 0;
    private static final ExecutorService SHOT_EXEC =
            Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "screenshot");
                t.setDaemon(true);
                return t;
            });
    private volatile long lastEnsureHttp = 0;
    private final Handler patrolHandler = new Handler(Looper.getMainLooper());
    private final Runnable patrol = new Runnable() {
        @Override public void run() {
            // 息屏没无障碍事件时也巡检：5 分钟一次，耗电可忽略
            if (!HttpControlService.isRunning()) Util.startHttp(ControlAccessibilityService.this);
            patrolHandler.postDelayed(this, 5 * 60 * 1000L);
        }
    };

    /** instance 在但系统已断开绑定时 getServiceInfo 为 null，不能假报已开启。 */
    public static boolean isAlive() {
        ControlAccessibilityService s = instance;
        if (s == null) return false;
        try { return s.getServiceInfo() != null; } catch (Throwable t) { return false; }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        // 无障碍连上后自动启动 HTTP 前台服务（尊重手动停止）
        Util.startHttp(this);
        patrolHandler.removeCallbacks(patrol);
        patrolHandler.postDelayed(patrol, 5 * 60 * 1000L);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // 保活巡检：HTTP 死了但无障碍还活着时，借事件把 HTTP 拉回来（30 秒最多一次）
        long now = System.currentTimeMillis();
        if (now - lastEnsureHttp > 30000) {
            lastEnsureHttp = now;
            if (!HttpControlService.isRunning() && Util.desiredRunning(this)) {
                Util.startHttp(this);
            }
        }
    }

    @Override
    public void onDestroy() {
        patrolHandler.removeCallbacks(patrol);
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override
    public void onInterrupt() {}

    @Override
    public boolean onUnbind(Intent intent) {
        patrolHandler.removeCallbacks(patrol);
        if (instance == this) instance = null;
        return super.onUnbind(intent);
    }

    public String currentPackage() {
        AccessibilityNodeInfo root = null;
        try {
            root = getRootInActiveWindow();
            if (root == null) return "";
            CharSequence p = root.getPackageName();
            return p == null ? "" : p.toString();
        } catch (Throwable t) {
            return "";
        } finally {
            if (root != null) try { root.recycle(); } catch (Throwable ignored) {}
        }
    }

    public String currentTitle() {
        List<AccessibilityWindowInfo> wins = null;
        try {
            wins = getWindows();
            if (wins != null) {
                for (AccessibilityWindowInfo w : wins) {
                    if (w.isActive() || w.isFocused()) {
                        CharSequence t = w.getTitle();
                        if (t != null && t.length() > 0) return t.toString();
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (wins != null) for (AccessibilityWindowInfo w : wins) {
                try { w.recycle(); } catch (Throwable ignored) {}
            }
        }
        return "";
    }

    public String screenJson() {
        AccessibilityNodeInfo root = null;
        try {
            root = getRootInActiveWindow();
            if (root == null) {
                // root 为空时窗口标题也可能敏感，不回传
                return "{\"ok\":false,\"error\":\"no_root\","
                        + "\"package\":\"\",\"title\":\"\",\"nodes\":[]}";
            }
            StringBuilder sb = new StringBuilder();
            CharSequence p = root.getPackageName();
            sb.append("{\"ok\":true,\"package\":\"")
              .append(Util.jsonEscape(p == null ? "" : p.toString())).append("\"");
            sb.append(",\"title\":\"").append(Util.jsonEscape(currentTitle())).append("\"");
            sb.append(",\"nodes\":[");
            int[] count = {0};
            long deadline = System.currentTimeMillis() + 6000;
            dumpNode(root, sb, count, 0, deadline);
            sb.append("]}");
            return sb.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"screen_failed\",\"nodes\":[]}";
        } finally {
            if (root != null) try { root.recycle(); } catch (Throwable ignored) {}
        }
    }

    private void dumpNode(AccessibilityNodeInfo node, StringBuilder sb, int[] count, int depth, long deadline) {
        if (node == null || depth > 40 || count[0] > 800) return;
        if (System.currentTimeMillis() > deadline) return;
        CharSequence text = node.getText();
        CharSequence desc = node.getContentDescription();
        boolean hasText = text != null && text.length() > 0;
        boolean hasDesc = desc != null && desc.length() > 0;
        if (hasText || hasDesc || node.isClickable() || node.isEditable()) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            if (count[0] > 0) sb.append(",");
            sb.append("{");
            // 密码框绝不回传明文；超长文本截断防 JSON 爆炸
            String textOut = "";
            if (hasText) textOut = node.isPassword() ? "***" : trunc(text.toString());
            sb.append("\"text\":\"").append(Util.jsonEscape(textOut)).append("\"");
            sb.append(",\"desc\":\"").append(Util.jsonEscape(hasDesc ? trunc(desc.toString()) : "")).append("\"");
            CharSequence cls = node.getClassName();
            sb.append(",\"class\":\"").append(Util.jsonEscape(cls == null ? "" : cls.toString())).append("\"");
            sb.append(",\"clickable\":").append(node.isClickable());
            sb.append(",\"editable\":").append(node.isEditable());
            sb.append(",\"focused\":").append(node.isFocused());
            sb.append(",\"bounds\":[").append(r.left).append(",").append(r.top)
              .append(",").append(r.right).append(",").append(r.bottom).append("]");
            sb.append(",\"center\":[").append(r.centerX()).append(",").append(r.centerY()).append("]");
            sb.append("}");
            count[0]++;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            // 超时/超量直接停遍历，不能只在入口返回却把整棵树走完
            if (count[0] > 800 || System.currentTimeMillis() > deadline) break;
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                dumpNode(child, sb, count, depth + 1, deadline);
                child.recycle();
            }
        }
    }

    private static String trunc(String s) {
        return s.length() > 500 ? s.substring(0, 500) : s;
    }

    public boolean tap(int x, int y) {
        Path path = new Path();
        path.moveTo(x, y);
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, 60))
                .build();
        return dispatchAndWait(gesture);
    }

    public boolean swipe(int x1, int y1, int x2, int y2, long durationMs) {
        if (durationMs < 50) durationMs = 50;
        if (durationMs > 5000) durationMs = 5000;
        Path path = new Path();
        path.moveTo(x1, y1);
        path.lineTo(x2, y2);
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, durationMs))
                .build();
        return dispatchAndWait(gesture);
    }

    private boolean dispatchAndWait(GestureDescription gesture) {
        CountDownLatch latch = new CountDownLatch(1);
        boolean[] ok = {false};
        boolean dispatched = dispatchGesture(gesture, new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription g) { ok[0] = true; latch.countDown(); }
            @Override public void onCancelled(GestureDescription g) { ok[0] = false; latch.countDown(); }
        }, null);
        if (!dispatched) return false;
        try { latch.await(6, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        return ok[0];
    }

    /** 返回 ok / need_keyboard / no_editable */
    public String inputText(String text) {
        AccessibilityNodeInfo root = null;
        AccessibilityNodeInfo target = null;
        try {
            root = getRootInActiveWindow();
            if (root == null) return "no_editable";
            long deadline = System.currentTimeMillis() + 4000;
            target = findEditable(root, true, 0, deadline);
            if (target == null) target = findEditable(root, false, 0, deadline);
            if (target == null) return "no_editable";
            if (!target.isFocused()) {
                target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            }
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
            boolean ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            return ok ? "ok" : "need_keyboard";
        } catch (Throwable t) {
            return "need_keyboard";
        } finally {
            if (target != null) try { target.recycle(); } catch (Throwable ignored) {}
            if (root != null) try { root.recycle(); } catch (Throwable ignored) {}
        }
    }

    private AccessibilityNodeInfo findEditable(AccessibilityNodeInfo node, boolean focusedOnly, int depth, long deadline) {
        if (depth > 40 || System.currentTimeMillis() > deadline) return null;
        if (node.isEditable() && (!focusedOnly || node.isFocused())) {
            return AccessibilityNodeInfo.obtain(node);
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (System.currentTimeMillis() > deadline) break;
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                AccessibilityNodeInfo found = findEditable(child, focusedOnly, depth + 1, deadline);
                child.recycle();
                if (found != null) return found;
            }
        }
        return null;
    }

    public boolean key(String action) {
        if ("back".equals(action)) return performGlobalAction(GLOBAL_ACTION_BACK);
        if ("home".equals(action)) return performGlobalAction(GLOBAL_ACTION_HOME);
        if ("recents".equals(action)) return performGlobalAction(GLOBAL_ACTION_RECENTS);
        return false;
    }

    /** Android 11+ 无障碍截图，返回 JPEG 字节；失败/超时返回 null 并记 lastScreenshotError */
    public synchronized byte[] screenshotJpeg() { // 串行化，并发请求排队不互相抢回调
        byte[] r = screenshotOnce();
        // 系统限频（连续截图太快，错误码 3）：等一秒多自动重试一次，不用调用方猜
        if (r == null && lastScreenshotError == 3) {
            try { Thread.sleep(1200); } catch (InterruptedException ignored) {}
            r = screenshotOnce();
        }
        return r;
    }

    private byte[] screenshotOnce() {
        if (Build.VERSION.SDK_INT < 30) { lastScreenshotError = -1; return null; }
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<byte[]> result = new AtomicReference<>(null);
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, SHOT_EXEC,
                    new TakeScreenshotCallback() {
                        @Override
                        public void onSuccess(ScreenshotResult screenshot) {
                            HardwareBuffer buffer = null;
                            try {
                                buffer = screenshot.getHardwareBuffer();
                                Bitmap bmp = Bitmap.wrapHardwareBuffer(
                                        buffer, screenshot.getColorSpace());
                                if (bmp != null) {
                                    Bitmap copy = bmp.copy(Bitmap.Config.ARGB_8888, false);
                                    if (copy != null) {
                                        ByteArrayOutputStream out = new ByteArrayOutputStream();
                                        copy.compress(Bitmap.CompressFormat.JPEG, 80, out);
                                        result.set(out.toByteArray());
                                        copy.recycle();
                                    }
                                    bmp.recycle();
                                    if (result.get() == null) lastScreenshotError = -5;
                                    else lastScreenshotError = 0;
                                } else {
                                    lastScreenshotError = -6;
                                }
                            } catch (Throwable t) {
                                lastScreenshotError = -2;
                            } finally {
                                if (buffer != null) try { buffer.close(); } catch (Throwable ignored) {}
                                latch.countDown();
                            }
                        }
                        @Override
                        public void onFailure(int errorCode) {
                            lastScreenshotError = errorCode;
                            latch.countDown();
                        }
                    });
        } catch (Throwable t) {
            lastScreenshotError = -3;
            return null;
        }
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) lastScreenshotError = -4; // 回调超时
        } catch (InterruptedException ignored) {}
        return result.get();
    }
}
