package com.deepseek.web.terminal;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

/**
 * rootfs 安装的前台服务：下载和解包都跑在这里，Activity 只负责看进度。
 *
 * 不放在 Activity 的线程里，是因为：
 * 1) 用户锁屏、切出去、甚至把 Activity 划掉，后台线程都可能被系统一起回收，最后只剩下半解析的 rootfs；
 * 2) Android 8+ 后台进程受限，必须带前台通知才有稳定的执行窗口。
 * 所以安装一旦由用户点开始，就 Own 在这里，直到成功或失败。
 */
public class RootfsInstallService extends Service {

    private static final String TAG = "RootfsInstallService";

    public static final String CHANNEL_ID = "rootfs-install";
    public static final int NOTIFICATION_ID = 0x0f7;

    public static final String ACTION_START = "com.deepseek.web.terminal.START_INSTALL";
    public static final String ACTION_STOP = "com.deepseek.web.terminal.STOP_INSTALL";

    /** 状态广播：百分比、状态文字、是否结束、是否成功。 */
    public static final String BROADCAST_PROGRESS = "com.deepseek.web.terminal.INSTALL_PROGRESS";
    public static final String EXTRA_PERCENT = "percent";
    public static final String EXTRA_STATUS = "status";
    public static final String EXTRA_DONE = "done";
    public static final String EXTRA_OK = "ok";

    private static volatile boolean running;
    private static volatile int lastPercent = 0;
    private static volatile String lastStatus = "";

    private Thread worker;
    private PowerManager.WakeLock wakeLock;
    private final Handler main = new Handler(Looper.getMainLooper());
    private long lastPost = 0;

    public static boolean isRunning() {
        return running;
    }

    public static int lastPercent() {
        return lastPercent;
    }

    public static String lastStatus() {
        return lastStatus;
    }

    public static void start(Context context) {
        Intent intent = new Intent(context, RootfsInstallService.class).setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    public static void stop(Context context) {
        context.stopService(new Intent(context, RootfsInstallService.class));
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }

        // 用户把通知划掉 = 明确要求停止安装。必须先发前台通知再 startForeground，
        // 否则 Android 12+ 会抛 ForegroundServiceDidNotStartInTimeException。
        startForegroundNotification("准备安装…", 0);

        if (ACTION_STOP.equals(action)) {
            Log.i(TAG, "install stopped by user");
            interrupt();
            stopSelf();
            return START_NOT_STICKY;
        }

        if (!ACTION_START.equals(action) || running) {
            return running ? START_STICKY : START_NOT_STICKY;
        }

        running = true;
        lastPercent = 0;
        lastStatus = "准备释放内置 rootfs…";
        acquireWakeLock();
        worker = new Thread(this::runInstall, "rootfs-install-service");
        worker.start();

        // 不给 START_STICKY：被杀就该明确失败，而不是静默重来
        return START_NOT_STICKY;
    }

    private void runInstall() {
        boolean ok = true;
        try {
            RootfsManager.install(this, new RootfsManager.Progress() {
                @Override
                public void onStatus(String text) {
                    post(text, Math.max(lastPercent, 0));
                }

                @Override
                public void onPercent(int percent) {
                    post(lastStatus, clamp(percent));
                }
            });
            post("安装完成", 100);
        } catch (Throwable t) {
            ok = false;
            Log.e(TAG, "rootfs install failed", t);
            android.util.Log.e(TAG, "rootfs install failed", t);
            post("安装失败：" + t.getClass().getSimpleName() + " " + t.getMessage(), clamp(lastPercent));
        } finally {
            running = false;
            releaseWakeLock();
            broadcast(true, ok);
            stopForeground(ok ? STOP_FOREGROUND_DETACH : STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    }

    /**
     * 被用户中断（通知点「取消」）时，不能留下「看起来在装」的半成品：
     * 直接删干净 ubuntu 目录和缓存的安装包，下次启动从内置包重新释放。
     */
    private void interrupt() {
        running = false;
        if (worker != null) worker.interrupt();
        RootfsManager.deleteRecursive(RootfsManager.rootfsDir(this));
        RootfsManager.deleteCache(this);
        releaseWakeLock();
        broadcast(true, false);
    }

    private void post(String status, int percent) {
        lastStatus = status == null ? lastStatus : status;
        if (percent >= 0) lastPercent = percent;

        long now = System.currentTimeMillis();
        // 进度太密会拖慢解包本身，节流到 150ms 一次
        if (now - lastPost < 150) return;
        lastPost = now;

        String text = lastStatus;
        int p = lastPercent;
        main.post(() -> updateNotification(text, p));
        broadcast(false, false);
    }

    private void broadcast(boolean done, boolean ok) {
        Intent intent = new Intent(BROADCAST_PROGRESS).setPackage(getPackageName());
        intent.putExtra(EXTRA_PERCENT, lastPercent);
        intent.putExtra(EXTRA_STATUS, lastStatus);
        intent.putExtra(EXTRA_DONE, done);
        intent.putExtra(EXTRA_OK, ok);
        sendBroadcast(intent);
    }

    private static int clamp(int percent) {
        if (percent < 0) return 0;
        if (percent > 100) return 100;
        return percent;
    }

    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null || wakeLock != null) return;
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK
                    | PowerManager.ON_AFTER_RELEASE, "DeepSeekWeb:rootfs-install");
            wakeLock.acquire(30 * 60_000L);
        } catch (Exception e) {
            Log.w(TAG, "wake lock unavailable", e);
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) {
        }
        wakeLock = null;
    }

    private NotificationCompat.Builder builder(String text, int percent) {
        Intent open = new Intent(this, TerminalActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent content = PendingIntent.getActivity(
                this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stop = new Intent(this, RootfsInstallService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(
                this, 1, stop, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("正在安装 Linux 环境")
                .setContentText(text)
                .setContentIntent(content)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setProgress(100, percent, percent <= 0 || percent >= 100)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消", stopPi);
    }

    private void startForegroundNotification(String text, int percent) {
        createChannel(this);
        Notification n = builder(text, percent).build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIFICATION_ID, n);
        }
    }

    private void updateNotification(String text, int percent) {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.notify(NOTIFICATION_ID, builder(text, percent).build());
        } catch (Exception e) {
            Log.w(TAG, "update notification failed", e);
        }
    }

    @Override
    public void onDestroy() {
        running = false;
        if (worker != null && worker.isAlive()) worker.interrupt();
        releaseWakeLock();
        super.onDestroy();
    }

    public static void createChannel(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm == null) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "Linux 环境安装",
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("释放和解包 Ubuntu rootfs 的进度");
        channel.setShowBadge(false);
        channel.setSound(null, null);
        nm.createNotificationChannel(channel);
    }
}
