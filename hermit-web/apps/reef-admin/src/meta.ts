import { reactive } from 'vue'
import { api } from './api'

export const siteMeta = reactive<{ author: string | null; loaded: boolean }>({
  author: null,
  loaded: false,
})

let inflight: Promise<void> | null = null
let generation = 0

export async function loadSiteMeta(force = false): Promise<void> {
  if (siteMeta.loaded && !force) return
  if (inflight && !force) return inflight
  if (typeof api.meta !== 'function') {
    siteMeta.loaded = true
    return
  }
  const seq = ++generation
  const promise = (async () => {
    try {
      const meta = await api.meta()
      if (seq !== generation) return
      const author = typeof meta?.author === 'string' ? meta.author.trim() : ''
      siteMeta.author = author || null
      siteMeta.loaded = true
    } catch {
      // 公开元数据拉取失败不阻塞登录与管理端使用，保持隐藏署名。
    } finally {
      if (seq === generation) inflight = null
    }
  })()
  inflight = promise
  return promise
}

export function setSiteMetaAuthor(author: string | null) {
  generation++
  inflight = null
  const trimmed = typeof author === 'string' ? author.trim() : ''
  siteMeta.author = trimmed || null
  siteMeta.loaded = true
}

export function resetSiteMetaForTest() {
  generation++
  siteMeta.author = null
  siteMeta.loaded = false
  inflight = null
}
