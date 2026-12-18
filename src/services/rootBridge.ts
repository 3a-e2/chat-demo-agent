import { useSettings } from './settings.js'

/** 原生 RootBridge 插件：root 通讯桥的状态查询与「启用 su」开关 */
export type RootBridgeStatus = {
  supported: boolean
  granted: boolean
  enabled: boolean
  running: boolean
}

type RootBridgePlugin = {
  status?: () => Promise<RootBridgeStatus>
  setEnabled?: (options: { enabled: boolean }) => Promise<{
    ok: boolean
    enabled: boolean
    running: boolean
    granted: boolean
    error?: string
  }>
}

const plugin = (): RootBridgePlugin | null => {
  const capacitor = (
    globalThis as { Capacitor?: { Plugins?: Record<string, unknown> } }
  ).Capacitor
  const current = capacitor?.Plugins?.RootBridge
  if (!current || typeof current !== 'object') {
    return null
  }
  return typeof (current as RootBridgePlugin).setEnabled === 'function'
    ? (current as RootBridgePlugin)
    : null
}

/** 是否具备原生 root 桥（浏览器预览里没有） */
export const hasRootBridge = () => plugin() !== null

export const getRootBridgeStatus = async (): Promise<RootBridgeStatus | null> => {
  const current = plugin()
  if (!current?.status) {
    return null
  }
  try {
    return await current.status()
  } catch {
    return null
  }
}

/**
 * 开关「启用 su」：原生侧会同步启动/停止 su -c 通讯桥，并把开关写进 SharedPreferences，
 * 终端和 Agent 都读同一份状态。返回 null 表示当前环境没有原生桥。
 */
export const applyRootBridgeEnabled = async (enabled: boolean) => {
  const current = plugin()
  if (!current?.setEnabled) {
    return null
  }
  try {
    return await current.setEnabled({ enabled })
  } catch (error) {
    return {
      ok: false,
      enabled: false,
      running: false,
      granted: false,
      error: error instanceof Error ? error.message : String(error),
    }
  }
}

/** App 启动时把本地保存的开关重新同步给原生：之前开着的话把桥拉起来 */
export const restoreSuBridge = () => {
  if (!hasRootBridge() || !useSettings.getState().suEnabled) {
    return
  }
  void applyRootBridgeEnabled(true)
}
