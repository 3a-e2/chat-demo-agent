# Agent 工具层（tool_calls 流式循环）

纯前端 TS，不依赖 UI 与存储；已接入聊天界面，作为 Agent 模式运行（`src/components/agent/`）。DeepSeek 官方接口与第三方 / 本地 OpenAI 兼容接口均可使用；第三方接口也能调用客户端 `bing_search` / `fetch_url` 工具（2.3.2）。

## 文件

| 文件 | 职责 |
| --- | --- |
| `types.ts` | 执行器、工具调用、执行结果等公共类型 |
| `shell.ts` | `executeShell`：有原生桥走真机，否则跑 mock；含危险命令拦截与输出截断 |
| `tools.ts` | 工具注册表（`execute_shell`、`bing_search`、`fetch_url`）、入参校验、结果格式化 |
| `loop.ts` | `runAgent`：多轮「模型 → 工具 → 模型」流式循环 |

## 工具

| 工具 | 说明 |
| --- | --- |
| `execute_shell` | 在本机执行一条 shell 命令。入参 `command`（必填）、`cwd?`、`timeout_ms?`（缺省 30000，上限 120000）、`environment?`（`ubuntu` / `android`）。执行环境由设置项 `aiTerminalEnv` 决定：固定 Ubuntu 或固定 Android 时强制使用该环境；设为混用（`both`）时听模型在 `environment` 里自己挑，缺省 Ubuntu |
| `bing_search` | 客户端 Bing 搜索，返回标题 + 摘要 + 链接。用于不支持服务端联网工具的接口（第三方 / 本地 / Pro） |
| `fetch_url` | 打开网页并提取正文。配合 `bing_search` 使用 |

`AGENT_TOOLS` 只含 `execute_shell`；`SEARCH_TOOLS` 含 `bing_search` 与 `fetch_url`。非零退出码不当成调用失败，交给模型自行判断。

## 用法

```ts
import { runAgent } from '../../services/agent/loop.js'

const abort = new AbortController()
const { messages, stopReason } = await runAgent({
  apiKey,
  system: '你是一个能执行本机命令的助手。',
  messages: [{ role: 'user', content: '看看当前目录有什么，再用 python 打印 Hello Agent' }],
  signal: abort.signal,
  onEvent: (event) => {
    if (event.type === 'text') appendText(event.text)
    if (event.type === 'tool_call') showToolCard(event.call)
    if (event.type === 'tool_result') updateToolCard(event.call.id, event.outcome)
  },
})
```

事件顺序不再固定为「先说完再执行」：`turn_start` 后，`thinking` / `text` / `tool_call` / `tool_result` 会按实际到达顺序穿插，模型一边输出后续正文，shell 一边在后台跑；本轮流结束后发 `turn_end`，等所有工具结果收齐再进入下一轮，最后发 `done`。

`messages` 是完整上下文，含 assistant 的 `tool_use` 与 user 的 `tool_result`，可直接落库；下次追问时把它拼在新提问前面即可。

## 选项

- `model`、`thinking`、`thinkingBudget`：模型与思考设置；开启思考时思考块连同 `signature` 回传。
- `clientTools`：自定义客户端工具，缺省用 `AGENT_TOOLS`。
- `serverTools`：服务端工具声明（官方接口的联网搜索等），与客户端工具共存。
- `stream`：自定义事件流，第三方 / 本地 OpenAI 兼容接口传入；缺省走官方 `streamMessage`。
- `maxTurns`：取设置项「最大工具调用次数」（1–999，默认 20）。

## 循环规则

- 只认 `stop_reason === 'tool_use'` 且本轮确实收到 `tool_use` 块时继续，否则结束。
- `tool_use.input` 由 `input_json_delta` 分片拼成，`content_block_stop` 时立刻 `JSON.parse` 并启动工具，不阻塞后续正文/思考继续流式到达；解析失败按空对象执行并回填错误。
- 第三方 OpenAI 兼容流在工具入参凑成完整 JSON 时立即下发该工具块，所以 `content` 与 `tool_calls` 混在一起时仍能边说话边执行。
- 开启思考时，思考块连同 `signature` 一起回传，保证工具往返连续。
- `maxTurns` 默认 20（设置项可调 1–999），达到上限返回 `stopReason: 'max_turns'`。
- 设置项 `maxToolCalls` 限制单轮工具调用次数；界面将本轮工具调用折叠为一行一条摘要，多个调用并行执行并与正文流式输出同时进行。
- 中止（`signal.aborted`）抛 `name === 'AbortError'` 的错误，不写回 tool_result。
- 同一轮多个工具调用会在各自的块结束时立即启动（并行执行），结果按调用顺序塞进**同一条** user 消息的多个 `tool_result` 块。

## mock 与真机

`executeShell` 自动探测 `globalThis.Capacitor.Plugins.ShellExecutor.execute(request)`：

```
request  = { command, cwd?, timeoutMs?, environment? }
response = { exitCode, stdout, stderr, durationMs?, cwd? }
```

没有原生桥时走 mock：`pwd` / `ls` / `cat` / `echo` / `whoami` / `date` / `uname` / `python3 -c "print(...)"` / `./gradlew`，其余返回 127；`rm -rf /`、`mkfs`、`dd` 之类返回 126 并标记拒绝。结果里的 `mock: true` 会透传到 `tool_result`，提示模型这是模拟结果。

真机侧（`ShellExecutorPlugin`）会再拦截一次危险命令并做强杀超时，运行时只保留输出头尾（头部 32KB + 尾部 16KB），不会因为日志刷屏无限涨内存；前端再按 8000 字符头尾截断，回传模型用精简内容（`modelContent`，上限 3000 字符）。Root 通讯桥同样在命令运行中就把缓冲区封顶，避免超大输出拖死应用。

## 已知边界

- 服务端工具块（`server_tool_use` / `web_search_tool_result`）仍由官方联网流程处理；第三方 / 本地接口改用客户端 `bing_search` / `fetch_url`，两条链路分开。
- 工具入参只按 `input_json_delta` 拼接；在 `content_block_start` 直接下发完整 `input` 的实现暂不兼容。
- 中断后已执行的命令不会回滚。
- 浏览器网页版没有原生桥，`execute_shell` 只能跑 mock；真实执行需 Android 应用。
