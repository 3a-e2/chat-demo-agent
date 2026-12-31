package com.deepseek.web.terminal;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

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
import java.util.zip.GZIPOutputStream;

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

    /** 把打包 / 恢复的百分比发给前端进度条 */
    private void reportProgress(String operation, int percent, String message) {
        JSObject data = new JSObject();
        data.put("operation", operation);
        data.put("percent", Math.max(0, Math.min(100, percent)));
        if (message != null) {
            data.put("message", message);
        }
        notifyListeners("progress", data);
    }

    /** 粗略估算 rootfs 打成 tar 后的未压缩字节数，用来算打包进度 */
    private static long estimateTarBytes(File file) {
        try {
            StructStat st = Os.lstat(file.getAbsolutePath());
            if (OsConstants.S_ISDIR(st.st_mode)) {
                long total = 512;
                File[] children = file.listFiles();
                if (children != null) {
                    for (File child : children) {
                        total += estimateTarBytes(child);
                    }
                }
                return total;
            }
            if (OsConstants.S_ISREG(st.st_mode)) {
                return 512 + ((st.st_size + 511) / 512) * 512;
            }
            return 512;
        } catch (ErrnoException e) {
            return 512;
        }
    }

    private static long queryFileSize(Context ctx, Uri uri) {
        try (Cursor cursor = ctx.getContentResolver().query(
                uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (index >= 0 && !cursor.isNull(index)) {
                    return cursor.getLong(index);
                }
            }
        } catch (Exception ignored) {
        }
        return -1;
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
                reportProgress("backup", 2, "正在打包…");
                long expected = Math.max(1024L, estimateTarBytes(rootfs));
                // tar 输出未压缩流，Java 侧压缩并统计字节数，进度才不是假转圈
                ProcessBuilder pb = new ProcessBuilder(
                        tar.getAbsolutePath(), "-cf", "-", ".");
                pb.directory(rootfs);
                pb.redirectErrorStream(false);
                Process process = pb.start();
                StringBuilder log = new StringBuilder();
                Thread logReader = new Thread(() -> {
                    try (BufferedReader r = new BufferedReader(
                            new InputStreamReader(process.getErrorStream()))) {
                        String line;
                        while ((line = r.readLine()) != null) {
                            if (log.length() < 4000) log.append(line).append('\n');
                        }
                    } catch (Exception ignored) {
                    }
                }, "terminal-backup-log");
                logReader.start();
                try (InputStream in = process.getInputStream();
                     OutputStream out = new GZIPOutputStream(
                             new FileOutputStream(tgz), 1 << 16)) {
                    byte[] buf = new byte[64 * 1024];
                    long read = 0;
                    long lastAt = 0;
                    int lastPercent = -1;
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        read += n;
                        int percent = (int) Math.min(90L, 2L + read * 88L / expected);
                        long now = SystemClock.elapsedRealtime();
                        if (percent != lastPercent && now - lastAt >= 120) {
                            lastPercent = percent;
                            lastAt = now;
                            reportProgress("backup", percent, "正在打包…");
                        }
                    }
                    out.flush();
                }
                int code = process.waitFor();
                logReader.join();
                if (code != 0 || !tgz.isFile() || tgz.length() == 0) {
                    String detail = log.length() > 0 ? log.toString().trim() : ("tar 退出码 " + code);
                    throw new IllegalStateException("打包失败：" + detail);
                }
                String path = saveToDownloads(ctx, filename, tgz);
                reportProgress("backup", 100, "打包完成");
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
                reportProgress("restore", 0, "正在读取备份…");
                long total = queryFileSize(ctx, uri);
                try (InputStream in = ctx.getContentResolver().openInputStream(uri);
                     OutputStream out = new FileOutputStream(cache)) {
                    if (in == null) throw new IllegalStateException("无法读取所选文件");
                    byte[] buf = new byte[64 * 1024];
                    long copied = 0;
                    long lastAt = 0;
                    int lastPercent = -1;
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        copied += n;
                        int percent = total > 0
                                ? (int) Math.min(15L, copied * 15L / total)
                                : 5;
                        long now = SystemClock.elapsedRealtime();
                        if (percent != lastPercent && now - lastAt >= 120) {
                            lastPercent = percent;
                            lastAt = now;
                            reportProgress("restore", percent, "正在读取备份…");
                        }
                    }
                    out.flush();
                }
                reportProgress("restore", 15, "正在解包备份…");
                TermSessionService.closeAll(ctx, "ubuntu");
                final int[] current = {15};
                final String[] stage = {"正在恢复终端环境…"};
                RootfsManager.restore(ctx, cache, new RootfsManager.Progress() {
                    @Override
                    public void onStatus(String text) {
                        stage[0] = text;
                        reportProgress("restore", current[0], text);
                    }

                    @Override
                    public void onPercent(int percent) {
                        current[0] = Math.max(current[0], 15 + percent * 85 / 100);
                        reportProgress("restore", current[0], stage[0]);
                    }
                });
                reportProgress("restore", 100, "恢复完成");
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
    private String saveToDownloads(Context ctx, String filename, File source) throws Exception {
        final long total = Math.max(1L, source.length());
        final long[] copied = {0};
        final long[] lastAt = {0};
        final int[] lastPercent = {-1};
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
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    copied[0] += n;
                    int percent = (int) Math.min(99L, 92L + copied[0] * 7L / total);
                    long now = SystemClock.elapsedRealtime();
                    if (percent != lastPercent[0] && now - lastAt[0] >= 120) {
                        lastPercent[0] = percent;
                        lastAt[0] = now;
                        reportProgress("backup", percent, "正在保存到 Download…");
                    }
                }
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
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                copied[0] += n;
                int percent = (int) Math.min(99L, 92L + copied[0] * 7L / total);
                long now = SystemClock.elapsedRealtime();
                if (percent != lastPercent[0] && now - lastAt[0] >= 120) {
                    lastPercent[0] = percent;
                    lastAt[0] = now;
                    reportProgress("backup", percent, "正在保存到 Download…");
                }
            }
            out.flush();
        }
        return target.getAbsolutePath();
    }

    // ---------------- 终端管理：proot 挂载指令 / 环境恢复 ----------------

    /** 当前生效的 proot 挂载指令原文（{rootfs} 已展开成本机真实路径），给设置页直接展示与编辑 */
    @PluginMethod
    public void getProotArgs(PluginCall call) {
        Context ctx = getContext();
        File rootfs = RootfsManager.rootfsDir(ctx);
        String custom = RootfsManager.getCustomProotArgs(ctx);
        String raw = custom.trim().isEmpty() ? RootfsManager.defaultProotArgsText(ctx) : custom;
        JSObject ret = new JSObject();
        ret.put("custom", !custom.trim().isEmpty());
        ret.put("text", RootfsManager.prettyProotArgs(raw, rootfs));
        call.resolve(ret);
    }

    /** 保存自定义的 proot 挂载指令；传空串就是恢复内置自动探测 */
    @PluginMethod
    public void setProotArgs(PluginCall call) {
        Context ctx = getContext();
        String value = call.getString("value", "");
        if (value == null) value = "";
        // 本机真实路径收回成 {rootfs} 再存，换设备也不会指错目录
        String stored = value.trim().isEmpty()
                ? ""
                : RootfsManager.abstractProotArgs(value, RootfsManager.rootfsDir(ctx));
        RootfsManager.setCustomProotArgs(ctx, stored);
        JSObject ret = new JSObject();
        ret.put("custom", !stored.trim().isEmpty());
        ret.put("text", value.trim().isEmpty()
                ? RootfsManager.prettyProotArgs(RootfsManager.defaultProotArgsText(ctx), RootfsManager.rootfsDir(ctx))
                : value);
        call.resolve(ret);
    }

    /**
     * 保留修复：只把 rootfs 里文件的所有者改回本应用 uid（带上可写位），不动内容。
     * 必须走 root 通道，没开「启用 su」或不给授权就明确拒绝。
     */
    @PluginMethod
    public void fixOwnership(PluginCall call) {
        final Context ctx = getContext();
        new Thread(() -> {
            File rootfs = RootfsManager.rootfsDir(ctx);
            if (!rootfs.isDirectory()) {
                call.reject("还没有 Ubuntu 环境，先打开一次终端");
                return;
            }
            if (!RootBridge.isEnabled(ctx)) {
                call.reject("保留修复需要 root：请先在「通用设置」里打开「启用 su」");
                return;
            }
            if (!RootBridge.ensureStarted()) {
                call.reject("拿不到 root 权限（su 未授权或设备没有 root）");
                return;
            }
            int uid = android.os.Process.myUid();
            String path = RootBridge.quote(rootfs.getAbsolutePath());
            RootBridge.Result result = RootBridge.exec(
                    "chown -R " + uid + ":" + uid + " " + path
                            + " && chmod -R u+rwX " + path
                            + " && echo OWNER-FIXED",
                    180_000);
            if (result.exitCode != 0) {
                call.reject("保留修复失败：" + (result.output == null || result.output.trim().isEmpty()
                        ? ("退出码 " + result.exitCode)
                        : result.output.trim()));
                return;
            }
            JSObject ret = new JSObject();
            ret.put("fixed", true);
            ret.put("uid", uid);
            call.resolve(ret);
        }, "proot-fix-ownership").start();
    }

    /** 彻底恢复：结束 Ubuntu 会话、删掉整个 rootfs，再从 APK 内置包重新释放一份 */
    @PluginMethod
    public void factoryReset(PluginCall call) {
        final Context ctx = getContext();
        new Thread(() -> {
            try {
                reportProgress("reset", 0, "正在结束终端会话…");
                TermSessionService.closeAll(ctx, "ubuntu");
                File rootfs = RootfsManager.rootfsDir(ctx);
                reportProgress("reset", 3, "正在删除旧的 Ubuntu 环境…");
                RootfsManager.deleteRecursive(rootfs);
                if (rootfs.exists()) {
                    // 上次被中断留下的只读目录/断链软链，普通 delete 删不掉，放开权限再删一遍
                    try {
                        RootBridge.Result chmod = RootBridge.exec(
                                "chmod -R u+rwX " + RootBridge.quote(rootfs.getAbsolutePath()), 60_000);
                        if (chmod.exitCode != 0) {
                            // 没 root 也不强求，下面的 install 会再试一次
                        }
                    } catch (Throwable ignored) {
                    }
                    RootfsManager.deleteRecursive(rootfs);
                }
                final int[] current = {3};
                final String[] stage = {"正在重新释放内置 Ubuntu…"};
                RootfsManager.install(ctx, new RootfsManager.Progress() {
                    @Override
                    public void onStatus(String text) {
                        stage[0] = text;
                        reportProgress("reset", current[0], text);
                    }

                    @Override
                    public void onPercent(int percent) {
                        current[0] = Math.max(current[0], 3 + percent * 96 / 100);
                        reportProgress("reset", current[0], stage[0]);
                    }
                });
                reportProgress("reset", 100, "终端环境已恢复");
                JSObject ret = new JSObject();
                ret.put("reset", true);
                call.resolve(ret);
            } catch (Exception e) {
                call.reject("彻底恢复失败：" + e.getMessage(), e);
            }
        }, "proot-factory-reset").start();
    }
}
