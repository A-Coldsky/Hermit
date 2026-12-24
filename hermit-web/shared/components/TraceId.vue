<script setup lang="ts">
import { CopyDocument } from '@element-plus/icons-vue'
import { computed } from 'vue'
import type { RouteLocationRaw } from 'vue-router'
import { copyText } from '@shared/format'

const props = defineProps<{ value: string; to?: RouteLocationRaw; length?: number }>()

const displayed = computed(() => (props.length === 0 ? props.value : props.value.slice(0, props.length ?? 8)))
</script>

<template>
  <span class="trace" @click.stop>
    <RouterLink v-if="to" :to="to" class="mono id" :title="value">{{ displayed }}</RouterLink>
    <span v-else class="mono id" :title="value">{{ displayed }}</span>
    <button type="button" class="copy" title="复制 traceId" aria-label="复制 traceId" @click="copyText(value, 'traceId 已复制')">
      <el-icon :size="13"><CopyDocument /></el-icon>
    </button>
  </span>
</template>

<style scoped>
.trace {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  max-width: 100%;
}

.id {
  padding: 1px 6px;
  border-radius: 5px;
  background: var(--hm-subtle);
  border: 1px solid var(--hm-border);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.copy {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 22px;
  height: 22px;
  border: none;
  border-radius: 5px;
  background: transparent;
  color: var(--hm-muted);
  cursor: pointer;
  opacity: 0.6;
  transition: opacity 0.15s, background 0.15s;
}

.copy:hover {
  opacity: 1;
  background: var(--el-fill-color-light);
  color: var(--el-color-primary);
}
</style>
