import { ref } from 'vue'
import { api, type TaskCounts } from './api'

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

export async function refreshPending(): Promise<void> {
  try {
    if (typeof api.tasks === 'function') {
      const result = await api.tasks()
      if (result?.counts) {
        applyTaskCounts(result.counts)
        return
      }
    }
    const result = await api.conches()
    pendingConches.value = result.conches.filter((s) => s.needsConfiguration && !s.switchedOff).length
  } catch {
    // 角标是附加信息，失败不打扰用户
  }
}
