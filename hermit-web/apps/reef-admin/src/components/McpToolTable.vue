<script setup lang="ts">
import { computed, ref } from 'vue'
import { groupDisplayTitle, type GroupDef } from '@shared/groups'
import CapabilityManualDrawer, { type CapabilityManualItem } from '@shared/components/CapabilityManualDrawer.vue'
import type { Capability, McpToolRow } from '../api'

const props = defineProps<{
  tools: McpToolRow[]
  groups?: GroupDef[]
  actions?: Record<string, Capability>
}>()

const activeManual = ref<CapabilityManualItem | null>(null)
const manualOpen = computed({
  get: () => activeManual.value !== null,
  set: (v: boolean) => {
    if (!v) activeManual.value = null
  },
})

const showGroup = computed(
  () => Boolean(props.groups?.length) || props.tools.some((t) => Boolean(t.group)),
)

const rows = computed(() =>
  props.tools.map((row) => {
    const entries = Object.entries(row.upstreamAnnotations ?? {})
    const action = props.actions?.[row.name]
    const manual = action?.manual && action.manual.trim() ? action.manual : null
    return {
      ...row,
      title: action?.title ?? '',
      manual,
      annotationsText: entries.length ? entries.map(([key, value]) => `${key}: ${JSON.stringify(value)}`).join('，') : '—',
      groupText: row.group ? groupDisplayTitle(props.groups, row.group) : '',
    }
  }),
)

type ToolDisplayRow = (typeof rows.value)[number]

function rowClassName({ row }: { row: ToolDisplayRow }): string {
  return row.manual ? 'mcp-row-clickable' : ''
}

function openManual(row: ToolDisplayRow) {
  if (!row.manual) {
    return
  }
  const kind = row.destructive ? 'sensitive' : row.readOnly ? 'read' : 'write'
  activeManual.value = {
    name: row.name,
    title: row.title || row.name,
    groupTitle: row.groupText || null,
    kind,
    manual: row.manual,
  }
}
</script>

<template>
  <el-table
    :data="rows"
    row-key="name"
    :row-class-name="rowClassName"
    data-test="mcp-tools"
    @row-click="openManual"
  >
    <template #empty>包里没有工具</template>
    <el-table-column label="工具" min-width="200">
      <template #default="{ row }">
        <div class="tool-name">
          <span class="mono strong">{{ row.name }}</span>
          <span v-if="row.title" class="hm-muted small">{{ row.title }}</span>
        </div>
      </template>
    </el-table-column>
    <el-table-column v-if="showGroup" label="分组" min-width="150">
      <template #default="{ row }">
        <el-tag v-if="row.groupText" size="small" effect="plain">{{ row.groupText }}</el-tag>
        <span v-else class="hm-muted">—</span>
      </template>
    </el-table-column>
    <el-table-column label="上游名称" min-width="160">
      <template #default="{ row }">
        <span class="mono" :class="{ 'hm-muted': row.upstreamName === row.name }">{{ row.upstreamName ?? '—' }}</span>
      </template>
    </el-table-column>
    <el-table-column label="类型" width="160">
      <template #default="{ row }">
        <el-tag v-if="row.readOnly && !row.destructive" size="small" type="success" effect="plain">只读</el-tag>
        <el-tag v-else-if="!row.readOnly" size="small" effect="plain">写入</el-tag>
        <el-tag v-if="row.destructive" size="small" type="danger" effect="plain" class="gap">敏感</el-tag>
      </template>
    </el-table-column>
    <el-table-column label="上游注解（包里记下的）" min-width="200">
      <template #default="{ row }">
        <span class="small">{{ row.annotationsText }}</span>
      </template>
    </el-table-column>
    <el-table-column label="参数摘要" width="130">
      <template #default="{ row }">
        <span class="mono small" :title="row.schemaSha256">{{ row.schemaSha256.slice(0, 12) }}</span>
      </template>
    </el-table-column>
    <el-table-column label="人工说明" width="100" align="right">
      <template #default="{ row }">
        <el-button
          v-if="row.manual"
          link
          type="primary"
          size="small"
          :data-test="`mcp-tool-manual-${row.name}`"
          @click.stop="openManual(row)"
        >
          查看说明
        </el-button>
        <span v-else class="hm-muted" :data-test="`mcp-tool-manual-empty-${row.name}`">—</span>
      </template>
    </el-table-column>
  </el-table>
  <CapabilityManualDrawer v-model="manualOpen" :item="activeManual" />
</template>

<style scoped>
.tool-name {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.strong {
  font-weight: 600;
}

.gap {
  margin-left: 4px;
}

.small {
  font-size: 12px;
}

:deep(tr.mcp-row-clickable > td) {
  cursor: pointer;
}
</style>
