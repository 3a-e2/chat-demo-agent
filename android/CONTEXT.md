# Android 工程说明（v2.4.0）

## 定位
Android 应用 `com.deepseek.web`：Capacitor 壳承载 chat-demo 网页界面，并内置 Ubuntu（proot）终端、Android 原生终端，向网页层提供终端 / Shell / Root / 导出插件。

- 版本：versionName `2.4.0`（versionCode `19`），minSdk `24`，compileSdk / targetSdk `36`（见 `android/variables.gradle`）
- 工程根：`android/`

## 技术栈
- 壳：Capacitor（`BridgeActivity`）、appcompat、core-splashscreen。
- 终端渲染：源码引入 Termux 的 `terminal-emulator` + `terminal-view`（不引 termux-shared）。
- Linux 层：proot，原生库在 `nativeLibraryDir`。另有 LD_PRELOAD 垫片：`libnostatx.so`（让 statx 返回 ENOSYS，逼 glibc 退回 proot 能翻译的 newfstatat）和 `libgrfix.so`（getgrgid 垫片，消掉未知 gid 报错），按 ABI 放在 `assets/nostatx`、`assets/preload`。
- rootfs：Ubuntu base `24.04.5`，整包内置在 APK 的 `assets/ubuntu-rootfs.bin`，首次使用时释放并解包到应用私有目录 `filesDir/ubuntu`，全程不联网下载；带 glibc 与 apt。后缀用 `.bin` 是为了避免 aapt 自动解压 `.gz`。
- 不支持 root 的设备也能用（proot 假 root）；检测到 `su` 时可开启 RootBridge 以真实 root 执行。

## 插件（MainActivity 注册）

| 插件 | 文件 | 能力 |
| --- | --- | --- |
| `TermuxTerminal` | `terminal/TermuxTerminalPlugin.java` | `open({ mode })` 打开终端页（`ubuntu` / `android`）；`backup` 把 Ubuntu 环境打包为 tar.gz 保存到 Download；`restore` 从备份恢复；`getProotArgs` / `setProotArgs` 读写 proot 挂载指令原文（`{rootfs}` 占位，空串自动探测）；`fixOwnership` 保留修复（root 下把 rootfs 所有者改回应用 UID）；`factoryReset` 彻底恢复（删除并重新释放内置 rootfs） |
| `ShellExecutor` | `terminal/ShellExecutorPlugin.java` | 供 Agent 执行一次性命令：`execute({ command, cwd?, timeout_ms?, environment? })` → `{ exitCode, stdout, stderr, durationMs, cwd }`。`environment` 取 `ubuntu`（缺省，proot）或 `android`（`/system/bin/sh`）；超时缺省 30s、上限 120s；破坏性命令（`rm -rf /`、`mkfs`、`dd if=` 等）正则拦截；输出运行中即封顶 48KB（头 32KB + 滚动尾 16KB） |
| `RootBridge` | `terminal/RootBridgePlugin.java` | 查询 / 开关 root 桥：`status`、`setEnabled` |
| `ChatExport` | `ChatExportPlugin.java` | `saveToDownloads({ filename, content })` 把聊天 Markdown 写入公共 Download（Android 10+ 走 MediaStore，以下走 File） |

## 文件职责

| 文件 | 职责 |
| --- | --- |
| `MainActivity.java` | Capacitor 入口：注册插件、申请权限、轮询 root 状态、启动应用级保活服务等 |
| `AppKeepAliveService.java` | 应用级保活前台服务：打开 App 即常驻低优先级通知，不依赖终端会话 |
| `terminal/TerminalActivity.java` | 终端页：TerminalView 渲染、状态页 / 进度条、剪贴板、捏合缩放、软键盘处理，按 mode 连接 Ubuntu 或 Android 终端 |
| `terminal/TermSessionService.java` | 前台服务：持有多个终端会话（各自独立的 PTY + proot 进程），页面关闭后会话仍存活，可重新 attach |
| `terminal/RootfsInstallService.java` | 前台服务：首次释放 / 解包 rootfs，通过广播上报进度，切后台不被杀 |
| `terminal/RootfsManager.java` | 从 `assets/ubuntu-rootfs.bin` 释放并解包 Ubuntu rootfs，写入最小配置，准备 proot 参数与 LD_PRELOAD 列表；支持用户自定义 proot 挂载指令（`{rootfs}` 占位，空串走自动探测）与彻底恢复时的重新释放 |
| `terminal/TarGz.java` | 纯 Java 的 tar.gz 解包 / 打包（rootfs 与终端备份共用） |
| `terminal/RootBridge.java` | `su -c` 拉起常驻 root shell，按序号标记切分输出并串行执行命令 |
| `terminal/TermuxTerminalPlugin.java` | 终端页入口、备份 / 恢复、proot 参数读写、保留修复与彻底恢复的 Capacitor 桥；打包 / 恢复过程上报进度 |

## 注意事项（踩过的坑）

- `TerminalRenderer` 只在 `setTextSize()` / `setTypeface()` 里创建，不调用会在 `onSizeChanged → updateSize()` 空指针。
- Android 15 强制 edge-to-edge 会顶掉 `adjustResize`，需要 `WindowCompat.setDecorFitsSystemWindows(true)`。
- 刚拿到焦点时 `showSoftInput` 常失效，要 `post` 一次。
- 捏合缩放：`TerminalView` 每次会重置 scale，必须自己累加（`scaleAccum`）。
- 布局初测行列会偏（4x4），需 `postDelayed(updateSize, 120)`。
- 预加载里混入加载不了的库会让整个 shell 起不来，只把设备 ABI 下存在且可加载的库写进 `LD_PRELOAD`。

## 构建

先构建网页产物（`pnpm build` 输出 `dist/`，`capacitor.config.ts` 的 `webDir` 即 `dist`），再同步并打包：

```sh
cd android && ./gradlew :app:assembleDebug --offline
```

产物：`app/build/outputs/apk/debug/app-debug.apk`。发布版需自行配置签名，签名文件与 keystore 不入库。
