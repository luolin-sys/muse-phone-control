package com.xiaolin.phonecontrol;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** AlarmManager 延迟重启入口：服务被杀/销毁后把 HTTP 服务拉回来。 */
public class RestartReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (Util.desiredRunning(context) && !HttpControlService.isRunning()) {
            // Android 12 后台启动前台服务可能被系统拒绝（异常已在 Util 里捕获），
            // 失败就 60 秒后再试，直到用户打开 App 或无障碍巡检把它拉起来。
            if (!Util.startHttp(context)) Util.scheduleRestart(context, 60000);
        }
    }
}
