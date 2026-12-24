<script setup lang="ts">
import { CopyDocument } from '@element-plus/icons-vue'
import { computed, ref, watch } from 'vue'
import { copyText } from '../format'

const PREVIEW_LIMIT = 40_000

const props = defineProps<{ value: unknown }>()
const expanded = ref(false)

watch(
  () => props.value,
  () => {
    expanded.value = false
  },
)

const text = computed(() => (typeof props.value === 'string' ? props.value : JSON.stringify(props.value, null, 2)) ?? '')
const tooLong = computed(() => text.value.length > PREVIEW_LIMIT)
const displayed = computed(() =>
  tooLong.value && !expanded.value
    ? `${text.value.slice(0, PREVIEW_LIMIT)}\n…（已折叠其余 ${(text.value.length - PREVIEW_LIMIT).toLocaleString()} 个字符）`
    : text.value,
)
</script>

<template>
  <div class="json-block">
    <button
      v-if="text"
      type="button"
      class="copy-btn"
      title="复制内容"
      aria-label="复制内容"
      @click="copyText(text, '已复制')"
    >
      <el-icon :size="13"><CopyDocument /></el-icon>
      <span>复制</span>
    </button>
    <pre class="hm-pre mono">{{ displayed }}</pre>
    <div v-if="tooLong" class="fold-bar">
      <button type="button" class="fold-btn" @click="expanded = !expanded">
        {{ expanded ? '收起预览' : `展开完整内容（共 ${text.length.toLocaleString()} 字符）` }}
      </button>
    </div>
  </div>
</template>

<style scoped>
.json-block {
  position: relative;
  min-width: 0;
}

.copy-btn {
  position: absolute;
  top: 8px;
  right: 10px;
  z-index: 1;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 3px 8px;
  border: 1px solid rgba(214, 228, 230, 0.16);
  border-radius: 6px;
  background: rgba(15, 29, 32, 0.78);
  color: var(--hm-code-text);
  font-size: 11.5px;
  cursor: pointer;
  opacity: 0;
  transition: opacity 0.15s var(--hm-ease), background-color 0.15s var(--hm-ease), border-color 0.15s var(--hm-ease);
}

.json-block:hover .copy-btn,
.copy-btn:focus-visible {
  opacity: 1;
}

.copy-btn:hover {
  background: rgba(20, 184, 166, 0.22);
  border-color: rgba(94, 234, 212, 0.45);
  color: #ffffff;
}

.fold-bar {
  margin-top: 6px;
  display: flex;
  justify-content: flex-end;
}

.fold-btn {
  border: 1px solid var(--hm-border);
  background: var(--hm-subtle);
  color: var(--el-color-primary);
  border-radius: 7px;
  padding: 3px 10px;
  font-size: 12px;
  cursor: pointer;
  transition: border-color 0.15s, background-color 0.15s;
}

.fold-btn:hover {
  border-color: var(--el-color-primary-light-5);
  background: var(--hm-surface-2);
}

:global(html.dark) .fold-btn {
  color: var(--hm-brand-soft);
}

@media (hover: none) {
  .copy-btn {
    opacity: 0.85;
  }
}
</style>
