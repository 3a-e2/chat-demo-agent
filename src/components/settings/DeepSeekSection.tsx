import { useCallback, useEffect, useRef, useState } from 'react'
import { ApiError, fetchModelList } from '../../services/api/client.js'
import { classifyApiError } from '../../services/api/errors.js'
import {
  DEFAULT_DEEPSEEK_MODEL,
  setDeepSeekModel,
  useSettings,
} from '../../services/settings.js'
import { useTranslate } from '../../i18n/index.js'
import { Select } from '../base/Select.js'
import { ApiKeyConfirm, ApiKeyField } from './ApiKeyField.js'
import type { useApiKeyEditor } from './ApiKeyField.js'
import styles from './Settings.module.css'

/**
 * DeepSeek 官方接口：填写 API Key 后从官方 /models 拉取模型列表，用户自行选择模型。
 * 保存 Key 后自动拉取一次，也支持手动重新拉取。
 */
export const DeepSeekSection = ({ editor }: { editor: ReturnType<typeof useApiKeyEditor> }) => {
  const t = useTranslate()
  const apiKey = editor.apiKey
  const savedModel = useSettings((state) => state.deepseekModel) || DEFAULT_DEEPSEEK_MODEL
  const [models, setModels] = useState<string[]>([])
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const attemptedKeyRef = useRef<string | null>(null)
  const requestRef = useRef(0)

  const describeError = useCallback(
    (cause: unknown) => {
      if (cause instanceof ApiError && cause.localMessage) {
        return t(cause.localMessage.key, cause.localMessage.params)
      }
      if (classifyApiError(cause) === 'network') {
        return t('apiKeyNetworkError')
      }
      return cause instanceof Error ? cause.message : String(cause)
    },
    [t]
  )

  const load = useCallback(
    async (key: string) => {
      if (!key) {
        return
      }
      const requestId = ++requestRef.current
      setLoading(true)
      setError(null)
      try {
        const list = await fetchModelList(key)
        if (requestId === requestRef.current) {
          setModels(list)
        }
      } catch (cause) {
        if (requestId === requestRef.current) {
          setError(t('deepseekModelsFetchFailed', { message: describeError(cause) }))
        }
      } finally {
        if (requestId === requestRef.current) {
          setLoading(false)
        }
      }
    },
    [describeError, t]
  )

  // 保存了（或已有）API Key 时自动拉取模型列表；换 Key 后重新拉取
  useEffect(() => {
    if (apiKey && attemptedKeyRef.current !== apiKey) {
      attemptedKeyRef.current = apiKey
      void load(apiKey)
    }
  }, [apiKey, load])

  useEffect(
    () => () => {
      requestRef.current += 1
    },
    []
  )

  const options = models.length
    ? Array.from(new Set(models.includes(savedModel) ? models : [savedModel, ...models]))
    : [savedModel]

  return (
    <>
      <div className={styles.cell}>
        <div className={styles.apiKey}>
          <div className={styles.label}>{t('deepseekApiTitle')}</div>
          <div className={styles.description}>{t('deepseekApiDescription')}</div>
        </div>
      </div>
      <ApiKeyField editor={editor} />
      <div className={styles.cell}>
        <div className={styles.apiKey}>
          <div className={styles.label}>{t('deepseekModelLabel')}</div>
          <div className={styles.modelRow}>
            <Select
              ariaLabel={t('deepseekModelLabel')}
              className={styles.modelSelect}
              value={savedModel}
              options={options.map((id) => ({ value: id, label: id }))}
              disabled={loading}
              onChange={setDeepSeekModel}
            />
            <button
              type="button"
              className={styles.saveButton}
              disabled={!apiKey || loading}
              onClick={() => {
                if (apiKey) {
                  void load(apiKey)
                }
              }}
            >
              {loading ? t('deepseekModelsLoading') : t('deepseekModelsFetch')}
            </button>
          </div>
          {error ? <div className={styles.error}>{error}</div> : null}
          <div className={styles.description}>{t('deepseekModelHint')}</div>
          {apiKey ? (
            <div className={styles.description}>
              {t('deepseekModelCurrent', { model: savedModel })}
            </div>
          ) : null}
        </div>
      </div>
      <ApiKeyConfirm editor={editor} />
    </>
  )
}
