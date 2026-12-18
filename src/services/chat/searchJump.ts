import { create } from 'zustand'

/** 从搜索结果点进会话时要定位的消息；nonce 区分同一目标被反复点击。 */
export type SearchJump = {
  sessionId: string
  messageId: string
  nonce: number
}

let sequence = 0

/** 待处理的跳转请求；消息列表渲染到目标后自行清空。 */
export const useSearchJump = create<{ target: SearchJump | null }>(() => ({ target: null }))

export const requestSearchJump = (sessionId: string, messageId: string) => {
  useSearchJump.setState({ target: { sessionId, messageId, nonce: ++sequence } })
}

export const clearSearchJump = (nonce: number) => {
  useSearchJump.setState((state) =>
    state.target?.nonce === nonce ? { target: null } : state
  )
}
