package com.anfang.toolbox;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 接收 PackageInstaller 会话的安装回执：
 * - STATUS_PENDING_USER_ACTION：拉起系统确认页
 * - STATUS_SUCCESS / 其它失败码：转交 Updater 回推给前端
 */
public class InstallResultReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        Updater.handleInstallResult(context.getApplicationContext(), intent);
    }
}
