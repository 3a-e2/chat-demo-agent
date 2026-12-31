package com.deepseek.web.terminal;

import android.content.Context;
import android.os.Build;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 给 Agent 用的真机执行桥：把一条命令丢进 Ubuntu（proot）里跑，拿回 stdout/stderr/退出码。
 *
 * 和终端页复用同一套 rootfs 与 proot 参数，区别只是这里不接 PTY——
 * 一次性命令不需要终端，拿到完整输出更重要，免得 Agent 还要去解析 ANSI 控制字符。
 */
@CapacitorPlugin(name = "ShellExecutor")
public class ShellExecutorPlugin extends Plugin {

    private static final int MAX_OUTPUT = 48 * 1024;
    private static final int HEAD_OUTPUT = 32 * 1024;
    private static final int TAIL_OUTPUT = MAX_OUTPUT - HEAD_OUTPUT;
    private static final int DEFAULT_TIMEOUT = 30_000;
    private static final int MAX_TIMEOUT = 120_000;

    /** 破坏性命令直接拦掉，真机上不给后悔的机会 */
    private static final Pattern DANGEROUS = Pattern.compile(
            "(^|\\s)(rm\\s+-rf?\\s+/(\\s|$)|mkfs|dd\\s+if=|/dev/(sd|mmcblk|block))");

    @PluginMethod
    public void execute(PluginCall call) {
        final String command = call.getString("command", "").trim();
        final String environment = call.getString("environment", "ubuntu");
        final String cwd = call.getString("cwd");
        final Integer timeoutMs = call.getInt("timeout_ms", DEFAULT_TIMEOUT);
        if (command.isEmpty()) {
            JSObject ret = error("缺少 command", 2);
            call.resolve(ret);
            return;
        }
        // Capacitor 的回调线程不一定适合长时间阻塞，自己开一个
        new Thread(() -> call.resolve(run(command, cwd, clampTimeout(timeoutMs), environment)), "shell-executor")
                .start();
    }

    private static int clampTimeout(Integer timeoutMs) {
        if (timeoutMs == null || timeoutMs <= 0) return DEFAULT_TIMEOUT;
        return Math.min(timeoutMs, MAX_TIMEOUT);
    }

    private JSObject run(String command, String cwd, int timeoutMs, String environment) {
        long startedAt = System.currentTimeMillis();
        Context ctx = getContext();
        if (DANGEROUS.matcher(command).find()) {
            JSObject ret = error("该命令被判为危险操作，已拒绝执行", 126);
            ret.put("durationMs", 0);
            return ret;
        }
        if ("android".equals(environment)) {
            return runAndroid(ctx, command, cwd, timeoutMs, startedAt);
        }
        if (!RootfsManager.isInstalled(ctx)) {
            JSObject ret = error("还没有 Linux 环境，先打开终端装一次 Ubuntu", 127);
            ret.put("durationMs", 0);
            return ret;
        }

        File nativeDir = new File(ctx.getApplicationInfo().nativeLibraryDir);
        File proot = new File(nativeDir, "libproot.so");
        File loader = new File(nativeDir, "libproot_loader.so");
        File rootfs = RootfsManager.rootfsDir(ctx);
        File prootTmp = new File(ctx.getFilesDir(), "proot-tmp");
        //noinspection ResultOfMethodCallIgnored
        prootTmp.mkdirs();

        if (!proot.exists()) {
            JSObject ret = error("当前 ABI 没有 proot 二进制：" + Build.SUPPORTED_ABIS[0], 127);
            ret.put("durationMs", 0);
            return ret;
        }

        String workDir = cwd == null || cwd.trim().isEmpty() ? "/root" : cwd.trim();
        List<String> args = new ArrayList<>();
        // 终端管理里改过 proot 挂载指令就用改过的那份；没改过用内置参数
        String customArgs = RootfsManager.getCustomProotArgs(ctx);
        List<String> customList = RootfsManager.expandProotArgs(customArgs, rootfs, workDir);
        if (customList.isEmpty()) {
            args.add("--kill-on-exit");
            args.add("--link2symlink");
            args.add("-0");
            args.add("-r");
            args.add(rootfs.getAbsolutePath());
            args.add("-b");
            args.add("/dev");
            args.add("-b");
            args.add("/proc");
            args.add("-b");
            args.add("/sys");
            args.add("-b");
            args.add("/dev/urandom:/dev/random");
            // 只把共享存储挂到 /sdcard，手机根 / 是只读分区，挂进去只会满屏 Permission denied
            args.add("-b");
            args.add("/storage/emulated/0:/sdcard");
        } else {
            args.addAll(customList);
        }
        args.add("-w");
        args.add(workDir);
        args.add("/usr/bin/env");
        args.add("-i");
        args.add("HOME=/root");
        args.add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        args.add("TERM=dumb");
        args.add("LANG=C.UTF-8");
        args.add("/bin/bash");
        args.add("-c");
        args.add(command);

        String[] rootEnv = {
                "PROOT_LOADER=" + loader.getAbsolutePath(),
                "PROOT_TMP_DIR=" + prootTmp.getAbsolutePath(),
                "PROOT_NO_SECCOMP=1",
                "HOME=/root",
                "PATH=" + proot.getParent() + ":/system/bin:/system/xbin:/sbin:/vendor/bin:/usr/bin:/bin"
        };
        // 开了「启用 su」：不直接起 proot，而是把整条 proot 命令丢给 root 通讯桥执行；
        // 桥被杀或还没起来时 exec 会自己重新拉起
        if (RootBridge.isEnabled(ctx)) {
            String line = RootBridge.shellCommand(rootEnv, proot.getAbsolutePath(), args);
            RootBridge.Result result = RootBridge.exec(line, timeoutMs);
            JSObject ret = new JSObject();
            ret.put("exitCode", result.exitCode);
            ret.put("stdout", result.output);
            ret.put("stderr", "");
            ret.put("durationMs", System.currentTimeMillis() - startedAt);
            ret.put("cwd", workDir);
            ret.put("mock", false);
            ret.put("root", true);
            return ret;
        }

        ProcessBuilder builder = new ProcessBuilder();
        List<String> cmdline = new ArrayList<>();
        cmdline.add(proot.getAbsolutePath());
        cmdline.addAll(args);
        builder.command(cmdline);
        builder.environment().put("PROOT_LOADER", loader.getAbsolutePath());
        builder.environment().put("PROOT_TMP_DIR", prootTmp.getAbsolutePath());
        builder.environment().put("PROOT_NO_SECCOMP", "1");
        builder.environment().put("HOME", "/root");
        builder.redirectErrorStream(false);

        Process process = null;
        try {
            process = builder.start();
            Drain out = new Drain(process.getInputStream());
            Drain err = new Drain(process.getErrorStream());
            out.start();
            err.start();

            boolean finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                out.join(1_000);
                err.join(1_000);
                JSObject ret = error("命令超时（" + timeoutMs + "ms）", 124);
                ret.put("stdout", out.text());
                ret.put("stderr", err.text());
                ret.put("durationMs", System.currentTimeMillis() - startedAt);
                ret.put("cwd", workDir);
                return ret;
            }
            out.join(2_000);
            err.join(2_000);

            JSObject ret = new JSObject();
            ret.put("exitCode", process.exitValue());
            ret.put("stdout", out.text());
            ret.put("stderr", err.text());
            ret.put("durationMs", System.currentTimeMillis() - startedAt);
            ret.put("cwd", workDir);
            ret.put("mock", false);
            return ret;
        } catch (Exception e) {
            if (process != null) process.destroyForcibly();
            JSObject ret = error("执行失败：" + e.getClass().getSimpleName() + " " + e.getMessage(), 1);
            ret.put("durationMs", System.currentTimeMillis() - startedAt);
            ret.put("cwd", workDir);
            return ret;
        }
    }

    /** Android 原生 shell：直接 /system/bin/sh -c，不经过 proot/rootfs */
    private JSObject runAndroid(Context ctx, String command, String cwd, int timeoutMs, long startedAt) {
        File dir = null;
        if (cwd != null && !cwd.trim().isEmpty()) {
            File candidate = new File(cwd.trim());
            if (candidate.isDirectory()) dir = candidate;
        }
        if (dir == null) {
            File home = new File(ctx.getFilesDir(), "home");
            if (!home.isDirectory() && !home.mkdirs()) home = ctx.getFilesDir();
            dir = home;
        }
        String workDir = dir.getAbsolutePath();
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder("/system/bin/sh", "-c", command);
            builder.directory(dir);
            builder.environment().put("HOME", workDir);
            builder.environment().put("TMPDIR", ctx.getCacheDir().getAbsolutePath());
            builder.environment().put("PATH", "/system/bin:/system/xbin:/sbin:/vendor/bin:/usr/bin:/bin");
            builder.environment().put("TERM", "xterm-256color");
            builder.redirectErrorStream(false);
            process = builder.start();
            Drain out = new Drain(process.getInputStream());
            Drain err = new Drain(process.getErrorStream());
            out.start();
            err.start();

            boolean finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                out.join(1_000);
                err.join(1_000);
                JSObject ret = error("命令超时（" + timeoutMs + "ms）", 124);
                ret.put("stdout", out.text());
                ret.put("stderr", err.text());
                ret.put("durationMs", System.currentTimeMillis() - startedAt);
                ret.put("cwd", workDir);
                return ret;
            }
            out.join(2_000);
            err.join(2_000);

            JSObject ret = new JSObject();
            ret.put("exitCode", process.exitValue());
            ret.put("stdout", out.text());
            ret.put("stderr", err.text());
            ret.put("durationMs", System.currentTimeMillis() - startedAt);
            ret.put("cwd", workDir);
            ret.put("mock", false);
            return ret;
        } catch (Exception e) {
            if (process != null) process.destroyForcibly();
            JSObject ret = error("执行失败：" + e.getClass().getSimpleName() + " " + e.getMessage(), 1);
            ret.put("durationMs", System.currentTimeMillis() - startedAt);
            ret.put("cwd", workDir);
            return ret;
        }
    }

    private static JSObject error(String message, int exitCode) {
        JSObject ret = new JSObject();
        ret.put("exitCode", exitCode);
        ret.put("stdout", "");
        ret.put("stderr", message);
        ret.put("mock", false);
        return ret;
    }

    /** 读干一条流；输出封顶，避免某条命令把内存刷爆 */
    /** ls 在 proot + FUSE 挂载点上的固定噪音行 */
    private static final Pattern FUSE_NOISE =
            Pattern.compile("^ls: cannot access '.*': Not a directory$");

    private static final class Drain extends Thread {
        private final InputStream in;
        private final ByteArrayOutputStream head = new ByteArrayOutputStream();
        private final byte[] tail = new byte[TAIL_OUTPUT];
        private int tailPos = 0;
        private long total = 0;

        Drain(InputStream in) {
            this.in = in;
            setDaemon(true);
        }

        @Override
        public void run() {
            byte[] chunk = new byte[8 * 1024];
            try {
                int n;
                while ((n = in.read(chunk)) > 0) {
                    append(chunk, n);
                }
            } catch (Exception ignored) {
                // 进程被 kill 时读端会抛，属正常结束
            }
        }

        /** 只保留头部和滚动的尾部，中间日志直接丢弃，避免大输出把内存和桥都撑爆 */
        private synchronized void append(byte[] chunk, int n) {
            total += n;
            int off = 0;
            int len = n;
            int headRoom = HEAD_OUTPUT - head.size();
            if (headRoom > 0) {
                int take = Math.min(len, headRoom);
                head.write(chunk, off, take);
                off += take;
                len -= take;
            }
            while (len > 0) {
                int take = Math.min(len, TAIL_OUTPUT - tailPos);
                System.arraycopy(chunk, off, tail, tailPos, take);
                tailPos = (tailPos + take) % TAIL_OUTPUT;
                off += take;
                len -= take;
            }
        }

        synchronized String text() {
            long afterHead = Math.max(0, total - head.size());
            int tailSize = (int) Math.min(afterHead, TAIL_OUTPUT);
            int start = afterHead > TAIL_OUTPUT ? tailPos : 0;
            byte[] tailBytes = new byte[tailSize];
            if (tailSize > 0) {
                int first = Math.min(tailSize, TAIL_OUTPUT - start);
                System.arraycopy(tail, start, tailBytes, 0, first);
                if (first < tailSize) {
                    System.arraycopy(tail, 0, tailBytes, first, tailSize - first);
                }
            }
            long omitted = afterHead - tailSize;
            StringBuilder text = new StringBuilder();
            text.append(new String(head.toByteArray(), StandardCharsets.UTF_8));
            if (omitted > 0) {
                text.append("\n…（输出过多，中间省略 ").append(omitted).append(" 字节）\n");
            }
            text.append(new String(tailBytes, StandardCharsets.UTF_8));
            String cleaned = dropFuseNoise(text.toString());
            if (omitted > 0) {
                cleaned += "\n…（输出已截断）";
            }
            return cleaned;
        }

        /**
         * proot 在 /sdcard 这类 FUSE 挂载点上 stat 会失败，ls 会给每个条目刷一行
         * "ls: cannot access 'xxx': Not a directory"。这是环境毛病，不是命令本身出错，
         * 塞给模型只会白烧 token，还可能让它误判磁盘状态，发回去之前先剔掉。
         */
        private static String dropFuseNoise(String text) {
            if (text.indexOf("Not a directory") < 0) {
                return text;
            }
            StringBuilder kept = new StringBuilder(text.length());
            int start = 0;
            while (start < text.length()) {
                int end = text.indexOf('\n', start);
                String line = end < 0 ? text.substring(start) : text.substring(start, end);
                if (!FUSE_NOISE.matcher(line).matches()) {
                    kept.append(line);
                    if (end >= 0) kept.append('\n');
                }
                if (end < 0) break;
                start = end + 1;
            }
            return kept.toString();
        }
    }
}
