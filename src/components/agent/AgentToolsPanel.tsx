import clsx from 'clsx'
import { useState } from 'react'
import { useTranslate } from '../../i18n/index.js'
import type { AgentToolStep } from '../../services/chat/view.js'
import { IconChevronDownOutline14, IconChevronRightOutline14 } from '../base/icons.js'
import { ToolCallCard } from './ToolCallCard.js'
import styles from './AgentToolsPanel.module.css'

/** 回填文本里的退出码；格式由 services/agent/tools.ts 保证 */
const exitCodeOf = (content: string | null) => /^exitCode:\s*(-?\d+)/m.exec(content ?? '')?.[1]

/**
 * 本轮工具调用：一条小折叠面板。
 * 默认只给每行一句摘要（等宽、单行省略），点某一行才摊开完整命令与输出，
 * 免得一次 Agent 执行把整段回答顶出屏幕。
 */
export const AgentToolsPanel = ({ steps }: { steps: AgentToolStep[] }) => {
  const t = useTranslate()
  const [panelOpen, setPanelOpen] = useState(true)
  const [openKey, setOpenKey] = useState<string | null>(null)

  if (steps.length === 0) {
    return null
  }

  const statusText = (step: AgentToolStep) => {
    if (step.status === 'wip') {
      return t('agentToolRunning')
    }
    if (step.status === 'failed') {
      const code = exitCodeOf(step.content)
      return code && code !== '0' ? `exit ${code}` : t('agentToolFailed')
    }
    return step.durationMs === null ? t('agentToolDone') : `${t('agentToolDone')} · ${step.durationMs}ms`
  }

  return (
    <div className={styles.panel}>
      <button
        type="button"
        className={styles.head}
        aria-expanded={panelOpen}
        onClick={() => setPanelOpen((value) => !value)}
      >
        {panelOpen ? <IconChevronDownOutline14 /> : <IconChevronRightOutline14 />}
        <span>{t('agentToolsUsed', { count: steps.length })}</span>
      </button>
      {panelOpen ? (
        <ol className={styles.list}>
          {steps.map((step) => {
            const opened = openKey === step.key
            const failed = step.status === 'failed'
            return (
              <li key={step.key} className={styles.item}>
                <button
                  type="button"
                  className={styles.row}
                  aria-expanded={opened}
                  onClick={() => setOpenKey(opened ? null : step.key)}
                >
                  <span
                    className={clsx(
                      styles.dot,
                      step.status === 'wip' && styles.dotWip,
                      failed && styles.dotFailed
                    )}
                  />
                  <code className={styles.command}>
                    {step.command === null ? step.name : `$ ${step.command}`}
                  </code>
                  <span className={clsx(styles.meta, failed && styles.metaFailed)}>
                    {statusText(step)}
                  </span>
                </button>
                {opened ? (
                  <div className={styles.detail}>
                    <ToolCallCard
                      name={step.name}
                      command={step.command}
                      state={step.status === 'wip' ? 'running' : 'done'}
                      full
                      outcome={
                        step.content
                          ? {
                              content: step.content,
                              isError: failed,
                              durationMs: step.durationMs ?? 0,
                            }
                          : undefined
                      }
                    />
                  </div>
                ) : null}
              </li>
            )
          })}
        </ol>
      ) : null}
    </div>
  )
}
