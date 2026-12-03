import clsx from 'clsx'
import { useTranslate } from '../../i18n/index.js'
import { formatTokens, hasUsage, type UsageTotals } from '../../services/chat/usage.js'
import styles from './UsageStats.module.css'

/**
 * 会话用量小字：输入 / 缓存 / 输出。
 * 会话底部、桌面标题栏右上角共用这一个组件，保证格式一致。
 */
export const UsageStats = ({
  totals,
  align = 'start',
}: {
  totals: UsageTotals
  align?: 'start' | 'end'
}) => {
  const t = useTranslate()
  if (!hasUsage(totals)) {
    return null
  }
  const items: { label: string; value: number }[] = [
    { label: t('usageInput'), value: totals.input },
  ]
  if (totals.cached > 0) {
    items.push({ label: t('usageCached'), value: totals.cached })
  }
  items.push({ label: t('usageOutput'), value: totals.output })
  return (
    <div
      className={clsx(styles.usage, align === 'end' && styles.end)}
      title={t('usageTitle')}
      aria-label={`${t('usageTitle')}：${items
        .map((item) => `${item.label} ${formatTokens(item.value)}`)
        .join('，')}`}
    >
      {items.map((item, index) => (
        <span key={item.label} className={styles.item}>
          {index > 0 ? <span className={styles.dot} aria-hidden /> : null}
          <span className={styles.label}>{item.label}</span>
          <span className={styles.value}>{formatTokens(item.value)}</span>
        </span>
      ))}
    </div>
  )
}
