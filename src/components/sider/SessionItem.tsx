import clsx from 'clsx'
import { memo, useState, type ReactNode } from 'react'
import { useTranslate } from '../../i18n/index.js'
import {
  IconDownloadOutline16,
  IconEditOutline16,
  IconEllipsisOutline16,
  IconTrashOutline16,
} from '../base/icons.js'
import { renameSession, selectSession } from '../../services/chat/store.js'
import { requestSearchJump } from '../../services/chat/searchJump.js'
import { exportChatById } from '../../services/chat/export.js'
import type { SessionSummary } from '../../services/chat/types.js'
import type { SessionSearchMatch } from '../../services/chat/db.js'
import { IconButton } from '../base/IconButton.js'
import { Menu } from '../base/Menu.js'
import { closeMobileSider } from './mobileSiderState.js'
import styles from './SessionItem.module.css'

/** 把关键词在文本中出现的片段标出来；keyword 为空或没命中时原样返回。 */
const highlight = (text: string, keyword: string): ReactNode => {
  if (!keyword) {
    return text
  }
  const lower = text.toLocaleLowerCase()
  const parts: ReactNode[] = []
  let from = 0
  let at = lower.indexOf(keyword)
  while (at >= 0) {
    if (at > from) {
      parts.push(text.slice(from, at))
    }
    parts.push(
      <mark key={at} className={styles.highlight}>
        {text.slice(at, at + keyword.length)}
      </mark>
    )
    from = at + keyword.length
    at = lower.indexOf(keyword, from)
  }
  if (parts.length === 0) {
    return text
  }
  if (from < text.length) {
    parts.push(text.slice(from))
  }
  return parts
}

export const SessionItem = memo(function SessionItem({
  session,
  active,
  keyword = '',
  match,
  onDelete,
}: {
  session: SessionSummary
  active: boolean
  /** 搜索关键词（已转小写），用于高亮标题与片段 */
  keyword?: string
  /** 正文命中：消息 id 与片段；标题命中时为空 */
  match?: SessionSearchMatch
  onDelete: () => void
}) {
  const t = useTranslate()
  const [editing, setEditing] = useState(false)
  const displayTitle = session.title || t('untitledChat')

  if (editing) {
    const finish = (title: string) => {
      setEditing(false)
      if (title.trim() && title.trim() !== displayTitle) {
        renameSession(session.id, title.trim())
      }
    }
    return (
      <input
        className={styles.renameInput}
        defaultValue={displayTitle}
        autoFocus
        onFocus={(event) => event.target.select()}
        onBlur={(event) => finish(event.target.value)}
        onKeyDown={(event) => {
          if (event.key === 'Enter' && !event.nativeEvent.isComposing) {
            finish(event.currentTarget.value)
          } else if (event.key === 'Escape') {
            setEditing(false)
          }
        }}
      />
    )
  }

  return (
    <div
      className={clsx(styles.item, active && styles.active, match && styles.withSnippet)}
      onClick={() => {
        if (match) {
          requestSearchJump(session.id, match.messageId)
        }
        selectSession(session.id)
        closeMobileSider()
      }}
    >
      <div className={styles.body}>
        <div className={styles.title}>{highlight(displayTitle, keyword)}</div>
        {match ? <div className={styles.snippet}>{highlight(match.snippet, keyword)}</div> : null}
      </div>
      <div className={styles.action} onClick={(event) => event.stopPropagation()}>
        <Menu
          options={[
            {
              key: 'rename',
              label: t('sessionItemMenuRenameOption'),
              icon: <IconEditOutline16 />,
              onSelect: () => setEditing(true),
            },
            {
              key: 'export-session',
              label: t('exportThisSession'),
              icon: <IconDownloadOutline16 />,
              onSelect: () => void exportChatById(session.id),
            },
            {
              key: 'delete',
              label: t('delete'),
              icon: <IconTrashOutline16 />,
              danger: true,
              onSelect: onDelete,
            },
          ]}
        >
          {({ toggle }) => (
            <IconButton icon={<IconEllipsisOutline16 />} aria-label={t('more')} onClick={toggle} />
          )}
        </Menu>
      </div>
    </div>
  )
})
