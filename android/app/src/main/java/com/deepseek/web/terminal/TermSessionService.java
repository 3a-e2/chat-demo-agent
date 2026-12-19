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
import android.os.IBinder;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import com.deepseek.web.R;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * 终端会话的宿主，支持多开。
 *
 * 每个 TerminalSession 都是一条独立的 PTY + proot 进程，全部由这个前台服务持有；
 * TerminalActivity 只是"显示器"，可以随时 attach / detach 到其中任意一个。
 * 页面关掉、WebView 重载、任务栈被收掉，会话都还活着，回来接着用。
 */
public class TermSessionService extends Service {

    public static final String ACTION_KEEP = "com.deepseek.web.terminal.KEEP";
    public static final String ACTION_STOP = "com.deepseek.web.terminal.STOP";

    private static final String CHANNEL_ID = "terminal-session";
    private static final int NOTIFICATION_ID = 0x7E4A;

    /** 一条终端窗口。id 直接用 TerminalSession 的 handle，稳定且不用另外发号。 */
    public static final class Entry {
        public final String id;
        public final TerminalSession session;
        public final String label;
        /** 会话所属终端环境：ubuntu 或 android */
        public final String mode;
        public final long createdAt;

        Entry(String id, TerminalSession session, String label, String mode) {
            this.id = id;
            this.session = session;
            this.label = label;
            this.mode = mode;
            this.createdAt = System.currentTimeMillis();
        }

        public boolean running() {
            return session.isRunning();
        }
    }

    private static final LinkedHashMap<String, Entry> SESSIONS = new LinkedHashMap<>();
    private static volatile String activeId;
    private static int serial;

    @NonNull
    public static synchronized List<Entry> entries() {
        return new ArrayList<>(SESSIONS.values());
    }

    @Nullable
    public static synchronized Entry find(String id) {
        return id == null ? null : SESSIONS.get(id);
    }

    @Nullable
    public static synchronized TerminalSession activeSession() {
        Entry entry = activeId == null ? null : SESSIONS.get(activeId);
        return entry == null ? null : entry.session;
    }

    /** 只取指定环境（ubuntu / android）的当前会话，避免两个终端互相串会话 */
    @Nullable
    public static synchronized TerminalSession activeSession(@NonNull String mode) {
        Entry entry = activeId == null ? null : SESSIONS.get(activeId);
        if (entry != null && mode.equals(entry.mode)) {
            return entry.session;
        }
        for (Entry e : SESSIONS.values()) {
            if (mode.equals(e.mode) && e.running()) {
                activeId = e.id;
                return e.session;
            }
        }
        return null;
    }

    @Nullable
    public static synchronized String activeId() {
        return activeId;
    }

    public static synchronized int count() {
        return SESSIONS.size();
    }

    /** 新会话建好后交给服务看管，并设为当前窗口。 */
    public static Entry add(@NonNull Context context, @NonNull TerminalSession session) {
        return add(context, session, "ubuntu");
    }

    public static Entry add(@NonNull Context context, @NonNull TerminalSession session, @NonNull String mode) {
        Entry entry;
        synchronized (TermSessionService.class) {
            serial++;
            String label = "android".equals(mode) ? "Android " + serial : "终端 " + serial;
            entry = new Entry(session.mHandle, session, label, mode);
            SESSIONS.put(entry.id, entry);
            activeId = entry.id;
        }
        keepAlive(context);
        return entry;
    }

    public static void setActive(@NonNull Context context, @NonNull String id) {
        synchronized (TermSessionService.class) {
            if (!SESSIONS.containsKey(id)) {
                return;
            }
            activeId = id;
        }
        keepAlive(context);
    }

    /** 关闭某个窗口；返回关闭后还剩几个会话。 */
    public static int close(@NonNull Context context, @NonNull String id) {
        Entry removed;
        int left;
        synchronized (TermSessionService.class) {
            removed = SESSIONS.remove(id);
            if (id.equals(activeId)) {
                activeId = SESSIONS.isEmpty() ? null : SESSIONS.keySet().iterator().next();
            }
            left = SESSIONS.size();
        }
        if (removed != null) {
            detachClient(removed.session);
            try {
                removed.session.finishIfRunning();
            } catch (Exception ignored) {
            }
        }
        if (left == 0) {
            context.stopService(new Intent(context, TermSessionService.class));
        } else {
            keepAlive(context);
        }
        return left;
    }

    /** 关掉某个终端环境（ubuntu / android）的全部会话，恢复备份前用 */
    public static void closeAll(@NonNull Context context, @NonNull String mode) {
        List<String> ids = new ArrayList<>();
        synchronized (TermSessionService.class) {
            for (Entry e : SESSIONS.values()) {
                if (mode.equals(e.mode)) ids.add(e.id);
            }
        }
        for (String id : ids) {
            close(context, id);
        }
    }

    /** 页面销毁时把回调摘掉，避免旧 Activity 被 session 引用住。会话本身不动。 */
    public static void detachClient(@Nullable TerminalSession session) {
        if (session != null) {
            session.updateTerminalSessionClient(IdleClient.INSTANCE);
        }
    }

    private static void keepAlive(@NonNull Context context) {
        Intent intent = new Intent(context, TermSessionService.class).setAction(ACTION_KEEP);
        try {
            ContextCompat.startForegroundService(context, intent);
        } catch (Exception ignored) {
            // 后台限制机型上可能拒绝启动，会话本身已经建好了，不影响当前使用
        }
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_KEEP : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopAll(this);
            return START_NOT_STICKY;
        }
        startForegroundCompat();
        return START_STICKY;
    }

    private static void stopAll(Context context) {
        List<Entry> all;
        synchronized (TermSessionService.class) {
            all = new ArrayList<>(SESSIONS.values());
            SESSIONS.clear();
            activeId = null;
        }
        for (Entry entry : all) {
            detachClient(entry.session);
            try {
                entry.session.finishIfRunning();
            } catch (Exception ignored) {
            }
        }
        context.stopService(new Intent(context, TermSessionService.class));
    }

    private void startForegroundCompat() {
        try {
            postForeground(buildNotification());
        } catch (Throwable first) {
            // 复杂通知失败（图标/渠道被 ROM 挑刺）时退到最简通知，
            // 绝不能什么都不发：startForegroundService 后 5 秒没 startForeground 会被系统判 ANR 直接崩
            try {
                Notification fallback = new NotificationCompat.Builder(this, CHANNEL_ID)
                        .setSmallIcon(R.drawable.ic_terminal_notify)
                        .setContentTitle("终端运行中")
                        .setPriority(NotificationCompat.PRIORITY_LOW)
                        .setOngoing(true)
                        .build();
                postForeground(fallback);
            } catch (Throwable second) {
                // 真的发不出通知就主动收摊，别留个空壳给系统超时杀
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
                    CHANNEL_ID, "终端会话", NotificationManager.IMPORTANCE_LOW);
            channel.setShowBadge(false);
            channel.enableVibration(false);
            channel.setSound(null, null);
            manager.createNotificationChannel(channel);
        }

        int n = count();
        Intent open = new Intent(this, TerminalActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openIntent = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stop = new Intent(this, TermSessionService.class).setAction(ACTION_STOP);
        PendingIntent stopIntent = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_terminal_notify)
                .setContentTitle(n <= 1 ? "终端会话运行中" : n + " 个终端在后台运行")
                .setContentText("切走也不会断，点这里回到终端")
                .setContentIntent(openIntent)
                .addAction(0, "全部结束", stopIntent)
                .setOngoing(true)
                .setSilent(true)
                .setShowWhen(false)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .build();
    }

    /**
     * 页面不在时挂在 session 上的哑客户端：所有回调都丢掉。
     * 不能让旧 Activity 继续当 client，否则屏幕更新会打到已销毁的视图上，还顺带泄漏。
     */
    static final class IdleClient implements TerminalSessionClient {

        static final IdleClient INSTANCE = new IdleClient();

        @Override
        public void onTextChanged(@NonNull TerminalSession changedSession) {
        }

        @Override
        public void onTitleChanged(@NonNull TerminalSession changedSession) {
        }

        @Override
        public void onSessionFinished(@NonNull TerminalSession finishedSession) {
        }

        @Override
        public void onCopyTextToClipboard(@NonNull TerminalSession session, String text) {
        }

        @Override
        public void onPasteTextFromClipboard(@Nullable TerminalSession session) {
        }

        @Override
        public void onBell(@NonNull TerminalSession session) {
        }

        @Override
        public void onColorsChanged(@NonNull TerminalSession session) {
        }

        @Override
        public void onTerminalCursorStateChange(boolean state) {
        }

        @Override
        public void setTerminalShellPid(@NonNull TerminalSession session, int pid) {
        }

        @Override
        public Integer getTerminalCursorStyle() {
            return null;
        }

        @Override
        public void logError(String tag, String message) {
        }

        @Override
        public void logWarn(String tag, String message) {
        }

        @Override
        public void logInfo(String tag, String message) {
        }

        @Override
        public void logDebug(String tag, String message) {
        }

        @Override
        public void logVerbose(String tag, String message) {
        }

        @Override
        public void logStackTraceWithMessage(String tag, String message, Exception e) {
        }

        @Override
        public void logStackTrace(String tag, Exception e) {
        }
    }
}
