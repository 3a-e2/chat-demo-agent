package com.deepseek.web;

import android.Manifest;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.deepseek.web.terminal.RootBridge;
import com.deepseek.web.terminal.RootBridgePlugin;
import com.deepseek.web.terminal.ShellExecutorPlugin;
import com.deepseek.web.terminal.TermuxTerminalPlugin;
import com.getcapacitor.Bridge;
import com.getcapacitor.BridgeActivity;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends BridgeActivity {

    private static final int REQ_PERMISSIONS = 1001;

    private static boolean restartScheduled = false;

    private final Handler rootWatchHandler = new Handler(Looper.getMainLooper());
    private boolean rootTickBusy = false;
    private Boolean lastSuPresent = null;
    private Boolean lastSuEnabled = null;
    private boolean bridgeWasRunning = false;

    private final Runnable rootWatch = new Runnable() {
        @Override
        public void run() {
            checkRootState();
            rootWatchHandler.postDelayed(this, 3000);
        }
    };

    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(TermuxTerminalPlugin.class);
        registerPlugin(ShellExecutorPlugin.class);
        registerPlugin(RootBridgePlugin.class);
        registerPlugin(ChatExportPlugin.class);
        super.onCreate(savedInstanceState);
        AppKeepAliveService.start(this);
        requestMissingPermissions();
        watchNetwork();
        maybeAskRoot();
        rootWatchHandler.postDelayed(rootWatch, 3000);
    }

    @Override
    public void onDestroy() {
        rootWatchHandler.removeCallbacks(rootWatch);
        super.onDestroy();
    }

    /** 每 3 秒看一次 root：状态切换就重启刷新配置，开着 su 但 root 没了就自动关掉开关 */
    private void checkRootState() {
        if (restartScheduled || rootTickBusy || isFinishing() || isDestroyed()) return;
        rootTickBusy = true;
        Context app = getApplicationContext();
        new Thread(() -> {
            boolean present = RootBridge.isSuPresent();
            boolean enabled = RootBridge.isEnabled(app);
            boolean running = RootBridge.isRunning();
            boolean starting = RootBridge.isStarting();
            runOnUiThread(() -> {
                rootTickBusy = false;
                if (isFinishing() || isDestroyed()) return;
                onRootTick(present, enabled, running, starting);
            });
        }, "root-watch").start();
    }

    private void onRootTick(boolean present, boolean enabled, boolean running, boolean starting) {
        if (restartScheduled) return;
        if (lastSuPresent != null && lastSuPresent != present) {
            dispatchSuStatus();
            restartApp(this, present ? "检测到 root" : "root 已失效");
            return;
        }
        if (enabled && !present) {
            RootBridge.writeEnabled(getApplicationContext(), false);
            RootBridge.stop();
            dispatchSuStatus();
            restartApp(this, "root 已失效，自动关闭 su");
            return;
        }
        if (enabled && !running && !starting && bridgeWasRunning) {
            RootBridge.writeEnabled(getApplicationContext(), false);
            RootBridge.stop();
            dispatchSuStatus();
            restartApp(this, "root 通讯桥已断开，自动关闭 su");
            return;
        }
        if (running) bridgeWasRunning = true;
        if (lastSuEnabled == null || lastSuEnabled != enabled) {
            dispatchSuStatus();
        }
        lastSuPresent = present;
        lastSuEnabled = enabled;
    }

    /** 重启应用刷新启动配置（root 状态变化、su 开关切换时用） */
    public static void restartApp(Context context, String reason) {
        if (restartScheduled) return;
        restartScheduled = true;
        Log.i("MainActivity", "restart app: " + reason);
        Context app = context.getApplicationContext();
        Handler main = new Handler(Looper.getMainLooper());
        main.postDelayed(() -> {
            try {
                Intent intent = app.getPackageManager().getLaunchIntentForPackage(app.getPackageName());
                if (intent != null) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                    app.startActivity(intent);
                }
            } catch (Exception e) {
                Log.w("MainActivity", "restart app failed", e);
            }
            main.postDelayed(() -> Runtime.getRuntime().exit(0), 400);
        }, 300);
    }

    /**
     * 启动时检测到有 su 就询问是否允许终端与 Agent 以 root 运行。
     * 取消：什么都不做，一切照旧；允许：记下授权并用 `su -c` 拉起 root 通讯桥，
     * 「启用 su」开关本身仍保持默认关闭，由用户在通用设置里手动打开。
     */
    private void maybeAskRoot() {
        // 探测 su 二进制要起 shell，别占主线程；延迟一点等页面画出来
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (isFinishing() || isDestroyed()) return;
            if (!RootBridge.isSuPresent()) return;
            if (RootBridge.isGranted(this)) {
                // 之前允许过：后台静默拉起通讯桥
                new Thread(RootBridge::ensureStarted, "root-bridge-start").start();
                return;
            }
            showRootDialog();
        }, 600);
    }

    private void showRootDialog() {
        new AlertDialog.Builder(this)
                .setTitle("检测到 Root")
                .setMessage("是否允许终端和 Agent 以 root 权限运行？\n"
                        + "允许后会在后台通过 su 启动 root 通讯桥。"
                        + "「设置 → 通用设置 → 启用 su」开关默认关闭，需要时手动打开即可。")
                .setPositiveButton("启用", (dialog, which) -> {
                    RootBridge.setGranted(this, true);
                    new Thread(() -> {
                        boolean ok = RootBridge.ensureStarted();
                        runOnUiThread(() -> {
                            Toast.makeText(this,
                                    ok ? "root 通讯桥已启动，可在通用设置里开启「启用 su」"
                                            : "未获得 root 权限，已保持普通模式",
                                    Toast.LENGTH_SHORT).show();
                            dispatchSuStatus();
                        });
                    }, "root-bridge-start").start();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void dispatchSuStatus() {
        runOnUiThread(() -> {
            Bridge bridge = getBridge();
            if (bridge == null || bridge.getWebView() == null) return;
            bridge.getWebView().evaluateJavascript(
                    "window.dispatchEvent(new Event('app:su-status'))", null);
        });
    }

    /** 当前是否已有可用网络。注册回调时按系统现状初始化，冷启动就断网也能在恢复时通知到 */
    private volatile boolean netOnline;

    /**
     * 网络恢复时把消息告诉页面。WebView 自己也有 online 事件，但 Android 上偶尔不触发
     * （尤其是从飞行模式回来），这里用 ConnectivityManager 兜一层，前端收到后把
     * 「网络异常」的提示换掉，用户点重试就是通的。
     */
    private void watchNetwork() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null) {
                return;
            }
            netOnline = hasInternet(cm);
            cm.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
                @Override
                public void onLost(Network network) {
                    // 系统里可能还连着别的网络（WiFi 切数据），以实际状态为准，避免误判成断网
                    netOnline = hasInternet(cm);
                }

                @Override
                public void onAvailable(Network network) {
                    boolean was = netOnline;
                    netOnline = true;
                    // 注册时的首次回调、切换网络都不算「从断网恢复」
                    if (was) {
                        return;
                    }
                    notifyWebOnline();
                }
            });
        } catch (Exception ignored) {
            // 没权限或系统不支持回调都别影响启动
        }
    }

    private static boolean hasInternet(ConnectivityManager cm) {
        Network network = cm.getActiveNetwork();
        NetworkCapabilities caps = network == null ? null : cm.getNetworkCapabilities(network);
        return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }

    private void notifyWebOnline() {
        runOnUiThread(() -> {
            Bridge bridge = getBridge();
            if (bridge == null || bridge.getWebView() == null) {
                return;
            }
            bridge.getWebView().evaluateJavascript(
                    "window.dispatchEvent(new Event('app:online'))", null);
        });
    }

    /**
     * Android 6 起权限都要运行时申请，清单里写了不等于拿到。
     * 这里按版本挑合适的集合，一次全弹给用户。
     */
    private void requestMissingPermissions() {
        List<String> wanted = new ArrayList<>();
        int sdk = Build.VERSION.SDK_INT;

        if (sdk >= 33) {
            // 终端会话的常驻通知要靠它，用户拒了服务还能跑，只是看不到通知
            wanted.add(Manifest.permission.POST_NOTIFICATIONS);
            wanted.add(Manifest.permission.READ_MEDIA_IMAGES);
            wanted.add(Manifest.permission.READ_MEDIA_VIDEO);
            wanted.add(Manifest.permission.READ_MEDIA_AUDIO);
        } else {
            wanted.add(Manifest.permission.READ_EXTERNAL_STORAGE);
            if (sdk <= 28) {
                wanted.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
            }
        }
        wanted.add(Manifest.permission.CAMERA);
        wanted.add(Manifest.permission.RECORD_AUDIO);

        List<String> missing = new ArrayList<>();
        for (String p : wanted) {
            if (ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) {
                missing.add(p);
            }
        }
        if (missing.isEmpty()) return;

        ActivityCompat.requestPermissions(
                this, missing.toArray(new String[0]), REQ_PERMISSIONS);
    }
}
