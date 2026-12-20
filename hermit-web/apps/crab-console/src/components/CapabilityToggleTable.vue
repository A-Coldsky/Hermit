<script setup lang="ts">
import { useNarrow } from '@shared/narrow'
import type { CapabilityState } from '../api'

const narrow = useNarrow()

defineProps<{
  conch: string
  capabilities: CapabilityState[]
  emptyText?: string
  ruleDisabled?: boolean
  busyAction: string | null
  busyGroup: string | null
}>()

const emit = defineEmits<{
  toggle: [cap: CapabilityState, enabled: boolean]
  inspect: [cap: CapabilityState]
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
    :row-class-name="rowClassName"
    :empty-text="emptyText || '没有能力'"
    @row-click="onRowClick"
  >
    <el-table-column label="能力" min-width="220">
      <template #default="{ row }">
        <div class="name">
          <div class="name-top">
            <span class="mono strong">{{ row.action }}</span>
            <button
              v-if="hasManual(row)"
              type="button"
              class="manual-chip"
              :data-test="`cap-manual-${row.action}`"
              @click.stop="emit('inspect', row)"
            >
              查看说明
            </button>
          </div>
          <span class="hm-muted">{{ row.title }}</span>
        </div>
      </template>
    </el-table-column>
    <el-table-column label="方法" width="90">
      <template #default="{ row }">
        <el-tag :type="row.method === 'GET' ? 'success' : 'warning'" size="small" class="mono">{{ row.method }}</el-tag>
      </template>
    </el-table-column>
    <el-table-column label="类型" width="90">
      <template #default="{ row }">
        <el-tag v-if="isSensitive(row)" type="danger" size="small" effect="plain">敏感</el-tag>
        <el-tag v-else :type="row.readOnly ? 'info' : 'warning'" size="small" effect="plain">
          {{ row.readOnly ? '只读' : '会修改' }}
        </el-tag>
      </template>
    </el-table-column>
    <el-table-column label="调用路径" min-width="220">
      <template #default="{ row }"><code>/api/{{ conch }}/{{ row.action }}</code></template>
    </el-table-column>
    <el-table-column label="启用" width="72" align="right" :fixed="narrow ? false : 'right'">
      <template #default="{ row }">
        <div class="switch-wrap" @click.stop>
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

.strong {
  font-weight: 600;
}

.manual-chip {
  appearance: none;
  border: 1px solid color-mix(in srgb, var(--el-color-primary) 34%, transparent);
  background: color-mix(in srgb, var(--el-color-primary) 9%, transparent);
  color: var(--el-color-primary);
  font-size: 11.5px;
  font-weight: 500;
  line-height: 1.3;
  padding: 1px 7px;
  border-radius: 999px;
  cursor: pointer;
  transition: background-color 0.14s ease, border-color 0.14s ease;
}

.manual-chip:hover {
  background: color-mix(in srgb, var(--el-color-primary) 16%, transparent);
  border-color: color-mix(in srgb, var(--el-color-primary) 55%, transparent);
}

.switch-wrap {
  display: inline-flex;
  align-items: center;
}

:deep(tr.cap-row-clickable > td) {
  cursor: pointer;
}
</style>
