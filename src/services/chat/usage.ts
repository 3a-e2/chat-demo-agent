import { translate } from '../../i18n/index.js'
import type { MessageUsage } from '../api/types.js'
import { getVisibleMessages } from './branches.js'
import type { AssistantMessage, Session } from './types.js'

/**
 * 界面上统一使用的用量口径：
 * - input：本轮全部输入（未命中缓存 + 缓存写入 + 缓存命中）
 * - cached：其中命中缓存的部分，单独展示，为 0 时不显示
 * - output：模型输出（续写累加后的值）
 */
export type UsageTotals = { input: number; cached: number; output: number }

export const EMPTY_USAGE: UsageTotals = { input: 0, cached: 0, output: 0 }

export const toUsageTotals = (usage: MessageUsage | undefined): UsageTotals =>
  usage
    ? {
        input:
          usage.input_tokens +
          usage.cache_creation_input_tokens +
          usage.cache_read_input_tokens,
        cached: usage.cache_read_input_tokens,
        output: usage.output_tokens,
      }
    : EMPTY_USAGE

export const addUsage = (a: UsageTotals, b: UsageTotals): UsageTotals => ({
  input: a.input + b.input,
  cached: a.cached + b.cached,
  output: a.output + b.output,
})

/**
 * 单条回答的用量。只统计 DeepSeek 官方接口的回复，第三方自定义接口的用量不计入。
 */
export const messageUsage = (message: AssistantMessage): UsageTotals =>
  message.provider === 'custom' ? EMPTY_USAGE : toUsageTotals(message.usage)

/** 当前分支上 DeepSeek 回答的合计，与界面看到的这段对话一致。 */
export const sessionUsage = (session: Session): UsageTotals =>
  getVisibleMessages(session).reduce(
    (total, message) =>
      message.role === 'assistant' ? addUsage(total, messageUsage(message)) : total,
    EMPTY_USAGE
  )

export const hasUsage = (totals: UsageTotals): boolean => totals.input > 0 || totals.output > 0

/** 1234 → 1.2k，123456 → 123k，1234567 → 1.2M */
export const formatTokens = (count: number): string => {
  const trim = (value: number) =>
    value >= 10 ? String(Math.round(value)) : value.toFixed(1).replace(/\.0$/, '')
  if (count < 1000) {
    return String(count)
  }
  if (count < 1_000_000) {
    return `${trim(count / 1000)}k`
  }
  return `${trim(count / 1_000_000)}M`
}

/** 纯文本形式，供导出 Markdown 与提示文案复用，与界面同一套顺序。 */
export const usageText = (totals: UsageTotals): string => {
  const parts = [`${translate('usageInput')} ${formatTokens(totals.input)}`]
  if (totals.cached > 0) {
    parts.push(`${translate('usageCached')} ${formatTokens(totals.cached)}`)
  }
  parts.push(`${translate('usageOutput')} ${formatTokens(totals.output)}`)
  return parts.join(' · ')
}
