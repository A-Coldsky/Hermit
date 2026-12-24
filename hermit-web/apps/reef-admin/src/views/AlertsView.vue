<script setup lang="ts">
import { isAdmin } from '../auth'
import { Check, CircleCheckFilled, Refresh } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import { onMounted, ref, watch } from 'vue'
import JsonBlock from '@shared/components/JsonBlock.vue'
import PageHeader from '@shared/components/PageHeader.vue'
import { formatTime, notifyError, relativeTime } from '@shared/format'
import { api, type Alert } from '../api'
import { refreshOpenAlerts } from '../alerts'
import { alertKindLabels } from '../labels'

const status = ref<'open' | 'all'>('open')
const loading = ref(true)
/** 只有最近一次加载成功时才说「没有告警」，失败时列表为空不代表没有告警。 */
const loaded = ref(false)
const loadFailed = ref(false)
const alerts = ref<Alert[]>([])
const acking = ref<number | null>(null)
const tableRef = ref<{ toggleRowExpansion?: (row: Alert) => void } | null>(null)
let loadSeq = 0

function toggleRow(row: Alert) {
  tableRef.value?.toggleRowExpansion?.(row)
}

async function load(quiet = false) {
  const seq = ++loadSeq
  if (!quiet) {
    loading.value = true
  }
  const wanted = status.value
  try {
    const result = (await api.alerts(wanted)).alerts
    if (seq !== loadSeq) return
    alerts.value = result
    loaded.value = true
    loadFailed.value = false
    if (wanted === 'open') {
      void refreshOpenAlerts(result.length)
    }
  } catch (error) {
    if (seq !== loadSeq) return
    if (!quiet) {
      loaded.value = false
      loadFailed.value = true
    }
    notifyError(error)
  } finally {
    if (seq === loadSeq) {
      loading.value = false
    }
  }
}

async function ack(alert: Alert) {
  acking.value = alert.id
  try {
    const updated = await api.ackAlert(alert.id)
    ElMessage.success('已确认')
    alerts.value =
      status.value === 'open'
        ? alerts.value.filter((a) => a.id !== alert.id)
        : alerts.value.map((a) => (a.id === alert.id ? { ...a, ...updated } : a))
    if (status.value === 'open') {
      await load(true)
    } else {
      await Promise.all([load(true), refreshOpenAlerts()])
    }
  } catch (error) {
    notifyError(error)
  } finally {
    acking.value = null
  }
}

watch(status, () => load())
onMounted(() => load())
</script>

<template>
  <div>
    <PageHeader title="告警" description="调用失败率上升或规则异常告警">
      <el-radio-group v-model="status">
        <el-radio-button value="open">未处理</el-radio-button>
        <el-radio-button value="all">全部</el-radio-button>
      </el-radio-group>
      <el-button :icon="Refresh" @click="load()">刷新</el-button>
    </PageHeader>

    <el-alert
      v-if="loadFailed"
      type="error"
      show-icon
      :closable="false"
      class="load-failed"
      :title="alerts.length ? '告警列表刷新失败，下面是上一次读到的内容' : '告警列表读取失败'"
      data-test="alerts-load-failed"
    >
      <el-button size="small" :loading="loading" @click="load()">重试</el-button>
    </el-alert>

    <div class="hm-card">
      <el-table
        ref="tableRef"
        v-loading="loading"
        :data="alerts"
        row-key="id"
        row-class-name="clickable"
        @row-click="toggleRow"
      >
        <template #empty>
          <div v-if="!loading && loaded" class="clear-empty">
            <el-icon v-if="status === 'open'" :size="34" class="ok-icon"><CircleCheckFilled /></el-icon>
            <span>{{ status === 'open' ? '没有未处理的告警' : '还没有告警' }}</span>
          </div>
        </template>
        <el-table-column type="expand">
          <template #default="{ row }">
            <div class="detail">
              <JsonBlock v-if="row.detail" :value="row.detail" />
              <span v-else class="hm-muted">没有附加信息</span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="类型" min-width="160">
          <template #default="{ row }">
            <el-tag :type="row.acknowledgedAt ? 'info' : 'danger'" effect="plain">{{ alertKindLabels[row.kind] ?? row.kind }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="规则包" min-width="160">
          <template #default="{ row }">
            <router-link :to="`/conches/${encodeURIComponent(row.conch)}?tab=stats`" class="mono" @click.stop>{{ row.conch }}</router-link>
            <span v-if="row.conchVersion" class="mono hm-muted"> v{{ row.conchVersion }}</span>
          </template>
        </el-table-column>
        <el-table-column label="产生时间" width="180">
          <template #default="{ row }">
            <el-tooltip :content="formatTime(row.createdAt)">
              <span>{{ relativeTime(row.createdAt) }}</span>
            </el-tooltip>
          </template>
        </el-table-column>
        <el-table-column label="处理" min-width="200">
          <template #default="{ row }">
            <span v-if="row.acknowledgedAt" class="hm-muted">{{ row.acknowledgedBy }} 于 {{ formatTime(row.acknowledgedAt) }} 确认</span>
            <span v-else-if="!isAdmin" class="hm-muted">待管理员确认</span>
            <el-button v-else type="primary" plain size="small" :icon="Check" :loading="acking === row.id" @click.stop="ack(row)">
              确认
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </div>
  </div>
</template>

<style scoped>
.load-failed {
  margin-bottom: 16px;
}

.detail {
  padding: 4px 20px;
}

:deep(.clickable) {
  cursor: pointer;
}

.clear-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 8px;
  padding: 20px 0;
  color: var(--hm-muted);
}

.ok-icon {
  color: var(--hm-success);
  filter: drop-shadow(0 6px 12px color-mix(in srgb, var(--hm-success) 28%, transparent));
}
</style>
