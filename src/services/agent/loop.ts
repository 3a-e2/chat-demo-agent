import { streamMessage } from '../api/client.js'
import type {
  AssistantBlockParam,
  ChatModel,
  CreateMessageRequest,
  CustomToolDef,
  MessageParam,
  MessageStreamEvent,
  MessageUsage,
  StopReason,
  ThinkingBlock,
  ToolResultBlockParam,
  ToolUseBlockParam,
} from '../api/types.js'
import { AGENT_TOOLS, runTool } from './tools.js'
import type { AgentToolCall, AgentToolOutcome, ToolRunner } from './types.js'

/**
 * Agent 流式循环：把「模型 → 工具 → 模型」的多轮往返收敛成一个异步函数。
 *
 * 一轮的流程：
 *   1. 发 messages（含历史 tool_use / tool_result）
 *   2. 消费 SSE，按 content_block 索引累积正文、思考与 tool_use 的 input_json_delta 分片
 *   3. 工具块 content_block_stop 时立刻启动执行，和本轮后续的正文/思考并行
 *   4. 收齐工具结果后把 assistant 块与 tool_result 追加进 messages，继续下一轮；否则结束
 *   5. 直到模型不再调用工具、被中止或触及 maxTurns
 *
 * 只负责编排，不碰 UI 和存储；所有中间态通过 onEvent 抛给调用方。
 */

const DEFAULT_MAX_TURNS = 8
const SAFETY_CHECK: CreateMessageRequest['safety_check'] = { level: 'high' }

export type AgentStreamEvent =
  | { type: 'turn_start'; turn: number }
  | { type: 'thinking'; text: string }
  | { type: 'text'; text: string }
  | { type: 'tool_call'; call: AgentToolCall }
  | { type: 'tool_result'; call: AgentToolCall; outcome: AgentToolOutcome }
  | { type: 'turn_end'; turn: number; stopReason: StopReason }
  | { type: 'turn_error'; turn: number; call: AgentToolCall; message: string }
  | { type: 'done'; turns: number; stopReason: StopReason | 'max_turns'; messages: MessageParam[] }

export type AgentOptions = {
  apiKey: string
  system: string
  /** 初始上下文，函数内只追加不修改入参 */
  messages: MessageParam[]
  signal: AbortSignal
  model?: ChatModel
  /** 是否开启思考；开启时思考块会带签名回传，保证工具往返连续 */
  thinking?: boolean
  /** 思考预算（仅 thinking 为 true 时生效），缺省交给服务端 */
  thinkingBudget?: number | null
  /** 客户端工具，缺省用内置注册表 */
  clientTools?: CustomToolDef[]
  /** 自定义事件流（第三方/本地 OpenAI 兼容接口用），缺省走 DeepSeek 官方接口 */
  stream?: (body: CreateMessageRequest) => AsyncGenerator<MessageStreamEvent>
  /** 服务端工具（联网搜索等），与客户端工具共存声明 */
  serverTools?: CreateMessageRequest['tools']
  maxTurns?: number
  onEvent?: (event: AgentStreamEvent) => void
  executeTool?: ToolRunner
}

export type AgentRunResult = {
  stopReason: StopReason | 'max_turns'
  turns: number
  /** 完整上下文，含所有 tool_use / tool_result，可直接落库或继续追加提问 */
  messages: MessageParam[]
  /** 本次运行全部轮次的用量合计；服务端一次都没报就保持 undefined */
  usage?: MessageUsage
}

/** 单个内容块的累积状态，pending 表示还在流式接收 */
type Accumulator =
  | { type: 'text'; text: string }
  | { type: 'thinking'; thinking: string; signature: string }
  | { type: 'tool_use'; id: string; name: string; json: string; parseError: boolean }

const abortError = () => {
  const error = new Error('Agent 已中止')
  error.name = 'AbortError'
  return error
}

/** 分片 JSON 收齐后再解析；解析失败不让整轮崩，交给工具层回填错误 */
const parseToolInput = (accumulator: Extract<Accumulator, { type: 'tool_use' }>) => {
  const raw = accumulator.json.trim()
  if (!raw) {
    return {}
  }
  try {
    return JSON.parse(raw) as unknown
  } catch {
    accumulator.parseError = true
    return {}
  }
}

const toAssistantBlocks = (
  blocks: (Accumulator | undefined)[]
): AssistantBlockParam[] =>
  blocks.flatMap((block): AssistantBlockParam[] => {
    if (!block) {
      return []
    }
    if (block.type === 'text') {
      return block.text ? [{ type: 'text', text: block.text }] : []
    }
    if (block.type === 'thinking') {
      const thinking: ThinkingBlock = {
        type: 'thinking',
        thinking: block.thinking,
        signature: block.signature,
      }
      return block.thinking ? [thinking] : []
    }
    const toolUse: ToolUseBlockParam = {
      type: 'tool_use',
      id: block.id,
      name: block.name,
      input: parseToolInput(block),
    }
    return [toolUse]
  })

/**
 * 跑完一次完整的 Agent 任务。中止时抛出 name 为 AbortError 的错误，
 * 其余异常（网络、协议、工具层以外的问题）原样抛出，由调用方决定如何展示。
 */
export const runAgent = async (options: AgentOptions): Promise<AgentRunResult> => {
  const {
    apiKey,
    system,
    signal,
    model = 'deepseek-flash',
    thinking = true,
    thinkingBudget = null,
    clientTools = AGENT_TOOLS,
    serverTools = [],
    stream,
    maxTurns = DEFAULT_MAX_TURNS,
    onEvent,
    executeTool = runTool,
  } = options
  const messages: MessageParam[] = [...options.messages]
  const emit = (event: AgentStreamEvent) => onEvent?.(event)
  // 一轮工具调用就是一次请求，用量按轮累加；界面上的「输入/输出」是所有请求的合计
  const totalUsage: MessageUsage = {
    input_tokens: 0,
    cache_creation_input_tokens: 0,
    cache_read_input_tokens: 0,
    output_tokens: 0,
  }
  let sawUsage = false
  const flushUsage = (input?: MessageUsage, output?: number) => {
    if (input) {
      totalUsage.input_tokens += input.input_tokens
      totalUsage.cache_creation_input_tokens += input.cache_creation_input_tokens
      totalUsage.cache_read_input_tokens += input.cache_read_input_tokens
      sawUsage = true
    }
    if (output !== undefined) {
      totalUsage.output_tokens += output
      sawUsage = true
    }
  }

  for (let turn = 1; turn <= maxTurns; turn++) {
    if (signal.aborted) {
      throw abortError()
    }
    emit({ type: 'turn_start', turn })
    const body: CreateMessageRequest = {
      model,
      system,
      messages,
      thinking: {
        type: thinking ? 'enabled' : 'disabled',
        ...(thinking && thinkingBudget ? { budget_tokens: thinkingBudget } : {}),
      },
      tools: [...serverTools, ...clientTools],
      safety_check: SAFETY_CHECK,
    }

    const blocks: (Accumulator | undefined)[] = []
    let stopReason: StopReason = 'end_turn'
    let turnUsage: MessageUsage | undefined
    let turnOutput: number | undefined

    // 工具在 content_block_stop 时立即执行，和同一轮后续的文本 / 思考并行；
    // toolAbort 在用户中止或流异常时切断工具，避免过期结果继续写回界面。
    const toolAbort = new AbortController()
    const abortTools = () => toolAbort.abort()
    if (signal.aborted) {
      toolAbort.abort()
    } else {
      signal.addEventListener('abort', abortTools, { once: true })
    }
    let streamOk = true

    const calls: AgentToolCall[] = []
    const started = new Set<number>()
    const tasks: Promise<{ call: AgentToolCall; result?: ToolResultBlockParam; aborted?: boolean }>[] = []

    const startTool = (call: AgentToolCall) => {
      calls.push(call)
      emit({ type: 'tool_call', call })
      const task = (async () => {
        if (toolAbort.signal.aborted) {
          return { call, aborted: true }
        }
        let outcome: AgentToolOutcome
        try {
          outcome = await executeTool(call, { signal: toolAbort.signal })
        } catch (error) {
          if (error instanceof Error && error.name === 'AbortError') {
            return { call, aborted: true }
          }
          const message = error instanceof Error ? error.message : String(error)
          outcome = { content: `工具执行失败：${message}`, isError: true, durationMs: 0 }
          emit({ type: 'turn_error', turn, call, message })
        }
        // 整条流已经出错或用户已中止时，不再把迟到的结果写回界面
        if (!streamOk || toolAbort.signal.aborted) {
          return { call, aborted: true }
        }
        emit({ type: 'tool_result', call, outcome })
        return {
          call,
          result: {
            type: 'tool_result' as const,
            tool_use_id: call.id,
            content: outcome.modelContent ?? outcome.content,
            ...(outcome.isError ? { is_error: true } : {}),
          },
        }
      })()
      tasks.push(task)
    }

    const emitToolCall = (index: number) => {
      if (started.has(index)) {
        return
      }
      const block = blocks[index]
      if (!block || block.type !== 'tool_use') {
        return
      }
      started.add(index)
      startTool({ id: block.id, name: block.name, input: parseToolInput(block) })
    }

    try {
      const events = stream ? stream(body) : streamMessage(apiKey, body, signal)
      try {
        for await (const event of events) {
          switch (event.type) {
            case 'content_block_start': {
              const block = event.content_block
              if (block.type === 'text') {
                blocks[event.index] = { type: 'text', text: block.text }
                if (block.text) {
                  emit({ type: 'text', text: block.text })
                }
              } else if (block.type === 'thinking') {
                blocks[event.index] = {
                  type: 'thinking',
                  thinking: block.thinking,
                  signature: block.signature ?? '',
                }
                if (block.thinking) {
                  emit({ type: 'thinking', text: block.thinking })
                }
              } else if (block.type === 'tool_use') {
                // input 此时基本是 {}，真正的入参从 delta 里一片片拼
                blocks[event.index] = {
                  type: 'tool_use',
                  id: block.id,
                  name: block.name,
                  json: '',
                  parseError: false,
                }
              }
              // 服务端工具块（搜索、读链接）不在本循环消费，直接跳过
              break
            }
            case 'content_block_delta': {
              const block = blocks[event.index]
              const delta = event.delta
              if (!block) {
                break
              }
              if (block.type === 'text' && delta.type === 'text_delta') {
                block.text += delta.text
                emit({ type: 'text', text: delta.text })
              } else if (block.type === 'thinking' && delta.type === 'thinking_delta') {
                block.thinking += delta.thinking
                emit({ type: 'thinking', text: delta.thinking })
              } else if (block.type === 'thinking' && delta.type === 'signature_delta') {
                block.signature += delta.signature
              } else if (block.type === 'tool_use' && delta.type === 'input_json_delta') {
                block.json += delta.partial_json
              }
              break
            }
            case 'content_block_stop': {
              // 这一块已经完整：工具立刻启动，不阻塞后续内容继续流式到达
              emitToolCall(event.index)
              break
            }
            case 'message_delta':
              stopReason = event.delta.stop_reason
              // 输入/缓存只在 message_start 报，输出量在 message_delta 报最终值
              if (event.usage) {
                turnOutput = event.usage.output_tokens
              }
              break
            case 'message_start':
              turnUsage = event.message.usage
              break
            default:
              break
          }
        }
      } catch (error) {
        streamOk = false
        toolAbort.abort()
        throw error
      }

      // 兼容没发 content_block_stop 的实现：流结束后把剩余工具块补发并启动
      for (const [index, block] of blocks.entries()) {
        if (block?.type === 'tool_use') {
          emitToolCall(index)
        }
      }

      flushUsage(turnUsage, turnOutput)
      emit({ type: 'turn_end', turn, stopReason })

      const settled = await Promise.all(tasks)
      if (signal.aborted || settled.some((item) => item.aborted)) {
        throw abortError()
      }

      const assistantBlocks = toAssistantBlocks(blocks)

      // 没有工具调用：对话结束
      if (stopReason !== 'tool_use' || calls.length === 0) {
        if (assistantBlocks.length) {
          messages.push({ role: 'assistant', content: assistantBlocks })
        }
        emit({ type: 'done', turns: turn, stopReason, messages })
        return { stopReason, turns: turn, messages, ...(sawUsage ? { usage: totalUsage } : {}) }
      }

      if (assistantBlocks.length) {
        messages.push({ role: 'assistant', content: assistantBlocks })
      }
      const results = settled.flatMap((item) => (item.result ? [item.result] : []))
      // 工具结果必须紧随本轮 assistant，成对回传后继续下一轮
      messages.push({ role: 'user', content: results })
    } finally {
      signal.removeEventListener('abort', abortTools)
    }
  }
  emit({ type: 'done', turns: maxTurns, stopReason: 'max_turns', messages })
  return {
    stopReason: 'max_turns',
    turns: maxTurns,
    messages,
    ...(sawUsage ? { usage: totalUsage } : {}),
  }
}
