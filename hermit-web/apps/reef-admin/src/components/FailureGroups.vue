<script setup lang="ts">
import { CopyDocument } from '@element-plus/icons-vue'
import { ref } from 'vue'
import { copyText, errorCodeLabels } from '@shared/format'
import type { FailureGroup } from '../api'

defineProps<{ groups: FailureGroup[]; showConch?: boolean; loading?: boolean }>()

const tableRef = ref<{ toggleRowExpansion?: (row: FailureGroup) => void } | null>(null)

function toggleRow(row: FailureGroup) {
  tableRef.value?.toggleRowExpansion?.(row)
}
</script>

<template>
  <el-table
    ref="tableRef"
    :data="groups"
    :row-key="(row: FailureGroup) => `${row.conch}:${row.conchVersion}:${row.action}:${row.stepIndex ?? ''}:${row.errorCode}`"
    row-class-name="clickable"
    @row-click="toggleRow"
  >
    <template #empty>{{ loading ? '' : '所选范围内没有失败上报' }}</template>
    <el-table-column type="expand">
      <template #default="{ row }">
        <ul class="recent">
          <li v-for="item in row.recent" :key="item.traceId">
            <code>{{ item.traceId }}</code>
            <el-button link :icon="CopyDocument" @click.stop="copyText(item.traceId, 'traceId 已复制')" />
            <span>{{ item.summary ?? '（无摘要）' }}</span>
            <span v-if="item.owner" class="hm-muted">· {{ item.owner }}</span>
          </li>
        </ul>
        <p class="hm-muted hint">
          在对应 Crab 的控制台「调用记录」里用 traceId 查看完整步骤；如需查看使用者主动提交的脱敏错误摘要与步骤轨迹，请查看
          <router-link :to="`/conches/${encodeURIComponent(row.conch)}?tab=issues`" @click.stop>「故障反馈」页签</router-link>。
        </p>
      </template>
    </el-table-column>
    <el-table-column v-if="showConch" label="规则包" min-width="140">
      <template #default="{ row }">
        <router-link :to="`/conches/${encodeURIComponent(row.conch)}?tab=stats`" class="mono" @click.stop>{{ row.conch }}</router-link>
      </template>
    </el-table-column>
    <el-table-column label="版本" width="100">
      <template #default="{ row }"><span class="mono">v{{ row.conchVersion }}</span></template>
    </el-table-column>
    <el-table-column label="能力" min-width="140">
      <template #default="{ row }"><span class="mono">{{ row.action }}</span></template>
    </el-table-column>
    <el-table-column label="失败步骤" width="140">
      <template #default="{ row }">
        <span v-if="row.stepIndex !== null" class="mono">#{{ row.stepIndex }} {{ row.stepType ?? '' }}</span>
        <span v-else class="hm-muted">—</span>
      </template>
    </el-table-column>
    <el-table-column label="错误码" min-width="160">
      <template #default="{ row }">
        <el-tag type="danger" effect="plain" size="small">{{ errorCodeLabels[row.errorCode] ?? row.errorCode }}</el-tag>
        <span class="mono hm-muted code">{{ row.errorCode }}</span>
      </template>
    </el-table-column>
    <el-table-column label="归属" width="120" show-overflow-tooltip>
      <template #default="{ row }">
        <span v-if="row.owner">{{ row.owner }}</span>
        <span v-else class="hm-muted">—</span>
      </template>
    </el-table-column>
    <el-table-column prop="count" label="次数" width="80" align="right" sortable />
  </el-table>
</template>

<style scoped>
:deep(.clickable) {
  cursor: pointer;
}

.recent {
  list-style: none;
  margin: 0;
  padding: 0 24px;
}

.recent li {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px 8px;
  padding: 5px 0;
}

.hint {
  padding: 0 24px;
  margin: 6px 0 0;
  font-size: 12px;
}

.code {
  margin-left: 6px;
  font-size: 11px;
}
</style>
