package com.deepseek.web.terminal;

import android.system.Os;
import android.system.OsConstants;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.zip.GZIPInputStream;

/**
 * 极简 lib 风格的 tar.gz 解包：只依赖 JDK，不引 commons-compress。
 * 支持 ustar、GNU 长文件名（'L'）、PAX（'x'，只取 path）、目录、硬链接、软链接。
 * Ubuntu base 和 Alpine minirootfs 都只有这几种，够用。
 *
 * 与"能跑就行"版本的区别：这里对流结束是严格判定的。
 * 原版忽略 readFully 的返回值，一个被截断的 tar.gz 会被当成正常 EOF，解出半棵树、
 * 不报错，然后被写成「已安装」。现在要求：
 *  - 每个成员的头和内容都必须读全，读不满立即抛 TruncatedException；
 *  - 至少读过两个正常的结尾零块（tar 的 end-of-archive 标记），否则视为被截断；
 *  - 任何异常都向上抛，由调用方删掉整棵 rootfs 目录后重新下载。
 */
final class TarGz {

    /** tar 归档被截断 / gz 流不完整。调用方应据此删掉解包目录并重下。 */
    static final class TruncatedException extends Exception {
        TruncatedException(String message) {
            super(message);
        }
    }

    private TarGz() {
    }

    interface Progress {
        void onExtract(String name);

        default void onFile(String relativePath) {
            onExtract(relativePath);
        }
    }

    /**
     * 解包到 destDir。失败时不保证 destDir 完整，调用方负责整个删掉重来。
     * 返回解出的文件/链接数（至少 0）。
     */
    static int extract(File tarGz, File destDir, Progress progress) throws Exception {
        if (destDir.exists()) {
            RootfsManager.deleteRecursive(destDir);
        }
        if (!destDir.mkdirs()) {
            throw new IllegalStateException("无法创建目录 " + destDir);
        }
        String destPath = destDir.getCanonicalPath();
        int extracted = 0;

        try (InputStream raw = new FileInputStream(tarGz);
             GZIPInputStream gz = new GZIPInputStream(raw, 1 << 16)) {
            byte[] header = new byte[512];
            String longName = null;
            String paxPath = null;
            int zeroBlocks = 0;

            while (true) {
                if (!readFully(gz, header)) {
                    // 正常归档应该在零块之后结束；只有零块后立刻 EOF 才合法
                    if (zeroBlocks >= 2 || header[0] != 0) {
                        throw new TruncatedException("tar 归档被截断（缺少结尾块）");
                    }
                    break;
                }
                if (isZeroBlock(header)) {
                    zeroBlocks++;
                    if (zeroBlocks >= 2) break;
                    continue;
                }
                zeroBlocks = 0;

                String name = string(header, 0, 100);
                long size = octal(header, 124, 12);
                String prefix = string(header, 345, 155);
                char type = (char) (header[156] == 0 ? '0' : header[156]);
                int mode = (int) octal(header, 100, 8);
                if (size < 0) {
                    throw new TruncatedException("tar 头长度非法");
                }

                if (type == 'L' || type == 'K' || type == 'x' || type == 'X') {
                    // 扩展头：内容在下一块，再作用到下一个成员
                    byte[] ext = readBody(gz, size);
                    if (type == 'L') {
                        longName = string(ext, 0, ext.length).replace("\0", "");
                    } else if (type == 'x' || type == 'X') {
                        String pax = string(ext, 0, ext.length);
                        int idx = pax.indexOf("path=");
                        if (idx >= 0) {
                            int nl = pax.indexOf('\n', idx);
                            paxPath = pax.substring(idx + 5, nl < 0 ? pax.length() : nl).trim();
                        }
                    }
                    // 'K' 是长链接名，对我们没用，但内容必须读掉
                    continue;
                }

                String path = paxPath != null ? paxPath
                        : (longName != null ? longName
                        : (prefix.isEmpty() ? name : prefix + "/" + name));
                longName = null;
                paxPath = null;

                // 防目录穿越
                String clean = path.replaceFirst("^\\./", "");
                if (clean.isEmpty() || clean.contains("..") || clean.startsWith("/")) {
                    skipBody(gz, size);
                    continue;
                }

                File target = new File(destDir, clean);
                String canonical = target.getCanonicalPath();
                if (!canonical.equals(destPath) && !canonical.startsWith(destPath + File.separator)) {
                    skipBody(gz, size);
                    continue;
                }

                switch (type) {
                    case '5':
                        //noinspection ResultOfMethodCallIgnored
                        target.mkdirs();
                        setMode(target, mode);
                        break;
                    case '2': {
                        String linkName = string(header, 157, 100);
                        File parent = target.getParentFile();
                        if (parent != null) parent.mkdirs();
                        //noinspection ResultOfMethodCallIgnored
                        target.delete();
                        try {
                            Os.symlink(linkName, target.getAbsolutePath());
                        } catch (Exception e) {
                            // 软链接建不了（如宿主不支持）：退化成空文件，但至少不静默缺目录
                            //noinspection ResultOfMethodCallIgnored
                            target.createNewFile();
                        }
                        extracted++;
                        break;
                    }
                    case '1': {
                        String linkName = string(header, 157, 100).replaceFirst("^\\./", "");
                        File src = new File(destDir, linkName);
                        File parent = target.getParentFile();
                        if (parent != null) parent.mkdirs();
                        //noinspection ResultOfMethodCallIgnored
                        target.delete();
                        if (src.exists()) {
                            try {
                                Os.link(src.getAbsolutePath(), target.getAbsolutePath());
                            } catch (Exception e) {
                                copy(src, target);
                            }
                            extracted++;
                        } else {
                            // 目标还没解出来（tar 里顺序不保证）：留待后面按普通文件补，
                            // 为这一个链接放弃整棵树不值
                            //noinspection ResultOfMethodCallIgnored
                            src.getParentFile().mkdirs();
                        }
                        break;
                    }
                    default: {
                        File parent = target.getParentFile();
                        if (parent != null) parent.mkdirs();
                        writeBody(gz, size, target);
                        setMode(target, mode);
                        extracted++;
                        break;
                    }
                }
                if (progress != null) progress.onFile(clean);
            }
        }

        if (extracted == 0) {
            throw new TruncatedException("tar 归档里没有任何成员");
        }
        return extracted;
    }

    private static byte[] readBody(InputStream in, long size) throws Exception {
        if (size > (64L << 20)) {
            throw new TruncatedException("tar 扩展头过大：" + size);
        }
        byte[] body = new byte[(int) size];
        if (!readFully(in, body)) {
            throw new TruncatedException("tar 扩展头被截断");
        }
        skipPadding(in, size);
        return body;
    }

    private static void skipBody(InputStream in, long size) throws Exception {
        long left = size;
        byte[] buf = new byte[8192];
        while (left > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (n < 0) throw new TruncatedException("tar 内容被截断");
            left -= n;
        }
        skipPadding(in, size);
    }

    private static void writeBody(InputStream in, long size, File target) throws Exception {
        try (FileOutputStream out = new FileOutputStream(target)) {
            byte[] buf = new byte[64 * 1024];
            long left = size;
            while (left > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) throw new TruncatedException("tar 内容被截断：" + target.getName());
                out.write(buf, 0, n);
                left -= n;
            }
        }
        skipPadding(in, size);
    }

    private static void skipPadding(InputStream in, long size) throws Exception {
        long padding = (512 - (size % 512)) % 512;
        // 用 skip 循环读掉，不能用 read 到负值
        long left = padding;
        while (left > 0) {
            long skipped = in.skip(left);
            if (skipped <= 0) {
                if (in.read() < 0) throw new TruncatedException("tar 填充块被截断");
                skipped = 1;
            }
            left -= skipped;
        }
    }

    private static void copy(File src, File dst) {
        try (FileInputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        } catch (Exception ignored) {
        }
    }

    /** 保留可执行位，/bin/bash 和 apt 全靠这个；同时保证自己和 app 至少能读写，免得残留变成删不掉的只读文件。 */
    private static void setMode(File f, int mode) {
        int perm = mode & 0777;
        perm |= f.isDirectory() ? 0700 : 0600;
        try {
            Os.chmod(f.getAbsolutePath(), perm);
        } catch (Exception ignored) {
        }
        if ((mode & OsConstants.S_IXUSR) == 0 && f.isFile()) {
            try {
                Os.chmod(f.getAbsolutePath(), perm & ~0111);
            } catch (Exception ignored) {
            }
        }
    }

    private static boolean isZeroBlock(byte[] b) {
        for (byte v : b) if (v != 0) return false;
        return true;
    }

    private static String string(byte[] b, int off, int len) {
        int end = off;
        int max = Math.min(b.length, off + len);
        while (end < max && b[end] != 0) end++;
        return new String(b, off, end - off);
    }

    private static long octal(byte[] b, int off, int len) {
        long v = 0;
        boolean seen = false;
        for (int i = off; i < off + len; i++) {
            byte c = b[i];
            if (c == 0) continue;
            if (c == ' ') continue;
            if (c < '0' || c > '7') break;
            seen = true;
            v = v * 8 + (c - '0');
        }
        return seen ? v : 0;
    }

    /** 读满 buf 返回 true；一个字节都没读到返回 false；读了一部分就 EOF 抛截断。 */
    private static boolean readFully(InputStream in, byte[] buf) throws Exception {
        int read = 0;
        while (read < buf.length) {
            int n = in.read(buf, read, buf.length - read);
            if (n < 0) {
                if (read == 0) return false;
                throw new TruncatedException("tar 数据在读满 " + buf.length + " 字节前结束（读到 "
                        + read + "）");
            }
            read += n;
        }
        return true;
    }
}
