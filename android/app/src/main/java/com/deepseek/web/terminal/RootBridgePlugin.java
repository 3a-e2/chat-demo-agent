package com.deepseek.web.terminal;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import com.deepseek.web.MainActivity;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

/** 给设置页用的 root 通讯桥接口：查状态、开关「启用 su」 */
@CapacitorPlugin(name = "RootBridge")
public class RootBridgePlugin extends Plugin {

    @PluginMethod
    public void status(PluginCall call) {
        new Thread(() -> {
            Context ctx = getContext();
            JSObject ret = new JSObject();
            ret.put("supported", RootBridge.isSuPresent());
            ret.put("granted", RootBridge.isGranted(ctx));
            ret.put("enabled", RootBridge.isEnabled(ctx));
            ret.put("running", RootBridge.isRunning());
            call.resolve(ret);
        }, "root-bridge-status").start();
    }

    @PluginMethod
    public void setEnabled(PluginCall call) {
        final boolean enabled = Boolean.TRUE.equals(call.getBoolean("enabled", false));
        new Thread(() -> {
            Context ctx = getContext();
            boolean wasEnabled = RootBridge.isEnabled(ctx);
            boolean ok = RootBridge.setEnabled(ctx, enabled);
            JSObject ret = new JSObject();
            ret.put("ok", ok);
            ret.put("enabled", RootBridge.isEnabled(ctx));
            ret.put("running", RootBridge.isRunning());
            ret.put("granted", RootBridge.isGranted(ctx));
            if (!ok) {
                ret.put("error", enabled ? "无法通过 su 启动 root 通讯桥（未授权或设备无 root）" : "");
            }
            call.resolve(ret);
            // 用户手动切换开关后重启一次，让终端/Agent 重新读取启动配置
            if (ok && wasEnabled != enabled) {
                new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(
                        ctx, enabled ? "已启用 su，正在重启应用" : "已关闭 su，正在重启应用",
                        Toast.LENGTH_SHORT).show());
                new Handler(Looper.getMainLooper()).postDelayed(
                        () -> MainActivity.restartApp(ctx, enabled ? "启用 su" : "关闭 su"), 1000);
            }
        }, "root-bridge-toggle").start();
    }
}
