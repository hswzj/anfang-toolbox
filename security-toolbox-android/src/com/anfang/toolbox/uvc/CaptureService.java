package com.anfang.toolbox.uvc;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/**
 * 录像用的前台服务。
 *
 * Android 14（API 34）起，取 MediaProjection 之前必须已经有一个
 * foregroundServiceType=mediaProjection 的前台服务在跑，否则 createVirtualDisplay 会抛
 * SecurityException；这里只负责把前台通知挂上，真正的录制在 UvcActivity 里做。
 */
public class CaptureService extends Service {

    private static final String CHANNEL = "uvc-record";
    private static final int NOTIFICATION_ID = 9001;

    public static void start(Context context) {
        Intent intent = new Intent(context, CaptureService.class);
        if (Build.VERSION.SDK_INT >= 26) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    public static void stop(Context context) {
        context.stopService(new Intent(context, CaptureService.class));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && manager != null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL, "采集录像", NotificationManager.IMPORTANCE_LOW);
            channel.setShowBadge(false);
            manager.createNotificationChannel(channel);
        }
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        builder.setContentTitle("安防工具箱正在录制采集画面")
                .setContentText("回到 App 点「停止」即可结束并保存")
                .setSmallIcon(android.R.drawable.presence_video_busy)
                .setOngoing(true);
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, builder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIFICATION_ID, builder.build());
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}