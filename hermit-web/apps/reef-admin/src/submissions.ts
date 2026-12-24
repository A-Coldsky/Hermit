import { ref } from 'vue'
import { api } from './api'

export const pendingSubmissions = ref(0)

let inflight: Promise<void> | null = null
let lastUpdatedAt = 0

export function setPendingSubmissions(count: number): void {
  pendingSubmissions.value = Math.max(0, count)
  lastUpdatedAt = Date.now()
}

export async function refreshPendingSubmissions(options?: { maxAgeMs?: number }): Promise<void> {
  if (options?.maxAgeMs && lastUpdatedAt > 0 && Date.now() - lastUpdatedAt < options.maxAgeMs) {
    return
  }
  if (inflight) {
    return inflight
  }
  inflight = (async () => {
    try {
      const result = await api.pendingSubmissionsCount()
      setPendingSubmissions(result.count)
    } catch {
      // 角标是附加信息，失败不打扰用户
    } finally {
      inflight = null
    }
  })()
  return inflight
}
