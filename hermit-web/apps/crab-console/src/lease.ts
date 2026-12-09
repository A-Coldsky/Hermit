import { ref } from 'vue'
import { api, type ClientLeaseStatus } from './api'

/** 全局共享的客户端租约与最低版本门禁状态。 */
export const clientLeaseState = ref<ClientLeaseStatus | null>(null)
export const leaseChecking = ref(false)

/** 仅允许 http/https 链接放入 href，防止 javascript: 等危险协议。 */
export function isSafeHttpLink(url: string | null | undefined): boolean {
  if (!url) return false
  try {
    const protocol = new URL(url).protocol
    return protocol === 'http:' || protocol === 'https:'
  } catch {
    return false
  }
}

export async function refreshLease(): Promise<ClientLeaseStatus | null> {
  if (typeof api.lease !== 'function') return null
  try {
    const status = await api.lease()
    clientLeaseState.value = status
    return status
  } catch {
    return null
  }
}

export async function recheckLease(): Promise<ClientLeaseStatus | null> {
  if (typeof api.checkLease !== 'function') return null
  leaseChecking.value = true
  try {
    const status = await api.checkLease()
    clientLeaseState.value = status
    return status
  } finally {
    leaseChecking.value = false
  }
}

export function resetLeaseStateForTest(): void {
  clientLeaseState.value = null
  leaseChecking.value = false
}
