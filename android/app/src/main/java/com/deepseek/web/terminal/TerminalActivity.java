package com.deepseek.web.terminal;

import android.Manifest;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;
import androidx.appcompat.app.AlertDialog;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.view.WindowCompat;

import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.view.TerminalView;
import com.termux.view.TerminalViewClient;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 真终端页面：Termux 的 terminal-emulator（PTY）+ terminal-view（渲染）跑在本进程里。
 *
 * 这里刻意不引 termux-shared，所以没有 Termux 的 bootstrap（apt、bash、/data/data/com.termux 那一套），
 * 而是直接 exec 系统自带的 /system/bin/sh，工作目录放在应用私有的 files/home。
 * 也就是说：拿到的是真 pty、真进程、真输出，只是里面的用户态工具是 Android 自带的 toybox。
 */
public class TerminalActivity extends AppCompatActivity
        implements TerminalViewClient, TerminalSessionClient {

    private static final String TAG = "DeepSeekTerminal";

    /** true 表示 Android 原生 shell（/system/bin/sh），false 表示 proot Ubuntu */
    private boolean nativeMode;

    private TerminalView terminalView;
    private TerminalSession session;

    /** 附加键栏：终端没有实体键，Ctrl/Alt/方向键全靠它。 */
    private LinearLayout keyPad;
    private TextView ctrlKeyBtn;
    private TextView altKeyBtn;
    /** 粘滞修饰键：按下 CTRL 后，下一次输入的字符按 Ctrl 组合解释，然后自动弹起。 */
    private boolean ctrlSticky;
    /** 「所有文件访问」问过了，别再连环弹窗。 */
    private boolean askedAllFiles;
    private boolean altSticky;
    private FrameLayout root;
    private TextView statusView;
    /** 常驻右上角的退出按钮，作用和实体返回键一致。 */
    private TextView exitButton;
    /** rootfs 下载/解包进度条，只在安装时露出来。 */
    private ProgressBar progressBar;
    /** 当前字号（dp），renderer 只认 px，每次都要自己乘 density。 */
    private int textSizeDp = 13;
    /** 捏合时 TerminalView 每次都会重置内部 scale，只能在这里累加。 */
    private float scaleAccum = 1f;
    /** session 真正 attach 到视图之后才允许刷新屏幕，否则回调里会踩空。 */
    private volatile boolean attached;
    /** startSession 到 attachSession 之间为 true，防止 onResume 与安装回调重复起会话 */
    private volatile boolean starting;
    /** rootfs 安装中，防重复点。 */
    private volatile boolean installing;
    private String installStatus = "";

    // 会话抽屉（左缘右滑拉出）
    private LinearLayout topBar;
    private FrameLayout drawer;
    private FrameLayout drawerScrim;
    private LinearLayout drawerList;
    private TextView drawerSummary;
    private int drawerWidth;
    private boolean drawerOpen;
    private float edgeStartX;
    private float edgeStartY;
    private boolean edgeTracking;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        nativeMode = "android".equals(getIntent().getStringExtra("mode"));

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#0d1117"));
        setContentView(root);

        // 开机自检面板：真机崩在哪一步能直接看到
        statusView = new TextView(this);
        statusView.setTextColor(Color.parseColor("#8b949e"));
        statusView.setTextSize(11f);
        statusView.setPadding(32, 64, 32, 32);
        statusView.setTextIsSelectable(true);
        root.addView(statusView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        installCrashLogger();
        step("0. activity created");

        try {
            getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            // Android 15 起强制 edge-to-edge，会把 adjustResize 顶掉，导致软键盘盖住终端
            WindowCompat.setDecorFitsSystemWindows(getWindow(), true);
            getWindow().setStatusBarColor(Color.parseColor("#0d1117"));
            step("1. window ok");

            terminalView = new TerminalView(this, null);
            step("2. TerminalView constructed");

            terminalView.setTerminalViewClient(this);
            terminalView.setBackgroundColor(Color.parseColor("#0d1117"));
            // 键盘输入的两个前提：能获取焦点、能进入 touch mode
            terminalView.setFocusable(true);
            terminalView.setFocusableInTouchMode(true);
            // 关键：TerminalRenderer 只有在 setTextSize/setTypeface 里才会被创建，
            // 不调用它，onSizeChanged -> updateSize() 就会踩到 null 的 mRenderer。
            applyTextSize();
            step("3. client set");

            FrameLayout.LayoutParams termLp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
            termLp.bottomMargin = dp(76); // 底部留给附加键栏，否则最后一行永远被盖住
            root.addView(terminalView, termLp);
            step("4. view added");

            addProgressBar();
            addExitButton();
            addExtraKeys();
            buildDrawer();

            if (nativeMode) {
                // Android 原生 shell 不需要 rootfs，也不碰 /sdcard 权限
                startSession();
                step("5. native session started");
            } else if (RootfsManager.isInstalled(this)) {
                startSessionOrAskStorage();
                step("5. session started");
            } else if (RootfsManager.isBroken(this)) {
                showRepairPanel();
            } else {
                showInstallPanel();
            }
        } catch (Throwable t) {
            Log.e(TAG, "failed to start terminal", t);
            showFatal(t);
        }
    }

    private void step(String text) {
        Log.i(TAG, text);
        if (statusView != null) statusView.setText(text);
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /** 右上角「退出」胶囊，点它等于按返回键。 */
    private void addExitButton() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);

        TextView sessionsBtn = pill("会话");
        sessionsBtn.setOnClickListener(v -> openDrawer());
        LinearLayout.LayoutParams sessionsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sessionsLp.rightMargin = dp(8);

        exitButton = pill("返回");
        // 点一下：只关页面，会话继续在后台跑（通知栏里可以全部结束）
        // 长按：结束当前这个窗口
        exitButton.setOnClickListener(v -> finish());
        exitButton.setOnLongClickListener(v -> {
            if (session != null) {
                TermSessionService.close(this, session.mHandle);
            }
            finish();
            return true;
        });

        bar.addView(sessionsBtn, sessionsLp);
        bar.addView(exitButton);
        topBar = bar;

        FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        barLp.topMargin = dp(10);
        barLp.rightMargin = dp(12);
        root.addView(bar, barLp);
    }

    /** 顶部的半透明小胶囊按钮，统一样式。 */
    private TextView pill(String label) {
        TextView view = new TextView(this);
        view.setText(label);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        view.setTextColor(Color.parseColor("#c9d1d9"));
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(14), dp(6), dp(14), dp(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(16));
        bg.setColor(Color.parseColor("#21262d"));
        bg.setStroke(dp(1), Color.parseColor("#30363d"));
        view.setBackground(bg);
        // 不能抢焦点，否则点完终端就丢键盘了
        view.setFocusable(false);
        view.setFocusableInTouchMode(false);
        return view;
    }

    /** 横向进度条，安装 rootfs 时才显示。 */
    private void addProgressBar() {
        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgressTintList(ColorStateList.valueOf(Color.parseColor("#58a6ff")));
        progressBar.setProgressBackgroundTintList(ColorStateList.valueOf(Color.parseColor("#21262d")));
        progressBar.setVisibility(android.view.View.GONE);

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(4),
                Gravity.BOTTOM);
        lp.leftMargin = dp(28);
        lp.rightMargin = dp(28);
        lp.bottomMargin = dp(96);
        root.addView(progressBar, lp);
    }

    /** 安装面板/报错页要压在最上层，否则会被终端视图盖住看不见。 */
    private void bringOverlaysToFront() {
        if (statusView != null) root.bringChildToFront(statusView);
        if (progressBar != null) root.bringChildToFront(progressBar);
        if (exitButton != null) root.bringChildToFront(exitButton);
        if (keyPad != null) root.bringChildToFront(keyPad);
    }

    /** 把未捕获异常也写到外部存储，方便真机取证。 */
    private void installCrashLogger() {
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, e) -> {
            writeCrashFile(e);
            if (prev != null) prev.uncaughtException(thread, e);
        });
    }

    private void writeCrashFile(Throwable e) {
        try {
            File dir = getExternalFilesDir(null);
            if (dir == null) dir = getFilesDir();
            File out = new File(dir, "terminal-crash.txt");
            java.io.PrintWriter pw = new java.io.PrintWriter(out);
            java.io.StringWriter sw = new java.io.StringWriter();
            e.printStackTrace(new java.io.PrintWriter(sw));
            pw.println(sw.toString());
            pw.close();
            Log.e(TAG, "crash written to " + out.getAbsolutePath());
        } catch (Throwable ignored) {
        }
    }

    private void showFatal(Throwable t) {
        StringBuilder sb = new StringBuilder("终端启动失败\n\n");
        sb.append(t).append("\n\n");
        for (StackTraceElement e : t.getStackTrace()) {
            sb.append("    at ").append(e).append('\n');
            if (sb.length() > 4000) break;
        }
        Throwable cause = t.getCause();
        if (cause != null) {
            sb.append("\nCaused by: ").append(cause).append('\n');
        }
        if (statusView != null) {
            statusView.setTextColor(Color.parseColor("#ff7b72"));
            statusView.setText(sb.toString());
            writeCrashFile(t);
            return;
        }
        TextView tv = new TextView(this);
    }

    /**
     * proot 启动参数：把 Ubuntu 的 / 换成 rootfs，其它设备目录用 -b 借进去。
     * -0 让 root 身份可用（apt 装包要写 /var），--kill-on-exit 防 proot 变僵尸。
     */
    /**
     * 一套 proot 启动参数。不同机型/文件系统上能吃哪套不一样：
     * 有的 f2fs 上 --link2symlink 会让所有 stat 变 ENOTDIR，有的 seccomp 加速会直接崩。
     * 所以不猜，启动前拿真 rootfs 跑一次探针，谁通过用谁。
     */
    private static final class Plan {
        final String name;
        final boolean link2symlink;
        final boolean bindStorage;
        final boolean bindUrandom;
        final boolean l2sInApp;
        final boolean noSeccomp;

        Plan(String name, boolean link2symlink, boolean bindStorage, boolean bindUrandom,
             boolean l2sInApp, boolean noSeccomp) {
            this.name = name;
            this.link2symlink = link2symlink;
            this.bindStorage = bindStorage;
            this.bindUrandom = bindUrandom;
            this.l2sInApp = l2sInApp;
            this.noSeccomp = noSeccomp;
        }
    }

    private static final Plan[] PLANS = {
            new Plan("默认", true, true, true, false, true),
            new Plan("关闭 link2symlink", false, true, true, false, true),
            new Plan("最简挂载", false, false, false, false, true),
            new Plan("开启 seccomp 加速", true, true, true, false, false),
            new Plan("硬链接目录换私有路径", true, true, true, true, true),
    };

    /**
     * proot 启动参数：把 Ubuntu 的 / 换成 rootfs，其它设备目录用 -b 借进去。
     * -0 让 root 身份可用（apt 装包要写 /var），--kill-on-exit 防 proot 变僵尸。
     */
    private void startSession() {
        if (starting || session != null) return;   // onResume 与安装回调可能同时进来
        // 有活着的当前窗口就直接接回（页面被回收过、或从对话退回来），探针都不用重跑
        TerminalSession alive = TermSessionService.activeSession(nativeMode ? "android" : "ubuntu");
        if (alive != null && alive.isRunning() && terminalView != null) {
            bindSession(alive);
            return;
        }
        spawnSession();
    }

    /** 新开一条 Android 原生 shell 会话，工作目录用应用私有的 files/home。 */
    private void spawnNativeSession() {
        starting = true;
        if (root != null && terminalView != null) {
            root.bringChildToFront(terminalView);
            bringOverlaysToFront();
        }
        File home = new File(getFilesDir(), "home");
        if (!home.isDirectory() && !home.mkdirs()) home = getFilesDir();
        try {
            String[] env = new String[]{
                    "HOME=" + home.getAbsolutePath(),
                    "TMPDIR=" + getCacheDir().getAbsolutePath(),
                    "PATH=/system/bin:/system/xbin:/sbin:/vendor/bin:/usr/bin:/bin",
                    "TERM=xterm-256color"
            };
            TerminalSession created = new TerminalSession(
                    "/system/bin/sh",
                    home.getAbsolutePath(),
                    new String[]{"sh"},
                    env,
                    2000,
                    this);
            starting = false;
            TermSessionService.add(this, created, "android");
            bindSession(created);
        } catch (Throwable e) {
            starting = false;
            showFatal(e);
        }
    }

    /** 新开一条 proot 会话。探针可能跑好几秒，全在工作线程。 */
    private void spawnSession() {
        if (starting) return;
        if (nativeMode) {
            spawnNativeSession();
            return;
        }
        starting = true;
        if (session != null) {
            // 新窗口要跑 proot 探针，几秒钟，给个即时反馈
            android.widget.Toast.makeText(this, "正在新开终端…", android.widget.Toast.LENGTH_SHORT).show();
        }
        // 安装面板可能压在上面，会话起来后让终端回到最底层、按钮仍在最上层
        if (root != null && terminalView != null) {
            root.bringChildToFront(terminalView);
            bringOverlaysToFront();
        }
        File nativeDir = new File(getApplicationInfo().nativeLibraryDir);
        File proot = new File(nativeDir, "libproot.so");
        File loader = new File(nativeDir, "libproot_loader.so");
        File rootfs = RootfsManager.rootfsDir(this);
        File prootTmp = new File(getFilesDir(), "proot-tmp");
        // 上次崩溃/被杀会在这里留下 proot-<pid>-xxxx 残骸，proot 紧接着会因为 chmod 失败刷一屏错误
        RootfsManager.deleteRecursive(prootTmp);
        //noinspection ResultOfMethodCallIgnored
        prootTmp.mkdirs();
        File l2sDir = new File(getFilesDir(), "l2s");

        if (!proot.exists()) {
            starting = false;
            showFatal(new IllegalStateException("当前 ABI 没有 proot 二进制：" + Build.SUPPORTED_ABIS[0]));
            return;
        }

        // 自检最多要起 5 次 proot（失败方案可能卡到 7 秒），绝不能放主线程等
        final File fProot = proot, fLoader = loader, fRootfs = rootfs, fTmp = prootTmp, fL2s = l2sDir;
        new Thread(() -> {
            // 起会话前把 guest 里几处"天生缺口"补上，不然一进去就是一屏红字
            RootfsManager.ensureGroupNames(TerminalActivity.this);
            RootfsManager.prepareNetwork(fRootfs);
            RootfsManager.prepareMountPoints(fRootfs);
            List<File> preloads = RootfsManager.preloadLibs(TerminalActivity.this);
            // 终端管理里改过 proot 挂载指令就按改过的来（不再跑探针）；没改过还是自动挑方案
            List<String> customArgs = RootfsManager.expandProotArgs(
                    RootfsManager.getCustomProotArgs(TerminalActivity.this), fRootfs, "/root");
            final Plan plan;
            final List<String> args;
            if (customArgs.isEmpty()) {
                plan = pickPlan(fProot, fLoader, fRootfs, fTmp, fL2s, preloads);
                args = buildArgs(plan, fRootfs, preloads);
            } else {
                // 用户自己写的参数：直接用，方案只用来定环境变量
                plan = PLANS[0];
                args = new ArrayList<>(customArgs);
            }
            args.add("-w");
            args.add("/root");
            args.add("/usr/bin/env");
            args.add("-i");
            args.add("HOME=/root");
            args.add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
            args.add("TERM=xterm-256color");
            args.add("LANG=C.UTF-8");
            String preload = guestPreload(preloads);
            if (preload.length() > 0) args.add("LD_PRELOAD=" + preload);
            args.add("/bin/bash");
            args.add("-l");
            String[] env = buildEnv(plan, fLoader, fTmp, fL2s);
            runOnUiThread(() -> attachSession(fProot, fRootfs, args, env));
        }, "proot-plan").start();
    }

    /** 探针跑完后回主线程真正起会话（TerminalSession 会自己开 pty 线程，这里只做绑定）。 */
    private void attachSession(File proot, File rootfs, List<String> args, String[] env) {
        starting = false;
        if (isFinishing() || isDestroyed() || terminalView == null) return;
        String shellPath = proot.getAbsolutePath();
        String[] argv = args.toArray(new String[0]);
        String[] sessionEnv = env;
        // 「启用 su」打开时，终端也通过 su -c 以真实 root 启动 proot：
        // proot 里的假 root 拿不到宿主权限，guest 里又没有 su 可调，只能从宿主这边提权。
        if (RootBridge.isEnabled(this)) {
            // su 切换后环境只认 /system/bin，把 proot 所在目录放进 PATH；
            // Termux 的 JNI 直接 execvp(shellPath, argv)，不会补 argv[0]，
            // 所以给 sh 的 argv 必须自带 "sh"，否则 -c 会被当成脚本文件名。
            String prootDir = proot.getParent();
            String suPath = (prootDir == null ? "" : prootDir + ":")
                    + "/system/bin:/system/xbin:/sbin:/vendor/bin:/usr/bin:/bin";
            String[] suEnv = new String[env.length + 1];
            System.arraycopy(env, 0, suEnv, 0, env.length);
            suEnv[env.length] = "PATH=" + suPath;
            String line = RootBridge.shellCommand(suEnv, proot.getAbsolutePath(), args);
            shellPath = "/system/bin/sh";
            argv = new String[]{"sh", "-c", "exec su -c " + RootBridge.quote(line)};
            sessionEnv = new String[]{};
            android.widget.Toast.makeText(this, "终端将以 root 身份运行", android.widget.Toast.LENGTH_SHORT).show();
        }
        TerminalSession created = new TerminalSession(
                shellPath,
                rootfs.getAbsolutePath(),
                argv,
                sessionEnv,
                2000,
                this);
        // PTY 从这一刻起归服务所有，页面关掉也不会断，并且立刻成为「当前窗口」
        TermSessionService.add(this, created, "ubuntu");
        bindSession(created);
    }

    /** 把会话挂到当前视图上。复用旧会话和新建会话都走这里。 */
    private void bindSession(TerminalSession target) {
        if (session != null && session != target) {
            // 旧窗口只是暂时不显示，PTY 继续在服务里跑
            TermSessionService.detachClient(session);
        }
        session = target;
        target.updateTerminalSessionClient(this);
        terminalView.attachSession(session);
        attached = true;
        terminalView.post(() -> {
            if (statusView != null) {
                root.removeView(statusView);
                statusView = null;
            }
            terminalView.requestFocus();
            terminalView.onScreenUpdated();
            // 布局和 IME insets 稳定后再算一次行列，避免刚进来是 4x4
            terminalView.postDelayed(() -> {
                if (terminalView != null) terminalView.updateSize();
            }, 120);
        });
    }

    private List<String> buildArgs(Plan plan, File rootfs, List<File> preloads) {
        List<String> args = new ArrayList<>();
        args.add("--kill-on-exit");
        // 部分设备/data 分区不支持硬链接，dpkg 安装会失败，靠这个把链接模拟成符号链接
        if (plan.link2symlink) args.add("--link2symlink");
        args.add("-0");
        args.add("-r");
        args.add(rootfs.getAbsolutePath());
        args.add("-b");
        args.add("/dev");
        args.add("-b");
        args.add("/proc");
        args.add("-b");
        args.add("/sys");
        // 有些程序读 /dev/random 会一直阻塞，指向 urandom 更快
        if (plan.bindUrandom) {
            args.add("-b");
            args.add("/dev/urandom:/dev/random");
        }
        // 预加载库：逐个绑到 guest 的 /usr/lib/<name>，再由 LD_PRELOAD 挂上
        for (File lib : preloads) {
            if (lib == null || !lib.isFile()) continue;
            args.add("-b");
            args.add(lib.getAbsolutePath() + ":/usr/lib/" + lib.getName());
        }
        // 共享存储：/storage 整棵挂进去，/sdcard 单独再指一次（老脚本只认 /sdcard），
        // /mnt 一起挂上，/mnt/media_rw 这种真实外置路径才找得到。
        // 手机根 / 是只读 system/data 分区，挂进去只会到处 Permission denied，不挂。
        if (plan.bindStorage) {
            bindMount(args, "/storage", null);
            bindMount(args, "/storage/emulated/0", "/sdcard");
            bindMount(args, "/storage/self", null);
            bindMount(args, "/mnt", null);
            bindMount(args, "/dev/shm", null);
        }
        return args;
    }

    /** guest 里 LD_PRELOAD 要用的路径串，空列表就是空串（别写 LD_PRELOAD=）。 */
    private String guestPreload(List<File> preloads) {
        StringBuilder sb = new StringBuilder();
        for (File lib : preloads) {
            if (lib == null || !lib.isFile()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append("/usr/lib/").append(lib.getName());
        }
        return sb.toString();
    }

    /** 只在宿主路径真的存在时才加 -b，省得 proot 因为绑不存在的路径直接退出。 */
    private void bindMount(List<String> args, String host, String guest) {
        if (host == null || !new File(host).exists()) return;
        args.add("-b");
        args.add(guest == null ? host : host + ":" + guest);
    }

    private String[] buildEnv(Plan plan, File loader, File prootTmp, File l2sDir) {
        List<String> env = new ArrayList<>();
        env.add("PROOT_LOADER=" + loader.getAbsolutePath());
        env.add("PROOT_TMP_DIR=" + prootTmp.getAbsolutePath());
        if (plan.l2sInApp) env.add("PROOT_L2S_DIR=" + l2sDir.getAbsolutePath());
        if (plan.noSeccomp) env.add("PROOT_NO_SECCOMP=1");
        env.add("TERM=xterm-256color");
        env.add("HOME=/root");
        return env.toArray(new String[0]);
    }

    /** 探针：真起一次 proot，看 guest 里能不能 stat 到目录。stat 坏掉时 test -d 一定失败。 */
    private boolean probe(Plan plan, File proot, File loader, File rootfs,
                          File prootTmp, File l2sDir, List<File> preloads, StringBuilder log) {
        List<String> cmd = new ArrayList<>();
        cmd.add(proot.getAbsolutePath());
        cmd.addAll(buildArgs(plan, rootfs, preloads));
        cmd.add("-w");
        cmd.add("/root");
        cmd.add("/usr/bin/env");
        cmd.add("-i");
        // 探针必须带上真实会话的 LD_PRELOAD：补丁库要是加载不了，bash 直接起不来
        String preload = guestPreload(preloads);
        if (preload.length() > 0) cmd.add("LD_PRELOAD=" + preload);
        cmd.add("/bin/sh");
        cmd.add("-c");
        cmd.add("test -d /usr/bin && test -r /etc/hostname && test -d /proc/self && echo PROBE-OK");

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        pb.environment().clear();
        for (String e : buildEnv(plan, loader, prootTmp, l2sDir)) {
            int eq = e.indexOf('=');
            if (eq > 0) pb.environment().put(e.substring(0, eq), e.substring(eq + 1));
        }

        final StringBuilder out = new StringBuilder();
        Process proc = null;
        try {
            proc = pb.start();
            final Process p = proc;
            Thread reader = new Thread(() -> {
                try (java.io.BufferedReader r = new java.io.BufferedReader(
                        new java.io.InputStreamReader(p.getInputStream()))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (out.length() < 4000) out.append(line).append('\n');
                    }
                } catch (Exception ignored) {
                }
            });
            reader.setDaemon(true);
            reader.start();
            if (!proc.waitFor(7, java.util.concurrent.TimeUnit.SECONDS)) {
                proc.destroy();
                log.append("  [超时]\n");
            }
            reader.join(400);
        } catch (Exception e) {
            log.append("  [异常] ").append(e).append('\n');
            if (proc != null) proc.destroy();
            return false;
        }

        boolean ok = out.indexOf("PROBE-OK") >= 0;
        if (!ok && out.length() > 0) {
            log.append("  输出: ").append(out.toString().trim().replace("\n", " | ")).append('\n');
        }
        return ok;
    }

    /** 先信上次成功的方案，探针不过再按顺序试其它方案。结果落到 /root/proot-probe.log。 */
    private Plan pickPlan(File proot, File loader, File rootfs, File prootTmp, File l2sDir, List<File> preloads) {
        StringBuilder log = new StringBuilder();
        log.append("rootfs=").append(rootfs.getAbsolutePath()).append('\n');
        log.append("proot=").append(proot.getAbsolutePath()).append('\n');

        String cached = getSharedPreferences("terminal", MODE_PRIVATE).getString("proot-plan", null);
        Plan hit = null;
        for (Plan p : PLANS) if (p.name.equals(cached)) hit = p;

        if (hit != null) {
            boolean ok = probe(hit, proot, loader, rootfs, prootTmp, l2sDir, preloads, log);
            log.append("缓存方案「").append(hit.name).append("」").append(ok ? "可用" : "失效").append('\n');
            if (ok) {
                writeProbeLog(rootfs, log);
                return hit;
            }
        }

        for (Plan p : PLANS) {
            if (p == hit) continue;
            boolean ok = probe(p, proot, loader, rootfs, prootTmp, l2sDir, preloads, log);
            log.append("「").append(p.name).append("」").append(ok ? "OK" : "FAIL").append('\n');
            if (ok) {
                getSharedPreferences("terminal", MODE_PRIVATE).edit()
                        .putString("proot-plan", p.name).apply();
                writeProbeLog(rootfs, log);
                return p;
            }
        }
        log.append("全部方案都失败，退回默认方案\n");
        writeProbeLog(rootfs, log);
        return PLANS[0];
    }

    private void writeProbeLog(File rootfs, StringBuilder log) {
        try {
            File dir = new File(rootfs, "root");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            java.io.FileWriter w = new java.io.FileWriter(new File(dir, "proot-probe.log"), false);
            w.write(log.toString());
            w.close();
        } catch (Exception ignored) {
        }
        Log.i(TAG, "proot probe:\n" + log);
    }

    // ---------------------------------------------------------------- 附加键栏

    /**
     * 底部两行七列，照 Termux 的排法：
     *   ESC  /  -  HOME  ↑  END  PGUP
     *   TAB CTRL ALT  ←   ↓   →  PGDN
     * 手机软键盘没有这些键，不铺出来 vim/nano/top/apt 的确认框全都没法操作。
     * 所有键都不抢焦点，点完软键盘不会收起来。
     */
    private void addExtraKeys() {
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        pad.setBackgroundColor(Color.parseColor("#0d1117"));
        pad.setPadding(dp(2), dp(2), dp(2), dp(4));

        LinearLayout row1 = newKeyRow();
        LinearLayout row2 = newKeyRow();

        addKey(row1, "ESC", "\u001b");
        addKey(row1, "/", "/");
        addKey(row1, "-", "-");
        addKey(row1, "HOME", "\u001b[H");
        addKey(row1, "↑", "\u001b[A");
        addKey(row1, "END", "\u001b[F");
        addKey(row1, "PGUP", "\u001b[5~");

        addKey(row2, "⇤", "\t");
        ctrlKeyBtn = addStickyKey(row2, "CTRL", true);
        altKeyBtn = addStickyKey(row2, "ALT", false);
        addKey(row2, "←", "\u001b[D");
        addKey(row2, "↓", "\u001b[B");
        addKey(row2, "→", "\u001b[C");
        addKey(row2, "PGDN", "\u001b[6~");

        pad.addView(row1, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(34)));
        pad.addView(row2, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(34)));

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(76), Gravity.BOTTOM);
        root.addView(pad, lp);
        keyPad = pad;
    }

    private LinearLayout newKeyRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        return row;
    }

    private TextView addKey(LinearLayout row, String label, String sequence) {
        TextView tv = makeKeyView(label);
        tv.setOnClickListener(v -> {
            if (session != null) session.write(sequence);
            if (terminalView != null) terminalView.requestFocus();
        });
        row.addView(tv);
        return tv;
    }

    private TextView addStickyKey(LinearLayout row, String label, boolean ctrl) {
        TextView tv = makeKeyView(label);
        tv.setOnClickListener(v -> {
            boolean now = ctrl ? !ctrlSticky : !altSticky;
            setSticky(ctrl ? now : ctrlSticky, ctrl ? altSticky : now);
            if (terminalView != null) terminalView.requestFocus();
        });
        row.addView(tv);
        return tv;
    }

    /** 粘滞键按下时高亮，让用户知道「下一个字符会带 Ctrl」。 */
    private void setSticky(boolean ctrl, boolean alt) {
        ctrlSticky = ctrl;
        altSticky = alt;
        paintSticky(ctrlKeyBtn, ctrl);
        paintSticky(altKeyBtn, alt);
    }

    private void paintSticky(TextView tv, boolean on) {
        if (tv == null) return;
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(5));
        bg.setColor(Color.parseColor(on ? "#1f6feb" : "#0d1117"));
        tv.setBackground(bg);
        tv.setTextColor(Color.parseColor(on ? "#ffffff" : "#c9d1d9"));
    }

    private TextView makeKeyView(String label) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        tv.setTypeface(android.graphics.Typeface.MONOSPACE);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(0, 0, 0, 0);
        paintSticky(tv, false);
        // 不能抢焦点，否则点一下软键盘就没了
        tv.setFocusable(false);
        tv.setFocusableInTouchMode(false);
        tv.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        return tv;
    }

    /**
     * Android 11 起 READ_EXTERNAL_STORAGE / READ_MEDIA_* 都只够读媒体文件，
     * 想 ls /sdcard、读写任意文档必须拿 MANAGE_EXTERNAL_STORAGE（设置里叫「所有文件访问」）。
     */
    private boolean hasStoragePermission() {
        if (Build.VERSION.SDK_INT >= 30) {
            return Environment.isExternalStorageManager();
        }
        return ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED
                && ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private boolean needsAllFilesAccess() {
        return Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager();
    }

    /**
     * 没有「所有文件访问」就先问一句。拒绝也照样进终端，只是 /sdcard 里读不了东西，
     * 所以不能拦死。授予后 onResume 自动把会话拉起来。
     */
    private void startSessionOrAskStorage() {
        if (!needsAllFilesAccess()) {
            startSession();
            return;
        }
        if (askedAllFiles) {
            startSession();
            return;
        }
        askedAllFiles = true;
        new AlertDialog.Builder(this)
                .setTitle("允许访问手机文件？")
                .setMessage("Ubuntu 里只有 /sdcard 这一个入口指向手机存储。\n\n"
                        + "Android 11 以后，读写 /sdcard 需要「所有文件访问」权限，"
                        + "系统弹出的照片/音频权限是不够的。\n\n"
                        + "不给也能进终端，但 ls /sdcard 会全是 Permission denied。")
                .setPositiveButton("去开启", (d, w) -> openAllFilesSettings())
                .setNegativeButton("先不用", (d, w) -> startSession())
                .setCancelable(false)
                .show();
    }

    private void openAllFilesSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            } catch (Exception ignored) {
                startSession();
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从「所有文件访问」设置页回来，权限到手就把刚才没起的会话补上
        if (!nativeMode && askedAllFiles && session == null && !installing
                && RootfsManager.isInstalled(this) && !needsAllFilesAccess()) {
            startSessionOrAskStorage();
        }
    }

    /** 首次进入：把状态面板当成「安装页」，点一下就开始释放内置 rootfs。 */
    private void showInstallPanel() {
        if (statusView == null) return;
        statusView.setTextColor(Color.parseColor("#c9d1d9"));
        statusView.setText("还没有 Linux 环境\n\n"
                + "点这里安装 Ubuntu " + RootfsManager.VERSION + "（内置包，约 29MB，装一次就够了）\n\n"
                + "装好之后这个终端里就是真的 Ubuntu + apt 包管理器，\n"
                + "可以 apt install git nano python3 gcc …\n\n"
                + "rootfs 放在应用私有目录，不占系统分区，卸载即清。");
        statusView.setOnClickListener(v -> startInstall());
        bringOverlaysToFront();
    }

    /** 上次装到一半：不是"没装"，而是"装坏了"，必须显式提示，否则用户只会看到一屏 proot 报错。 */
    private void showRepairPanel() {
        if (statusView == null) return;
        statusView.setTextColor(Color.parseColor("#f0883e"));
        statusView.setText("Linux 环境上次没装完\n\n"
                + "解包中途被打断，环境是不完整的，\n"
                + "直接启动会出现 proot error: execve(\"/usr/bin/env\") 之类的报错。\n\n"
                + "点这里修复（已下载的安装包会复用，不用重新下）\n\n"
                + "修复过程会清掉旧的半成品。");
        statusView.setOnClickListener(v -> startInstall());
        bringOverlaysToFront();
    }

    private void startInstall() {
        if (installing || statusView == null) return;
        installing = true;
        statusView.setTextColor(Color.parseColor("#c9d1d9"));
        statusView.setOnClickListener(null);
        installStatus = "准备下载…";
        statusView.setText(installStatus + "\n\n0%");
        if (progressBar != null) {
            progressBar.setProgress(0);
            progressBar.setVisibility(android.view.View.VISIBLE);
        }
        bringOverlaysToFront();

        new Thread(() -> {
            try {
                RootfsManager.install(this, new RootfsManager.Progress() {
                    @Override
                    public void onStatus(String text) {
                        installStatus = text;
                        runOnUiThread(() -> {
                            if (statusView != null) statusView.setText(installStatus);
                        });
                    }

                    @Override
                    public void onPercent(int percent) {
                        runOnUiThread(() -> {
                            if (progressBar != null) {
                                progressBar.setVisibility(android.view.View.VISIBLE);
                                progressBar.setProgress(percent);
                            }
                            if (statusView != null) {
                                statusView.setText(installStatus + "\n\n" + percent + "%");
                            }
                        });
                    }
                });
                runOnUiThread(() -> {
                    installing = false;
                    if (progressBar != null) progressBar.setVisibility(android.view.View.GONE);
                    if (statusView != null) {
                        root.removeView(statusView);
                        statusView = null;
                    }
                    startSessionOrAskStorage();
                });
            } catch (Throwable e) {
                Log.e(TAG, "rootfs install failed", e);
                writeCrashFile(e);
                runOnUiThread(() -> {
                    installing = false;
                    if (progressBar != null) progressBar.setVisibility(android.view.View.GONE);
                    if (statusView != null) {
                        statusView.setTextColor(Color.parseColor("#ff7b72"));
                        statusView.setText("安装失败：" + e + "\n\n点这里重试");
                        statusView.setOnClickListener(v -> startInstall());
                        bringOverlaysToFront();
                    }
                });
            }
        }, "rootfs-install").start();
    }

    /** 实体返回键：和右上角「退出」按钮一样，直接退出终端。 */
    @Override
    public void onBackPressed() {
        if (drawerOpen) {
            closeDrawer();
            return;
        }
        finish();
    }

    // ---------------------------------------------------------------- 多窗口抽屉

    /** 从左边拉出来的会话列表：白底、列出所有窗口、可切换 / 新建 / 关闭。 */
    private void buildDrawer() {
        drawerWidth = Math.min(dp(320),
                Math.round(getResources().getDisplayMetrics().widthPixels * 0.84f));

        drawerScrim = new FrameLayout(this);
        drawerScrim.setBackgroundColor(Color.parseColor("#66000000"));
        drawerScrim.setAlpha(0f);
        drawerScrim.setVisibility(View.GONE);
        drawerScrim.setOnClickListener(v -> closeDrawer());
        root.addView(drawerScrim, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        drawer = new FrameLayout(this);
        drawer.setBackgroundColor(Color.WHITE);
        drawer.setClickable(true);
        drawer.setVisibility(View.GONE);
        drawer.setTranslationX(-drawerWidth);

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(Color.WHITE);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.VERTICAL);
        head.setPadding(dp(20), dp(26), dp(20), dp(12));

        TextView title = new TextView(this);
        title.setText("终端会话");
        title.setTextSize(18f);
        title.setTextColor(Color.parseColor("#111111"));
        title.setTypeface(Typeface.DEFAULT_BOLD);

        drawerSummary = new TextView(this);
        drawerSummary.setTextSize(11f);
        drawerSummary.setTextColor(Color.parseColor("#8a8a8a"));
        drawerSummary.setPadding(0, dp(4), 0, 0);

        head.addView(title);
        head.addView(drawerSummary);
        panel.addView(head, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.WHITE);
        drawerList = new LinearLayout(this);
        drawerList.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(drawerList, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        panel.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        View divider = new View(this);
        divider.setBackgroundColor(Color.parseColor("#ececec"));
        panel.addView(divider, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1)));

        TextView create = new TextView(this);
        create.setText("＋ 新建终端");
        create.setTextSize(15f);
        create.setTextColor(Color.parseColor("#1a73e8"));
        create.setGravity(Gravity.CENTER);
        create.setPadding(0, dp(16), 0, dp(16));
        create.setBackgroundColor(Color.WHITE);
        create.setOnClickListener(v -> {
            closeDrawer();
            spawnSession();
        });
        panel.addView(create, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        drawer.addView(panel, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        root.addView(drawer, new FrameLayout.LayoutParams(
                drawerWidth, FrameLayout.LayoutParams.MATCH_PARENT));

        // 抽屉/遮罩是后加的，会盖住顶部胶囊；把按钮栏提回最上层
        if (topBar != null) {
            topBar.bringToFront();
        }
    }

    private void openDrawer() {
        if (drawer == null) return;
        rebuildDrawerList();
        drawerOpen = true;
        drawer.setVisibility(View.VISIBLE);
        drawerScrim.setVisibility(View.VISIBLE);
        drawer.animate().translationX(0f).setDuration(200).start();
        drawerScrim.animate().alpha(1f).setDuration(200).start();
    }

    private void closeDrawer() {
        if (drawer == null) return;
        drawerOpen = false;
        drawer.animate().translationX(-drawerWidth).setDuration(160)
                .withEndAction(() -> {
                    drawer.setVisibility(View.GONE);
                    drawer.setTranslationX(-drawerWidth);
                }).start();
        drawerScrim.animate().alpha(0f).setDuration(160)
                .withEndAction(() -> {
                    drawerScrim.setVisibility(View.GONE);
                    drawerScrim.setAlpha(0f);
                }).start();
    }

    private void rebuildDrawerList() {
        if (drawerList == null) return;
        drawerList.removeAllViews();
        List<TermSessionService.Entry> entries = TermSessionService.entries();
        String active = TermSessionService.activeId();
        int running = 0;
        for (TermSessionService.Entry entry : entries) {
            if (entry.running()) running++;
        }
        drawerSummary.setText(entries.size() + " 个窗口 · " + running + " 个在跑");

        if (entries.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("还没有窗口");
            empty.setTextSize(13f);
            empty.setTextColor(Color.parseColor("#9a9a9a"));
            empty.setPadding(dp(20), dp(18), dp(20), dp(18));
            drawerList.addView(empty);
            return;
        }
        for (TermSessionService.Entry entry : entries) {
            drawerList.addView(buildDrawerRow(entry, entry.id.equals(active)));
        }
    }

    private View buildDrawerRow(TermSessionService.Entry entry, boolean active) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(20), 0, dp(8), 0);
        row.setMinimumHeight(dp(62));
        row.setBackgroundColor(active ? Color.parseColor("#eef4ff") : Color.WHITE);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setPadding(0, dp(10), 0, dp(10));

        TextView name = new TextView(this);
        name.setText(entry.label);
        name.setTextSize(15f);
        name.setTextColor(Color.parseColor("#1a1a1a"));
        if (active) name.setTypeface(Typeface.DEFAULT_BOLD);

        TextView meta = new TextView(this);
        meta.setTextSize(11f);
        meta.setPadding(0, dp(3), 0, 0);
        if (entry.running()) {
            meta.setText("运行中 · " + formatTime(entry.createdAt));
            meta.setTextColor(Color.parseColor("#2f8f4e"));
        } else {
            meta.setText("已结束 · " + formatTime(entry.createdAt));
            meta.setTextColor(Color.parseColor("#b23b3b"));
        }

        texts.addView(name);
        texts.addView(meta);

        TextView close = new TextView(this);
        close.setText("×");
        close.setTextSize(20f);
        close.setTextColor(Color.parseColor("#9a9a9a"));
        close.setGravity(Gravity.CENTER);
        close.setPadding(dp(14), dp(10), dp(14), dp(10));
        close.setOnClickListener(v -> closeSession(entry.id));

        row.addView(texts, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(close);
        row.setOnClickListener(v -> switchSession(entry.id));
        return row;
    }

    private String formatTime(long millis) {
        return new java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                .format(new java.util.Date(millis));
    }

    private void switchSession(String id) {
        TermSessionService.Entry entry = TermSessionService.find(id);
        if (entry == null) return;
        TermSessionService.setActive(this, id);
        if (session != entry.session) {
            bindSession(entry.session);
        }
        closeDrawer();
    }

    private void closeSession(String id) {
        TermSessionService.Entry entry = TermSessionService.find(id);
        if (entry == null) return;
        boolean wasCurrent = entry.session == session;
        int left = TermSessionService.close(this, id);
        if (wasCurrent) {
            session = null;
            TerminalSession next = TermSessionService.activeSession();
            if (next == null) {
                closeDrawer();
                finish();
                return;
            }
            bindSession(next);
        }
        if (left <= 0) {
            closeDrawer();
            finish();
            return;
        }
        rebuildDrawerList();
    }

    /** 左缘右滑：终端视图会自己吃掉触摸事件，所以在 dispatch 阶段先截一道。 */
    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (drawer != null && !drawerOpen) {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    edgeTracking = ev.getX() <= dp(24);
                    edgeStartX = ev.getX();
                    edgeStartY = ev.getY();
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (edgeTracking) {
                        float dx = ev.getX() - edgeStartX;
                        float dy = ev.getY() - edgeStartY;
                        if (dx > dp(56) && Math.abs(dx) > Math.abs(dy) * 1.4f) {
                            edgeTracking = false;
                            openDrawer();
                        }
                    }
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    edgeTracking = false;
                    break;
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override
    protected void onDestroy() {
        attached = false;
        // 页面只是显示器：退出时把回调摘掉就行，PTY 和 shell 留在 TermSessionService 里继续跑
        if (session != null) {
            TermSessionService.detachClient(session);
        }
        terminalView = null;
        session = null;
        super.onDestroy();
    }

    /** renderer 接受的是 px，这里统一把 dp 换算过去。 */
    private void applyTextSize() {
        int px = Math.max(6, Math.round(textSizeDp * getResources().getDisplayMetrics().density));
        terminalView.setTextSize(px);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && terminalView != null && !terminalView.hasFocus()) {
            terminalView.requestFocus();
        }
    }

    private void showIme() {
        if (terminalView == null) return;
        terminalView.requestFocus();
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm == null) return;
        // 刚拿到焦点那一刻 showSoftInput 经常无效，post 一次更稳
        terminalView.post(() -> imm.showSoftInput(terminalView, InputMethodManager.SHOW_IMPLICIT));
    }

    // ---------------------------------------------------------------- TerminalViewClient

    @Override
    public float onScale(float scale) {
        // TerminalView 每次都会把 mScaleFactor 重置成我们返回的值，
        // 所以这里拿到的是「增量」，得自己累加，够一档再改字号。
        scaleAccum *= scale;
        if (scaleAccum > 1.18f || scaleAccum < 0.85f) {
            int next = Math.round(textSizeDp * scaleAccum);
            next = Math.max(7, Math.min(30, next));
            if (next != textSizeDp) {
                textSizeDp = next;
                applyTextSize();
            }
            scaleAccum = 1f;
        }
        return 1.0f;
    }

    @Override
    public void onSingleTapUp(MotionEvent e) {
        showIme();
    }

    @Override
    public boolean shouldBackButtonBeMappedToEscape() {
        return false;
    }

    @Override
    public boolean shouldEnforceCharBasedInput() {
        return false;
    }

    @Override
    public boolean shouldUseCtrlSpaceWorkaround() {
        return false;
    }

    @Override
    public boolean isTerminalViewSelected() {
        return true;
    }

    @Override
    public void copyModeChanged(boolean copyMode) {
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent e, TerminalSession target) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            finish();
            return true;
        }
        return false;
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent e) {
        return false;
    }

    @Override
    public boolean onLongPress(MotionEvent event) {
        return false;
    }

    @Override
    public boolean readControlKey() {
        return ctrlSticky;
    }

    @Override
    public boolean readAltKey() {
        return altSticky;
    }

    @Override
    public boolean readShiftKey() {
        return false;
    }

    @Override
    public boolean readFnKey() {
        return false;
    }

    @Override
    public boolean onCodePoint(int codePoint, boolean ctrlDown, TerminalSession target) {
        // 粘滞修饰键用完就弹起；字符本身交给 TerminalView 按 ctrlDown 转换，所以这里返回 false
        if (ctrlSticky || altSticky) {
            setSticky(false, false);
        }
        return false;
    }

    @Override
    public void onEmulatorSet() {
        if (terminalView == null) return;
        terminalView.post(() -> {
            if (terminalView != null) {
                terminalView.requestFocus();
                terminalView.onScreenUpdated();
            }
        });
    }

    // ---------------------------------------------------------------- TerminalSessionClient

    @Override
    public void onTextChanged(@NonNull TerminalSession changedSession) {
        // 这个回调可能是 session 后台读线程发来的，必须回 UI 线程，且要等 attach 完成
        if (!attached || terminalView == null) return;
        terminalView.post(terminalView::onScreenUpdated);
    }

    @Override
    public void onTitleChanged(@NonNull TerminalSession changedSession) {
    }

    @Override
    public void onSessionFinished(@NonNull TerminalSession finishedSession) {
        if (terminalView == null) return;
        terminalView.post(terminalView::onScreenUpdated);
    }

    @Override
    public void onCopyTextToClipboard(@NonNull TerminalSession target, String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("terminal", text));
        }
    }

    @Override
    public void onPasteTextFromClipboard(@Nullable TerminalSession target) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null && cm.getPrimaryClip() != null && target != null) {
            CharSequence text = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
            if (text != null) {
                target.write(text.toString());
            }
        }
    }

    @Override
    public void onBell(@NonNull TerminalSession s) {
    }

    @Override
    public void onColorsChanged(@NonNull TerminalSession s) {
        if (terminalView == null) return;
        terminalView.post(terminalView::onScreenUpdated);
    }

    @Override
    public void onTerminalCursorStateChange(boolean state) {
    }

    @Override
    public void setTerminalShellPid(@NonNull TerminalSession s, int pid) {
    }

    @Override
    public Integer getTerminalCursorStyle() {
        return 0;
    }

    @Override
    public void logError(String tag, String message) {
        Log.e(TAG, message);
    }

    @Override
    public void logWarn(String tag, String message) {
        Log.w(TAG, message);
    }

    @Override
    public void logInfo(String tag, String message) {
        Log.i(TAG, message);
    }

    @Override
    public void logDebug(String tag, String message) {
        Log.d(TAG, message);
    }

    @Override
    public void logVerbose(String tag, String message) {
        Log.v(TAG, message);
    }

    @Override
    public void logStackTraceWithMessage(String tag, String message, Exception e) {
        Log.e(TAG, message, e);
    }

    @Override
    public void logStackTrace(String tag, Exception e) {
        Log.e(TAG, "stack trace", e);
    }
}
