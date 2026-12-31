package com.deepseek.web.terminal;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.content.res.AssetManager;
import android.os.Build;
import android.system.Os;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Ubuntu base rootfs 管理：从 APK 内置包释放、解包、写入最小可用配置。
 *
 * 为什么是 Ubuntu base 而不是 Alpine minirootfs：Alpine 只有 4MB，但 musl 对上
 * 主流 Linux 二进制（glibc 编译的、带 .so 依赖的）基本不通，包生态也小一圈。
 * Ubuntu base 29MB，换来的是 glibc 2.39 + apt 全套 universe，装上就能跑常见程序。
 * 交给 proot 做路径重映射，`apt install` 就是真的包管理器。
 */
final class RootfsManager {

    static final String VERSION = "24.04.5";

    /**
     * 随 APK 打包的 rootfs（assets 根目录）。全流程唯一来源，没有下载、没有网兜底。
     * 后缀故意用 .bin：aapt 见到 .gz 会自动解压并把名字改成 .tar，包会凭空多 5M。
     */
    private static final String ASSET_ROOTFS = "ubuntu-rootfs.bin";

    private RootfsManager() {
    }

    /**
     * 预加载库：都走 LD_PRELOAD 挂进 guest，谁也不改 rootfs。
     *   libnostatx.so —— proot 5.1.107 不翻译 statx，让它返回 ENOSYS，逼 glibc 退回
     *                    newfstatat（那个 proot 翻译），否则 ls -l 满屏问号、目录报 ENOTDIR。
     *   libgrfix.so   —— getgrgid 垫片，未知 gid 合成 "android_g<N>"，
     *                    消掉 groups/id 的 "cannot find name for group ID 20281"。
     * 按设备真实 ABI 挑目录，只把存在的、能加载的库写进 LD_PRELOAD —— 少一个都别放，
     * 预加载里混进加载不了的库会让整个 shell 起不来。
     */
    static java.util.List<File> preloadLibs(Context ctx) {
        java.util.List<File> out = new java.util.ArrayList<>();
        String abi = null;
        for (String a : Build.SUPPORTED_ABIS) {
            try {
                String[] names = ctx.getAssets().list("preload/" + a);
                if (names != null && names.length > 0) {
                    abi = a;
                    break;
                }
            } catch (IOException ignored) {
            }
        }
        if (abi == null) return out;
        File dir = new File(ctx.getFilesDir(), "preload/" + abi);
        if (!dir.isDirectory() && !dir.mkdirs()) return out;
        try {
            String[] names = ctx.getAssets().list("preload/" + abi);
            if (names == null) return out;
            for (String n : names) {
                if (!n.endsWith(".so")) continue;
                try (InputStream in = ctx.getAssets().open("preload/" + abi + "/" + n)) {
                    File f = new File(dir, n);
                    try (FileOutputStream os = new FileOutputStream(f)) {
                        byte[] buf = new byte[8192];
                        int k;
                        while ((k = in.read(buf)) > 0) os.write(buf, 0, k);
                    }
                    f.setReadable(true, false);
                    out.add(f);
                }
            }
        } catch (IOException ignored) {
        }
        return out;
    }

    /** proot 的 -b 目标必须真实存在，否则绑定失败；/sdcard 这些打包时是没有的。 */
    static void prepareMountPoints(File rootfs) {
        for (String d : new String[]{"sdcard", "storage", "mnt", "dev/shm"}) {
            File f = new File(rootfs, d);
            if (!f.isDirectory()) //noinspection ResultOfMethodCallIgnored
                f.mkdirs();
        }
    }

    /**
     * 把宿主的 supplementary gid 补进 /etc/group。
     * Android 应用进程带着 3003(inet)/9997(everybody)/app 专属 gid 进来，-0 只伪造 uid，
     * gid 是原样透传的，bash 一启动就刷 “cannot find name for group ID 3003”。
     */
    static void ensureGroupNames(Context ctx) {
        try {
            File group = new File(rootfsDir(ctx), "etc/group");
            if (!group.isFile()) return;
            int[] gids = readGroupIds();
            if (gids == null || gids.length == 0) return;
            java.util.Set<Integer> have = new java.util.HashSet<>();
            try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(group))) {
                String line;
                while ((line = r.readLine()) != null) {
                    int c1 = line.indexOf(':');
                    int c2 = c1 < 0 ? -1 : line.indexOf(':', c1 + 1);
                    if (c2 > c1) {
                        try {
                            have.add(Integer.parseInt(line.substring(c1 + 1, c2).trim()));
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
            }
            StringBuilder sb = new StringBuilder();
            for (int gid : gids) {
                if (have.contains(gid)) continue;
                have.add(gid);
                sb.append("android_g").append(gid).append(":x:").append(gid).append(":\n");
            }
            if (sb.length() > 0) {
                try (java.io.FileWriter w = new java.io.FileWriter(group, true)) {
                    w.write(sb.toString());
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /** android.system.Os 没有 getgroups()，直接读 /proc/self/status 的 Groups 行。 */
    private static int[] readGroupIds() {
        try (java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.FileReader("/proc/self/status"))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (!line.startsWith("Groups:")) continue;
                String[] parts = line.substring(7).trim().split("\\s+");
                int[] out = new int[parts.length];
                for (int i = 0; i < parts.length; i++) out[i] = Integer.parseInt(parts[i]);
                return out;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** guest 里缺 DNS/hosts，apt 连域名会直接失败；只补缺的，用户改过的不动。 */
    static void prepareNetwork(File rootfs) {
        File etc = new File(rootfs, "etc");
        if (!etc.isDirectory()) return;
        File resolv = new File(etc, "resolv.conf");
        if (!resolv.isFile() || resolv.length() == 0) {
            // 可能是指向 ../run/systemd/resolve/... 的坏链接，delete 删的是链接本身
            //noinspection ResultOfMethodCallIgnored
            resolv.delete();
            writeText(resolv, "nameserver 223.5.5.5\nnameserver 1.1.1.1\n");
        }
        File hosts = new File(etc, "hosts");
        if (!hosts.isFile() || hosts.length() == 0) {
            writeText(hosts, "127.0.0.1 localhost\n::1 localhost\n");
        }
        File mtab = new File(etc, "mtab");
        if (!mtab.exists()) {
            try {
                Os.symlink("/proc/mounts", mtab.getAbsolutePath());
            } catch (Throwable ignored) {
            }
        }
    }

    private static void writeText(File f, String text) {
        try (java.io.FileWriter w = new java.io.FileWriter(f, false)) {
            w.write(text);
        } catch (Exception ignored) {
        }
    }


    interface Progress {
        void onStatus(String text);

        void onPercent(int percent);
    }

    static File rootfsDir(Context ctx) {
        return new File(ctx.getFilesDir(), "ubuntu");
    }

    /** 装完才会写这个标记；半成品解包绝不会留下它。 */
    private static final String MARKER = ".installed";

    /**
     * 关键路径全在、且有完成标记才算装好。
     * 只查 bin/busybox 是不够的：tar.gz 是按字母序解包的，busybox 和 apk 都排在前面，
     * 解到 usr/ 时被杀掉就会出现「看起来装好了，一启动 proot 就 execve /usr/bin/env 失败」。
     */
    static boolean isInstalled(Context ctx) {
        return looksInstalled(rootfsDir(ctx));
    }

    private static boolean looksInstalled(File rootfs) {
        return present(new File(rootfs, MARKER))
                && present(new File(rootfs, "usr/bin/apt"))
                && present(new File(rootfs, "bin/sh"))
                && present(new File(rootfs, "usr/bin/env"))
                && present(new File(rootfs, "usr/lib/aarch64-linux-gnu/libc.so.6"));
    }

    /**
     * 关键路径是否存在。注意不能用 File.exists()：
     * Ubuntu base 里 bin 本身就是指向 usr/bin 的软链接，bin/sh 还再跳一层 dash；
     * 这些链接的最终目标只有进了 proot 才有意义，在宿主上看一眼就判残缺会误杀。
     */
    private static boolean present(File f) {
        if (f.exists()) {
            return true;
        }
        try {
            return Os.lstat(f.getAbsolutePath()) != null;
        } catch (Exception e) {
            return false;
        }
    }

    /** 上次装到一半留下的残骸：目录在、但没装完。 */
    static boolean isBroken(Context ctx) {
        File rootfs = rootfsDir(ctx);
        return rootfs.exists() && !isInstalled(ctx);
    }

    /** APK 里到底有没有这块内置包：有就一定能装，没有就是打包出了问题。 */
    private static boolean hasEmbedded(Context ctx) {
        try (InputStream in = ctx.getAssets().open(ASSET_ROOTFS)) {
            return in.read() >= 0;
        } catch (IOException e) {
            return false;
        }
    }

    /** 从 assets 拷到 cache：解包器只吃 File，且失败时能整份删掉重来。 */
    private static void copyAsset(Context ctx, String name, File dest, Progress cb) throws IOException {
        AssetManager am = ctx.getAssets();
        long total = -1;
        try (AssetFileDescriptor fd = am.openFd(name)) {
            total = fd.getLength();
        } catch (IOException ignored) {
            // 未压缩但没被 aapt 索引时拿不到长度，进度条就按拷贝量估算
        }
        try (InputStream in = am.open(name);
             FileOutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[64 * 1024];
            long done = 0;
            int last = -1;
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                done += n;
                if (total > 0) {
                    int p = (int) (done * 25 / total);
                    if (p != last) {
                        last = p;
                        cb.onPercent(p);
                    }
                }
            }
            out.flush();
            out.getFD().sync();
        }
    }


    static void install(Context ctx, Progress cb) throws Exception {
        File rootfs = rootfsDir(ctx);
        File cache = new File(ctx.getCacheDir(), "ubuntu-rootfs.tar.gz");
        // 老版本装的是 Alpine：名字不同不会被覆盖，留着白占几十兆
        deleteRecursive(new File(ctx.getFilesDir(), "alpine"));
        //noinspection ResultOfMethodCallIgnored
        new File(ctx.getCacheDir(), "alpine-rootfs.tar.gz").delete();
        // 先摘标记：从这一刻起即使被杀，下次也一定会走修复流程
        //noinspection ResultOfMethodCallIgnored
        new File(rootfs, MARKER).delete();

        // 1. 唯一来源：APK 内置包。不联网、不下载、不复用旧的残缺 cache
        if (!hasEmbedded(ctx)) {
            throw new IOException("APK 内缺少 assets/" + ASSET_ROOTFS + "，请重新安装完整包");
        }
        cb.onStatus("正在释放内置 Ubuntu " + VERSION + "…");
        cb.onPercent(0);
        //noinspection ResultOfMethodCallIgnored
        cache.delete();
        copyAsset(ctx, ASSET_ROOTFS, cache, cb);
        if (!isGzipComplete(cache)) {
            //noinspection ResultOfMethodCallIgnored
            cache.delete();
            throw new IOException("内置包解压校验失败，请重新安装 APK");
        }

        // 2. 清掉旧 rootfs 再解包
        cb.onStatus("正在解包…");
        cb.onPercent(0);
        // 上次中断可能留下只读目录或断链软链，普通 delete 删不掉，先放开权限再删一遍
        deleteRecursive(rootfs);
        if (rootfs.exists()) {
            forceWritable(rootfs);
            deleteRecursive(rootfs);
        }
        if (!rootfs.isDirectory() && !rootfs.mkdirs()) {
            throw new IOException("无法创建 rootfs 目录：" + rootfs.getAbsolutePath()
                    + "（已存在=" + rootfs.exists() + "，是目录=" + rootfs.isDirectory()
                    + "，可写=" + rootfs.canWrite() + "）");
        }

        final int[] last = {-1};
        try {
            TarGz.extract(cache, rootfs, name -> {
                if (name.startsWith("bin/") || name.startsWith("sbin/") || name.startsWith("usr/")) {
                    int p = Math.min(99, 10 + Math.abs(name.hashCode() % 90));
                    if (p != last[0]) {
                        last[0] = p;
                        cb.onPercent(p);
                    }
                }
            });

            // 2.5 解包完整性校验：缺关键文件说明包残缺或解包失败
            final String[] keys = {"usr/bin/apt", "bin/sh", "usr/bin/env",
                    "usr/lib/aarch64-linux-gnu/libc.so.6"};
            StringBuilder missing = new StringBuilder();
            for (String k : keys) {
                if (!present(new File(rootfs, k))) {
                    missing.append(missing.length() == 0 ? "" : "、").append(k);
                }
            }
            if (missing.length() > 0) {
                throw new IOException("解包后缺少 " + missing + "，rootfs 不完整");
            }

            // 3. 最小配置：DNS（Android 没有 /etc/resolv.conf 可用）
            cb.onStatus("正在写入基础配置…");
            write(new File(rootfs, "etc/resolv.conf"),
                    "nameserver 223.5.5.5\nnameserver 8.8.8.8\nnameserver 1.1.1.1\n");
            // apt 源不用管：base 镜像自带 ports.ubuntu.com（arm64 走 ports，不是 archive）
            new File(rootfs, "etc/apt/sources.list.d").mkdirs();
            write(new File(rootfs, "etc/hostname"), "ubuntu\n");
            new File(rootfs, "root").mkdirs();
            new File(rootfs, "tmp").mkdirs();
        } catch (Exception e) {
            // 解包或写配置失败：清干净半成品，但保留已校验的安装包，下次不必重下
            deleteRecursive(rootfs);
            throw e;
        }

        // 3.5 配置就绪，落完成标记；到此才允许被当成可用环境
        write(new File(rootfs, MARKER), VERSION + "\n");
        if (!isInstalled(ctx)) {
            deleteRecursive(rootfs);
            throw new IOException("环境自检未通过（apt / libc 缺失），请重试");
        }

        //noinspection ResultOfMethodCallIgnored
        cache.delete();
        cb.onPercent(100);
        cb.onStatus("完成");
    }

    /** 用备份 tar.gz 恢复 Ubuntu rootfs：先解到临时目录校验，再整体替换旧的 */
    static void restore(Context ctx, File archive, Progress cb) throws Exception {
        File rootfs = rootfsDir(ctx);
        File tmp = new File(ctx.getFilesDir(), "ubuntu-restore");
        deleteRecursive(tmp);
        if (tmp.exists()) {
            forceWritable(tmp);
            deleteRecursive(tmp);
        }
        if (cb != null) cb.onStatus("正在解包备份…");
        if (cb != null) cb.onPercent(0);
        try {
            final int[] last = {-1};
            TarGz.extract(archive, tmp, name -> {
                if (cb == null) return;
                int p = Math.min(95, 5 + Math.abs(name.hashCode() % 91));
                if (p != last[0]) {
                    last[0] = p;
                    cb.onPercent(p);
                }
            });
            if (!looksInstalled(tmp)) {
                throw new IOException("备份内容不是完整的 Ubuntu 终端环境（缺少 .installed 或关键文件）");
            }
            if (cb != null) cb.onStatus("正在替换旧环境…");
            deleteRecursive(rootfs);
            if (rootfs.exists()) {
                forceWritable(rootfs);
                deleteRecursive(rootfs);
            }
            if (!tmp.renameTo(rootfs)) {
                throw new IOException("替换 rootfs 目录失败");
            }
        } catch (Exception e) {
            deleteRecursive(tmp);
            throw e;
        }
        if (cb != null) {
            cb.onPercent(100);
            cb.onStatus("恢复完成");
        }
    }

    private static boolean isGzipComplete(File f) {
        if (!f.isFile() || f.length() < 1024) return false;
        try (java.util.zip.GZIPInputStream in =
                     new java.util.zip.GZIPInputStream(new java.io.FileInputStream(f))) {
            byte[] buf = new byte[64 * 1024];
            while (in.read(buf) >= 0) {
                // 只是把流读完，触发末尾 CRC/长度校验
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static void write(File f, String content) throws IOException {
        File parent = f.getParentFile();
        if (parent != null) parent.mkdirs();
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(content.getBytes("UTF-8"));
        }
    }

    /** 递归放开权限：只读目录会让 delete() 静默失败 */
    private static void forceWritable(File f) {
        if (f == null) return;
        try {
            Os.chmod(f.getAbsolutePath(), f.isDirectory() ? 0700 : 0600);
        } catch (Exception ignored) {
        }
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) forceWritable(c);
        }
    }

    static void deleteRecursive(File f) {
        if (f == null) return;
        if (!f.exists()) {
            // 断链的符号链接 exists() 为 false，但目录项还在，照样要删
            //noinspection ResultOfMethodCallIgnored
            f.delete();
            return;
        }
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursive(c);

        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    /** 删掉下载缓存（断点重下用的 tar.gz），失败不影响已装好的 rootfs。 */
    static void deleteCache(Context ctx) {
        if (ctx == null) return;
        try {
            File cache = new File(ctx.getCacheDir(), "ubuntu-rootfs.tar.gz");
            if (cache.exists()) {
                //noinspection ResultOfMethodCallIgnored
                cache.delete();
            }
            File tmp = new File(ctx.getCacheDir(), "alpine-rootfs.tar.gz.part");
            if (tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------- proot 挂载指令（终端管理里可直接改原文） ----------------

    private static final String PREFS_TERMINAL = "terminal-prefs";
    private static final String KEY_PROOT_ARGS = "proot-args";

    private static android.content.SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext()
                .getSharedPreferences(PREFS_TERMINAL, Context.MODE_PRIVATE);
    }

    /** 用户自己改过的 proot 挂载指令（{rootfs} 占位符形式）；空串表示走内置自动探测 */
    static String getCustomProotArgs(Context ctx) {
        String value = prefs(ctx).getString(KEY_PROOT_ARGS, "");
        return value == null ? "" : value;
    }

    static void setCustomProotArgs(Context ctx, String value) {
        prefs(ctx).edit().putString(KEY_PROOT_ARGS, value == null ? "" : value).apply();
    }

    /** 按 shell 习惯拆词：空白分隔，单双引号能包住带空格的参数，不做变量展开 */
    static List<String> splitArgText(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        StringBuilder cur = new StringBuilder();
        boolean quoted = false;
        char quote = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                } else {
                    cur.append(c);
                }
                continue;
            }
            if (c == '"' || c == '\'') {
                quote = c;
                quoted = true;
                continue;
            }
            if (Character.isWhitespace(c)) {
                if (quoted || cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                    quoted = false;
                }
                continue;
            }
            cur.append(c);
        }
        if (quoted || cur.length() > 0) out.add(cur.toString());
        return out;
    }

    /**
     * 把一行挂载指令展开成 proot 的参数表：
     * {rootfs} / {cwd} 换成实际路径；开头的 proot 前缀（命令名）丢掉，可执行文件由调用方另外给。
     */
    static List<String> expandProotArgs(String text, File rootfs, String cwd) {
        List<String> out = new ArrayList<>();
        for (String token : splitArgText(text)) {
            String value = token.replace("{rootfs}", rootfs.getAbsolutePath());
            if (cwd != null) value = value.replace("{cwd}", cwd);
            if (out.isEmpty()
                    && (value.equals("proot") || value.equals("{proot}") || value.endsWith("/libproot.so"))) {
                continue;
            }
            out.add(value);
        }
        return out;
    }

    /** 内置默认方案（探针的第一套）对应的挂载指令原文，设置页里「直接显示原文」就显示它 */
    static String defaultProotArgsText(Context ctx) {
        StringBuilder sb = new StringBuilder("proot --kill-on-exit --link2symlink -0 -r {rootfs}");
        sb.append(" -b /dev -b /proc -b /sys -b /dev/urandom:/dev/random");
        for (File lib : preloadLibs(ctx)) {
            if (lib == null || !lib.isFile()) continue;
            sb.append(" -b ").append(lib.getAbsolutePath()).append(":/usr/lib/").append(lib.getName());
        }
        if (new File("/storage").exists()) sb.append(" -b /storage");
        if (new File("/storage/emulated/0").exists()) sb.append(" -b /storage/emulated/0:/sdcard");
        if (new File("/storage/self").exists()) sb.append(" -b /storage/self");
        if (new File("/mnt").exists()) sb.append(" -b /mnt");
        if (new File("/dev/shm").exists()) sb.append(" -b /dev/shm");
        return sb.toString();
    }

    /** 展示用：把 {rootfs} 换成本机真实路径，别的原样保留 */
    static String prettyProotArgs(String text, File rootfs) {
        return text.replace("{rootfs}", rootfs.getAbsolutePath());
    }

    /** 保存前把本机真实 rootfs 路径收回成 {rootfs}，换设备、换路径也能接着用 */
    static String abstractProotArgs(String text, File rootfs) {
        if (text == null) return "";
        return text.replace(rootfs.getAbsolutePath(), "{rootfs}");
    }
}
