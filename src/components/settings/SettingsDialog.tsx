import clsx from 'clsx'
import { useEffect, useRef, useState, type ReactNode } from 'react'
import {
  IconDarkOutline16,
  IconDataOutline16,
  IconInfoOutline16,
  IconDownloadOutline16,
  IconEditOutline16,
  IconFollowsystemOutline16,
  IconLightOutline16,
  IconLinkOutline16,
  IconSettingsOutline16,
  IconTerminalOutline16,
  IconUploadOutline14,
} from '../base/icons.js'
import {
  BackupError,
  clearHistory,
  exportHistory,
  importHistory,
} from '../../services/chat/backup.js'
import { useChatStore } from '../../services/chat/store.js'
import { regionCodes, getRegionName, provinces } from '../../services/location.js'
import {
  MAX_TOOL_CALLS_MAX,
  MAX_TOOL_CALLS_MIN,
  isChineseBrowser,
  setLocale,
  setLocation,
  setMaxToolCalls,
  setProotArgs,
  setProviderMode,
  setSuEnabled,
  setSystemPromptInject,
  setThemePreference,
  setTtsVoice,
  useSettings,
  type ProviderMode,
  type TerminalEnv,
  type ThemePreference,
} from '../../services/settings.js'
import {
  applyRootBridgeEnabled,
  getRootBridgeStatus,
  hasRootBridge,
} from '../../services/rootBridge.js'
import { useTranslate, type TranslationKey, type TranslationMessage } from '../../i18n/index.js'
import {
  backupNativeTerminal,
  factoryResetNativeTerminal,
  fixNativeTerminalOwnership,
  getNativeProotArgs,
  hasNativeTerminal,
  onNativeTerminalProgress,
  openNativeTerminal,
  restoreNativeTerminal,
  setNativeProotArgs,
  type TerminalProgress,
} from '../agent/terminalBridge.js'
import { Button } from '../base/Button.js'
import { Modal } from '../base/Modal.js'
import { Select } from '../base/Select.js'
import { showToast } from '../base/toastState.js'
import { useApiKeyEditor } from './ApiKeyField.js'
import { DeepSeekSection } from './DeepSeekSection.js'
import { CustomApiSection } from './CustomApiSection.js'
import { closeSettings, useSettingsDialog, type SettingsSection } from './settingsDialogState.js'
import styles from './Settings.module.css'

/**
 * 设置弹窗：分「通用设置」（主题、语言、朗读音色、位置）、「模型与接口」（DeepSeek 官方接口、第三方接口）、
 * 「AI 管理」（提示词注入）、「终端管理」、「数据管理」（导入、导出、删除）与「关于」。
 * 桌面端为居中弹窗、左侧导航；移动端为底部弹层、导航横排在内容上方
 */
export const SettingsDialog = () => {
  const open = useSettingsDialog((state) => state.open)
  return open ? <SettingsContent /> : null
}

const sections: { value: SettingsSection; label: TranslationKey; icon: ReactNode }[] = [
  {
    value: 'general',
    label: 'settingDialogAsideGeneralOptionLabel',
    icon: <IconSettingsOutline16 />,
  },
  { value: 'model', label: 'settingDialogAsideModelOptionLabel', icon: <IconLinkOutline16 /> },
  { value: 'ai', label: 'settingDialogAsideAiOptionLabel', icon: <IconEditOutline16 /> },
  {
    value: 'terminal',
    label: 'settingDialogAsideTerminalOptionLabel',
    icon: <IconTerminalOutline16 />,
  },
  { value: 'data', label: 'settingDialogAsideDataOptionLabel', icon: <IconDataOutline16 /> },
  { value: 'about', label: 'aboutSectionLabel', icon: <IconInfoOutline16 /> },
]

/** 关于页的静态信息；联系方式直接改这里。 */
const ABOUT = {
  author: '3a-e2',
  repository: 'https://github.com/3a-e2/chat-demo-agent/',
  contact: 'QQ：1817607408 / 3995216526',
  contactEmail: '1817607408@qq.com',
}

const providerOptions: { value: ProviderMode; label: TranslationKey }[] = [
  { value: 'deepseek', label: 'providerModeDeepSeek' },
  { value: 'custom', label: 'providerModeCustom' },
]

/** 接口来源：明确选择官方或第三方，结果立即持久化，不再靠第三方留空来推断 */
const ProviderSetting = () => {
  const t = useTranslate()
  const providerMode = useSettings((state) => state.providerMode)
  const label = t('providerModeLabel')
  return (
    <div className={styles.cell}>
      <div className={styles.apiKey}>
        <div className={styles.label}>{label}</div>
        <div role="radiogroup" aria-label={label} className={styles.providerOptions}>
          {providerOptions.map((option) => (
            <button
              key={option.value}
              type="button"
              role="radio"
              aria-checked={providerMode === option.value}
              className={clsx(
                styles.providerOption,
                providerMode === option.value && styles.providerOptionSelected
              )}
              onClick={() => setProviderMode(option.value)}
            >
              {t(option.label)}
            </button>
          ))}
        </div>
        <div className={styles.description}>
          {providerMode === 'deepseek'
            ? t('providerModeDeepSeekHint')
            : t('providerModeCustomHint')}
        </div>
      </div>
    </div>
  )
}

/** AI 管理：目前只有提示词注入，保存后每次请求都会拼进 system */
const AiSection = () => {
  const t = useTranslate()
  const saved = useSettings((state) => state.systemPromptInject)
  const [value, setValue] = useState(saved)
  const save = () => {
    const next = value.trim()
    setSystemPromptInject(next)
    setValue(next)
    showToast({ key: 'customApiSaved' })
  }
  return (
    <>
      <div className={styles.cell}>
        <div className={styles.apiKey}>
          <div className={styles.label}>{t('aiPromptInjectTitle')}</div>
        <div className={styles.description}>{t('aiPromptInjectDescription')}</div>
        <textarea
          className={styles.promptTextarea}
          rows={6}
          spellCheck={false}
          placeholder={t('aiPromptInjectPlaceholder')}
          value={value}
          onChange={(event) => setValue(event.target.value)}
        />
        <div className={styles.customFooter}>
          <span className={styles.description}>
            {saved.trim()
              ? t('aiPromptInjectActive', { count: saved.trim().length })
              : t('aiPromptInjectEmpty')}
          </span>
          <button type="button" className={styles.saveButton} onClick={save}>
            {t('customApiSave')}
          </button>
        </div>
          <div className={styles.description}>{t('aiPromptInjectHint')}</div>
        </div>
      </div>
      <MaxToolCallsSetting />
    </>
  )
}

/** 单轮对话的 Agent 工具调用上限：整数输入，越界或非法值时禁用保存 */
const MaxToolCallsSetting = () => {
  const t = useTranslate()
  const saved = useSettings((state) => state.maxToolCalls)
  const [value, setValue] = useState(String(saved))
  const trimmed = value.trim()
  const parsed = Number(trimmed)
  const valid =
    trimmed !== '' &&
    Number.isInteger(parsed) &&
    parsed >= MAX_TOOL_CALLS_MIN &&
    parsed <= MAX_TOOL_CALLS_MAX
  const save = () => {
    if (!valid) {
      return
    }
    setValue(String(setMaxToolCalls(parsed)))
    showToast({ key: 'customApiSaved' })
  }
  return (
    <div className={styles.cell}>
      <div className={styles.apiKey}>
        <div className={styles.label}>{t('aiMaxToolCallsTitle')}</div>
        <div className={styles.description}>{t('aiMaxToolCallsDescription')}</div>
        <div className={styles.toolCallsRow}>
          <input
            className={styles.customInput}
            type="number"
            inputMode="numeric"
            min={MAX_TOOL_CALLS_MIN}
            max={MAX_TOOL_CALLS_MAX}
            value={value}
            onChange={(event) => setValue(event.target.value)}
            onKeyDown={(event) => {
              if (event.key === 'Enter' && !event.nativeEvent.isComposing) {
                save()
              }
            }}
          />
          <button type="button" className={styles.saveButton} disabled={!valid} onClick={save}>
            {t('customApiSave')}
          </button>
        </div>
        <div className={styles.description}>
          {valid
            ? t('aiMaxToolCallsHint', { count: saved })
            : t('aiMaxToolCallsInvalid', { min: MAX_TOOL_CALLS_MIN, max: MAX_TOOL_CALLS_MAX })}
        </div>
      </div>
    </div>
  )
}

const errorText = (error: unknown) => (error instanceof Error ? error.message : String(error))

/** 终端管理：原生终端两个入口，proot Ubuntu 与 Android 原生 shell 各开各的窗口 */

const TerminalSection = () => {
  const t = useTranslate()
  const [busy, setBusy] = useState<'backup' | 'restore' | 'fix' | 'reset' | null>(null)
  const [progress, setProgress] = useState<TerminalProgress | null>(null)
  const [resetConfirm, setResetConfirm] = useState(false)
  const active = useRef<TerminalProgress['operation'] | null>(null)
  useEffect(
    () =>
      onNativeTerminalProgress((next) => {
        if (next && next.operation === active.current) {
          const percent = Number.isFinite(next.percent)
            ? Math.max(0, Math.min(100, next.percent))
            : 0
          setProgress({ ...next, percent })
        }
      }),
    []
  )
  const open = async (mode: TerminalEnv) => {
    if (!hasNativeTerminal()) {
      showToast(t('agentTerminalWebOnly'))
      return
    }
    if (!(await openNativeTerminal(mode))) {
      showToast(t('agentTerminalWebOnly'))
    }
  }
  const backup = async () => {
    if (!hasNativeTerminal()) {
      showToast(t('agentTerminalWebOnly'))
      return
    }
    active.current = 'backup'
    setBusy('backup')
    setProgress({ operation: 'backup', percent: 0, message: t('terminalBackupBusy') })
    try {
      const path = await backupNativeTerminal()
      showToast(
        path
          ? t('terminalBackupSaved', { path })
          : t('terminalBackupFailed', { message: t('agentTerminalWebOnly') })
      )
    } catch (error) {
      showToast(t('terminalBackupFailed', { message: errorText(error) }))
    } finally {
      active.current = null
      setProgress(null)
      setBusy(null)
    }
  }
  const restore = async () => {
    if (!hasNativeTerminal()) {
      showToast(t('agentTerminalWebOnly'))
      return
    }
    active.current = 'restore'
    setBusy('restore')
    try {
      const result = await restoreNativeTerminal()
      if (result?.restored) {
        showToast(t('terminalRestoreDone'))
      }
    } catch (error) {
      showToast(t('terminalRestoreFailed', { message: errorText(error) }))
    } finally {
      active.current = null
      setProgress(null)
      setBusy(null)
    }
  }
  const fixOwnership = async () => {
    if (!hasNativeTerminal()) {
      showToast(t('agentTerminalWebOnly'))
      return
    }
    setBusy('fix')
    try {
      await fixNativeTerminalOwnership()
      showToast(t('terminalFixOwnershipDone'))
    } catch (error) {
      showToast(t('terminalFixOwnershipFailed', { message: errorText(error) }))
    } finally {
      setBusy(null)
    }
  }
  const factoryReset = async () => {
    setResetConfirm(false)
    if (!hasNativeTerminal()) {
      showToast(t('agentTerminalWebOnly'))
      return
    }
    active.current = 'reset'
    setBusy('reset')
    setProgress({ operation: 'reset', percent: 0, message: t('terminalFactoryResetBusy') })
    try {
      await factoryResetNativeTerminal()
      showToast(t('terminalFactoryResetDone'))
    } catch (error) {
      showToast(t('terminalFactoryResetFailed', { message: errorText(error) }))
    } finally {
      active.current = null
      setProgress(null)
      setBusy(null)
    }
  }
  const progressKey = {
    backup: 'terminalBackupTitle',
    restore: 'terminalRestoreTitle',
    reset: 'terminalFactoryResetTitle',
  } as const
  const busyKey = {
    backup: 'terminalBackupBusy',
    restore: 'terminalRestoreBusy',
    reset: 'terminalFactoryResetBusy',
  } as const
  return (
    <>
      <SettingCell
        label={t('settingsTerminalUbuntu')}
        description={t('settingsTerminalUbuntuDesc')}
        status={null}
        action={
          <Button variant="outlined" size="m" onClick={() => void open('ubuntu')}>
            {t('agentTerminalOpen')}
          </Button>
        }
      />
      <SettingCell
        label={t('settingsTerminalAndroid')}
        description={t('settingsTerminalAndroidDesc')}
        status={null}
        action={
          <Button variant="outlined" size="m" onClick={() => void open('android')}>
            {t('agentTerminalOpen')}
          </Button>
        }
      />
      <SettingCell
        label={t('terminalBackupTitle')}
        description={t('terminalBackupDesc')}
        status={null}
        action={
          <Button
            variant="outlined"
            size="m"
            disabled={busy !== null}
            onClick={() => void backup()}
          >
            {busy === 'backup' ? t('terminalBackupBusy') : t('terminalBackupAction')}
          </Button>
        }
      />
      <SettingCell
        label={t('terminalRestoreTitle')}
        description={t('terminalRestoreDesc')}
        status={null}
        action={
          <Button
            variant="outlined"
            size="m"
            disabled={busy !== null}
            onClick={() => void restore()}
          >
            {busy === 'restore' ? t('terminalRestoreBusy') : t('terminalRestoreAction')}
          </Button>
        }
      />
      <ProotArgsSetting />
      <SettingCell
        label={t('terminalRecoverTitle')}
        description={t('terminalRecoverDesc')}
        status={null}
        action={
          <div className={styles.recoverActions}>
            <Button
              variant="outlined"
              size="m"
              disabled={busy !== null}
              onClick={() => void fixOwnership()}
            >
              {busy === 'fix' ? t('terminalFixOwnershipBusy') : t('terminalFixOwnershipAction')}
            </Button>
            <Button
              variant="dangerOutlined"
              size="m"
              disabled={busy !== null}
              onClick={() => setResetConfirm(true)}
            >
              {busy === 'reset' ? t('terminalFactoryResetBusy') : t('terminalFactoryResetAction')}
            </Button>
          </div>
        }
      />
      {progress ? (
        <Modal
          title={t(progressKey[progress.operation as keyof typeof progressKey])}
          className={styles.importConfirm}
          onClose={() => {}}
        >
          <div className={styles.importProgress}>
            <div className={styles.importProgressText}>
              {progress.message ??
                t(busyKey[progress.operation as keyof typeof busyKey] ?? 'terminalRestoreBusy')}{' '}
              {Math.round(progress.percent)}%
            </div>
            <div className={styles.importProgressTrack}>
              <div
                className={styles.importProgressBar}
                style={{ width: `${progress.percent}%` }}
              />
            </div>
          </div>
        </Modal>
      ) : null}
      {resetConfirm ? (
        <Modal
          title={t('terminalFactoryResetConfirmTitle')}
          className={styles.deleteConfirm}
          onClose={() => setResetConfirm(false)}
          footer={
            <div className={styles.deleteActions}>
              <Button variant="outlined" autoFocus onClick={() => setResetConfirm(false)}>
                {t('cancel')}
              </Button>
              <Button variant="danger" onClick={() => void factoryReset()}>
                {t('terminalFactoryResetAction')}
              </Button>
            </div>
          }
        >
          {t('terminalFactoryResetConfirmContent')}
        </Modal>
      ) : null}
    </>
  )
}

/**
 * proot 挂载指令：直接把原生当前生效的原文摊在输入框里（含 proot 前缀），
 * 改完保存即同步到原生；留空 / 恢复默认 = 回到内置的自动探测。
 */
const ProotArgsSetting = () => {
  const t = useTranslate()
  const saved = useSettings((state) => state.prootArgs)
  const [value, setValue] = useState(saved)
  useEffect(() => {
    let alive = true
    void getNativeProotArgs()
      .then((result) => {
        if (!alive || !result || result.text.trim() === '') {
          return
        }
        setValue(result.text)
      })
      .catch((error) => {
        if (alive) {
          showToast(t('terminalProotArgsLoadFailed', { message: errorText(error) }))
        }
      })
    return () => {
      alive = false
    }
  }, [t])
  const save = async (next: string) => {
    setProotArgs(next)
    try {
      const result = await setNativeProotArgs(next)
      if (result) {
        setValue(result.text)
      }
    } catch (error) {
      showToast(t('terminalProotArgsLoadFailed', { message: errorText(error) }))
      return
    }
    showToast({ key: 'customApiSaved' })
  }
  return (
    <div className={styles.cell}>
      <div className={styles.apiKey}>
        <div className={styles.label}>{t('terminalProotArgsTitle')}</div>
        <div className={styles.description}>{t('terminalProotArgsDescription')}</div>
        <textarea
          className={styles.prootArgs}
          spellCheck={false}
          autoCapitalize="off"
          autoCorrect="off"
          rows={4}
          value={value}
          placeholder="proot --kill-on-exit --link2symlink -0 -r {rootfs} -b /dev -b /proc -b /sys"
          onChange={(event) => setValue(event.target.value)}
        />
        <div className={styles.description}>{t('terminalProotArgsHint')}</div>
        <div className={styles.prootArgsActions}>
          <button
            type="button"
            className={styles.prootArgsReset}
            onClick={() => void save('')}
          >
            {t('terminalProotArgsReset')}
          </button>
          <button type="button" className={styles.saveButton} onClick={() => void save(value)}>
            {t('customApiSave')}
          </button>
        </div>
      </div>
    </div>
  )
}

const SettingsContent = () => {
  const t = useTranslate()
  // 打开时按调用方指定的分组选中，之后在弹窗内切换
  const [section, setSection] = useState(() => useSettingsDialog.getState().section)
  const providerMode = useSettings((state) => state.providerMode)
  // 切换分组不丢失正在输入的 API Key 与导入状态
  const apiKeyEditor = useApiKeyEditor()
  const historyImport = useHistoryImport()
  const historyDelete = useHistoryDelete()
  const replacingHistory = useChatStore((state) => state.importingHistory)
  const historyBusy = historyImport.busy || historyDelete.busy || replacingHistory
  return (
    <>
      <Modal
        title={t('settings')}
        closable
        className={styles.dialog}
        mainClassName={styles.dialogMain}
        onClose={() => {
          if (!historyDelete.busy) {
            closeSettings()
          }
        }}
      >
        <div role="tablist" className={styles.navigation}>
          {sections.map((item) => (
            <button
              key={item.value}
              type="button"
              role="tab"
              aria-selected={section === item.value}
              className={clsx(styles.navItem, section === item.value && styles.navItemActive)}
              onClick={() => setSection(item.value)}
            >
              {item.icon}
              {t(item.label)}
            </button>
          ))}
        </div>
        <div role="tabpanel" className={styles.content}>
          {section === 'general' ? (
            <>
              <ThemeSetting />
              <LocaleSetting />
              <TtsVoiceSetting />
              <SuSetting />
              <LocationSetting />
            </>
          ) : section === 'model' ? (
            <>
              <ProviderSetting />
              {providerMode === 'deepseek' ? (
                <DeepSeekSection editor={apiKeyEditor} />
              ) : (
                <CustomApiSection />
              )}
            </>
          ) : section === 'ai' ? (
            <AiSection />
          ) : section === 'terminal' ? (
            <TerminalSection />
          ) : section === 'about' ? (
            <AboutSection />
          ) : (
            <>
              <ImportHistory historyImport={historyImport} disabled={historyBusy} />
              <ExportHistory disabled={historyBusy} />
              <SettingCell
                label={t('deleteAllSessions')}
                status={null}
                action={
                  <Button
                    variant="dangerOutlined"
                    size="m"
                    className={styles.cellButton}
                    disabled={historyBusy}
                    onClick={historyDelete.open}
                  >
                    {t('delete')}
                  </Button>
                }
              />
            </>
          )}
        </div>
      </Modal>
      {historyImport.file ? <ImportConfirm historyImport={historyImport} /> : null}
      {historyDelete.opened ? <DeleteAllConfirm historyDelete={historyDelete} /> : null}
    </>
  )
}

/** 删除确认保留在设置之上；失败可重试，成功只关闭确认弹窗。 */
const DeleteAllConfirm = ({
  historyDelete,
}: {
  historyDelete: ReturnType<typeof useHistoryDelete>
}) => {
  const t = useTranslate()
  return (
    <Modal
      title={t('deleteAllSessionsModalTitle')}
      className={styles.deleteConfirm}
      onClose={historyDelete.cancel}
      footer={
        <div className={styles.deleteActions} aria-busy={historyDelete.busy}>
          <Button
            variant="outlined"
            autoFocus
            disabled={historyDelete.busy}
            onClick={historyDelete.cancel}
          >
            {t('cancel')}
          </Button>
          <Button
            variant="danger"
            disabled={historyDelete.busy}
            onClick={() => void historyDelete.confirm()}
          >
            {t(historyDelete.busy ? 'historyDeleting' : 'deleteAllSessions')}
          </Button>
        </div>
      }
    >
      {t('deleteAllSessionsModalDescription')}
    </Modal>
  )
}

const useHistoryDelete = () => {
  const [opened, setOpened] = useState(false)
  const [busy, setBusy] = useState(false)
  const deleting = useRef(false)

  const confirm = async () => {
    if (deleting.current) {
      return
    }
    deleting.current = true
    setBusy(true)
    try {
      await clearHistory()
      setOpened(false)
      showToast({ key: 'historyDeleted' })
    } catch {
      showToast({ key: 'historyDeleteFailed', type: 'error' })
    } finally {
      deleting.current = false
      setBusy(false)
    }
  }

  return {
    opened,
    busy,
    open: () => setOpened(true),
    cancel: () => {
      if (!deleting.current) {
        setOpened(false)
      }
    },
    confirm,
  }
}

const LocationSetting = () => {
  const t = useTranslate()
  const locale = useSettings((state) => state.locale)
  const location = useSettings((state) => state.location)
  const province =
    location?.region === 'CN'
      ? provinces.find((item) => item.code === location.province)
      : undefined

  return (
    <SettingCell
      label={t('settingsLocation')}
      status={null}
      className={styles.locationCell}
      action={
        <div className={styles.locationSelectors}>
          {isChineseBrowser() ? (
            <>
              <Select
                ariaLabel={t('settingsLocationProvince')}
                className={styles.provinceSelect}
                value={province?.code ?? ''}
                placeholder={t('settingsLocationProvince')}
                options={provinces.map((item) => ({ value: item.code, label: item.name }))}
                onChange={(value) => {
                  if (value !== province?.code) {
                    setLocation({ region: 'CN', province: value })
                  }
                }}
              />
              <Select
                ariaLabel={t('settingsLocationCity')}
                className={styles.citySelect}
                value={province ? (location?.city ?? '') : ''}
                disabled={!province?.cities.length}
                placeholder={t('settingsLocationCity')}
                options={
                  province?.cities.map((item) => ({ value: item.code, label: item.name })) ?? []
                }
                onChange={(value) => {
                  if (province) {
                    setLocation({ region: 'CN', province: province.code, city: value })
                  }
                }}
              />
            </>
          ) : (
            <Select
              ariaLabel={t('settingsLocationRegion')}
              className={styles.regionSelect}
              value={location?.region ?? ''}
              placeholder={t('settingsLocationRegion')}
              options={regionCodes
                .map((code) => ({ value: code, label: getRegionName(code, locale) }))
                .sort((a, b) => a.label.localeCompare(b.label, locale))}
              onChange={(value) => setLocation({ region: value })}
            />
          )}
        </div>
      }
    />
  )
}

const LocaleSetting = () => {
  const t = useTranslate()
  const locale = useSettings((state) => state.locale)
  return (
    <SettingCell
      label={t('settingsLocalePreference')}
      status={null}
      action={
        <Select
          ariaLabel={t('settingsLocalePreference')}
          value={locale}
          options={[
            { value: 'zh-CN', label: t('settingsLocaleZhCN'), lang: 'zh-CN' },
            { value: 'en-US', label: t('settingsLocaleEnUS'), lang: 'en' },
          ]}
          onChange={setLocale}
        />
      }
    />
  )
}

/** 启用 su：默认关闭。切换时同步原生 root 通讯桥，成功才写本地偏好 */
const SuSetting = () => {
  const t = useTranslate()
  const suEnabled = useSettings((state) => state.suEnabled)
  const [supported, setSupported] = useState(() => hasRootBridge())
  const [busy, setBusy] = useState(false)

  useEffect(() => {
    let cancelled = false
    const refresh = async () => {
      const status = await getRootBridgeStatus()
      if (cancelled) {
        return
      }
      setSupported(status ? status.supported : hasRootBridge())
      // 本地开关开着但原生桥没同步上（比如刚被系统杀掉），按开关状态再拉一次
      if (status?.supported && !status.enabled && useSettings.getState().suEnabled) {
        const result = await applyRootBridgeEnabled(true)
        if (!cancelled && result && !result.ok) {
          setSuEnabled(false)
          showToast({ key: 'settingsSuFailed', type: 'error' })
        }
      }
    }
    void refresh()
    window.addEventListener('app:su-status', refresh)
    return () => {
      cancelled = true
      window.removeEventListener('app:su-status', refresh)
    }
  }, [])

  const toggle = async () => {
    if (busy) {
      return
    }
    setBusy(true)
    const next = !suEnabled
    const result = await applyRootBridgeEnabled(next)
    setBusy(false)
    if (!result) {
      showToast({ key: 'settingsSuUnavailable', type: 'error' })
      return
    }
    if (next && !result.ok) {
      showToast({ key: 'settingsSuFailed', type: 'error' })
      return
    }
    setSupported(true)
    setSuEnabled(next)
  }

  return (
    <SettingCell
      label={t('settingsSuLabel')}
      description={supported ? t('settingsSuDescription') : t('settingsSuUnavailable')}
      status={null}
      action={
        <button
          type="button"
          role="switch"
          aria-checked={suEnabled}
          aria-label={t('settingsSuLabel')}
          disabled={!supported || busy}
          className={clsx(styles.switch, suEnabled && styles.switchOn)}
          onClick={() => void toggle()}
        >
          <span className={styles.switchThumb} />
        </button>
      }
    />
  )
}

/** 朗读音色：stella（海星，女声）/ tide（暗潮，男声） */
const TtsVoiceSetting = () => {
  const t = useTranslate()
  const ttsVoice = useSettings((state) => state.ttsVoice)
  return (
    <SettingCell
      label={t('settingsTtsVoice')}
      status={null}
      action={
        <Select
          ariaLabel={t('settingsTtsVoice')}
          value={ttsVoice}
          options={[
            { value: 'stella', label: t('settingsTtsVoiceStella') },
            { value: 'tide', label: t('settingsTtsVoiceTide') },
          ]}
          onChange={setTtsVoice}
        />
      }
    />
  )
}

/** 覆盖导入的二次确认，叠在设置弹窗上：导入期间原地显示进度，失败就地显示原因 */
const ImportConfirm = ({ historyImport }: { historyImport: ReturnType<typeof useHistoryImport> }) => {
  const t = useTranslate()
  const { busy, progress, status, forceable } = historyImport
  const percent = progress && progress.total > 0 ? (progress.done / progress.total) * 100 : 0

  return (
    <Modal
      title={t('historyImportConfirmTitle')}
      className={styles.importConfirm}
      onClose={historyImport.cancel}
      footer={
        <>
          <Button variant="outlined" size="m" autoFocus disabled={busy} onClick={historyImport.cancel}>
            {t('cancel')}
          </Button>
          {forceable ? (
            <Button variant="dangerOutlined" size="m" onClick={() => void historyImport.force()}>
              {t('historyImportForce')}
            </Button>
          ) : null}
          <Button
            variant="dangerOutlined"
            size="m"
            disabled={busy || forceable}
            onClick={() => void historyImport.confirm()}
          >
            {busy ? t('historyImportRunning') : t('historyImportConfirm')}
          </Button>
        </>
      }
    >
      <div className={styles.importConfirmText}>{t('historyImportConfirmDescription')}</div>
      {busy ? (
        <div className={styles.importProgress}>
          <div className={styles.importProgressText}>
            {progress && progress.total > 0
              ? t('historyImportProgress', { done: progress.done, total: progress.total })
              : t('historyImportPreparing')}
          </div>
          <div className={styles.importProgressTrack}>
            <div className={styles.importProgressBar} style={{ width: `${percent}%` }} />
          </div>
        </div>
      ) : null}
      {status?.error ? (
        <div className={clsx(styles.importProgressText, styles.error)}>{t(status.key, status.params)}</div>
      ) : null}
      {forceable ? (
        <div className={styles.importProgressText}>{t('historyImportForceHint')}</div>
      ) : null}
    </Modal>
  )
}

const themeOptions: { value: ThemePreference; label: TranslationKey; icon: ReactNode }[] = [
  {
    value: 'light',
    label: 'avatarMenuSettingsDialogThemeSelectLightOption',
    icon: <IconLightOutline16 />,
  },
  {
    value: 'dark',
    label: 'avatarMenuSettingsDialogThemeSelectDarkOption',
    icon: <IconDarkOutline16 />,
  },
  {
    value: 'system',
    label: 'avatarMenuSettingsDialogThemeSelectSystemOption',
    icon: <IconFollowsystemOutline16 />,
  },
]

/**
 * 主题项：标题下方浅色 / 深色 / 跟随系统三个选块。
 * 与下方语言选项连续排列。
 */
const ThemeSetting = () => {
  const t = useTranslate()
  const themePreference = useSettings((state) => state.themePreference)
  const label = t('avatarMenuSettingsDialogThemeItemLabel')
  return (
    <div className={styles.theme}>
      {label}
      <div role="radiogroup" aria-label={label} className={styles.themeOptions}>
        {themeOptions.map((option) => (
          <button
            key={option.value}
            type="button"
            role="radio"
            aria-checked={themePreference === option.value}
            className={clsx(
              styles.themeOption,
              themePreference === option.value && styles.themeOptionSelected
            )}
            onClick={() => setThemePreference(option.value)}
          >
            {option.icon}
            {t(option.label)}
          </button>
        ))}
      </div>
    </div>
  )
}

/** `reason` 为失败原因的文案 key，展示时按当前语言翻译后填入 `message` 参数。 */
type Status = (TranslationMessage & { error?: boolean; reason?: TranslationKey }) | null

/** 导出失败附带原因：预期的错误用对应文案作原因，其他错误用错误信息。 */
const errorStatus = (key: TranslationKey, error: unknown): Status => ({
  key,
  ...(error instanceof BackupError
    ? { reason: error.key }
    : { params: { message: error instanceof Error ? error.message : String(error) } }),
  error: true,
})

/** 关于：作者、仓库、联系方式；链接用 a 标签，保证可右键复制、可中键新标签页打开。 */
const AboutSection = () => {
  const t = useTranslate()
  const [copied, setCopied] = useState(false)
  const copyContact = async () => {
    try {
      await navigator.clipboard.writeText(ABOUT.contactEmail)
      setCopied(true)
      setTimeout(() => setCopied(false), 2000)
    } catch {
      showToast({ key: 'copyFailed', type: 'error' })
    }
  }
  return (
    <>
      <SettingCell
        label={t('aboutRepositoryLabel')}
        description={ABOUT.repository}
        status={null}
        action={
          <a
            className={clsx(styles.cellButton, styles.aboutLink)}
            href={ABOUT.repository}
            target="_blank"
            rel="noopener noreferrer"
          >
            {t('aboutOpenLink')}
          </a>
        }
      />
      <SettingCell
        label={t('aboutContactLabel')}
        description={t('aboutContactDetail', {
          email: ABOUT.contactEmail,
          qq: '1817607408 / 3995216526',
        })}
        status={null}
        action={
          <Button variant="outlined" size="s" className={styles.cellButton} onClick={copyContact}>
            {copied ? t('copied') : t('copy')}
          </Button>
        }
      />
    </>
  )
}

const SettingCell = ({
  label,
  description,
  status,
  action,
  className,
}: {
  label: string
  description?: string
  status: Status
  action: ReactNode
  className?: string
}) => {
  const t = useTranslate()
  return (
    <div className={clsx(styles.cell, styles.row, className)}>
      <div className={styles.text}>
        <div className={styles.label}>{label}</div>
        {status || description ? (
          <div className={clsx(styles.description, status?.error && styles.error)}>
            {status
              ? t(status.key, status.reason ? { message: t(status.reason) } : status.params)
              : description}
          </div>
        ) : null}
      </div>
      {action}
    </div>
  )
}

/** 选文件后先提示覆盖；确认后执行导入，期间显示条目进度，失败时留在弹窗里给出原因。 */
const useHistoryImport = () => {
  const [file, setFile] = useState<File | null>(null)
  const [busy, setBusy] = useState(false)
  const [progress, setProgress] = useState<{ done: number; total: number } | null>(null)
  const [status, setStatus] = useState<Status>(null)
  /** 版本或结构对不上时，允许用户选择继续读（跳过读不懂的会话） */
  const [forceable, setForceable] = useState(false)
  const importing = useRef(false)

  const run = async (lenient: boolean) => {
    if (!file || importing.current) {
      return
    }
    importing.current = true
    setBusy(true)
    setForceable(false)
    setStatus(null)
    setProgress({ done: 0, total: 0 })
    try {
      const { count, skipped } = await importHistory(file, { lenient, onProgress: setProgress })
      setFile(null)
      setStatus(
        skipped
          ? { key: 'historyImportPartial', params: { count, skipped } }
          : { key: count === 1 ? 'historyImportedOne' : 'historyImported', params: { count } }
      )
    } catch (error) {
      const key = error instanceof BackupError ? error.key : 'historyImportFailed'
      setStatus({ key, error: true })
      if (
        !lenient &&
        (key === 'backupInvalidVersion' ||
          key === 'backupNewerVersion' ||
          key === 'backupIncomplete')
      ) {
        setForceable(true)
      } else {
        setFile(null)
      }
    } finally {
      importing.current = false
      setBusy(false)
      setProgress(null)
    }
  }

  return {
    file,
    busy,
    progress,
    status,
    forceable,
    select: (next: File) => {
      setForceable(false)
      setStatus(null)
      setFile(next)
    },
    cancel: () => {
      if (!importing.current) {
        setForceable(false)
        setFile(null)
      }
    },
    confirm: () => run(false),
    force: () => run(true),
  }
}

/** 导入 = 覆盖：用选中文件替换本地全部会话与附件。 */
const ImportHistory = ({
  historyImport,
  disabled,
}: {
  historyImport: ReturnType<typeof useHistoryImport>
  disabled: boolean
}) => {
  const t = useTranslate()
  const inputRef = useRef<HTMLInputElement>(null)

  return (
    <SettingCell
      label={t('historyImport')}
      description={t('historyImportDescription')}
      status={historyImport.status}
      action={
        <>
          <Button
            variant="outlined"
            size="m"
            className={clsx(styles.cellButton, styles.uploadButton)}
            disabled={disabled}
            onClick={() => inputRef.current?.click()}
          >
            <IconUploadOutline14 />
            {t('upload')}
          </Button>
          <input
            ref={inputRef}
            type="file"
            accept=".zip,application/zip,application/x-zip-compressed"
            hidden
            onChange={(event) => {
              const file = event.target.files?.[0]
              event.target.value = ''
              if (file) {
                historyImport.select(file)
              }
            }}
          />
        </>
      }
    />
  )
}

/** 将全部会话及图片导出为 ZIP 文件并下载 */
const ExportHistory = ({ disabled }: { disabled: boolean }) => {
  const t = useTranslate()
  const empty = useChatStore((state) => state.sessions.length === 0)
  const [busy, setBusy] = useState(false)
  const [status, setStatus] = useState<Status>(null)

  const onExport = async () => {
    setBusy(true)
    setStatus(null)
    try {
      const { name, blob } = await exportHistory()
      const url = URL.createObjectURL(blob)
      const link = document.createElement('a')
      link.href = url
      link.download = name
      link.click()
      setTimeout(() => URL.revokeObjectURL(url), 10_000)
    } catch (error) {
      setStatus(errorStatus('historyExportFailed', error))
    } finally {
      setBusy(false)
    }
  }

  return (
    <SettingCell
      label={t('exportAllLabel')}
      description={t('historyExportDescription')}
      status={status}
      action={
        <Button
          variant="outlined"
          size="m"
          className={styles.cellButton}
          disabled={disabled || busy || empty}
          onClick={() => void onExport()}
        >
          <IconDownloadOutline16 />
          {t('exportAllDownload')}
        </Button>
      }
    />
  )
}
