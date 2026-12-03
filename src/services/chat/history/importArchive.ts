import * as db from '../db.js'
import type { Session } from '../types.js'
import { BackupError, fail } from './errors.js'
import type { SessionIndexEntry } from './format.js'
import { INDEX_PATH, MANIFEST_PATH, USER_PATH, parseSessionPath, sessionFilesDir } from './paths.js'
import { checkManifest, readSessionFile, readSessionIndex } from './schema.js'
import { toLocalSession } from './toLocal.js'
import {
  ArchiveError,
  isZipFile,
  readArchive,
  readEntry,
  skipEntry,
  type ArchiveEntry,
} from './zipReader.js'

export type ImportProgress = {
  /** 已处理条目数 */
  done: number
  /** 条目总数 */
  total: number
  /** 当前条目路径 */
  path: string
  /** 兼容模式下降级跳过、未导入的会话数 */
  skipped: number
}

export type ImportOptions = {
  /** 强制导入：版本号不同也读，坏条目跳过、不整体失败 */
  lenient?: boolean
  onProgress?: (progress: ImportProgress) => void
}

/** 会话写库攒批大小：每个会话一个独立事务时，上千条会话光提交就要十几秒。 */
const SESSION_BATCH = 50
/** 附件攒批：条数与累计字节双阈值，兼顾事务次数与内存峰值（不是单文件大小上限）。 */
const FILE_BATCH = 8
const FILE_BATCH_BYTES = 16 * 1024 * 1024

/** 从原件字节补充图片 MIME；无法识别时为空字符串，图片身份仍由归档的 is_image 决定。 */
const imageType = (bytes: Uint8Array): string => {
  const startsWith = (...prefix: number[]) => prefix.every((byte, index) => bytes[index] === byte)
  const header = new TextDecoder('ascii').decode(bytes.subarray(0, 12))
  if (startsWith(0xff, 0xd8, 0xff)) {
    return 'image/jpeg'
  }
  if (startsWith(0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)) {
    return 'image/png'
  }
  if (header.startsWith('GIF87a') || header.startsWith('GIF89a')) {
    return 'image/gif'
  }
  if (header.startsWith('RIFF') && header.slice(8, 12) === 'WEBP') {
    return 'image/webp'
  }
  if (startsWith(0x42, 0x4d)) {
    return 'image/bmp'
  }
  if (startsWith(0x49, 0x49, 0x2a, 0) || startsWith(0x4d, 0x4d, 0, 0x2a)) {
    return 'image/tiff'
  }
  if (header.slice(4, 8) === 'ftyp' && ['avif', 'avis'].includes(header.slice(8, 12))) {
    return 'image/avif'
  }
  return ''
}

const readJson = async (entry: ArchiveEntry): Promise<unknown> => {
  const text = await (await readEntry(entry)).text()
  try {
    return JSON.parse(text)
  } catch {
    return fail('backupInvalidJson')
  }
}

/**
 * 检查 ZIP 格式、首个 manifest 条目及格式版本。
 * 校验失败时保留正在生成的回答和现有暂存数据。
 */
export const checkArchiveFormat = async (file: File): Promise<void> => {
  if (!(await isZipFile(file))) {
    fail('backupUnrecognized')
  }
  try {
    for await (const entry of readArchive(file)) {
      if (entry.path !== MANIFEST_PATH) {
        fail('backupUnrecognized')
      }
      checkManifest(await readJson(entry))
      return
    }
  } catch (error) {
    throw error instanceof ArchiveError ? new BackupError('backupIncomplete') : error
  }
  fail('backupUnrecognized')
}

/**
 * 流式导入：manifest → user（不导入）→ 全部会话 JSON → index → 全部图片。
 * 也支持会话与图片交错排列、index 位于末尾的条目顺序。
 * 会话读完立即暂存，只保留图片路径映射；图片全部读完后逐会话回填 MIME，不改变图片身份。
 * 写入导入暂存存储；调用方负责先清空暂存，成功后替换正式数据，失败时清理暂存。
 */
export const importArchive = async (
  file: File,
  { lenient = false, onProgress }: ImportOptions = {}
): Promise<{ count: number; skipped: number }> => {
  if (!(await isZipFile(file))) {
    fail('backupUnrecognized')
  }
  const imported = new Set<string>()
  const images = new Map<string, string>()
  /** 已保存的原件：文件 ID → MIME。同一图片出现在多个会话目录时只保存一次。 */
  const stored = new Map<string, string>()
  let manifest = false
  let index: SessionIndexEntry[] | undefined
  let currentSessionId: string | undefined
  let skipped = 0
  let total = 0
  let done = 0
  const pendingSessions: Session[] = []
  const flushSessions = async () => {
    if (pendingSessions.length === 0) {
      return
    }
    await db.addStagingSessions(pendingSessions.splice(0))
  }
  const report = (path: string) => onProgress?.({ done, total, path, skipped })

  const pendingFiles: db.StoredFile[] = []
  let pendingBytes = 0
  const flushFiles = async () => {
    if (pendingFiles.length === 0) {
      return
    }
    await db.saveStagingFiles(pendingFiles.splice(0))
    pendingBytes = 0
  }

  const saveImage = async (entry: ArchiveEntry, id: string) => {
    if (stored.has(id)) {
      await skipEntry(entry)
      return
    }
    const data = await readEntry(entry)
    const type = imageType(new Uint8Array(await data.slice(0, 16).arrayBuffer()))
    // slice(0, size, type) 是零拷贝改 MIME；new Blob([data]) 会把整张图复制一遍。
    pendingFiles.push({ id, blob: type ? data.slice(0, data.size, type) : data })
    pendingBytes += data.size
    // 先落盘再登记：写失败时 stored 里不能留下"已保存"的假记录。
    if (pendingFiles.length >= FILE_BATCH || pendingBytes >= FILE_BATCH_BYTES) {
      await flushFiles()
    }
    stored.set(id, type)
  }

  try {
    for await (const entry of readArchive(file, (progress) => {
      done = progress.done
      total = progress.total
      report(progress.path)
    })) {
      const { path } = entry
      const sessionId = parseSessionPath(path)
      if (!manifest) {
        if (path !== MANIFEST_PATH) {
          fail('backupUnrecognized')
        }
        checkManifest(await readJson(entry), !lenient)
        manifest = true
      } else if (path === USER_PATH && !index && imported.size === 0) {
        // 账号信息（已脱敏）不导入；文件可能缺失。
        await skipEntry(entry)
      } else if (sessionId !== null && !index) {
        let local: ReturnType<typeof toLocalSession>
        try {
          local = toLocalSession(readSessionFile(await readJson(entry)))
          if (local.session.id !== sessionId || imported.has(sessionId)) {
            fail('backupIncomplete')
          }
        } catch (error) {
          // 强制导入：单个会话结构不认识就跳过它，不拖垮整个文件
          if (lenient && (error instanceof BackupError || error instanceof ArchiveError)) {
            skipped++
            report(path)
            continue
          }
          throw error
        }
        imported.add(sessionId)
        currentSessionId = sessionId
        for (const [imagePath, id] of local.images) {
          images.set(imagePath, id)
        }
        pendingSessions.push(local.session)
        if (pendingSessions.length >= SESSION_BATCH) {
          await flushSessions()
        }
      } else if (path === INDEX_PATH && !index) {
        index = readSessionIndex(await readJson(entry))
      } else if (
        index
          ? imported.has(/^chat_sessions\/([^/]+)_files\//.exec(path)?.[1] ?? '')
          : currentSessionId && path.startsWith(sessionFilesDir(currentSessionId))
      ) {
        // 没有被引用的条目不保存，引用了但缺失的图片只展示文件名。
        const id = images.get(path)
        await (id === undefined ? skipEntry(entry) : saveImage(entry, id))
      } else if (lenient) {
        skipped++
        await skipEntry(entry)
      } else {
        fail('backupIncomplete')
      }
    }
  } catch (error) {
    throw error instanceof ArchiveError ? new BackupError('backupIncomplete') : error
  }
  if (!manifest) {
    fail('backupUnrecognized')
  }
  // index 只列出成功写出的会话，与会话文件一一对应。
  const listed = new Set((index ?? []).map((entry) => entry.id))
  const consistent =
    index !== undefined &&
    listed.size === index.length &&
    listed.size === imported.size &&
    [...imported].every((id) => listed.has(id))
  if (!consistent) {
    // 强制导入：没有 index、或 index 少列了会话都可以容忍；写进去的会话缺 JSON 属于真损坏，仍然失败
    if (!lenient || [...imported].some((id) => !listed.has(id))) {
      fail('backupIncomplete')
    }
    skipped++
  }
  await flushFiles()
  await flushSessions()
  await db.updateStagingFileTypes(stored)
  return { count: imported.size, skipped }
}
