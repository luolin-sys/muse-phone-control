package com.xiaolin.phonecontrol;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            if (Util.desiredRunning(context) && !Util.startHttp(context)) {
                // 开机时后台启动前台服务可能被拒，延迟重试（无障碍绑定也会再拉一次）
                Util.scheduleRestart(context, 60000);
            }
        }
    }
}
