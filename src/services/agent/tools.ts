import type { CustomToolDef } from '../api/types.js'
import { bingSearch, fetchWebPage } from '../search/bing.js'
import { executeShell } from './shell.js'
import { useSettings } from '../settings.js'
import type { AgentToolOutcome, AgentToolCall, ToolRunner } from './types.js'

/**
 * Agent 的工具注册表。
 * 新增工具时：在这里加 CustomToolDef + runTool 的分支即可，循环层不需要改动。
 */

export const EXECUTE_SHELL_TOOL: CustomToolDef = {
  name: 'execute_shell',
  description: [
    '在本机执行一条 shell 命令并返回输出。',
    '适合查看文件、运行构建、跑脚本；命令必须有明确目的，禁止执行删除根目录、格式化磁盘等破坏性操作。',
    '输出过长会被截断，请用 head/tail/grep 收窄范围。',
  ].join(''),
  input_schema: {
    type: 'object',
    properties: {
      command: { type: 'string', description: '要执行的完整命令，例如 ls -la 或 python3 -c "print(1)"' },
      cwd: { type: 'string', description: '执行目录，缺省由执行端决定' },
      timeout_ms: { type: 'number', description: '超时毫秒数，缺省 30000，上限 120000' },
      environment: {
        type: 'string',
        enum: ['ubuntu', 'android'],
        description:
          '执行环境：ubuntu 为 proot 挂载的 Ubuntu，android 为 Android 原生 /system/bin/sh。混用模式下每次必须指定；固定模式可省略。',
      },
    },
    required: ['command'],
  },
}

export const AGENT_TOOLS: CustomToolDef[] = [EXECUTE_SHELL_TOOL]

/** 非官方联网：Pro 和第三方接口不走服务端联网工具，改由客户端调用 Bing 搜索 */
export const BING_SEARCH_TOOL: CustomToolDef = {
  name: 'bing_search',
  description:
    'Web search. Use when the user asks about real-time info, news, weather, recent events, or facts you are not sure about. Do not use for casual chat or roleplay. Returns title + snippet + link. If the snippet is not enough, use fetch_url to open the link.',
  input_schema: {
    type: 'object',
    properties: {
      query: { type: 'string', description: "Search keywords, concise, e.g. 'Beijing weather today'" },
    },
    required: ['query'],
  },
}

export const FETCH_URL_TOOL: CustomToolDef = {
  name: 'fetch_url',
  description:
    'Open a web page and extract the main text. Use when the search snippet is not enough, when detailed content is needed, or when the user explicitly asks to open a link. Note: some pages (JS-rendered or anti-scraping) may fail.',
  input_schema: {
    type: 'object',
    properties: {
      url: { type: 'string', description: 'Full URL to open, starting with http:// or https://' },
    },
    required: ['url'],
  },
}

/** 非官方联网工具集（bing_search / fetch_url） */
export const SEARCH_TOOLS: CustomToolDef[] = [BING_SEARCH_TOOL, FETCH_URL_TOOL]

const readStringField = (input: unknown, field: string): string => {
  if (!isRecord(input)) {
    throw new Error('入参必须是对象')
  }
  const value = input[field]
  if (typeof value !== 'string' || !value.trim()) {
    throw new Error(`缺少 ${field}`)
  }
  return value.trim()
}

const runWebTool = async (
  call: AgentToolCall,
  field: 'query' | 'url',
  run: (value: string, signal: AbortSignal) => Promise<string>,
  signal: AbortSignal
): Promise<AgentToolOutcome> => {
  const startedAt = performance.now()
  let value: string
  try {
    value = readStringField(call.input, field)
  } catch (error) {
    return {
      content: `工具入参有误：${error instanceof Error ? error.message : String(error)}`,
      isError: true,
      durationMs: Math.round(performance.now() - startedAt),
    }
  }
  if (signal.aborted) {
    return { content: '工具调用已中止', isError: true, durationMs: 0 }
  }
  try {
    const content = await run(value, signal)
    return {
      content,
      isError: false,
      durationMs: Math.round(performance.now() - startedAt),
    }
  } catch (error) {
    if (error instanceof Error && error.name === 'AbortError') {
      return { content: '工具调用已中止', isError: true, durationMs: 0 }
    }
    return {
      content: `执行异常：${error instanceof Error ? error.message : String(error)}`,
      isError: true,
      durationMs: Math.round(performance.now() - startedAt),
    }
  }
}

const MAX_COMMAND_LENGTH = 2_000
const MAX_TIMEOUT = 120_000
const DEFAULT_TIMEOUT = 30_000

type ShellInput = {
  command: string
  cwd?: string
  timeoutMs?: number
  environment?: 'ubuntu' | 'android'
}

const isRecord = (value: unknown): value is Record<string, unknown> =>
  typeof value === 'object' && value !== null && !Array.isArray(value)

/** 入参来自模型生成的 JSON，一律当不可信数据处理 */
const readShellInput = (input: unknown): ShellInput => {
  if (!isRecord(input)) {
    throw new Error('入参必须是对象')
  }
  const { command, cwd, timeout_ms: timeout, environment } = input
  if (typeof command !== 'string' || !command.trim()) {
    throw new Error('缺少 command')
  }
  if (command.length > MAX_COMMAND_LENGTH) {
    throw new Error(`command 超过 ${MAX_COMMAND_LENGTH} 字符`)
  }
  if (environment !== undefined && environment !== 'ubuntu' && environment !== 'android') {
    throw new Error('environment 只能是 ubuntu 或 android')
  }
  return {
    command: command.trim(),
    cwd: typeof cwd === 'string' && cwd.trim() ? cwd.trim() : undefined,
    timeoutMs:
      typeof timeout === 'number' && Number.isFinite(timeout) && timeout > 0
        ? Math.min(Math.round(timeout), MAX_TIMEOUT)
        : DEFAULT_TIMEOUT,
    environment: environment as 'ubuntu' | 'android' | undefined,
  }
}

/** 界面展示用的完整结果：先给元信息，再给输出，方便用户查看 */
const formatOutcome = (result: Awaited<ReturnType<typeof executeShell>>) =>
  [
    `exitCode: ${result.exitCode}${result.mock ? '（模拟执行，非真机结果）' : ''}`,
    `cwd: ${result.cwd}`,
    `durationMs: ${result.durationMs}`,
    '--- stdout ---',
    result.stdout || '(empty)',
    ...(result.stderr ? ['--- stderr ---', result.stderr] : []),
  ].join('\n')

/** 回传给模型的 shell 结果上限：长输出截成头 + 尾，避免每轮工具往返都把大段日志算进 token */
const MODEL_SHELL_MAX_CHARS = 3000
const ANSI_ESCAPE = /\u001b\[[0-?]*[ -/]*[@-~]/g

const compactForModel = (text: string, limit = MODEL_SHELL_MAX_CHARS) => {
  const cleaned = text
    .replace(ANSI_ESCAPE, '')
    .replace(/\r\n/g, '\n')
    .replace(/\n{3,}/g, '\n\n')
    .trim()
  if (cleaned.length <= limit) {
    return cleaned
  }
  const headLength = Math.floor(limit * 0.65)
  const tailLength = Math.floor(limit * 0.3)
  const head = cleaned.slice(0, headLength)
  const tail = cleaned.slice(-tailLength)
  const omitted = cleaned.length - head.length - tail.length
  return `${head}\n…（中间省略 ${omitted} 字符；需要细节请用 head/tail/grep 收窄输出）\n${tail}`
}

/** 模型侧只要 exitCode + cwd + 输出，durationMs 留给界面 */
const formatOutcomeForModel = (result: Awaited<ReturnType<typeof executeShell>>) =>
  compactForModel(
    [
      `exitCode: ${result.exitCode}${result.mock ? '（模拟执行，非真机结果）' : ''}`,
      `cwd: ${result.cwd}`,
      '--- stdout ---',
      result.stdout || '(empty)',
      ...(result.stderr ? ['--- stderr ---', result.stderr] : []),
    ].join('\n')
  )

const runExecuteShell = async (
  call: AgentToolCall,
  signal: AbortSignal
): Promise<AgentToolOutcome> => {
  const startedAt = performance.now()
  let input: ShellInput
  try {
    input = readShellInput(call.input)
  } catch (error) {
    return {
      content: `工具入参有误：${error instanceof Error ? error.message : String(error)}`,
      isError: true,
      durationMs: Math.round(performance.now() - startedAt),
    }
  }
  if (signal.aborted) {
    return { content: '工具调用已中止', isError: true, durationMs: 0 }
  }
  try {
    const mode = useSettings.getState().aiTerminalEnv
    // 混用模式：听模型这次自己挑的；固定模式：强制用设置里的环境，避免它乱选
    const environment = mode === 'both' ? (input.environment ?? 'ubuntu') : mode
    const result = await executeShell({ ...input, environment }, { signal })
    return {
      content: formatOutcome(result),
      modelContent: formatOutcomeForModel(result),
      // 非零退出码交给模型自行决策，不当成调用失败
      isError: false,
      durationMs: result.durationMs,
    }
  } catch (error) {
    if (error instanceof Error && error.name === 'AbortError') {
      return { content: '工具调用已中止', isError: true, durationMs: 0 }
    }
    return {
      content: `执行异常：${error instanceof Error ? error.message : String(error)}`,
      isError: true,
      durationMs: Math.round(performance.now() - startedAt),
    }
  }
}

/** 默认工具执行器：只认注册表里的工具，未注册的一律报错回填 */
export const runTool: ToolRunner = async (call, { signal }) => {
  switch (call.name) {
    case EXECUTE_SHELL_TOOL.name:
      return runExecuteShell(call, signal)
    case BING_SEARCH_TOOL.name:
      return runWebTool(call, 'query', bingSearch, signal)
    case FETCH_URL_TOOL.name:
      return runWebTool(call, 'url', fetchWebPage, signal)
    default:
      return { content: `未知工具：${call.name}`, isError: true, durationMs: 0 }
  }
}
