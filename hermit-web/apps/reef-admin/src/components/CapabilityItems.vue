<script setup lang="ts">
import { Document } from '@element-plus/icons-vue'
import JsonBlock from '@shared/components/JsonBlock.vue'
import type { Capability } from '../api'

defineProps<{
  items: Capability[]
  open: string[]
  nested?: boolean
}>()

const emit = defineEmits<{
  'update:open': [names: string[]]
  openRelated: [name: string]
  openManual: [cap: Capability]
}>()

function hasManual(cap: Capability): boolean {
  return Boolean(cap.manual && cap.manual.trim())
}

function methodType(method: string): 'success' | 'warning' {
  return method === 'GET' ? 'success' : 'warning'
}

function onOpenChange(v: string | number | Array<string | number>) {
  emit('update:open', Array.isArray(v) ? v.map(String) : [String(v)])
}
</script>

<template>
  <el-collapse :model-value="open" class="caps" :class="{ nested }" @update:model-value="onOpenChange">
    <el-collapse-item v-for="cap in items" :key="cap.name" :name="cap.name">
      <template #title>
        <div class="title">
          <el-tag :type="methodType(cap.effectiveMethod)" size="small" class="method mono">{{ cap.effectiveMethod }}</el-tag>
          <span class="mono name">{{ cap.name }}</span>
          <span class="label">{{ cap.title }}</span>
          <el-tag v-if="!cap.mcp.expose" size="small" type="info" effect="plain">不暴露给 MCP</el-tag>
          <el-tag v-if="cap.mcp.readOnly && !cap.mcp.destructive" size="small" effect="plain">只读</el-tag>
          <el-tag v-if="cap.mcp.destructive" size="small" type="danger" effect="plain">敏感</el-tag>
          <el-tag
            v-if="cap.mcp.consoleConfirm"
            size="small"
            type="danger"
            effect="dark"
            data-test="reef-cap-console-confirm"
          >
            控制台确认
          </el-tag>
          <button
            v-if="hasManual(cap)"
            type="button"
            class="hm-manual-chip manual-btn"
            title="点击打开使用说明"
            :data-test="`reef-cap-manual-${cap.name}`"
            @click.stop="emit('openManual', cap)"
          >
            <el-icon class="hm-manual-chip-icon" aria-hidden="true"><Document /></el-icon>
            使用说明
          </button>
        </div>
      </template>
      <template v-if="open.includes(cap.name)">
        <p class="desc">{{ cap.description }}</p>
        <el-alert v-if="cap.notes" :title="cap.notes" type="info" :closable="false" class="notes" />
        <div class="hm-grid cols-2">
          <div>
            <h4>输入 Schema</h4>
            <JsonBlock :value="cap.inputJsonSchema" />
          </div>
          <div>
            <h4>输出 Schema</h4>
            <JsonBlock :value="cap.outputJsonSchema" />
          </div>
        </div>
        <template v-if="cap.examples.length">
          <h4>示例</h4>
          <div v-for="(example, index) in cap.examples" :key="index" class="hm-grid cols-2 example">
            <JsonBlock :value="example.input" />
            <JsonBlock :value="example.output" />
          </div>
        </template>
        <div v-if="cap.related.length" class="related">
          <span class="hm-muted">相关能力：</span>
          <el-tag v-for="name in cap.related" :key="name" size="small" class="mono" @click="emit('openRelated', name)">{{ name }}</el-tag>
        </div>
      </template>
    </el-collapse-item>
  </el-collapse>
</template>

<style scoped>
.caps {
  background: var(--hm-surface);
  border: 1px solid var(--hm-border);
  border-radius: 12px;
  padding: 0 16px;
  box-shadow: var(--hm-shadow);
  overflow: hidden;
}

.caps.nested {
  border: none;
  border-radius: 0;
  box-shadow: none;
  padding: 0 12px;
  background: transparent;
}

.caps.nested :deep(.el-collapse-item:last-child .el-collapse-item__wrap),
.caps.nested :deep(.el-collapse-item:last-child .el-collapse-item__header) {
  border-bottom: none;
}

.caps :deep(.el-collapse-item__header) {
  gap: 8px;
}

.title {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  flex: 1;
  overflow: hidden;
  padding-right: 8px;
}

.method {
  min-width: 48px;
  text-align: center;
  flex-shrink: 0;
}

.name {
  font-weight: 600;
  flex-shrink: 0;
  max-width: 45%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.label {
  color: var(--hm-muted);
  min-width: 0;
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.title :deep(.el-tag) {
  flex-shrink: 0;
}

.desc {
  margin: 0 0 12px;
  line-height: 1.7;
}

.notes {
  margin-bottom: 12px;
}

h4 {
  margin: 12px 0 8px;
  font-size: 13px;
  color: var(--hm-muted);
}

.example + .example {
  margin-top: 8px;
}

.related {
  margin-top: 12px;
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  align-items: center;
}

.related .el-tag {
  cursor: pointer;
}

.manual-btn {
  flex-shrink: 0;
  margin-left: 6px;
}
</style>
