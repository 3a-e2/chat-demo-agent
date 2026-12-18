import { createRoot } from 'react-dom/client'
import { App } from './app/App.js'
import { setupTheme } from './app/theme.js'
import { ensureKatex } from './services/markdown/katex.js'
import { watchNetwork } from './services/net/watch.js'
import { restoreSuBridge } from './services/rootBridge.js'
import './app/theme.css'
import './app/global.css'

ensureKatex()
setupTheme()
watchNetwork()
restoreSuBridge()

createRoot(document.getElementById('root') as HTMLElement).render(<App />)
