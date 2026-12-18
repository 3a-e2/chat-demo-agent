import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react'
import { useIsMobile } from '../../app/viewport.js'
import {
  buildMessageVersions,
  getVisibleMessages,
  type MessageVersions,
} from '../../services/chat/branches.js'
import { clearSearchJump, useSearchJump, type SearchJump } from '../../services/chat/searchJump.js'
import { selectMessageVersion } from '../../services/chat/store.js'
import type { Session } from '../../services/chat/types.js'
import { closeSearchPanel } from '../search/searchPanelState.js'
import { AssistantMessage } from './AssistantMessage.js'
import { ScrollToBottomContext } from './scrollContext.js'
import { UserMessage } from './UserMessage.js'
import type { Message } from '../../services/chat/types.js'

/**
 * 会话共用可重试的附件上传失败入口，覆盖当前提问与历史消息中的附件。
 * 点击后按失败的回答重新补传附件并请求。
 */
const getUploadRetryId = (messages: Message[], streaming: boolean) => {
  const last = messages.at(-1)
  return !streaming &&
    last?.role === 'assistant' &&
    last.status === 'error' &&
    last.error?.kind === 'upload' &&
    last.error.retryable
    ? last.id
    : null
}
import styles from './MessageList.module.css'

/** 距底部小于该值时视为在底部，流式内容增长时跟随 */
const STICKY_THRESHOLD = 40
/** 长会话只渲染最近这么多条，其余等用户往上滑再加载，避免一次建几千个 DOM */
const INITIAL_WINDOW = 30
/** 滚到顶部附近时，每次往前补多少条 */
const WINDOW_STEP = 40
/** 搜索跳转命中后的高亮时长 */
const JUMP_FLASH_MS = 1600
/** 距顶部小于该值即触发加载更早消息 */
const LOAD_NEAR_TOP = 64
const EMPTY_VERSIONS: MessageVersions = { ids: [], index: -1 }

export const MessageList = ({
  session,
  streaming,
  footer,
}: {
  session: Session
  streaming: boolean
  footer: React.ReactNode
}) => {
  const isMobile = useIsMobile()
  const scrollRef = useRef<HTMLDivElement>(null)
  const contentRef = useRef<HTMLDivElement>(null)
  const stickyRef = useRef(true)
  const scrollTopRef = useRef(0)
  const restoreScrollRef = useRef<{ messageId: string; top: number } | null>(null)
  const messages = getVisibleMessages(session)
  // 窗口只对「当前会话」生效：切会话立即回到最近 INITIAL_WINDOW 条
  const [windowState, setWindowState] = useState({
    id: session.id,
    count: INITIAL_WINDOW,
  })
  useEffect(() => {
    setWindowState({ id: session.id, count: INITIAL_WINDOW })
  }, [session.id])
  const windowCount = windowState.id === session.id ? windowState.count : INITIAL_WINDOW
  const hiddenCount = Math.max(0, messages.length - windowCount)
  const visibleMessages = hiddenCount > 0 ? messages.slice(hiddenCount) : messages
  // 滚动回调是原生监听的，拿 ref 读最新窗口状态
  const windowRef = useRef({ id: session.id, count: windowCount, hasMore: hiddenCount > 0 })
  windowRef.current = { id: session.id, count: windowCount, hasMore: hiddenCount > 0 }
  // 补加载更早消息后，用高度差把阅读位置钉住
  const keepScrollRef = useRef({ id: '', height: 0, count: 0 })
  const [previousVersions, setPreviousVersions] = useState(() =>
    buildMessageVersions(session, new Map())
  )
  const versions = useMemo(
    () => buildMessageVersions(session, previousVersions),
    [session, previousVersions]
  )
  if (versions !== previousVersions) {
    setPreviousVersions(versions)
  }
  const lastMessageId = messages.at(-1)?.id
  const scrollToBottom = useCallback(() => {
    const el = scrollRef.current
    if (el && stickyRef.current) {
      el.scrollTop = el.scrollHeight
      scrollTopRef.current = el.scrollTop
    }
  }, [])

  // 内容、键盘和输入框高度变化时，继续遵循当前跟随状态。
  useLayoutEffect(() => {
    const content = contentRef.current
    const scroll = scrollRef.current
    if (!content || !scroll) {
      return
    }
    const observer = new ResizeObserver(scrollToBottom)
    observer.observe(content)
    observer.observe(scroll)
    return () => observer.disconnect()
  }, [isMobile, scrollToBottom])

  // 切换版本后将选择器留在原位置，避免回答长短变化导致操作区跳出视口。
  useLayoutEffect(() => {
    const anchor = restoreScrollRef.current
    const scroll = scrollRef.current
    if (anchor && scroll) {
      const switcher = scroll.querySelector<HTMLElement>(
        `[data-message-version="${CSS.escape(anchor.messageId)}"]`
      )
      if (switcher) {
        scroll.scrollTop += switcher.getBoundingClientRect().top - anchor.top
      }
      restoreScrollRef.current = null
      return
    }
    stickyRef.current = true
    scrollToBottom()
  }, [session.id, lastMessageId, scrollToBottom])

  useEffect(closeSearchPanel, [session.id, lastMessageId])

  const selectVersion = useCallback(
    (messageId: string, anchorTop: number) => {
      if (streaming) {
        return
      }
      restoreScrollRef.current = { messageId, top: anchorTop }
      stickyRef.current = false
      closeSearchPanel()
      selectMessageVersion(session.id, messageId)
    },
    [session.id, streaming]
  )

  // 跨移动端断点时切换滚动层，并保持输入框及当前阅读位置。
  useLayoutEffect(() => {
    const el = scrollRef.current
    if (!el) {
      return
    }
    if (stickyRef.current) {
      scrollToBottom()
    } else {
      el.scrollTop = scrollTopRef.current
    }
    const onScroll = () => {
      const nearBottom = el.scrollHeight - el.scrollTop - el.clientHeight < STICKY_THRESHOLD
      // 仅在用户向上滚动时停止跟随底部，布局或内容增高时保持跟随状态。
      if (nearBottom) {
        stickyRef.current = true
      } else if (el.scrollTop < scrollTopRef.current) {
        stickyRef.current = false
      }
      scrollTopRef.current = el.scrollTop
      // 滑到已加载内容的顶部，继续往前补一批
      if (el.scrollTop < LOAD_NEAR_TOP && windowRef.current.hasMore) {
        const { id } = windowRef.current
        setWindowState((state) =>
          state.id === id ? { id: state.id, count: state.count + WINDOW_STEP } : state
        )
      }
    }
    el.addEventListener('scroll', onScroll, { passive: true })
    return () => el.removeEventListener('scroll', onScroll)
  }, [isMobile, scrollToBottom])

  // 最近窗口不满两屏时自动多补一批，避免「打开像没有历史」的错觉
  useEffect(() => {
    if (!stickyRef.current) {
      return
    }
    const scroll = scrollRef.current
    const content = contentRef.current
    if (!scroll || !content || hiddenCount <= 0 || content.scrollHeight >= scroll.clientHeight * 2) {
      return
    }
    const timer = setTimeout(() => {
      const { id } = windowRef.current
      setWindowState((state) =>
        state.id === id ? { id: state.id, count: state.count + INITIAL_WINDOW } : state
      )
    }, 40)
    return () => clearTimeout(timer)
  }, [session.id, windowCount, messages.length, hiddenCount])

  // 加载更早消息后保持阅读位置：内容顶部多出的高度补进 scrollTop
  useLayoutEffect(() => {
    const scroll = scrollRef.current
    const content = contentRef.current
    if (!scroll || !content) {
      return
    }
    const height = content.scrollHeight
    const keep = keepScrollRef.current
    if (keep.id === session.id && windowCount > keep.count && !stickyRef.current) {
      scroll.scrollTop += height - keep.height
    }
    keepScrollRef.current = { id: session.id, height, count: windowCount }
  }, [session.id, windowCount])

  // 搜索结果跳转：记住待定位的消息，等它进入渲染窗口后滚过去并闪一下。
  const jump = useSearchJump((state) => state.target)
  const jumpRef = useRef<SearchJump | null>(null)
  if (jump) {
    jumpRef.current = jump.sessionId === session.id ? jump : null
  }
  const pendingJump = jumpRef.current
  useLayoutEffect(() => {
    if (!pendingJump || pendingJump.sessionId !== session.id) {
      return
    }
    const index = messages.findIndex((message) => message.id === pendingJump.messageId)
    if (index < 0) {
      // 会话尚未读完或消息已不在这条分支上，保持等待
      return
    }
    if (index < hiddenCount) {
      // 目标还在窗口之外，先把窗口扩到包含它
      setWindowState({ id: session.id, count: messages.length - index })
      return
    }
    const scroll = scrollRef.current
    const node = scroll?.querySelector<HTMLElement>(
      `[data-message-id="${CSS.escape(pendingJump.messageId)}"]`
    )
    if (!scroll || !node) {
      return
    }
    jumpRef.current = null
    clearSearchJump(pendingJump.nonce)
    stickyRef.current = false
    const offset = node.getBoundingClientRect().top - scroll.getBoundingClientRect().top
    scroll.scrollTop = Math.max(0, scroll.scrollTop + offset - scroll.clientHeight / 3)
    scrollTopRef.current = scroll.scrollTop
    node.classList.remove(styles.jumpFlash)
    void node.offsetWidth
    node.classList.add(styles.jumpFlash)
    window.setTimeout(() => node.classList.remove(styles.jumpFlash), JUMP_FLASH_MS)
  }, [pendingJump, session.id, messages, hiddenCount, windowCount])

  const lastIndex = messages.length - 1
  const uploadRetryId = getUploadRetryId(messages, streaming)
  return (
    <ScrollToBottomContext.Provider value={scrollToBottom}>
      <div ref={isMobile ? undefined : scrollRef} className={styles.container}>
        <div ref={isMobile ? scrollRef : undefined} className={styles.scroll}>
          <div ref={contentRef} className={styles.column}>
            {visibleMessages.map((message, offset) => {
              // 窗口只裁显示，首尾判断仍按整段消息的绝对位置算
              const index = hiddenCount + offset
              return message.role === 'user' ? (
                <UserMessage
                  key={message.id}
                  sessionId={session.id}
                  message={message}
                  retryUploadId={uploadRetryId}
                  isFirst={index === 0}
                  isLast={index === lastIndex || index === lastIndex - 1}
                  busy={streaming}
                  versions={versions.get(message.id) ?? EMPTY_VERSIONS}
                  onSelectVersion={selectVersion}
                />
              ) : (
                <AssistantMessage
                  key={message.id}
                  sessionId={session.id}
                  message={message}
                  isLast={index === lastIndex}
                  streaming={streaming && index === lastIndex}
                  busy={streaming}
                  versions={versions.get(message.id) ?? EMPTY_VERSIONS}
                  onSelectVersion={selectVersion}
                />
              )
            })}
          </div>
        </div>
        {footer}
      </div>
    </ScrollToBottomContext.Provider>
  )
}
