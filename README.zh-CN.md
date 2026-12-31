# chat-demo-agent

[English](README.md) | 简体中文

基于 DeepSeek API 的聊天客户端：网页版是纯静态应用，浏览器直接请求配置的 API 服务，无需自有后端；同时打包为 Android 应用，并内置 Linux 终端。

- [在线体验网页版](https://3a-e2.github.io/chat-demo-agent/)
- 前往 [Releases](https://github.com/3a-e2/chat-demo-agent/releases) 下载 Android APK 与源码压缩包

首次使用时，请在设置中填写 API Key：可以使用 DeepSeek 官方接口，也可以使用兼容 OpenAI 的第三方接口或本地模型。

## 功能

- 多会话、自动标题、重命名与删除；编辑提问、重新生成和切换消息分支。
- 流式回答、深度思考、智能搜索、链接阅读与来源引用；支持停止和符合条件的继续生成。
- 附件上传、粘贴与拖拽，语音输入和回复朗读；移动端录音时输入框首行显示实时频谱。
- Markdown、代码高亮、KaTeX 公式和 Mermaid 图表。
- 简体中文与英文、浅色与深色主题、移动端布局、位置设置、历史导入导出。
- 接口来源切换：DeepSeek 官方接口与第三方 OpenAI 兼容接口二选一，支持本地模型回环地址（免密钥）。
- 编辑历史回复：可修改对话中已有的 AI 回答，后续请求沿用修改后的内容。
- 应用保活：打开应用即常驻低优先级前台通知，不依赖终端模式，划掉任务后进程仍可存活。
- 提示词注入：设置中保存的文本会自动追加到每次请求的 system 提示词，对所有会话和 Agent 生效。
- Agent 模式：可让模型真正执行 Shell 命令，DeepSeek 官方接口、第三方接口与本地模型均支持；最大工具调用次数可在 1–999 之间设置（默认 20），输出只保留头部 32KB 与尾部 16KB，危险命令会被拦截并强制超时结束。
- 工具调用面板：本轮工具调用以折叠区展示，一行一条摘要，点开才显示完整命令与输出；多个调用并行执行，不阻塞正文流式输出。
- 终端管理：提供 Ubuntu（proot）终端和 Android 原生终端；AI 执行命令时可选择 Ubuntu / Android / 混用；proot 挂载指令可直接编辑原文（`{rootfs}` 占位替换，留空恢复自动探测）；Ubuntu 环境可打包为 tar.gz 保存到 Download 目录，也可从备份恢复；环境异常时支持「保留修复」（root 下把 rootfs 文件所有者改回应用 UID）与「彻底恢复」（删除后重新释放内置 rootfs，带二次确认）。

## Android 应用

Android 版本（包名 `com.deepseek.web`，当前版本 2.4.0）使用 Capacitor 壳包裹网页界面，并内置终端：

- 终端渲染基于 Termux 的 `terminal-emulator` / `terminal-view`。
- Ubuntu rootfs 随 APK 打包，首次使用时释放到应用私有目录，支持 `apt`。
- Android 原生终端直接运行 `/system/bin/sh`，工作目录在应用私有目录。
- 本地构建：`cd android && ./gradlew :app:assembleDebug --offline`；架构说明与注意事项见 [android/CONTEXT.md](android/CONTEXT.md)。

## 运行

准备 Node.js 22.12+ 和 pnpm：

```sh
git clone https://github.com/3a-e2/chat-demo-agent.git
cd chat-demo-agent
pnpm install
pnpm dev
```

打开 http://localhost:8090 。

生成静态产物：

```sh
pnpm build
```

产物位于 `dist/`，可部署到静态服务器，也可直接打开 `dist/index.html`。直接打开时，浏览器和 API 服务需允许 `file://` 页面的存储与跨域请求。

## 数据

API Key 和设置保存在浏览器 localStorage，会话及附件原件保存在 IndexedDB，本地数据按浏览器用户配置和站点源（origin）隔离。发送对话、上传附件和使用语音功能时，相应内容会提交给配置的 API 服务。

设置中的历史导入导出使用 ZIP 格式。导入会在确认并校验成功后替换全部本地会话和附件；导出包含会话与本地可用的图片原件，不包含 API Key、设置或非图片附件原件。格式与保留范围见[历史导入导出](src/services/chat/history/README.md)。

设置 → 数据管理 → 删除所有对话，会在确认后清空全部本地会话、附件原件和未发送的草稿，停止正在生成的回复并回到新对话。API Key 和其他设置保留，已上传到 API 服务的文件不受影响。

## 开发

| 命令          | 用途                |
| ------------- | ------------------- |
| `pnpm dev`    | 启动开发服务器      |
| `pnpm build`  | 构建到 `dist/`      |
| `pnpm type`   | TypeScript 类型检查 |
| `pnpm lint`   | oxlint 检查         |
| `pnpm format` | oxfmt 格式化        |

[rspack.config.ts](rspack.config.ts) 默认连接 `https://api.deepseek.com`。`createConfig({ apiOrigin, devServer })` 支持自定义 API 地址和开发服务器代理。

聊天默认使用 `deepseek-flash`，通过 Anthropic 兼容的 Messages / Files API 通信；语音使用 ASR / TTS 接口。请求使用搜索、链接阅读、标题和 `latest_reminder` 等扩展，接入服务需支持相应能力。附件实际支持的格式以服务端校验为准。第三方与本地 OpenAI 兼容接口可用于对话和 Agent 模式，工具循环与 Shell 桥接见 [src/services/agent/README.md](src/services/agent/README.md)。

```text
src/
  app/                 应用布局、主题与全局样式
  components/          聊天、设置、Agent、Markdown 等界面组件
  i18n/                中英文文案
  services/
    agent/             Agent 工具循环与 Shell 执行桥接
    api/               API 请求、SSE 与协议类型
    chat/              会话、消息分支、本地存储与历史导入导出
    markdown/          Markdown 解析、代码高亮与图表
    net/               网络辅助
    search/            智能搜索与链接阅读
    speech/            录音与朗读
  utils/               通用工具
android/               Capacitor Android 工程、终端插件与 Shell 执行器
```

## 许可证

[MIT](LICENSE)。构建会将许可证复制到 `dist/LICENSE`，分发时请一并保留；第三方依赖遵循各自的许可证。

## 致谢

本项目基于 [deepseek-ai/chat-demo](https://github.com/deepseek-ai/chat-demo) 起步，感谢原项目及其贡献者。
