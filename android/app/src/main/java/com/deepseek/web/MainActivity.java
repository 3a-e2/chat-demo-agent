package com.deepseek.web;

import android.Manifest;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Bundle;

import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.deepseek.web.terminal.ShellExecutorPlugin;
import com.deepseek.web.terminal.TermuxTerminalPlugin;
import com.getcapacitor.Bridge;
import com.getcapacitor.BridgeActivity;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends BridgeActivity {

    private static final int REQ_PERMISSIONS = 1001;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(TermuxTerminalPlugin.class);
        registerPlugin(ShellExecutorPlugin.class);
        registerPlugin(ChatExportPlugin.class);
        super.onCreate(savedInstanceState);
        requestMissingPermissions();
        watchNetwork();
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
