import { create } from 'zustand'
import type { TtsVoice } from './api/speech.js'
import { normalizeLocation, type UserLocation } from './location.js'

export type Locale = 'zh-CN' | 'en-US'

/** 主题偏好；默认跟随系统 */
export type ThemePreference = 'light' | 'dark' | 'system'

/** 接口来源：DeepSeek 官方 / 第三方 OpenAI 兼容接口 */
export type ProviderMode = 'deepseek' | 'custom'

/** 思考强度：off 关闭，low→max 预算递增 */
export type ThinkingLevel = 'off' | 'low' | 'medium' | 'high' | 'max'

/** AI 执行命令时使用的终端环境：Ubuntu proot / Android 原生 shell */
export type TerminalEnv = 'ubuntu' | 'android'

/** AI 终端设置：固定用某一种，或 both 混用让 AI 自己按需挑 */
export type AiTerminalEnv = TerminalEnv | 'both'

export const THINKING_LEVELS: ThinkingLevel[] = ['off', 'low', 'medium', 'high', 'max']

/** 单轮对话里 Agent 工具调用的默认上限与合法范围 */
export const MAX_TOOL_CALLS_DEFAULT = 20
export const MAX_TOOL_CALLS_MIN = 1
export const MAX_TOOL_CALLS_MAX = 999

/** proot 挂载指令模板的默认值：空串表示按设备自动探测（内置那几套参数） */
export const PROOT_ARGS_DEFAULT = ''

/** 传给服务端的思考预算；off 时不发 budget_tokens */
export const thinkingBudget = (level: ThinkingLevel): number | null => THINKING_BUDGETS[level]

/** DeepSeek 官方接口默认模型：同时支持深度思考与图片输入 */
export const DEFAULT_DEEPSEEK_MODEL = 'deepseek-flash'

/** 本机设置，存 localStorage：API Key、官方模型、语言、主题、位置、朗读音色、思考强度、Agent 与联网搜索开关、侧边栏收起状态 */
export type Settings = {
  apiKey: string | null
  /** DeepSeek 官方接口选用的模型，空时回退 DEFAULT_DEEPSEEK_MODEL */
  deepseekModel: string
  /** 当前选择的接口来源；显式选择，不再根据第三方配置是否留空来猜 */
  providerMode: ProviderMode
  /** 提示词注入：用户自定义文本，发请求时拼进 system */
  systemPromptInject: string
  /** 第三方 OpenAI 兼容接口配置 */
  customBaseUrl: string
  customApiKey: string | null
  customModel: string
  locale: Locale
  themePreference: ThemePreference
  location: UserLocation | null
  ttsVoice: TtsVoice
  thinking: boolean
  thinkingLevel: ThinkingLevel
  /** Agent 模式：聊天时允许模型调用本机终端执行命令 */
  agent: boolean
  /** AI 终端环境：ubuntu 走 proot，android 走 /system/bin/sh，both 由 AI 每次自选 */
  aiTerminalEnv: AiTerminalEnv
  /** 启用 su：终端与 Agent 以 root 身份运行；默认关闭，需原生侧 root 通讯桥支撑 */
  suEnabled: boolean
  /** 单轮对话内 Agent 工具调用的最大次数上限：整数，1–999，默认 20 */
  maxToolCalls: number
  /** proot 挂载指令原文（终端管理里直接编辑）；空串表示使用内置自动探测 */
  prootArgs: string
  search: boolean
  siderCollapsed: boolean
}

const KEYS = {
  apiKey: 'chat-demo:api-key',
  deepseekModel: 'chat-demo:deepseek-model',
  providerMode: 'chat-demo:provider-mode',
  systemPromptInject: 'chat-demo:system-prompt-inject',
  customBaseUrl: 'chat-demo:custom-base-url',
  customApiKey: 'chat-demo:custom-api-key',
  customModel: 'chat-demo:custom-model',
  locale: 'chat-demo:locale',
  location: 'chat-demo:location',
  themePreference: 'chat-demo:theme-preference',
  ttsVoice: 'chat-demo:tts-voice',
  thinking: 'chat-demo:thinking',
  thinkingLevel: 'chat-demo:thinking-level',
  agent: 'chat-demo:agent',
  aiTerminalEnv: 'chat-demo:ai-terminal-env',
  suEnabled: 'chat-demo:su-enabled',
  maxToolCalls: 'chat-demo:max-tool-calls',
  prootArgs: 'chat-demo:proot-args',
  search: 'chat-demo:search',
  siderCollapsed: 'chat-demo:sider-collapsed',
} as const

const read = (key: string) => {
  try {
    return localStorage.getItem(key)
  } catch {
    return null
  }
}

const write = (key: string, value: string | null) => {
  try {
    if (value === null) {
      localStorage.removeItem(key)
    } else {
      localStorage.setItem(key, value)
    }
  } catch {
    // 存储不可用时只在内存中生效
  }
}

/** 位置选择模式跟随浏览器语言，与应用内选择的界面语言无关。 */
export const isChineseBrowser = (): boolean =>
  (typeof navigator === 'undefined' ? 'zh' : navigator.language).toLowerCase().startsWith('zh')

const initialLocale = (): Locale => {
  const saved = read(KEYS.locale)
  if (saved === 'zh-CN' || saved === 'en-US') {
    return saved
  }
  return isChineseBrowser() ? 'zh-CN' : 'en-US'
}

const initialLocation = (): UserLocation | null => {
  try {
    const location = normalizeLocation(JSON.parse(read(KEYS.location) ?? 'null'))
    if (!location) {
      return null
    }
    return isChineseBrowser()
      ? location.region === 'CN' && location.province
        ? location
        : null
      : { region: location.region }
  } catch {
    return null
  }
}

/** 未保存过时跟随系统 */
const initialThemePreference = (): ThemePreference => {
  const saved = read(KEYS.themePreference)
  return saved === 'light' || saved === 'dark' ? saved : 'system'
}

/** 未保存过时使用服务端默认音色 stella（海星） */
const initialTtsVoice = (): TtsVoice => (read(KEYS.ttsVoice) === 'tide' ? 'tide' : 'stella')

/** 未保存过时兼容旧逻辑：第三方地址与密钥都填了就当第三方，否则官方 */
const initialProviderMode = (): ProviderMode => {
  const saved = read(KEYS.providerMode)
  if (saved === 'deepseek' || saved === 'custom') {
    return saved
  }
  const baseUrl = (read(KEYS.customBaseUrl) ?? '').trim()
  const key = (read(KEYS.customApiKey) ?? '').trim()
  return baseUrl && key ? 'custom' : 'deepseek'
}

/** 工具调用上限：存坏了或越界都回落到默认值 */
const initialMaxToolCalls = (): number => {
  const saved = Number(read(KEYS.maxToolCalls))
  if (!Number.isFinite(saved) || Math.floor(saved) !== saved) {
    return MAX_TOOL_CALLS_DEFAULT
  }
  if (saved < MAX_TOOL_CALLS_MIN || saved > MAX_TOOL_CALLS_MAX) {
    return MAX_TOOL_CALLS_DEFAULT
  }
  return saved
}

/** 老版本只存了布尔开关，升级后按 true→high 迁移 */
const initialThinkingLevel = (): ThinkingLevel => {
  const saved = read(KEYS.thinkingLevel)
  if (saved && (THINKING_LEVELS as string[]).includes(saved)) {
    return saved as ThinkingLevel
  }
  return read(KEYS.thinking) === 'true' ? 'high' : 'off'
}

export const useSettings = create<Settings>(() => ({
  apiKey: read(KEYS.apiKey),
  deepseekModel: read(KEYS.deepseekModel) ?? DEFAULT_DEEPSEEK_MODEL,
  providerMode: initialProviderMode(),
  systemPromptInject: read(KEYS.systemPromptInject) ?? '',
  customBaseUrl: read(KEYS.customBaseUrl) ?? '',
  customApiKey: read(KEYS.customApiKey),
  customModel: read(KEYS.customModel) ?? '',
  locale: initialLocale(),
  location: initialLocation(),
  themePreference: initialThemePreference(),
  ttsVoice: initialTtsVoice(),
  thinkingLevel: initialThinkingLevel(),
  thinking: initialThinkingLevel() !== 'off',
  agent: read(KEYS.agent) === 'true',
  aiTerminalEnv: (() => {
    const saved = read(KEYS.aiTerminalEnv)
    return saved === 'android' || saved === 'both' ? saved : 'ubuntu'
  })(),
  suEnabled: read(KEYS.suEnabled) === 'true',
  maxToolCalls: initialMaxToolCalls(),
  prootArgs: read(KEYS.prootArgs) ?? PROOT_ARGS_DEFAULT,
  search: read(KEYS.search) === 'true',
  siderCollapsed: read(KEYS.siderCollapsed) === 'true',
}))

export const setLocale = (locale: Locale) => {
  write(KEYS.locale, locale)
  useSettings.setState({ locale })
}

export const setLocation = (value: UserLocation | null) => {
  const location = normalizeLocation(value)
  write(KEYS.location, location ? JSON.stringify(location) : null)
  useSettings.setState({ location })
}

export const setThemePreference = (themePreference: ThemePreference) => {
  write(KEYS.themePreference, themePreference)
  useSettings.setState({ themePreference })
}

export const setTtsVoice = (ttsVoice: TtsVoice) => {
  write(KEYS.ttsVoice, ttsVoice)
  useSettings.setState({ ttsVoice })
}

export const setApiKey = (apiKey: string | null) => {
  write(KEYS.apiKey, apiKey)
  useSettings.setState({ apiKey })
}

/** 选择 DeepSeek 官方接口使用的模型 */
export const setDeepSeekModel = (deepseekModel: string) => {
  const next = deepseekModel.trim() || DEFAULT_DEEPSEEK_MODEL
  write(KEYS.deepseekModel, next)
  useSettings.setState({ deepseekModel: next })
}

export type CustomEndpoint = { baseUrl: string; apiKey: string | null; model: string }

/** 保存第三方接口的三项配置；留空即视为不使用 */
export const setProviderMode = (providerMode: ProviderMode) => {
  write(KEYS.providerMode, providerMode)
  useSettings.setState({ providerMode })
}

export const setSystemPromptInject = (systemPromptInject: string) => {
  write(KEYS.systemPromptInject, systemPromptInject)
  useSettings.setState({ systemPromptInject })
}

export const setCustomEndpoint = ({
  baseUrl,
  apiKey,
  model,
}: { baseUrl?: string; apiKey?: string | null; model?: string }) => {
  const next = {
    customBaseUrl: baseUrl ?? useSettings.getState().customBaseUrl,
    customApiKey: apiKey === undefined ? useSettings.getState().customApiKey : apiKey,
    customModel: model ?? useSettings.getState().customModel,
  }
  write(KEYS.customBaseUrl, next.customBaseUrl)
  write(KEYS.customApiKey, next.customApiKey)
  write(KEYS.customModel, next.customModel)
  useSettings.setState(next)
}

/** 各档思考强度的预算；off 时不发 thinking 也不发预算 */
export const THINKING_BUDGETS: Record<ThinkingLevel, number | null> = {
  off: null,
  low: 1024,
  medium: 2048,
  high: 4096,
  max: 16384,
}

/** 兼容旧调用：布尔开关等价于 off / high */
export const setThinking = (thinking: boolean) => {
  setThinkingLevel(thinking ? 'high' : 'off')
}

export const setThinkingLevel = (thinkingLevel: ThinkingLevel) => {
  write(KEYS.thinkingLevel, thinkingLevel)
  write(KEYS.thinking, String(thinkingLevel !== 'off'))
  useSettings.setState({ thinkingLevel, thinking: thinkingLevel !== 'off' })
}

export const setAiTerminalEnv = (aiTerminalEnv: AiTerminalEnv) => {
  write(KEYS.aiTerminalEnv, aiTerminalEnv)
  useSettings.setState({ aiTerminalEnv })
}

export const setAgent = (agent: boolean) => {
  write(KEYS.agent, String(agent))
  useSettings.setState({ agent })
}

/** 只改本地偏好；原生开关由 rootBridge.ts 的 applyRootBridgeEnabled 同步 */
export const setSuEnabled = (suEnabled: boolean) => {
  write(KEYS.suEnabled, String(suEnabled))
  useSettings.setState({ suEnabled })
}

/** 工具调用上限：非整数/越界直接夹到合法范围，别把脏值写进存储 */
export const setMaxToolCalls = (value: number) => {
  const rounded = Number.isFinite(value) ? Math.floor(value) : MAX_TOOL_CALLS_DEFAULT
  const clamped = Math.min(MAX_TOOL_CALLS_MAX, Math.max(MAX_TOOL_CALLS_MIN, rounded))
  write(KEYS.maxToolCalls, String(clamped))
  useSettings.setState({ maxToolCalls: clamped })
  return clamped
}

/** proot 挂载指令原文：全空白视为「跟随内置自动探测」，否则原样保存（保留换行与缩进） */
export const setProotArgs = (prootArgs: string) => {
  const next = prootArgs.trim() === '' ? PROOT_ARGS_DEFAULT : prootArgs
  write(KEYS.prootArgs, next === PROOT_ARGS_DEFAULT ? null : next)
  useSettings.setState({ prootArgs: next })
  return next
}

export const setSearch = (search: boolean) => {
  write(KEYS.search, String(search))
  useSettings.setState({ search })
}

export const setSiderCollapsed = (siderCollapsed: boolean) => {
  write(KEYS.siderCollapsed, String(siderCollapsed))
  useSettings.setState({ siderCollapsed })
}
