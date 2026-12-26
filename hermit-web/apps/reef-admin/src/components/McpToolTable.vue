<script setup lang="ts">
import { Document, Search } from '@element-plus/icons-vue'
import { computed, ref } from 'vue'
import { groupDisplayTitle, type GroupDef } from '@shared/groups'
import CapabilityManualDrawer, { type CapabilityManualItem } from '@shared/components/CapabilityManualDrawer.vue'
import type { Capability, McpToolRow } from '../api'

const props = defineProps<{
  tools: McpToolRow[]
  groups?: GroupDef[]
  actions?: Record<string, Capability>
}>()

const keyword = ref('')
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
const showSearch = computed(() => props.tools.length >= 4)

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

const filteredRows = computed(() => {
  const q = keyword.value.trim().toLowerCase()
  if (!q) return rows.value
  return rows.value.filter(
    (r) =>
      r.name.toLowerCase().includes(q) ||
      r.title.toLowerCase().includes(q) ||
      (r.upstreamName ?? '').toLowerCase().includes(q) ||
      r.groupText.toLowerCase().includes(q),
  )
})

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
    consoleConfirm: Boolean(row.consoleConfirm),
    manual: row.manual,
  }
}
</script>

<template>
  <div v-if="showSearch" class="tool-search-bar">
    <el-input
      v-model="keyword"
      size="small"
      clearable
      :prefix-icon="Search"
      placeholder="搜索工具名称或分组…"
      class="tool-search"
      data-test="mcp-tool-search"
    />
    <span v-if="keyword.trim()" class="hm-muted small">匹配 {{ filteredRows.length }} / {{ rows.length }}</span>
  </div>
  <el-table
    :data="filteredRows"
    row-key="name"
    :row-class-name="rowClassName"
    data-test="mcp-tools"
    @row-click="openManual"
  >
    <template #empty>{{ keyword.trim() ? '没有匹配的工具' : '暂无工具' }}</template>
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
    <el-table-column label="类型" width="156">
      <template #default="{ row }">
        <div class="kind-tags">
          <el-tag v-if="row.destructive" size="small" type="danger" effect="plain">敏感</el-tag>
          <el-tag v-else-if="row.readOnly" size="small" type="success" effect="plain">只读</el-tag>
          <el-tag v-else size="small" effect="plain">写入</el-tag>
          <el-tag
            v-if="row.consoleConfirm"
            size="small"
            type="danger"
            effect="dark"
            data-test="mcp-tool-console-confirm"
          >
            控制台确认
          </el-tag>
        </div>
      </template>
    </el-table-column>
    <el-table-column label="上游注解" min-width="190">
      <template #default="{ row }">
        <span class="small">{{ row.annotationsText }}</span>
      </template>
    </el-table-column>
    <el-table-column label="参数摘要" width="124">
      <template #default="{ row }">
        <span class="mono small" :title="row.schemaSha256">{{ row.schemaSha256.slice(0, 12) }}</span>
      </template>
    </el-table-column>
    <el-table-column label="使用说明" width="118" align="right">
      <template #default="{ row }">
        <button
          v-if="row.manual"
          type="button"
          class="hm-manual-chip"
          title="点击打开使用说明"
          :data-test="`mcp-tool-manual-${row.name}`"
          @click.stop="openManual(row)"
        >
          <el-icon class="hm-manual-chip-icon" aria-hidden="true"><Document /></el-icon>
          使用说明
        </button>
        <span v-else class="hm-muted" :data-test="`mcp-tool-manual-empty-${row.name}`">—</span>
      </template>
    </el-table-column>
  </el-table>
  <CapabilityManualDrawer v-model="manualOpen" :item="activeManual" />
</template>

<style scoped>
.tool-search-bar {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 12px;
}

.tool-search {
  width: 240px;
  max-width: 100%;
}

.tool-name {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.strong {
  font-weight: 600;
}

.small {
  font-size: 12px;
}

.kind-tags {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
}

:deep(tr.mcp-row-clickable > td) {
  cursor: pointer;
}
</style>
