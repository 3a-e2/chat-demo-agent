import clsx from 'clsx'
import { useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react'
import { useTranslate } from '../../i18n/index.js'
import {
  IconCloseOutline16,
  IconDownloadOutline16,
  IconPanelLeftOutline16,
  IconSearchOutline16,
  IconSettingsOutline16,
  IconTerminalOutline16,
  NewChatIcon,
} from '../base/icons.js'
import { setSiderCollapsed } from '../../services/settings.js'
import { groupSessions } from '../../services/chat/sessionGroups.js'
import { searchSessionContents, type SessionSearchMatch } from '../../services/chat/db.js'
import { newChat, removeSession, useChatStore } from '../../services/chat/store.js'
import { exportAllChats } from '../../services/chat/export.js'
import type { SessionSummary } from '../../services/chat/types.js'
import { Button } from '../base/Button.js'
import { IconButton } from '../base/IconButton.js'
import { Modal } from '../base/Modal.js'
import { showToast } from '../base/toastState.js'
import { openSettings } from '../settings/settingsDialogState.js'
import { hasNativeTerminal, openNativeTerminal } from '../agent/terminalBridge.js'
import { closeMobileSider, useMobileSider } from './mobileSiderState.js'
import { SessionItem } from './SessionItem.js'
import styles from './Sider.module.css'

/** 展开的侧边栏：名称与收起按钮、开启新对话、按时间分组的会话列表、底部设置；移动端放在抽屉里，收起按钮关闭抽屉 */
export const Sider = ({ mobile = false }: { mobile?: boolean }) => {
  const t = useTranslate()
  const sessions = useChatStore((state) => state.sessions)
  const activeId = useChatStore((state) => state.activeId)
  const [now, setNow] = useState(Date.now)
  const [query, setQuery] = useState('')
  const [contentMatches, setContentMatches] = useState<Map<string, SessionSearchMatch>>(new Map())
  const [searching, setSearching] = useState(false)
  const keyword = query.trim()
  const needle = keyword.toLocaleLowerCase()
  // 标题按摘要同步筛，正文命中交给数据库按关键词去扫（防抖 + 丢弃过期结果）。
  const matched = useMemo(
    () =>
      needle
        ? sessions.filter(
            (session) =>
              (session.title || t('untitledChat')).toLocaleLowerCase().includes(needle) ||
              contentMatches.has(session.id)
          )
        : sessions,
    [sessions, needle, contentMatches, t]
  )
  const groups = useMemo(() => groupSessions(matched, now, t), [matched, now, t])
  const [deleting, setDeleting] = useState<SessionSummary | null>(null)
  const [deletePending, setDeletePending] = useState(false)

  useEffect(() => {
    setContentMatches(new Map())
    if (!needle) {
      setSearching(false)
      return
    }
    let cancelled = false
    setSearching(true)
    const timer = setTimeout(() => {
      void searchSessionContents(needle)
        .then((result) => {
          if (!cancelled) {
            setContentMatches(result)
          }
        })
        .catch(() => {
          if (!cancelled) {
            setContentMatches(new Map())
          }
        })
        .finally(() => {
          if (!cancelled) {
            setSearching(false)
          }
        })
    }, 200)
    return () => {
      cancelled = true
      clearTimeout(timer)
    }
  }, [needle])

  useEffect(() => {
    let timer: ReturnType<typeof setTimeout>
    const refresh = () => {
      clearTimeout(timer)
      const time = Date.now()
      setNow(time)
      const midnight = new Date(time).setHours(24, 0, 0, 0)
      timer = setTimeout(refresh, midnight - time)
    }
    const onVisibilityChange = () => {
      if (document.visibilityState === 'visible') {
        refresh()
      }
    }
    refresh()
    document.addEventListener('visibilitychange', onVisibilityChange)
    window.addEventListener('focus', refresh)
    return () => {
      clearTimeout(timer)
      document.removeEventListener('visibilitychange', onVisibilityChange)
      window.removeEventListener('focus', refresh)
    }
  }, [])

  return (
    <div className={clsx(styles.sider, mobile && styles.mobile)}>
      <div className={styles.top}>
        <div className={styles.appName}>{t('appName')}</div>
        <IconButton
          size="m"
          icon={<IconPanelLeftOutline16 />}
          tooltip={t('collapseSiderbarButton')}
          tooltipPlacement="bottom"
          onClick={() => (mobile ? closeMobileSider() : setSiderCollapsed(true))}
        />
      </div>
      <button
        type="button"
        className={styles.newChat}
        onClick={() => {
          newChat()
          closeMobileSider()
        }}
      >
        <span className={styles.newChatIcon}>
          <NewChatIcon />
        </span>
        {t('newChat')}
      </button>
      <div className={styles.search}>
        <span className={styles.searchIcon}>
          <IconSearchOutline16 />
        </span>
        <input
          type="search"
          className={styles.searchInput}
          value={query}
          placeholder={t('sessionSearchPlaceholder')}
          aria-label={t('sessionSearchPlaceholder')}
          onChange={(event) => setQuery(event.target.value)}
          onKeyDown={(event) => {
            if (event.key === 'Escape' && query) {
              event.stopPropagation()
              setQuery('')
            }
          }}
        />
        {query ? (
          <button
            type="button"
            className={styles.searchClear}
            aria-label={t('sessionSearchClear')}
            onClick={() => setQuery('')}
          >
            <IconCloseOutline16 />
          </button>
        ) : null}
      </div>
      <div className={styles.listWrap}>
        <div className={styles.list}>
          {groups.map((group) => (
            <div key={group.key} className={styles.section}>
              <div className={styles.sectionHeader}>{group.label}</div>
              {group.sessions.map((session) => (
                <SessionItem
                  key={session.id}
                  session={session}
                  active={session.id === activeId}
                  keyword={needle}
                  match={contentMatches.get(session.id)}
                  onDelete={() => setDeleting(session)}
                />
              ))}
            </div>
          ))}
          {needle && !searching && matched.length === 0 ? (
            <div className={styles.empty}>{t('sessionSearchEmpty')}</div>
          ) : null}
        </div>
      </div>
      <div className={styles.bottom}>
        <button
          type="button"
          className={styles.settings}
          onClick={() => {
            if (mobile) {
              closeMobileSider()
            }
            if (!hasNativeTerminal()) {
              showToast(t('agentTerminalWebOnly'))
              return
            }
            void openNativeTerminal()
          }}
        >
          <span className={styles.settingsIcon}>
            <IconTerminalOutline16 />
          </span>
          <span className={styles.settingsLabel}>{t('agentTerminalOpen')}</span>
        </button>
        <button
          type="button"
          className={styles.settings}
          onClick={() => {
            closeMobileSider()
            void exportAllChats()
          }}
        >
          <span className={styles.settingsIcon}>
            <IconDownloadOutline16 />
          </span>
          <span className={styles.settingsLabel}>{t('exportAllChats')}</span>
        </button>
        <button type="button" className={styles.settings} onClick={() => openSettings('general')}>
          <span className={styles.settingsIcon}>
            <IconSettingsOutline16 />
          </span>
          <span className={styles.settingsLabel}>{t('settings')}</span>
        </button>
      </div>
      {deleting ? (
        <Modal
          title={t('deleteSessionModalContentTitle')}
          onClose={() => {
            if (!deletePending) {
              setDeleting(null)
            }
          }}
          footer={
            <>
              <Button variant="outlined" disabled={deletePending} onClick={() => setDeleting(null)}>
                {t('cancel')}
              </Button>
              <Button
                variant="danger"
                disabled={deletePending}
                onClick={async () => {
                  setDeletePending(true)
                  try {
                    if (await removeSession(deleting.id)) {
                      setDeleting(null)
                    } else {
                      showToast({ key: 'sessionDeleteFailed', type: 'error' })
                    }
                  } finally {
                    setDeletePending(false)
                  }
                }}
              >
                {t('delete')}
              </Button>
            </>
          }
        >
          {t('deleteSessionWithFilesDescription')}
        </Modal>
      ) : null}
    </div>
  )
}

/** 移动端抽屉：浮在页面上方，点空白区域关闭。 */
/** 量不到真实宽度时的兜底值，和 .mobile 的 width 一致 */
const DRAWER_FALLBACK_WIDTH = 300

/**
 * 移动端抽屉：常驻挂载，靠 transform 滑动，避免打开/关闭时重新挂载整棵会话列表。
 * 手指拖动时直接把「可见宽度」写成内联样式，跳过过渡，保证跟手；松手后才交给 CSS 过渡收尾。
 */
export const MobileSider = () => {
  const open = useMobileSider((state) => state.open)
  const visible = useMobileSider((state) => state.visible)
  const ref = useRef<HTMLDivElement>(null)
  const [width, setWidth] = useState(DRAWER_FALLBACK_WIDTH)

  useLayoutEffect(() => {
    const element = ref.current
    if (!element) {
      return
    }
    const measure = () => setWidth(element.getBoundingClientRect().width || DRAWER_FALLBACK_WIDTH)
    measure()
    window.addEventListener('resize', measure)
    return () => window.removeEventListener('resize', measure)
  }, [])

  const dragging = visible !== null
  const shown = visible ?? (open ? width : 0)
  const progress = width > 0 ? Math.min(1, Math.max(0, shown / width)) : 0

  return (
    <div
      className={styles.drawerLayer}
      style={{ pointerEvents: shown > 0 ? 'auto' : 'none' }}
      aria-hidden={shown <= 0}
    >
      <div
        className={styles.drawerMask}
        style={{
          opacity: progress,
          transition: dragging ? 'none' : undefined,
          pointerEvents: shown > 0 ? 'auto' : 'none',
        }}
        onClick={closeMobileSider}
      />
      <div
        ref={ref}
        data-mobile-sider
        className={styles.drawer}
        style={{
          transform: `translate3d(${-(width - shown)}px, 0, 0)`,
          transition: dragging ? 'none' : undefined,
        }}
      >
        <Sider mobile />
      </div>
    </div>
  )
}
