import type {
  ContentBlockDelta,
  MessageStreamEvent,
  MessageUsage,
  OutputBlockStart,
  TextCitation,
} from './types.js'

const isRecord = (value: unknown): value is Record<string, unknown> =>
  value !== null && typeof value === 'object' && !Array.isArray(value)

const isString = (value: unknown): value is string => typeof value === 'string'
const isOptionalString = (value: unknown) => value === undefined || isString(value)
const isNullableString = (value: unknown) => value == null || isString(value)
const isIndex = (value: unknown) => Number.isSafeInteger(value) && (value as number) >= 0

const isCitation = (value: unknown): value is TextCitation =>
  isRecord(value) &&
  value.type === 'web_search_result_location' &&
  isString(value.url) &&
  isNullableString(value.title)

/** 只检查消费内容所需的字段，签名及服务端附带的信息保持原样。 */
const readBlock = (value: unknown): OutputBlockStart | null => {
  if (!isRecord(value)) {
    return null
  }
  switch (value.type) {
    case 'text':
      if (!isString(value.text)) {
        return null
      }
      return {
        ...value,
        type: 'text',
        text: value.text,
        ...(value.citations === undefined
          ? {}
          : {
              citations: Array.isArray(value.citations) ? value.citations.filter(isCitation) : [],
            }),
      }
    case 'thinking':
      if (!isString(value.thinking)) {
        return null
      }
      return {
        ...value,
        signature: isOptionalString(value.signature) ? value.signature : undefined,
      } as OutputBlockStart
    case 'server_tool_use': {
      const input = value.input
      if (
        !isString(value.id) ||
        !['search', 'deep_search', 'read_link', 'image_search', 'deep_image_search'].includes(
          value.kind as string
        ) ||
        !['deepseek_web_search', 'deepseek_read_url'].includes(value.name as string) ||
        !isRecord(input)
      ) {
        return null
      }
      switch (input.action) {
        case 'search':
          if (!Array.isArray(input.queries) || !input.queries.every(isString)) {
            return null
          }
          break
        case 'open_page':
        case 'read_link':
          if (!isString(input.url)) {
            return null
          }
          break
        case 'find_in_page':
          if (!isString(input.url) || !isString(input.pattern)) {
            return null
          }
          break
        default:
          return null
      }
      break
    }
    case 'web_search_tool_result':
      if (
        !isString(value.tool_use_id) ||
        !['search', 'deep_search', 'image_search', 'deep_image_search'].includes(
          value.kind as string
        ) ||
        !Array.isArray(value.content)
      ) {
        return null
      }
      return {
        ...value,
        content: value.content.filter((item) => {
          if (!isRecord(item)) {
            return false
          }
          if (item.type === 'web_search_tool_result_error') {
            return isString(item.error_code)
          }
          return (
            item.type === 'web_search_result' &&
            isString(item.url) &&
            isString(item.title) &&
            isNullableString(item.snippet) &&
            isNullableString(item.site_name) &&
            isNullableString(item.site_icon) &&
            isNullableString(item.page_age)
          )
        }),
      } as OutputBlockStart
    case 'web_fetch_tool_result': {
      const content = value.content
      if (
        !isString(value.tool_use_id) ||
        !['read_link', 'deep_search'].includes(value.kind as string) ||
        !isRecord(content)
      ) {
        return null
      }
      if (content.type === 'web_fetch_tool_result_error') {
        if (!isString(content.error_code)) {
          return null
        }
      } else if (
        content.type !== 'web_fetch_result' ||
        !isString(content.url) ||
        !isRecord(content.content) ||
        !isNullableString(content.content.title) ||
        !isNullableString(content.published_at)
      ) {
        return null
      }
      return {
        ...value,
        signature: isOptionalString(value.signature) ? value.signature : undefined,
      } as OutputBlockStart
    }
    case 'tool_use':
      // 客户端工具调用：input 在 content_block_start 时通常为 {}，
      // 完整入参靠后续 input_json_delta 拼接，这里只校验块本身的骨架。
      return isString(value.id) && isString(value.name)
        ? {
            type: 'tool_use',
            id: value.id,
            name: value.name,
            input: isRecord(value.input) ? value.input : {},
          }
        : null
    default:
      return null
  }
  return value as OutputBlockStart
}

const readDelta = (value: unknown): ContentBlockDelta | null => {
  if (!isRecord(value)) {
    return null
  }
  switch (value.type) {
    case 'text_delta':
      return isString(value.text) ? (value as ContentBlockDelta) : null
    case 'thinking_delta':
      return isString(value.thinking) ? (value as ContentBlockDelta) : null
    case 'signature_delta':
      return isString(value.signature) ? (value as ContentBlockDelta) : null
    case 'citations_delta':
      return isCitation(value.citation) ? (value as ContentBlockDelta) : null
    case 'input_json_delta':
      // 工具入参分片，可能是不完整的 JSON 前缀，只能原样累积，不能在此解析。
      return isString(value.partial_json) ? (value as ContentBlockDelta) : null
    default:
      return null
  }
}

const USAGE_KEYS = [
  'input_tokens',
  'cache_creation_input_tokens',
  'cache_read_input_tokens',
  'output_tokens',
] as const

/**
 * 用量宽容读取：官方 message_delta 只回 output_tokens，不少中转更省，四个字段给不全。
 * 只要有一个合法数字就收下，缺的补 0——否则整条用量会被当成无效丢掉，界面就永远显示不出 token。
 */
const readUsage = (value: unknown): MessageUsage | null => {
  if (!isRecord(value)) {
    return null
  }
  const usage: MessageUsage = {
    input_tokens: 0,
    cache_creation_input_tokens: 0,
    cache_read_input_tokens: 0,
    output_tokens: 0,
  }
  let seen = false
  for (const key of USAGE_KEYS) {
    const raw = value[key]
    if (typeof raw === 'number' && Number.isFinite(raw) && raw >= 0) {
      usage[key] = raw
      seen = true
    }
  }
  const toolUse = value.server_tool_use
  if (isRecord(toolUse)) {
    const web = toolUse.web_search_requests
    const tool = toolUse.tool_search
    if (typeof web === 'number' && typeof tool === 'number') {
      usage.server_tool_use = { web_search_requests: web, tool_search: tool }
    }
  }
  return seen ? usage : null
}

/** 未识别或无法安全消费的事件静默丢弃，不影响后续有效内容与正常结束。 */
export const readMessageEvent = (value: unknown): MessageStreamEvent | null => {
  if (!isRecord(value)) {
    return null
  }
  switch (value.type) {
    case 'message_start':
      if (!isRecord(value.message)) {
        return null
      }
      return {
        ...value,
        message: {
          ...value.message,
          usage: readUsage(value.message.usage) ?? undefined,
        },
      } as MessageStreamEvent
    case 'content_block_start': {
      const block = readBlock(value.content_block)
      return isIndex(value.index) && block
        ? { type: 'content_block_start', index: value.index as number, content_block: block }
        : null
    }
    case 'content_block_delta': {
      const delta = readDelta(value.delta)
      return isIndex(value.index) && delta
        ? { type: 'content_block_delta', index: value.index as number, delta }
        : null
    }
    case 'content_block_stop':
      if (!isIndex(value.index)) {
        return null
      }
      break
    case 'message_delta':
      if (
        !isRecord(value.delta) ||
        !['end_turn', 'max_tokens', 'tool_use', 'refusal'].includes(
          value.delta.stop_reason as string
        )
      ) {
        return null
      }
      return {
        ...value,
        delta: {
          ...value.delta,
          title: isOptionalString(value.delta.title) ? value.delta.title : undefined,
        },
        usage: readUsage(value.usage) ?? undefined,
      } as MessageStreamEvent
    case 'message_stop':
      break
    default:
      return null
  }
  return value as MessageStreamEvent
}
