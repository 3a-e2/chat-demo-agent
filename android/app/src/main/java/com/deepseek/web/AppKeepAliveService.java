package com.deepseek.web;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

/**
 * 应用级保活前台服务：打开 App 就常驻一条低优先级通知，和终端会话 / 安装服务的通知分开。
 * 只负责把进程优先级提上去，不持有任何业务状态。
 */
public class AppKeepAliveService extends Service {

    private static final String CHANNEL_ID = "app-keepalive";
    private static final int NOTIFICATION_ID = 0x0A11;

    public static void start(Context context) {
        Intent intent = new Intent(context, AppKeepAliveService.class);
        try {
            ContextCompat.startForegroundService(context, intent);
        } catch (Exception ignored) {
            // 部分机型在后台限制下会拒绝启动，不影响前台正常使用
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForegroundCompat();
        return START_STICKY;
    }

    private void startForegroundCompat() {
        try {
            postForeground(buildNotification());
        } catch (Throwable first) {
            // 和终端服务一样：复杂通知被 ROM 挑刺时退到最简通知，避免 5 秒 ANR
            try {
                Notification fallback = new NotificationCompat.Builder(this, CHANNEL_ID)
                        .setSmallIcon(R.drawable.ic_app_notify)
                        .setContentTitle("应用保活中")
                        .setPriority(NotificationCompat.PRIORITY_LOW)
                        .setOngoing(true)
                        .build();
                postForeground(fallback);
            } catch (Throwable second) {
                stopSelf();
            }
        }
    }

    private void postForeground(Notification notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private Notification buildNotification() {
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "应用保活", NotificationManager.IMPORTANCE_LOW);
            channel.setShowBadge(false);
            channel.enableVibration(false);
            channel.setSound(null, null);
            manager.createNotificationChannel(channel);
        }

        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openIntent = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_app_notify)
                .setContentTitle("DeepSeek 正在运行")
                .setContentText("点这里回到聊天")
                .setContentIntent(openIntent)
                .setOngoing(true)
                .setSilent(true)
                .setShowWhen(false)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .build();
    }
}
