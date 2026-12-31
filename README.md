# chat-demo-agent

English | [简体中文](README.zh-CN.md)

A DeepSeek chat client. The web UI is a static app that connects directly to the configured API service without its own backend; it is also packaged as an Android app with a built-in Linux terminal.

- [Try the web app online](https://3a-e2.github.io/chat-demo-agent/)
- Download the Android APK and the source archive from [Releases](https://github.com/3a-e2/chat-demo-agent/releases)

On first launch, fill in your API key in Settings: either the official DeepSeek API or a third-party OpenAI-compatible endpoint.

## Features

- Multiple conversations with automatic titles, renaming, and deletion; edit prompts, regenerate replies, and switch between message branches.
- Streaming replies, deep thinking, smart search, link reading, and source citations; stop generation or continue eligible replies.
- Upload, paste, or drag and drop attachments; use voice input and read replies aloud. A live audio spectrum appears in the first row of the input area while recording on mobile.
- Markdown, syntax highlighting, KaTeX math, and Mermaid diagrams.
- Simplified Chinese and English, light and dark themes, mobile layouts, location settings, and chat history import and export.
- Interface source switching: official DeepSeek API or a third-party OpenAI-compatible endpoint, including local models on loopback addresses (which do not require a key).
- Edit earlier replies: modify an existing assistant answer in the conversation; later requests use the edited content.
- App keep-alive: a low-priority foreground notification stays resident while the app is open, independent of the terminal.
- Prompt injection: text saved in Settings is appended to the system prompt of every request for all conversations and Agent runs.
- Agent mode: the model actually runs shell commands, with the official DeepSeek API and third-party / local endpoints alike; the maximum number of tool calls per turn is configurable from 1 to 999 (default 20), command output keeps only the first 32 KB and last 16 KB, dangerous commands are blocked, and commands are force-stopped on timeout.
- Tool call panel: tool calls in the current turn are shown as a collapsible section with one summary line per call; expand to see the full command and output. Multiple calls run in parallel without blocking streaming text.
- Terminal management: an Ubuntu (proot) terminal and an Android native shell. AI command execution can target Ubuntu, Android, or a mix of both; the raw proot mount arguments are editable (`{rootfs}` is substituted; leave empty to restore auto-detection); the Ubuntu environment can be packed to a `tar.gz` in the Download folder and restored from a backup; recovery offers Keep-repair (re-owns rootfs files to the app UID, requires root) and Full restore (deletes and re-extracts the built-in rootfs, with a second confirmation).

## Android app

The Android build (`com.deepseek.web`, current version 2.4.0) wraps the web UI in a Capacitor shell and adds a terminal:

- Terminal rendering uses Termux `terminal-emulator` / `terminal-view`.
- The Ubuntu rootfs is bundled in the APK and unpacked into app-private storage on first use; `apt` is available.
- The Android native terminal runs `/system/bin/sh` directly with its working directory in app-private storage.
- To build locally: `cd android && ./gradlew :app:assembleDebug --offline`. See [android/CONTEXT.md](android/CONTEXT.md) for architecture notes and caveats.

## Getting started

Install Node.js 22.12+ and pnpm, then run:

```sh
git clone https://github.com/3a-e2/chat-demo-agent.git
cd chat-demo-agent
pnpm install
pnpm dev
```

Open http://localhost:8090.

To build the static site:

```sh
pnpm build
```

The output is written to `dist/`. Deploy it to a static web server or open `dist/index.html` directly. Opening the file directly requires browser support for storage on `file://` pages and an API service that permits their cross-origin requests.

## Data and storage

Your API key and settings are stored in the browser's localStorage. Conversations and original attachments are stored in IndexedDB. Local data is isolated by browser profile and site origin. Sending messages, uploading attachments, and using speech features sends the relevant content to the configured API service.

History import and export in Settings use ZIP archives. After confirmation and successful validation, importing replaces all local conversations and attachments. Exports include conversations and locally available original images, but exclude API keys, settings, and original non-image attachments. See the [history import/export documentation (Chinese)](src/services/chat/history/README.md) for the archive format and preservation details.

Settings → Data → Delete all chats clears all local conversations, original attachments, and unsent drafts after confirmation. It stops ongoing replies and returns to a new chat. Your API key and settings are preserved; files already uploaded to the API service are not deleted.

## Development

| Command       | Description                  |
| ------------- | ---------------------------- |
| `pnpm dev`    | Start the development server |
| `pnpm build`  | Build into `dist/`           |
| `pnpm type`   | Run TypeScript type checks   |
| `pnpm lint`   | Lint with oxlint             |
| `pnpm format` | Format with oxfmt            |

[rspack.config.ts](rspack.config.ts) uses `https://api.deepseek.com` by default. Use `createConfig({ apiOrigin, devServer })` to customize the API origin and development server proxy.

Chat uses `deepseek-flash` by default through Anthropic-compatible Messages / Files APIs. Speech features use ASR / TTS endpoints. Requests include extensions for search, link reading, titles, and `latest_reminder`, so the configured service must support the corresponding capabilities. Supported attachment formats are determined by server-side validation. Third-party and local OpenAI-compatible endpoints are supported for chat and Agent mode; see [src/services/agent/README.md](src/services/agent/README.md) for the tool loop and shell bridge.

```text
src/
  app/                 Application layout, themes, and global styles
  components/          Chat, settings, Agent, Markdown, and other UI components
  i18n/                English and Chinese translations
  services/
    agent/             Agent tool loop and shell execution bridge
    api/               API requests, SSE, and protocol types
    chat/              Conversations, message branches, storage, and history import/export
    markdown/          Markdown parsing, syntax highlighting, and diagrams
    net/               Network helpers
    search/            Smart search and link reading
    speech/            Audio recording and read-aloud playback
  utils/               Shared utilities
android/               Capacitor Android project, terminal plugins, and shell executor
```

## License

[MIT](LICENSE). The build copies the license to `dist/LICENSE`; include it when distributing the app. Third-party dependencies are subject to their own licenses.

## Acknowledgements

This project started from [deepseek-ai/chat-demo](https://github.com/deepseek-ai/chat-demo). Thanks to the original project and its contributors.
