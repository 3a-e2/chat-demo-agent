import { ApiError } from './client.js'
import { readServerSentEvents } from './sse.js'
import { loadFile } from '../chat/db.js'
import type {
  CreateMessageRequest,
  MessageStreamEvent,
  MessageUsage,
  StopReason,
} from './types.js'

/**
 * 第三方 OpenAI 兼容接口（POST {baseUrl}/chat/completions, stream: true）。
 * 只依赖最通用的字段：messages / stream / choices[].delta，思考内容读 reasoning_content。
 * 与 DeepSeek 通道的事件协议保持一致，上层的 applyEvent 无需区分来源。
 */

type OpenAITextPart = { type: 'text'; text: string }
type OpenAIImagePart = { type: 'image_url'; image_url: { url: string } }
type OpenAIToolCall = {
  id: string
  type: 'function'
  function: { name: string; arguments: string }
}
type OpenAIMessage =
  | { role: 'system'; content: string }
  | { role: 'user'; content: string | (OpenAITextPart | OpenAIImagePart)[] }
  | { role: 'assistant'; content: string | null; tool_calls?: OpenAIToolCall[] }
  | { role: 'tool'; tool_call_id: string; content: string }

const blobToDataUrl = (blob: Blob) =>
  new Promise<string>((resolve, reject) => {
    const reader = new FileReader()
    reader.onload = () => resolve(String(reader.result))
    reader.onerror = () => reject(reader.error ?? new Error('read failed'))
    reader.readAsDataURL(blob)
  })

const imageToPart = async (fileId: string, signal: AbortSignal): Promise<OpenAIImagePart | null> => {
  if (signal.aborted) {
    return null
  }
  const blob = await loadFile(fileId)
  if (!blob) {
    return null
  }
  return { type: 'image_url', image_url: { url: await blobToDataUrl(blob) } }
}

/**
 * Anthropic 风格的消息转 OpenAI：
 * - latest_reminder 作为一条 system 消息留在原位；
 * - 图片按本地原件内联为 data URL（第三方没有 Files API），文档附件跳过；
 * - assistant 只回传正文，思考与工具块不回传。
 */
const toOpenAIMessages = async (
  system: string,
  messages: CreateMessageRequest['messages'],
  signal: AbortSignal
): Promise<OpenAIMessage[]> => {
  const result: OpenAIMessage[] = [{ role: 'system', content: system }]
  for (const message of messages) {
    if (message.role === 'latest_reminder') {
      result.push({ role: 'system', content: message.content })
      continue
    }
    if (message.role === 'assistant') {
      const text = message.content
        .flatMap((block) => (block.type === 'text' ? [block.text] : []))
        .join('')
      const toolCalls: OpenAIToolCall[] = message.content.flatMap((block) =>
        block.type === 'tool_use'
          ? [
              {
                id: block.id,
                type: 'function' as const,
                function: {
                  name: block.name,
                  arguments: JSON.stringify(block.input ?? {}),
                },
              },
            ]
          : []
      )
      if (text.trim() || toolCalls.length > 0) {
        result.push({
          role: 'assistant',
          content: text || (toolCalls.length > 0 ? null : ''),
          ...(toolCalls.length > 0 ? { tool_calls: toolCalls } : {}),
        })
      }
      continue
    }
    if (typeof message.content === 'string') {
      result.push({ role: 'user', content: message.content })
      continue
    }
    const parts: (OpenAITextPart | OpenAIImagePart)[] = []
    for (const block of message.content) {
      if (block.type === 'tool_result') {
        result.push({ role: 'tool', tool_call_id: block.tool_use_id, content: block.content })
      } else if (block.type === 'text') {
        parts.push({ type: 'text', text: block.text })
      } else if (block.type === 'image' && block.source.type === 'file') {
        const part = await imageToPart(block.source.file_id, signal)
        if (part) {
          parts.push(part)
        }
      }
    }
    if (parts.length === 1 && parts[0].type === 'text') {
      result.push({ role: 'user', content: parts[0].text })
    } else if (parts.length > 0) {
      result.push({ role: 'user', content: parts })
    }
  }
  return result
}

const toOpenAITools = (tools: CreateMessageRequest['tools']) =>
  tools.flatMap((tool) =>
    'input_schema' in tool
      ? [
          {
            type: 'function' as const,
            function: {
              name: tool.name,
              description: tool.description,
              parameters: tool.input_schema,
            },
          },
        ]
      : []
  )

const toStopReason = (reason: unknown): StopReason => {
  if (reason === 'length') {
    return 'max_tokens'
  }
  if (reason === 'tool_calls' || reason === 'function_call') {
    return 'tool_use'
  }
  if (reason === 'content_filter') {
    return 'refusal'
  }
  return 'end_turn'
}

const toUsage = (raw: unknown): MessageUsage | undefined => {
  if (typeof raw !== 'object' || raw === null) {
    return undefined
  }
  const usage = raw as {
    prompt_tokens?: number
    completion_tokens?: number
    /** DeepSeek 直连用这两个字段报缓存命中/未命中 */
    prompt_cache_hit_tokens?: number
    prompt_cache_miss_tokens?: number
    prompt_tokens_details?: { cached_tokens?: number }
  }
  // 缓存命中量：OpenAI 兼容格式放在 details.cached_tokens，DeepSeek 直连是 prompt_cache_hit_tokens
  const cached = usage.prompt_tokens_details?.cached_tokens ?? usage.prompt_cache_hit_tokens ?? 0
  // 少数中转只给 hit/miss 不给 prompt_tokens，能还原就还原，否则输入量会变成 0
  const prompt =
    usage.prompt_tokens ??
    (usage.prompt_cache_hit_tokens ?? 0) + (usage.prompt_cache_miss_tokens ?? 0)
  return {
    input_tokens: Math.max(0, prompt - cached),
    cache_creation_input_tokens: 0,
    cache_read_input_tokens: cached,
    output_tokens: usage.completion_tokens ?? 0,
  }
}

const readError = async (response: Response): Promise<ApiError> => {
  const text = await response.text().catch(() => '')
  let message = text || response.statusText
  try {
    const body = JSON.parse(text) as { error?: { message?: unknown } }
    if (typeof body.error?.message === 'string') {
      message = body.error.message
    }
  } catch {
    // 非 JSON 错误体直接用原文
  }
  return new ApiError('http', message, response.status)
}

export async function* streamCustomMessage(
  endpoint: { baseUrl: string; apiKey: string; model: string },
  body: CreateMessageRequest,
  signal: AbortSignal
): AsyncGenerator<MessageStreamEvent> {
  const messages = await toOpenAIMessages(body.system, body.messages, signal)
  const tools = toOpenAITools(body.tools)

  // 流式默认不返回 usage，必须显式要，否则界面上 token 统计永远是 0。
  // 少部分中转不认这个字段会直接 400，那就退一步不要用量，别为了统计把回答弄挂。
  const send = (includeUsage: boolean) =>
    fetch(`${endpoint.baseUrl}/chat/completions`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'text/event-stream',
        Authorization: `Bearer ${endpoint.apiKey}`,
      },
      body: JSON.stringify({
        model: endpoint.model,
        messages,
        stream: true,
        ...(tools.length > 0 ? { tools } : {}),
        ...(includeUsage ? { stream_options: { include_usage: true } } : {}),
      }),
      signal,
    })

  let response: Response
  try {
    response = await send(true)
  } catch (error) {
    if (signal.aborted) {
      throw error
    }
    throw new ApiError('network', error instanceof Error ? error.message : String(error))
  }

  if (response.status === 400) {
    const detail = await response
      .clone()
      .text()
      .catch(() => '')
    if (/stream_options|include_usage|unknown|unrecognized|unsupported|extra/i.test(detail)) {
      try {
        response = await send(false)
      } catch (error) {
        if (signal.aborted) {
          throw error
        }
        throw new ApiError('network', error instanceof Error ? error.message : String(error))
      }
    }
  }
  if (!response.ok) {
    throw await readError(response)
  }
  const contentType = response.headers.get('Content-Type') ?? ''
  if (!response.body || !contentType.includes('event-stream')) {
    throw new ApiError('protocol', '')
  }

  const id = `custom-${Date.now()}`
  yield { type: 'message_start', message: { id, model: endpoint.model } }

  let nextIndex = 0
  let thinkingOpen = false
  let thinkingIndex = -1
  let textOpen = false
  let textIndex = -1
  let sawContent = false
  let finishReason: unknown
  let usage: MessageUsage | undefined
  let rawUsage: unknown

  type ToolEntry = { id: string; name: string; args: string; emitted: boolean }
  const toolCalls = new Map<number, ToolEntry>()

  type RawToolCallDelta = {
    index?: number
    id?: string
    function?: { name?: string; arguments?: unknown }
  }

  const closeThinking = function* (): Generator<MessageStreamEvent> {
    if (!thinkingOpen) return
    thinkingOpen = false
    yield { type: 'content_block_stop', index: thinkingIndex }
  }
  const closeText = function* (): Generator<MessageStreamEvent> {
    if (!textOpen) return
    textOpen = false
    yield { type: 'content_block_stop', index: textIndex }
  }

  // 工具入参一凑成完整 JSON 就立刻下发，让 Agent 循环能一边收后续正文一边执行 shell；
  // 最后一小段残缺 / 空入参留到流结束再兜底发出。
  const isCompleteArgs = (args: string) => {
    const trimmed = args.trim()
    if (!trimmed) return false
    try {
      const parsed = JSON.parse(trimmed) as unknown
      return typeof parsed === 'object' && parsed !== null
    } catch {
      return false
    }
  }

  const emitToolCall = function* (
    callIndex: number,
    call: ToolEntry
  ): Generator<MessageStreamEvent> {
    if (call.emitted) return
    call.emitted = true
    yield* closeText()
    yield* closeThinking()
    const blockIndex = nextIndex++
    yield {
      type: 'content_block_start',
      index: blockIndex,
      content_block: {
        type: 'tool_use',
        id: call.id || `call_${id}_${callIndex}`,
        name: call.name,
        input: {},
      },
    }
    if (call.args) {
      yield {
        type: 'content_block_delta',
        index: blockIndex,
        delta: { type: 'input_json_delta', partial_json: call.args },
      }
    }
    yield { type: 'content_block_stop', index: blockIndex }
  }

  const emitCompletedToolCalls = function* (force: boolean): Generator<MessageStreamEvent> {
    const ordered = [...toolCalls.entries()].sort(([a], [b]) => a - b)
    for (const [callIndex, call] of ordered) {
      if (call.emitted) continue
      if (!force && (!call.name || !isCompleteArgs(call.args))) continue
      yield* emitToolCall(callIndex, call)
    }
  }

  const mergeToolCall = (raw: RawToolCallDelta, fallbackIndex: number) => {
    const index = typeof raw.index === 'number' ? raw.index : fallbackIndex
    const entry = toolCalls.get(index) ?? { id: '', name: '', args: '', emitted: false }
    if (entry.emitted) return
    if (raw.id) {
      entry.id = raw.id
    }
    const name = raw.function?.name
    if (name) {
      entry.name = !entry.name || entry.name.endsWith(name) ? entry.name || name : entry.name + name
    }
    const args = raw.function?.arguments
    if (typeof args === 'string') {
      entry.args += args
    } else if (args && typeof args === 'object') {
      entry.args += JSON.stringify(args)
    }
    toolCalls.set(index, entry)
  }

  for await (const { data } of readServerSentEvents(response.body, signal)) {
    if (data === '[DONE]') {
      break
    }
    let payload: {
      error?: { message?: unknown }
      usage?: unknown
      choices?: {
        delta?: {
          content?: string | null
          reasoning_content?: string | null
          tool_calls?: RawToolCallDelta[]
        }
        message?: { tool_calls?: RawToolCallDelta[] }
        finish_reason?: unknown
      }[]
    }
    try {
      payload = JSON.parse(data)
    } catch {
      continue
    }
    if (payload.error) {
      throw new ApiError(
        'stream',
        typeof payload.error.message === 'string' ? payload.error.message : data
      )
    }
    if (payload.usage) {
      rawUsage = payload.usage
    }
    const choice = payload.choices?.[0]
    if (!choice) {
      continue
    }
    const rawToolCalls = choice.delta?.tool_calls ?? choice.message?.tool_calls
    if (rawToolCalls?.length) {
      sawContent = true
      rawToolCalls.forEach((raw, index) => mergeToolCall(raw, index))
    }
    const reasoning = choice.delta?.reasoning_content
    if (reasoning) {
      sawContent = true
      if (!thinkingOpen) {
        yield* closeText()
        thinkingIndex = nextIndex++
        thinkingOpen = true
        yield {
          type: 'content_block_start',
          index: thinkingIndex,
          content_block: { type: 'thinking', thinking: '', signature: '' },
        }
      }
      yield {
        type: 'content_block_delta',
        index: thinkingIndex,
        delta: { type: 'thinking_delta', thinking: reasoning },
      }
    }
    const text = choice.delta?.content
    if (text) {
      sawContent = true
      if (!textOpen) {
        yield* closeThinking()
        textIndex = nextIndex++
        textOpen = true
        yield {
          type: 'content_block_start',
          index: textIndex,
          content_block: { type: 'text', text: '' },
        }
      }
      yield {
        type: 'content_block_delta',
        index: textIndex,
        delta: { type: 'text_delta', text },
      }
    }
    if (rawToolCalls?.length) {
      yield* emitCompletedToolCalls(false)
    }
    if (choice.finish_reason) {
      finishReason = choice.finish_reason
    }
  }

  if (!finishReason && !sawContent) {
    throw new ApiError('interrupted', '')
  }
  yield* emitCompletedToolCalls(true)
  yield* closeText()
  yield* closeThinking()
  usage = toUsage(rawUsage)
  yield {
    type: 'message_delta',
    delta: {
      stop_reason: toolCalls.size > 0 ? 'tool_use' : toStopReason(finishReason),
      stop_sequence: null,
    },
    usage,
  }
  yield { type: 'message_stop' }
}
