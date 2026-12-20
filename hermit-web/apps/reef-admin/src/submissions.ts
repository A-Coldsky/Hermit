import { ref } from 'vue'
import { api } from './api'

export const pendingSubmissions = ref(0)

let inflight: Promise<void> | null = null

export function setPendingSubmissions(count: number): void {
  pendingSubmissions.value = Math.max(0, count)
}

export async function refreshPendingSubmissions(): Promise<void> {
  if (inflight) {
    return inflight
  }
  inflight = (async () => {
    try {
      const result = await api.pendingSubmissionsCount()
      pendingSubmissions.value = result.count
    } catch {
      // 角标是附加信息，失败不打扰用户
    } finally {
      inflight = null
    }
  })()
  return inflight
}
