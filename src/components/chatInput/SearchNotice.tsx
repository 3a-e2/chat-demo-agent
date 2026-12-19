import { useTranslate } from '../../i18n/index.js'
import { isCustomProvider, supportsOfficialWebTools } from '../../services/api/provider.js'
import {
  DEFAULT_DEEPSEEK_MODEL,
  setDeepSeekModel,
  useSettings,
} from '../../services/settings.js'
import { showToast } from '../base/toastState.js'
import styles from './SearchNotice.module.css'

/**
 * 聊天框下方的联网途径提示：
 * 选了非 Flash 模型（如 Pro）并开启智能搜索时，说明本轮走的是非官方 Bing 搜索，可一键切回 Flash。
 */
export const SearchNotice = () => {
  const t = useTranslate()
  const model = useSettings((state) => state.deepseekModel)
  const search = useSettings((state) => state.search)
  const providerMode = useSettings((state) => state.providerMode)
  const customBaseUrl = useSettings((state) => state.customBaseUrl)
  const customApiKey = useSettings((state) => state.customApiKey)
  const current = model.trim() || DEFAULT_DEEPSEEK_MODEL
  const customActive = isCustomProvider({
    apiKey: null,
    providerMode,
    customBaseUrl,
    customApiKey,
    customModel: '',
  })
  if (!search || customActive || supportsOfficialWebTools(current)) {
    return null
  }
  return (
    <div className={styles.notice}>
      <span>{t('nonOfficialSearchHint')}</span>
      <button
        type="button"
        className={styles.switch}
        onClick={() => {
          setDeepSeekModel(DEFAULT_DEEPSEEK_MODEL)
          showToast({ key: 'nonOfficialSearchSwitched' })
        }}
      >
        {t('nonOfficialSearchSwitch')}
      </button>
    </div>
  )
}
