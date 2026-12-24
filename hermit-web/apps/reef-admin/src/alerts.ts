import { ref } from 'vue'
import { api } from './api'

export const openAlerts = ref(0)

let inflight: Promise<void> | null = null
let lastUpdatedAt = 0

export function setOpenAlerts(count: number): void {
  openAlerts.value = Math.max(0, count)
  lastUpdatedAt = Date.now()
}

export async function refreshOpenAlerts(knownCount?: number, options?: { maxAgeMs?: number }): Promise<void> {
  if (typeof knownCount === 'number') {
    setOpenAlerts(knownCount)
    return
  }
  if (options?.maxAgeMs && lastUpdatedAt > 0 && Date.now() - lastUpdatedAt < options.maxAgeMs) {
    return
  }
  if (inflight) {
    return inflight
  }
  inflight = (async () => {
    try {
      const result = await api.alerts('open')
      setOpenAlerts(result.alerts.length)
    } catch {
      // 角标是附加信息，失败不打扰用户
    } finally {
      inflight = null
    }
  })()
  return inflight
}
