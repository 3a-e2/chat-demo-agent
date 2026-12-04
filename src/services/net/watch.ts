import { showToast } from '../../components/base/toastState.js'
import { translate } from '../../i18n/index.js'
import { useChatStore } from '../chat/store.js'

/** 当前会话最后一条回答是不是「因为断网失败」——只有这种情况下才值得提示网络恢复 */
const hasNetworkError = () => {
  const { activeId, sessionCache, streaming } = useChatStore.getState()
  if (!activeId || streaming[activeId]) {
    return false
  }
  const last = sessionCache[activeId]?.messages.at(-1)
  return last?.role === 'assistant' && last.status === 'error' && last.error?.kind === 'network'
}

/**
 * 网络状态监听。
 * 断网时请求失败，界面上是「网络异常」；恢复网络后要把这条提示换掉，否则用户会以为
 * 还连不上——其实只是提示没更新。
 *
 * 两个来源：
 * - 浏览器的 online / offline（Chromium 依赖 ACCESS_NETWORK_STATE 才能感知，清单里已补）；
 * - 原生 ConnectivityManager 的回调（MainActivity.watchNetwork 派发的 app:online），
 *   飞行模式切换、WebView 没收到系统广播时靠它兜底。
 */
export const watchNetwork = () => {
  let offline = navigator.onLine === false

  const markOffline = () => {
    offline = true
  }

  const markOnline = () => {
    const recovered = offline
    offline = false
    // 只提示、不自动重发：自动重发会多分出一条回答版本，用户自己点重试更干净
    if (recovered || hasNetworkError()) {
      showToast(translate('networkRestoredToast'))
    }
  }

  window.addEventListener('offline', markOffline)
  window.addEventListener('online', markOnline)
  // 原生回调走这条，事件名与 MainActivity 里派发的保持一致
  window.addEventListener('app:online', markOnline)
}
