package com.deepseek.web.terminal;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import androidx.activity.result.ActivityResult;
import androidx.appcompat.app.AlertDialog;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 极薄的桥：拉起原生终端、打包 / 恢复 Ubuntu 终端环境。 */
@CapacitorPlugin(name = "TermuxTerminal")
public class TermuxTerminalPlugin extends Plugin {

    @PluginMethod
    public void open(PluginCall call) {
        String mode = call.getString("mode", "ubuntu");
        Intent intent = new Intent(getContext(), TerminalActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        intent.putExtra("mode", "android".equals(mode) ? "android" : "ubuntu");
        getContext().startActivity(intent);
        call.resolve();
    }

    /** 把当前 Ubuntu rootfs 打包成 tar.gz 保存到公共 Download 目录 */
    @PluginMethod
    public void backup(PluginCall call) {
        final Context ctx = getContext();
        new Thread(() -> {
            File tgz = null;
            try {
                File rootfs = RootfsManager.rootfsDir(ctx);
                if (!RootfsManager.isInstalled(ctx)) {
                    call.reject("还没有可打包的 Ubuntu 终端环境，先打开终端安装一次");
                    return;
                }
                File tar = new File("/system/bin/tar");
                if (!tar.exists()) {
                    call.reject("系统里没有 tar，无法打包");
                    return;
                }
                String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
                String filename = "terminal-backup-" + stamp + ".tar.gz";
                tgz = new File(ctx.getCacheDir(), filename);
                ProcessBuilder pb = new ProcessBuilder(
                        tar.getAbsolutePath(), "-czf", tgz.getAbsolutePath(), ".");
                pb.directory(rootfs);
                pb.redirectErrorStream(true);
                Process process = pb.start();
                StringBuilder log = new StringBuilder();
                try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(process.getInputStream()))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (log.length() < 4000) log.append(line).append('\n');
                    }
                }
                int code = process.waitFor();
                if (code != 0 || !tgz.isFile() || tgz.length() == 0) {
                    String detail = log.length() > 0 ? log.toString().trim() : ("tar 退出码 " + code);
                    throw new IllegalStateException("打包失败：" + detail);
                }
                String path = saveToDownloads(ctx, filename, tgz);
                JSObject ret = new JSObject();
                ret.put("path", path);
                call.resolve(ret);
            } catch (Exception e) {
                call.reject("打包终端失败：" + e.getMessage(), e);
            } finally {
                if (tgz != null) {
                    //noinspection ResultOfMethodCallIgnored
                    tgz.delete();
                }
            }
        }, "terminal-backup").start();
    }

    /** 恢复备份：先拉起 Android 原生文件选择器，选完 tar.gz 再解包替换 Ubuntu rootfs */
    @PluginMethod
    public void restore(PluginCall call) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "application/gzip", "application/x-gzip", "application/octet-stream"
        });
        startActivityForResult(call, intent, "onBackupPicked");
    }

    @ActivityCallback
    private void onBackupPicked(PluginCall call, ActivityResult result) {
        if (call == null) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null
                || result.getData().getData() == null) {
            JSObject ret = new JSObject();
            ret.put("canceled", true);
            call.resolve(ret);
            return;
        }
        final Uri uri = result.getData().getData();
        Activity activity = getActivity();
        if (activity == null) {
            call.reject("页面已关闭，无法恢复备份");
            return;
        }
        new AlertDialog.Builder(activity)
                .setTitle("恢复终端备份？")
                .setMessage("会覆盖当前 Ubuntu 终端环境，正在运行的 Ubuntu 终端会话会被结束。")
                .setPositiveButton("恢复", (d, w) -> doRestore(call, uri))
                .setNegativeButton("取消", (d, w) -> {
                    JSObject ret = new JSObject();
                    ret.put("canceled", true);
                    call.resolve(ret);
                })
                .setCancelable(false)
                .show();
    }

    private void doRestore(PluginCall call, Uri uri) {
        final Context ctx = getContext();
        new Thread(() -> {
            File cache = new File(ctx.getCacheDir(), "terminal-restore.tar.gz");
            try {
                try (InputStream in = ctx.getContentResolver().openInputStream(uri);
                     OutputStream out = new FileOutputStream(cache)) {
                    if (in == null) throw new IllegalStateException("无法读取所选文件");
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    out.flush();
                }
                TermSessionService.closeAll(ctx, "ubuntu");
                RootfsManager.restore(ctx, cache, null);
                JSObject ret = new JSObject();
                ret.put("restored", true);
                call.resolve(ret);
            } catch (Exception e) {
                call.reject("恢复终端备份失败：" + e.getMessage(), e);
            } finally {
                //noinspection ResultOfMethodCallIgnored
                cache.delete();
            }
        }, "terminal-restore").start();
    }

    /** 复制到公共 Download：Android 10+ 走 MediaStore，10 以下直接写文件 */
    private static String saveToDownloads(Context ctx, String filename, File source) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, filename);
            values.put(MediaStore.MediaColumns.MIME_TYPE, "application/gzip");
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            Uri uri = ctx.getContentResolver()
                    .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) throw new IllegalStateException("系统没有给出可写的位置");
            try (InputStream in = new FileInputStream(source);
                 OutputStream out = ctx.getContentResolver().openOutputStream(uri)) {
                if (out == null) throw new IllegalStateException("打开文件失败");
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                out.flush();
            }
            return "Download/" + filename;
        }
        File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if (!dir.exists() && !dir.mkdirs()) throw new IllegalStateException("无法创建 Download 目录");
        File target = new File(dir, filename);
        try (InputStream in = new FileInputStream(source);
             OutputStream out = new FileOutputStream(target)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
        }
        return target.getAbsolutePath();
    }
}
