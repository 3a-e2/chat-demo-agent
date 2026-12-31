package com.deepseek.web.terminal;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * root 通讯桥：App 进程本身是普通应用 uid，proot 里的「root」也只是假身份。
 * 启动时如果检测到 su，就用 `su -c` 拉起一个常驻的 root shell，之后的 root 命令
 * 都通过它的 stdin/stdout 送进去，避免每个会话/每条命令都去重新触发一次授权弹窗。
 *
 * 交互协议：写一段 `( command ) 2>&1 </dev/null` 再写一行带序号标记的 printf，
 * 读线程在输出里等标记出现，标记前面的就是命令输出，标记里带退出码。
 * 同一时刻只跑一条命令，用 LOCK 串行化。
 */
public final class RootBridge {

    private static final String PREFS = "root-bridge";
    private static final String KEY_GRANTED = "granted";
    private static final String KEY_ENABLED = "enabled";
    /** 单次命令回传上限：运行中也要封顶，否则大日志会把整个进程拖到 OOM */
    private static final int MAX_OUTPUT = 48 * 1024;
    private static final int HEAD_OUTPUT = 32 * 1024;
    private static final int TAIL_OUTPUT = MAX_OUTPUT - HEAD_OUTPUT;
    private static final AtomicInteger SEQ = new AtomicInteger();

    /** 命令执行结果；exitCode 124 表示超时，1 表示桥不可用 */
    public static final class Result {
        public final int exitCode;
        public final String output;

        Result(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output == null ? "" : output;
        }
    }

    /** 一次 exec 的等待状态，读线程往里填结果 */
    private static final class Waiter {
        final String marker;
        /** 被滚动窗口丢掉的头部先留在这里，最终和尾部拼成头 + 尾 */
        final StringBuilder head = new StringBuilder();
        long omitted;
        boolean done;
        Result result;
        String error;

        Waiter(String marker) {
            this.marker = marker;
        }

        /** 缓冲区超限时，把即将从头部删掉的部分留在 head 里，只保留前 HEAD_OUTPUT 字符 */
        void retainHead(StringBuilder buf, int drop) {
            if (drop <= 0) return;
            int keep = Math.min(drop, HEAD_OUTPUT - head.length());
            if (keep > 0) {
                head.append(buf, 0, keep);
            }
            omitted += drop - Math.max(0, keep);
        }

        void scan(StringBuilder buf) {
            if (done) return;
            int idx = buf.indexOf(marker);
            if (idx < 0) return;
            int codeStart = idx + marker.length();
            int end = buf.indexOf("__", codeStart);
            if (end < 0) return;
            int exit;
            try {
                exit = Integer.parseInt(buf.substring(codeStart, end).trim());
            } catch (Exception e) {
                exit = -1;
            }
            String out = buf.substring(0, idx);
            // printf 在标记前多打了一个换行，去掉它，保留命令自己的输出
            if (out.endsWith("\n")) out = out.substring(0, out.length() - 1);
            if (head.length() > 0) {
                out = head + "\n…（输出过多，中间省略 " + omitted + " 字符）\n" + out;
            }
            result = new Result(exit, out);
            done = true;
            int consume = end + 2;
            if (consume < buf.length() && buf.charAt(consume) == '\n') consume++;
            buf.delete(0, Math.min(consume, buf.length()));
        }
    }

    private static final Object LOCK = new Object();
    private static final AtomicBoolean STARTING = new AtomicBoolean(false);
    private static final Object READER_LOCK = new Object();
    private static final StringBuilder buffer = new StringBuilder();
    private static Waiter waiter;

    private static Process shell;
    private static OutputStream shellIn;
    private static volatile boolean alive;

    private RootBridge() {
    }

    // ---------------- 偏好与检测 ----------------

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 是否已经允许使用 root（启动弹窗点过「允许」或手动开过开关） */
    public static boolean isGranted(Context context) {
        return prefs(context).getBoolean(KEY_GRANTED, false);
    }

    public static void setGranted(Context context, boolean granted) {
        prefs(context).edit().putBoolean(KEY_GRANTED, granted).apply();
    }

    /** 「启用 su」开关：默认关闭 */
    public static boolean isEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, false);
    }

    public static void writeEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    /**
     * 不开 su 探测有没有 root：只看 su 二进制是否存在，避免还没等用户同意就弹出授权框。
     */
    public static boolean isSuPresent() {
        String[] paths = {
                "/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su",
                "/debug_ramdisk/su", "/dev/su"
        };
        for (String path : paths) {
            if (new File(path).exists()) return true;
        }
        Process p = null;
        try {
            p = new ProcessBuilder("/system/bin/sh", "-c", "command -v su").redirectErrorStream(true).start();
            if (!p.waitFor(1500, TimeUnit.MILLISECONDS)) {
                p.destroy();
                return false;
            }
            byte[] buf = new byte[256];
            int n = p.getInputStream().read(buf);
            if (n <= 0) return false;
            String out = new String(buf, 0, n, StandardCharsets.UTF_8).trim();
            return !out.isEmpty() && out.contains("su");
        } catch (Exception e) {
            return false;
        } finally {
            if (p != null) p.destroy();
        }
    }

    // ---------------- 桥的生命周期 ----------------

    public static boolean isRunning() {
        Process p = shell;
        return alive && p != null && p.isAlive();
    }

    /**
     * 确保 root shell 已启动并确实拿到了 uid=0。首次启动会触发系统/Magisk 的授权弹窗，
     * 所以探测命令的超时给足（20 秒）。工作线程调用，别放主线程。
     */
    /** 是否正在拉起 root 桥（可能在等用户点授权弹窗），轮询监控据此避免误判 */
    public static boolean isStarting() {
        return STARTING.get();
    }

    public static boolean ensureStarted() {
        synchronized (LOCK) {
            if (isRunning()) return true;
            STARTING.set(true);
            try {
                stopLocked();
                try {
                    // 用 su -c 起一个常驻 sh，之后命令都从 stdin 喂进去
                    ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", "exec su -c /system/bin/sh");
                    pb.redirectErrorStream(true);
                    shell = pb.start();
                    shellIn = shell.getOutputStream();
                    alive = true;
                    startReader(shell);
                } catch (Exception e) {
                    stopLocked();
                    return false;
                }
                Result probe = execRaw("id", 20_000);
                if (probe.exitCode == 0 && probe.output.contains("uid=0")) {
                    return true;
                }
                stopLocked();
                return false;
            } finally {
                STARTING.set(false);
            }
        }
    }

    /** 打开「启用 su」：启动失败时不把开关写死成开启 */
    public static boolean setEnabled(Context context, boolean enabled) {
        if (!enabled) {
            writeEnabled(context, false);
            stop();
            return true;
        }
        setGranted(context, true);
        boolean ok = ensureStarted();
        writeEnabled(context, ok);
        return ok;
    }

    public static void stop() {
        synchronized (LOCK) {
            stopLocked();
        }
    }

    private static void stopLocked() {
        if (shell != null) {
            try {
                if (shellIn != null) {
                    shellIn.write("exit\n".getBytes(StandardCharsets.UTF_8));
                    shellIn.flush();
                }
            } catch (Exception ignored) {
            }
            try {
                shell.destroy();
            } catch (Exception ignored) {
            }
        }
        shell = null;
        shellIn = null;
        alive = false;
        synchronized (READER_LOCK) {
            buffer.setLength(0);
            if (waiter != null && !waiter.done) {
                waiter.error = "root 通讯桥已停止";
                waiter.done = true;
            }
            waiter = null;
            READER_LOCK.notifyAll();
        }
    }

    private static void startReader(final Process process) {
        Thread thread = new Thread(() -> {
            char[] chunk = new char[4096];
            try (InputStreamReader reader = new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)) {
                int n;
                while ((n = reader.read(chunk)) > 0) {
                    synchronized (READER_LOCK) {
                        buffer.append(chunk, 0, n);
                        if (waiter != null) {
                            waiter.scan(buffer);
                            // 命令还在刷日志时也必须封顶：保留头部 + 滚动尾部，等标记到了再拼回去
                            if (!waiter.done && buffer.length() > MAX_OUTPUT) {
                                int drop = buffer.length() - TAIL_OUTPUT;
                                waiter.retainHead(buffer, drop);
                                buffer.delete(0, drop);
                            }
                        }
                        // 没人等结果时别让缓冲区无限长（例如 shell 的杂散输出）
                        if (waiter == null && buffer.length() > MAX_OUTPUT) {
                            buffer.delete(0, buffer.length() - 4096);
                        }
                        READER_LOCK.notifyAll();
                    }
                }
            } catch (Exception ignored) {
            } finally {
                synchronized (READER_LOCK) {
                    if (shell == process) alive = false;
                    if (waiter != null && !waiter.done) {
                        waiter.error = "root 通讯桥已退出";
                        waiter.done = true;
                    }
                    READER_LOCK.notifyAll();
                }
            }
        }, "root-bridge-reader");
        thread.setDaemon(true);
        thread.start();
    }

    // ---------------- 执行 ----------------

    /** 通过 root shell 执行一行命令；桥没起来会自动拉起。永不抛异常，失败用退出码和文本表达 */
    public static Result exec(String command, int timeoutMs) {
        synchronized (LOCK) {
            if (!isRunning() && !ensureStarted()) {
                return new Result(1, "无法通过 su 启动 root 通讯桥（未授权或设备无 root）");
            }
            return execRaw(command, timeoutMs);
        }
    }

    private static Result execRaw(String command, int timeoutMs) {
        if (!isRunning() || shellIn == null) {
            return new Result(1, "root 通讯桥未运行");
        }
        final String marker = "__BRC_" + SEQ.incrementAndGet() + "__";
        final Waiter w = new Waiter(marker);
        synchronized (READER_LOCK) {
            buffer.setLength(0);
            waiter = w;
        }
        try {
            String script = "( " + command + "\n) </dev/null 2>&1\n"
                    + "printf '\\n" + marker + "%s__\\n' \"$?\"\n";
            shellIn.write(script.getBytes(StandardCharsets.UTF_8));
            shellIn.flush();
        } catch (IOException e) {
            stopLocked();
            return new Result(1, "写入 root 通讯桥失败：" + e.getMessage());
        }
        long deadline = System.currentTimeMillis() + Math.max(1000, timeoutMs);
        synchronized (READER_LOCK) {
            while (!w.done) {
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) break;
                try {
                    READER_LOCK.wait(remain);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        if (!w.done) {
            // 命令卡死，桥里的 shell 还在等它，只能把桥杀掉下次重拉
            synchronized (LOCK) {
                stopLocked();
            }
            return new Result(124, "命令超时（" + timeoutMs + "ms）");
        }
        synchronized (READER_LOCK) {
            if (waiter == w) waiter = null;
        }
        if (w.error != null) {
            synchronized (LOCK) {
                stopLocked();
            }
            return new Result(1, w.error);
        }
        return w.result;
    }

    // ---------------- shell 拼接工具 ----------------

    /** 单引号转义，拼进 `su -c '...'` 的命令串里用 */
    public static String quote(String value) {
        if (value == null) return "''";
        return "'" + value.replace("'", "'\\''") + "'";
    }

    /**
     * 把环境变量 + 可执行文件 + 参数拼成一行 shell 命令。
     * su 可能会清环境，所以环境变量必须在命令行里显式赋值。
     */
    public static String shellCommand(String[] env, String executable, List<String> args) {
        StringBuilder sb = new StringBuilder();
        if (env != null) {
            for (String entry : env) {
                int eq = entry.indexOf('=');
                if (eq <= 0) continue;
                sb.append(entry, 0, eq).append('=').append(quote(entry.substring(eq + 1))).append(' ');
            }
        }
        sb.append(quote(executable));
        if (args != null) {
            for (String arg : args) {
                sb.append(' ').append(quote(arg));
            }
        }
        return sb.toString();
    }
}
