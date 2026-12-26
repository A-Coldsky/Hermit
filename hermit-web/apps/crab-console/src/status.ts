import { ref } from 'vue'
import { reefConnectedSeq } from './reef-guide'
import { api, type ConsoleTasksResponse, type TaskCounts } from './api'

/**
 * 侧栏「待办事项」红点计数（实时等待 + 异常与待配置，不含可选更新）。
 * 保持 `pendingConches` 导出名以兼容既有引用与测试。
 */
export const pendingConches = ref(0)
export const taskCounts = ref<TaskCounts | null>(null)

export function applyTaskCounts(counts: TaskCounts | null | undefined): void {
  if (!counts) return
  taskCounts.value = counts
  pendingConches.value = counts.badge
}

let inflightConnection = -1
let inflightTasks: Promise<ConsoleTasksResponse> | null = null
let inflightFallback: Promise<void> | null = null

/**
 * 拉取完整待办事项并同步侧栏角标。
 * 并发调用共享同一在途请求，消除 App 壳与 Overview / Tasks 首屏并发重复拉取。
 */
export async function fetchTasks(): Promise<ConsoleTasksResponse> {
  const connection = reefConnectedSeq.value
  if (inflightTasks && inflightConnection === connection) {
    return inflightTasks
  }
  const req = api.tasks().then((result) => {
    if (connection === reefConnectedSeq.value && result?.counts) {
      applyTaskCounts(result.counts)
    }
    return result
  })
  inflightConnection = connection
  inflightTasks = req
  try {
    return await req
  } finally {
    if (inflightTasks === req) {
      inflightTasks = null
    }
  }
}

export async function refreshPending(knownCounts?: TaskCounts | null): Promise<void> {
  if (knownCounts) {
    applyTaskCounts(knownCounts)
    return
  }
  if (typeof api.tasks === 'function') {
    try {
      const result = await fetchTasks()
      if (result?.counts) {
        return
      }
    } catch {
      return
    }
  }
  if (inflightFallback) {
    return inflightFallback
  }
  inflightFallback = (async () => {
    try {
      const result = await api.conches()
      pendingConches.value = result.conches.filter((s) => s.needsConfiguration && !s.switchedOff).length
    } catch {
      // 角标是附加信息，失败不打扰用户
    } finally {
      inflightFallback = null
    }
  })()
  return inflightFallback
}
