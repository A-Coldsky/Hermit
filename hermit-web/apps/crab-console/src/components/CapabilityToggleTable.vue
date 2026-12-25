<script setup lang="ts">
import { Document } from '@element-plus/icons-vue'
import { useNarrow } from '@shared/narrow'
import type { CapabilityState } from '../api'

const narrow = useNarrow()

withDefaults(
  defineProps<{
    conch: string
    capabilities: CapabilityState[]
    emptyText?: string
    ruleDisabled?: boolean
    busyAction: string | null
    busyGroup: string | null
    showHeader?: boolean
    devMode?: boolean
  }>(),
  { showHeader: true, devMode: false },
)

const emit = defineEmits<{
  toggle: [cap: CapabilityState, enabled: boolean]
  inspect: [cap: CapabilityState]
  viewYaml: [cap: CapabilityState]
}>()

function hasManual(row: CapabilityState): boolean {
  return Boolean(row.manual && row.manual.trim())
}

function isSensitive(row: CapabilityState): boolean {
  return row.kind === 'sensitive' || Boolean(row.destructive)
}

function rowClassName({ row }: { row: CapabilityState }): string {
  return hasManual(row) ? 'cap-row-clickable' : ''
}

function onRowClick(row: CapabilityState) {
  if (hasManual(row)) {
    emit('inspect', row)
  }
}
</script>

<template>
  <el-table
    :data="capabilities"
    row-key="action"
    :show-header="showHeader"
    :row-class-name="rowClassName"
    :empty-text="emptyText || '没有能力'"
    @row-click="onRowClick"
  >
    <el-table-column label="能力" min-width="240">
      <template #default="{ row }">
        <div class="name">
          <div class="name-top">
            <span class="title">{{ row.title || row.action }}</span>
            <button
              v-if="hasManual(row)"
              type="button"
              class="hm-manual-chip"
              title="点击打开使用说明"
              :data-test="`cap-manual-${row.action}`"
              @click.stop="emit('inspect', row)"
            >
              <el-icon class="hm-manual-chip-icon" aria-hidden="true"><Document /></el-icon>
              使用说明
            </button>
          </div>
          <span v-if="row.title" class="mono hm-muted action-id">{{ row.action }}</span>
        </div>
      </template>
    </el-table-column>
    <el-table-column label="方法" width="88">
      <template #default="{ row }">
        <el-tag :type="row.method === 'GET' ? 'success' : 'warning'" size="small" class="mono">{{ row.method }}</el-tag>
      </template>
    </el-table-column>
    <el-table-column label="类型" width="148">
      <template #default="{ row }">
        <div class="kind-tags">
          <el-tag v-if="isSensitive(row)" type="danger" size="small" effect="plain">敏感</el-tag>
          <el-tag v-else :type="row.readOnly ? 'info' : 'warning'" size="small" effect="plain">
            {{ row.readOnly ? '只读' : '会修改' }}
          </el-tag>
          <el-tag
            v-if="row.consoleConfirm"
            type="danger"
            size="small"
            effect="dark"
            data-test="cap-console-confirm"
          >
            控制台确认
          </el-tag>
        </div>
      </template>
    </el-table-column>
    <el-table-column label="调用路径" min-width="220">
      <template #default="{ row }"><code class="path-code">/api/{{ conch }}/{{ row.action }}</code></template>
    </el-table-column>
    <el-table-column label="启用" :width="devMode ? 108 : 72" align="right" :fixed="narrow ? false : 'right'">
      <template #default="{ row }">
        <div class="switch-wrap" @click.stop>
          <button
            v-if="devMode"
            type="button"
            class="hm-source-icon-btn mono"
            title="查看规则原文（只读）"
            :aria-label="`查看能力 ${row.action} 的规则原文`"
            :data-test="`cap-yaml-${row.action}`"
            @click.stop="emit('viewYaml', row)"
          >
            &lt;/&gt;
          </button>
          <el-switch
            :model-value="!row.disabled && !ruleDisabled"
            :disabled="ruleDisabled || busyGroup !== null || busyAction !== null"
            :loading="busyAction === row.action"
            :data-test="`cap-switch-${row.action}`"
            @change="(v: string | number | boolean) => emit('toggle', row, Boolean(v))"
          />
        </div>
      </template>
    </el-table-column>
  </el-table>
</template>

<style scoped>
.name {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.name-top {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.title {
  font-weight: 600;
  color: var(--hm-text);
  line-height: 1.4;
}

.action-id {
  font-size: 12px;
}

.path-code {
  font-size: 12px;
}

.kind-tags {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
}

.switch-wrap {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}

:deep(tr.cap-row-clickable > td) {
  cursor: pointer;
}
</style>
