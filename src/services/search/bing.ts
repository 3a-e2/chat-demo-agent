import { Capacitor, CapacitorHttp } from '@capacitor/core'

/**
 * 非官方联网工具：直接抓取 Bing 搜索结果页并解析，再按需抓取网页正文。
 * 逻辑对应 AstrBot 的 bing_search 插件（main.py），在端上跑：
 * - 原生端（Capacitor Android）走 CapacitorHttp 原生请求，不受 WebView 的 CORS 限制；
 * - 浏览器端退化为普通 fetch，Bing 未放行跨域时会失败并如实回报。
 */

const SEARCH_MAX_RESULTS = 5
const FETCH_MAX_CHARS = 6000
const FETCH_LINK_LIMIT = 20
const TIMEOUT_MS = 15_000

const UA =
  'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36'

const HEADERS = {
  'User-Agent': UA,
  'Accept-Language': 'zh-CN,zh;q=0.9,en;q=0.8',
  Referer: 'https://www.bing.com/',
}

const getText = async (url: string, signal?: AbortSignal): Promise<string> => {
  if (Capacitor.isNativePlatform()) {
    const response = await CapacitorHttp.get({
      url,
      headers: HEADERS,
      responseType: 'text',
      connectTimeout: TIMEOUT_MS,
      readTimeout: TIMEOUT_MS,
    })
    if (response.status < 200 || response.status >= 300) {
      throw new Error(`HTTP ${response.status}`)
    }
    const data = response.data
    return typeof data === 'string' ? data : JSON.stringify(data)
  }
  const response = await fetch(url, { headers: HEADERS, signal })
  if (!response.ok) {
    throw new Error(`HTTP ${response.status}`)
  }
  return response.text()
}

/** Bing 跳转链接形如 ...?u=a1<base64url>&ntb=1，还原成真实 URL */
const decodeBingLink = (link: string): string => {
  if (!link || !link.includes('bing.com/ck/a')) {
    return link
  }
  const match = /[?&]u=a1([A-Za-z0-9_-]+)/.exec(link)
  if (!match) {
    return link
  }
  let b64 = match[1]
  b64 += '='.repeat((4 - (b64.length % 4)) % 4)
  try {
    const binary = atob(b64.replace(/-/g, '+').replace(/_/g, '/'))
    const bytes = Uint8Array.from(binary, (char) => char.charCodeAt(0))
    const real = new TextDecoder().decode(bytes)
    return real.startsWith('http') ? real : link
  } catch {
    return link
  }
}

export const bingSearch = async (query: string, signal?: AbortSignal): Promise<string> => {
  const keyword = query.trim()
  if (!keyword) {
    return '搜索关键词为空'
  }
  let page = ''
  let lastError: unknown
  for (let attempt = 0; attempt < 2; attempt += 1) {
    try {
      page = await getText(
        `https://www.bing.com/search?q=${encodeURIComponent(keyword)}`,
        signal
      )
      break
    } catch (error) {
      lastError = error
      if (attempt === 0) {
        await new Promise((resolve) => setTimeout(resolve, 1000))
      }
    }
  }
  if (!page) {
    return `搜索请求失败: ${lastError instanceof Error ? lastError.message : String(lastError)}`
  }
  const doc = new DOMParser().parseFromString(page, 'text/html')
  const results: string[] = []
  for (const item of Array.from(doc.querySelectorAll('li.b_algo'))) {
    const anchor = item.querySelector('h2 a')
    if (!anchor) {
      continue
    }
    const title = (anchor.textContent ?? '').trim()
    const link = decodeBingLink(anchor.getAttribute('href') ?? '')
    const snippet = (item.querySelector('p')?.textContent ?? '').trim()
    if (title) {
      results.push(`【${title}】\n${snippet}\n${link}`)
    }
    if (results.length >= SEARCH_MAX_RESULTS) {
      break
    }
  }
  return results.length > 0 ? results.join('\n\n') : '未找到相关搜索结果'
}

/** 把 HTML 转成纯文本：去掉脚本、样式、导航等噪音 */
const htmlToText = (html: string): string => {
  const doc = new DOMParser().parseFromString(html, 'text/html')
  for (const node of Array.from(
    doc.querySelectorAll('script, style, nav, header, footer, noscript')
  )) {
    node.remove()
  }
  return (doc.body?.textContent ?? '').replace(/\s+/g, ' ').trim()
}

const extractLinks = (html: string): string[] => {
  const doc = new DOMParser().parseFromString(html, 'text/html')
  const links: string[] = []
  for (const anchor of Array.from(doc.querySelectorAll('a[href]'))) {
    const href = anchor.getAttribute('href') ?? ''
    if (!/^https?:\/\//i.test(href) || links.includes(href)) {
      continue
    }
    links.push(href)
    if (links.length >= FETCH_LINK_LIMIT) {
      break
    }
  }
  return links
}

export const fetchWebPage = async (input: string, signal?: AbortSignal): Promise<string> => {
  let url = input.trim()
  if (!url) {
    return '网址为空'
  }
  if (!/^https?:\/\//i.test(url)) {
    url = `https://${url}`
  }
  let page: string
  try {
    page = await getText(url, signal)
  } catch (error) {
    return `打开链接失败: ${error instanceof Error ? error.message : String(error)}`
  }
  let text = htmlToText(page)
  if (text.length < 50) {
    return '页面内容为空或无法解析（可能是 JS 渲染页面）'
  }
  const links = extractLinks(page)
  if (links.length > 0) {
    text += `\n\n【页面内可继续抓取的链接】\n${links.join('\n')}`
  }
  return text.length > FETCH_MAX_CHARS ? `${text.slice(0, FETCH_MAX_CHARS)}……（内容过长已截断）` : text
}
