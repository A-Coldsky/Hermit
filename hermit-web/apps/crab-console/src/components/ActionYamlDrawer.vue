<script setup lang="ts">
import { CopyDocument } from '@element-plus/icons-vue'
import { computed } from 'vue'
import { copyText } from '@shared/format'
import { useNarrow } from '@shared/narrow'
import type { ActionYamlSlice } from '../api'

export interface ActionYamlTarget {
  action: string
  title?: string | null
  kind?: 'read' | 'write' | 'sensitive'
}

const props = defineProps<{
  modelValue: boolean
  target: ActionYamlTarget | null
  slice: ActionYamlSlice | null
  loading: boolean
  error: string | null
}>()

const emit = defineEmits<{
  'update:modelValue': [open: boolean]
  retry: []
}>()

const narrow = useNarrow()

const kindTag = computed<{ label: string; type: 'success' | 'warning' | 'danger' } | null>(() => {
  switch (props.target?.kind) {
    case 'read':
      return { label: '只读', type: 'success' }
    case 'write':
      return { label: '会修改', type: 'warning' }
    case 'sensitive':
      return { label: '敏感', type: 'danger' }
    default:
      return null
  }
})

const numberedLines = computed(() => {
  if (!props.slice?.yaml) return []
  const start = props.slice.startLine > 0 ? props.slice.startLine : 1
  return props.slice.yaml.split('\n').map((text, index) => ({
    num: start + index,
    text,
  }))
})

const lineRangeText = computed(() => {
  if (!props.slice) return ''
  const { startLine, endLine } = props.slice
  return startLine === endLine ? `第 ${startLine} 行` : `第 ${startLine}–${endLine} 行`
})
</script>

<template>
  <el-drawer
    :model-value="modelValue"
    :size="narrow ? '94%' : '640px'"
    destroy-on-close
    append-to-body
    class="cap-yaml-drawer"
    data-test="cap-yaml-drawer"
    @update:model-value="(v: boolean) => emit('update:modelValue', v)"
  >
    <template #header>
      <div v-if="target" class="drawer-head">
        <div class="drawer-title" data-test="cap-yaml-title">{{ target.title || target.action }}</div>
        <div class="drawer-meta">
          <code class="drawer-code">actions.{{ target.action }}</code>
          <el-tag v-if="kindTag" :type="kindTag.type" size="small" effect="plain">{{ kindTag.label }}</el-tag>
          <el-tag size="small" type="info" effect="plain" data-test="cap-yaml-readonly">只读原文</el-tag>
          <el-tag v-if="slice?.version" size="small" type="info" effect="plain" class="mono">v{{ slice.version }}</el-tag>
          <el-tag v-if="lineRangeText" size="small" effect="plain" class="mono" data-test="cap-yaml-lines">{{ lineRangeText }}</el-tag>
        </div>
      </div>
    </template>

    <div v-loading="loading" class="drawer-body" data-test="cap-yaml-body">
      <el-alert
        v-if="error"
        type="warning"
        show-icon
        :closable="false"
        :title="error"
        data-test="cap-yaml-error"
      >
        <template #default>
          <el-button size="small" class="retry-btn" data-test="cap-yaml-retry" @click="emit('retry')">重试</el-button>
        </template>
      </el-alert>

      <template v-else-if="slice">
        <div class="yaml-bar">
          <span class="hm-muted small">
            {{ slice.source === 'LOCAL' ? '本地规则包' : 'Reef 正式包' }} · {{ slice.conch }}
          </span>
          <el-button
            size="small"
            plain
            :icon="CopyDocument"
            data-test="cap-yaml-copy"
            @click="copyText(slice.yaml, '已复制规则原文')"
          >
            复制原文
          </el-button>
        </div>
        <div class="yaml-frame" data-test="cap-yaml-code">
          <div class="yaml-gutter" aria-hidden="true">
            <span v-for="line in numberedLines" :key="line.num" class="yaml-ln">{{ line.num }}</span>
          </div>
          <pre class="yaml-pre"><code>{{ slice.yaml }}</code></pre>
        </div>
      </template>
    </div>
  </el-drawer>
</template>

<style scoped>
.drawer-head {
  display: flex;
  flex-direction: column;
  gap: 8px;
  min-width: 0;
  padding-right: 12px;
}

.drawer-title {
  font-size: 16px;
  font-weight: 600;
  line-height: 1.4;
  color: var(--hm-text);
  word-break: break-word;
}

.drawer-meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.drawer-code {
  font-family: var(--hm-mono);
  font-size: 12px;
  padding: 2px 7px;
  border-radius: 6px;
  background: var(--hm-subtle);
  border: 1px solid var(--hm-border);
  color: var(--hm-muted);
}

.drawer-body {
  min-height: 120px;
  padding: 2px 2px 16px;
}

.retry-btn {
  margin-top: 8px;
}

.yaml-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 10px;
}

.small {
  font-size: 12.5px;
}

.yaml-frame {
  display: flex;
  align-items: stretch;
  overflow: auto;
  max-height: calc(100vh - 200px);
  border-radius: 10px;
  background: var(--hm-code-bg);
  color: var(--hm-code-text);
  border: 1px solid rgba(255, 255, 255, 0.08);
  font-family: var(--hm-mono);
  font-size: 12.5px;
  line-height: 1.6;
}

.yaml-gutter {
  display: flex;
  flex-direction: column;
  flex-shrink: 0;
  padding: 14px 10px 14px 12px;
  text-align: right;
  color: rgba(214, 228, 230, 0.42);
  border-right: 1px solid rgba(255, 255, 255, 0.08);
  user-select: none;
}

.yaml-ln {
  font-variant-numeric: tabular-nums;
}

.yaml-pre {
  margin: 0;
  padding: 14px 16px;
  flex: 1;
  min-width: 0;
  overflow: visible;
  font-family: inherit;
  font-size: inherit;
  line-height: inherit;
  white-space: pre;
}

.yaml-pre code {
  font-family: inherit;
}
</style>
