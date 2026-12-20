export type TerminalProgress = {
  operation: 'backup' | 'restore'
  percent: number
  message?: string
}

type TerminalListener = { remove?: () => Promise<void> | void }

type TerminalPlugin = {
  open?: (options?: { mode?: string }) => Promise<void>
  backup?: () => Promise<{ path?: string }>
  restore?: () => Promise<{ canceled?: boolean; restored?: boolean }>
  addListener?: (
    event: string,
    listener: (progress: TerminalProgress) => void
  ) => Promise<TerminalListener> | TerminalListener
}

const plugin = (): TerminalPlugin | undefined =>
  (globalThis as { Capacitor?: { Plugins?: Record<string, TerminalPlugin> } }).Capacitor?.Plugins
    ?.TermuxTerminal

/** 订阅原生打包 / 恢复进度，返回取消订阅函数 */
export const onNativeTerminalProgress = (listener: (progress: TerminalProgress) => void) => {
  const handle = plugin()?.addListener?.('progress', listener)
  return () => {
    void Promise.resolve(handle)
      .then((value) => value?.remove?.())
      .catch(() => {})
  }
}

/** 终端是原生页面，只有装进 APK 里跑的时候才存在；浏览器里恒为 false。 */
export const hasNativeTerminal = () => typeof plugin()?.open === 'function'

/** 拉起原生终端页：ubuntu 进 proot Ubuntu，android 进 /system/bin/sh。 */
export const openNativeTerminal = async (mode: 'ubuntu' | 'android' = 'ubuntu') => {
  const open = plugin()?.open
  if (!open) {
    return false
  }
  await open({ mode })
  return true
}

/** 打包 Ubuntu 终端环境为 tar.gz，保存到 Download，返回保存位置 */
export const backupNativeTerminal = async () => {
  const backup = plugin()?.backup
  if (!backup) {
    return null
  }
  const result = await backup()
  return result.path ?? null
}

/** 唤起系统文件选择器挑 tar.gz 备份并恢复；取消返回 canceled */
export const restoreNativeTerminal = async () => {
  const restore = plugin()?.restore
  if (!restore) {
    return null
  }
  return restore()
}
