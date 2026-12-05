<script setup lang="ts">
import { RefreshLeft } from '@element-plus/icons-vue'
import { formatTime, formatUtc } from '@shared/format'
import type { LocalConchHistoryEntry } from '../api'

withDefaults(
  defineProps<{
    entries: LocalConchHistoryEntry[]
    error: string | null
    loadingId: string | null
    showTitle?: boolean
  }>(),
  { showTitle: true },
)

const emit = defineEmits<{ restore: [entry: LocalConchHistoryEntry] }>()

/** 接口没给时间时，从文件名前缀 `yyyyMMddHHmmssSSS` 还原成本机时间。 */
function when(entry: LocalConchHistoryEntry): string {
  if (entry.savedAt) return entry.savedAt
  const match = /^(\d{4})(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})(\d{3})/.exec(entry.id)
  if (!match) return ''
  const [, year, month, day, hour, minute, second, millis] = match
  return `${year}-${month}-${day}T${hour}:${minute}:${second}.${millis}`
}
</script>

<template>
  <div class="history" data-test="local-history" @click.stop @keyup.enter.stop>
    <div v-if="showTitle" class="history-title">历史版本</div>
    <p v-if="error" class="history-error" data-test="history-error">{{ error }}</p>
    <p v-else-if="!entries.length" class="hm-muted history-empty">还没有历史版本</p>
    <ul v-else>
      <li v-for="entry in entries" :key="entry.id" data-test="history-entry">
        <span class="mono version-tag" data-test="history-version">v{{ entry.version }}</span>
        <span class="hm-muted time-text" :title="formatUtc(when(entry))">备份于 {{ formatTime(when(entry)) }}</span>
        <span class="spacer" />
        <el-button
          size="small"
          :icon="RefreshLeft"
          data-test="restore"
          :loading="loadingId === entry.id"
          @click.stop="emit('restore', entry)"
        >回退</el-button>
      </li>
    </ul>
  </div>
</template>

<style scoped>
.history {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.history-title {
  font-size: 13px;
  font-weight: 600;
}

.history ul {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.history li {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 12px;
  padding: 10px 12px;
  border: 1px solid var(--hm-border);
  border-radius: 10px;
  background: var(--hm-subtle);
  font-size: 13px;
}

.version-tag {
  display: inline-flex;
  align-items: center;
  padding: 2px 8px;
  border-radius: 999px;
  font-size: 12.5px;
  font-weight: 600;
  background: var(--hm-surface);
  border: 1px solid var(--hm-border);
}

.time-text {
  font-size: 12.5px;
}

.spacer {
  flex: 1;
}

.history-empty,
.history-error {
  margin: 0;
  font-size: 13px;
}

.history-error {
  color: var(--hm-danger);
}
</style>
