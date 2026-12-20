import { useSettings, type Settings } from '../settings.js'

/** 第三方接口未填模型时的默认值：多数 OpenAI 兼容服务都提供这个别名 */
export const DEFAULT_CUSTOM_MODEL = 'gpt-4o-mini'

export type ChatProvider =
  /** DeepSeek 官方接口（Anthropic 兼容） */
  | { kind: 'deepseek'; apiKey: string }
  /** 任意 OpenAI 兼容接口（/chat/completions） */
  | { kind: 'custom'; baseUrl: string; apiKey: string; model: string }

type SettingsLike = Pick<
  Settings,
  'apiKey' | 'providerMode' | 'customBaseUrl' | 'customApiKey' | 'customModel'
>

/** 去掉末尾斜杠，避免拼出 //chat/completions */
export const normalizeBaseUrl = (value: string) => value.trim().replace(/\/+$/, '')

/** 本机回环地址：本地跑的模型服务（Ollama / vLLM / LM Studio 等）通常不需要 API Key */
export const isLoopbackUrl = (value: string): boolean => {
  try {
    const host = new URL(normalizeBaseUrl(value)).hostname.toLowerCase()
    return (
      host === 'localhost' ||
      host === '::1' ||
      host === '[::1]' ||
      host === '0.0.0.0' ||
      host === '10.0.2.2' ||
      /^127\./.test(host) ||
      host.endsWith('.localhost')
    )
  } catch {
    return false
  }
}

/**
 * 按用户显式选择的接口来源决定本次请求用哪个接口：
 * - custom → 必须已配置第三方地址（密钥或本地回环），模型留空时取默认值，配置不全返回 null；
 * - deepseek → 使用官方 API Key，没填返回 null；
 * 不再根据第三方是否留空来猜，调用方负责引导用户去设置。
 */
export const resolveProvider = (settings: SettingsLike = useSettings.getState()): ChatProvider | null => {
  if (settings.providerMode === 'custom') {
    const baseUrl = normalizeBaseUrl(settings.customBaseUrl)
    const customApiKey = settings.customApiKey?.trim() ?? ''
    if (!baseUrl || (!customApiKey && !isLoopbackUrl(baseUrl))) {
      return null
    }
    // 回环地址的本地模型服务允许不填密钥，请求时用一个占位值
    return {
      kind: 'custom',
      baseUrl,
      apiKey: customApiKey || 'local',
      model: settings.customModel.trim() || DEFAULT_CUSTOM_MODEL,
    }
  }
  const apiKey = settings.apiKey?.trim() ?? ''
  return apiKey ? { kind: 'deepseek', apiKey } : null
}

/** 是否已经配置了可用的接口（DeepSeek 或第三方） */
export const hasProvider = (settings?: SettingsLike) => resolveProvider(settings) !== null

/**
 * 官方服务端联网工具（deepseek_web_search / deepseek_read_url）目前仅 Flash 系列模型支持；
 * Pro 等非 Flash 模型和第三方接口改用客户端 Bing 搜索。
 */
export const supportsOfficialWebTools = (model: string) =>
  /flash/i.test(model)

/**
 * 时间快照消息（latest_reminder）同样只有 Flash 系列支持；
 * Pro 等模型带上它会直接报 latest_reminder message is unavailable。
 */
export const supportsLatestReminder = (model: string) =>
  /flash/i.test(model)

/** 当前是否走第三方接口；附件等没有服务端能力的场景据此降级（Agent 工具调用两条通道都支持） */
export const isCustomProvider = (settings?: SettingsLike) =>
  resolveProvider(settings)?.kind === 'custom'
