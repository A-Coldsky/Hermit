<script setup lang="ts">
import { computed } from 'vue'
import { useNarrow } from '../narrow'
import MarkdownView from './MarkdownView.vue'

export interface CapabilityManualItem {
  name: string
  title?: string | null
  groupTitle?: string | null
  kind?: 'read' | 'write' | 'sensitive'
  consoleConfirm?: boolean
  manual?: string | null
}

const props = defineProps<{
  modelValue: boolean
  item: CapabilityManualItem | null
}>()

const emit = defineEmits<{
  'update:modelValue': [open: boolean]
}>()

const narrow = useNarrow()

const kindTag = computed<{ label: string; type: 'success' | 'warning' | 'danger' } | null>(() => {
  switch (props.item?.kind) {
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
</script>

<template>
  <el-drawer
    :model-value="modelValue"
    :size="narrow ? '94%' : '540px'"
    destroy-on-close
    append-to-body
    class="cap-manual-drawer"
    data-test="cap-manual-drawer"
    @update:model-value="(v: boolean) => emit('update:modelValue', v)"
  >
    <template #header>
      <div v-if="item" class="drawer-head">
        <div class="drawer-title" data-test="cap-manual-title">{{ item.title || item.name }}</div>
        <div class="drawer-meta">
          <code class="drawer-code">{{ item.name }}</code>
          <el-tag v-if="kindTag" :type="kindTag.type" size="small" effect="plain">{{ kindTag.label }}</el-tag>
          <el-tag v-if="item.consoleConfirm" type="danger" size="small" effect="dark" data-test="cap-manual-console-confirm">
            控制台确认
          </el-tag>
          <el-tag v-if="item.groupTitle" size="small" effect="plain">{{ item.groupTitle }}</el-tag>
          <el-tag size="small" type="info" effect="plain" data-test="cap-manual-human-only">
            仅人工阅读
          </el-tag>
          <slot name="meta-extra" />
        </div>
      </div>
    </template>

    <div class="drawer-body" data-test="cap-manual-body">
      <MarkdownView :markdown="item?.manual" empty-text="暂无使用说明" />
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
  padding: 2px 2px 16px;
}
</style>
