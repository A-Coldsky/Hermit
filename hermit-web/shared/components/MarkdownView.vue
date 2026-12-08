<script setup lang="ts">
import { computed } from 'vue'
import { renderMarkdown } from '../markdown'

const props = withDefaults(
  defineProps<{
    markdown?: string | null
    emptyText?: string
  }>(),
  {
    markdown: '',
    emptyText: '暂无使用说明',
  },
)

const html = computed(() => renderMarkdown(props.markdown))
</script>

<template>
  <div v-if="html" class="hermit-md" v-html="html" />
  <div v-else class="hermit-md-empty">{{ emptyText }}</div>
</template>

<style scoped>
.hermit-md {
  color: var(--el-text-color-primary);
  font-size: 14px;
  line-height: 1.7;
  word-break: break-word;
}

.hermit-md-empty {
  color: var(--el-text-color-secondary);
  font-size: 13px;
}

.hermit-md :deep(h1),
.hermit-md :deep(h2),
.hermit-md :deep(h3),
.hermit-md :deep(h4),
.hermit-md :deep(h5),
.hermit-md :deep(h6) {
  margin: 14px 0 8px;
  font-weight: 600;
  line-height: 1.4;
  color: var(--el-text-color-primary);
}

.hermit-md :deep(h1) {
  font-size: 18px;
  padding-bottom: 6px;
  border-bottom: 1px solid var(--el-border-color-lighter);
}

.hermit-md :deep(h2) {
  font-size: 16px;
}

.hermit-md :deep(h3) {
  font-size: 15px;
}

.hermit-md :deep(> :first-child) {
  margin-top: 0;
}

.hermit-md :deep(> :last-child) {
  margin-bottom: 0;
}

.hermit-md :deep(p) {
  margin: 8px 0;
}

.hermit-md :deep(ul),
.hermit-md :deep(ol) {
  margin: 8px 0;
  padding-left: 22px;
}

.hermit-md :deep(li) {
  margin: 4px 0;
}

.hermit-md :deep(blockquote) {
  margin: 10px 0;
  padding: 8px 12px;
  border-left: 3px solid var(--el-color-primary-light-5);
  background: var(--el-fill-color-lighter);
  color: var(--el-text-color-regular);
  border-radius: 0 6px 6px 0;
}

.hermit-md :deep(code) {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-size: 12.5px;
  padding: 2px 5px;
  border-radius: 4px;
  background: var(--el-fill-color-light);
  color: var(--el-text-color-primary);
}

.hermit-md :deep(pre) {
  margin: 10px 0;
  padding: 12px 14px;
  border-radius: 8px;
  background: var(--el-fill-color-darker);
  border: 1px solid var(--el-border-color-lighter);
  overflow-x: auto;
}

.hermit-md :deep(pre code) {
  padding: 0;
  background: transparent;
  font-size: 12.5px;
  line-height: 1.55;
}

.hermit-md :deep(a) {
  color: var(--el-color-primary);
  text-decoration: underline;
  text-underline-offset: 2px;
}

.hermit-md :deep(hr) {
  border: none;
  border-top: 1px solid var(--el-border-color-lighter);
  margin: 14px 0;
}

.hermit-md :deep(.md-table-wrap) {
  overflow-x: auto;
  margin: 10px 0;
}

.hermit-md :deep(table) {
  width: 100%;
  border-collapse: collapse;
  font-size: 13px;
}

.hermit-md :deep(th),
.hermit-md :deep(td) {
  padding: 6px 10px;
  border: 1px solid var(--el-border-color-lighter);
  text-align: left;
}

.hermit-md :deep(th) {
  background: var(--el-fill-color-light);
  font-weight: 600;
}
</style>
