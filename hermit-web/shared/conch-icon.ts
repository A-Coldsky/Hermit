import type { InjectionKey } from 'vue'

/**
 * 规则包自定义图标的带鉴权内存缓存加载器。
 *
 * Reef 管理台依赖 Bearer JWT（sessionStorage），Crab 控制台依赖 `X-Hermit-Console: 1`，
 * 裸 `<img src>` 无法携带自定义鉴权头；因此统一通过 `fetch -> Blob -> objectURL` 加载，
 * 按 `iconPath + iconHash` 在内存中去重并限制 LRU 容量，失败时静默回退到字母头像。
 */
export interface ConchIconLoader {
  load(path: string, hash: string): Promise<string | null>
  peek(path: string, hash: string): string | null
  clear(): void
}

export const CONCH_ICON_LOADER: InjectionKey<ConchIconLoader> = Symbol('hermit.conchIconLoader')

export const MAX_ICON_BYTES = 64 * 1024
export const MAX_ICON_DIMENSION = 256
export const ALLOWED_ICON_MIME = new Set(['image/png', 'image/webp', 'image/jpeg'])
export const ICON_ACCEPT = 'image/png,image/webp,image/jpeg,.png,.webp,.jpg,.jpeg'

export function reefConchIconPath(conch: string): string {
  return `/api/admin/conches/${encodeURIComponent(conch)}/icon`
}

export function reefSubmissionIconPath(id: number): string {
  return `/api/admin/submissions/${id}/icon`
}

export function crabConchIconPath(conch: string, source?: 'LOCAL' | 'REEF' | 'OFFICIAL' | string | null): string {
  const path = `/console/api/conches/${encodeURIComponent(conch)}/icon`
  if (source === 'LOCAL') {
    return `${path}?source=LOCAL`
  }
  if (source === 'REEF' || source === 'OFFICIAL') {
    return `${path}?source=REEF`
  }
  return path
}

export function crabCatalogIconPath(conch: string): string {
  return `/console/api/catalog/${encodeURIComponent(conch)}/icon`
}

export function validateIconFileClient(file: File): string | null {
  if (!file || file.size <= 0) {
    return '图标文件不能为空'
  }
  if (file.size > MAX_ICON_BYTES) {
    return '图标大小不能超过 64 KiB'
  }
  const type = (file.type || '').toLowerCase()
  const lowerName = (file.name || '').toLowerCase()
  if (
    type === 'image/svg+xml'
    || lowerName.endsWith('.svg')
    || lowerName.endsWith('.svgz')
    || lowerName.endsWith('.gif')
    || lowerName.endsWith('.html')
  ) {
    return '仅支持 PNG、WebP、JPEG 静态位图，不支持 SVG 或动图'
  }
  if (type && !ALLOWED_ICON_MIME.has(type)) {
    return '仅支持 PNG、WebP、JPEG 图标格式'
  }
  return null
}

function cacheKey(path: string, hash: string): string {
  const sep = path.includes('?') ? '&' : '?'
  return `${path}${sep}v=${encodeURIComponent(hash)}`
}

export function createConchIconLoader(
  fetcher: (url: string) => Promise<Blob>,
  maxEntries = 160,
): ConchIconLoader {
  const cache = new Map<string, string>()
  const inflight = new Map<string, Promise<string | null>>()
  let epoch = 0

  function evictIfNeeded() {
    while (cache.size > maxEntries) {
      const oldest = cache.keys().next().value
      if (oldest === undefined) break
      const url = cache.get(oldest)
      cache.delete(oldest)
      if (url && typeof URL.revokeObjectURL === 'function') {
        URL.revokeObjectURL(url)
      }
    }
  }

  return {
    peek(path: string, hash: string): string | null {
      if (!path || !hash) return null
      const key = cacheKey(path, hash)
      const hit = cache.get(key)
      if (!hit) return null
      // LRU refresh
      cache.delete(key)
      cache.set(key, hit)
      return hit
    },

    async load(path: string, hash: string): Promise<string | null> {
      if (!path || !hash) return null
      const key = cacheKey(path, hash)
      const hit = cache.get(key)
      if (hit) {
        cache.delete(key)
        cache.set(key, hit)
        return hit
      }
      const running = inflight.get(key)
      if (running) return running

      const myEpoch = epoch
      const task = (async () => {
        try {
          const blob = await fetcher(key)
          if (!blob || blob.size === 0 || myEpoch !== epoch) {
            return null
          }
          if (typeof URL.createObjectURL !== 'function') {
            return null
          }
          const objectUrl = URL.createObjectURL(blob)
          cache.set(key, objectUrl)
          evictIfNeeded()
          return objectUrl
        } catch {
          return null
        } finally {
          inflight.delete(key)
        }
      })()
      inflight.set(key, task)
      return task
    },

    clear() {
      epoch++
      inflight.clear()
      for (const url of cache.values()) {
        if (typeof URL.revokeObjectURL === 'function') {
          URL.revokeObjectURL(url)
        }
      }
      cache.clear()
    },
  }
}
