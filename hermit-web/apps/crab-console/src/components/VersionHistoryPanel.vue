<script setup lang="ts">
import { Clock, RefreshLeft, Upload } from '@element-plus/icons-vue'
import { computed } from 'vue'
import TimeText from '@shared/components/TimeText.vue'
import type { ConchDetail, LocalConchHistoryEntry } from '../api'
import { canRollback, previousBlockedNote } from '../previous'
import LocalHistoryList from './LocalHistoryList.vue'

const props = defineProps<{
  detail: ConchDetail
  working: boolean
  localHistory: LocalConchHistoryEntry[]
  historyLoading: boolean
  historyError: string | null
  restoringId: string | null
}>()

const emit = defineEmits<{
  update: []
  rollback: []
  restore: [entry: LocalConchHistoryEntry]
}>()

const isLocal = computed(() => props.detail.source === 'LOCAL')
const rollbackable = computed(() => !isLocal.value && canRollback(props.detail))
const blockedNote = computed(() => (!isLocal.value ? previousBlockedNote(props.detail) : null))
</script>

<template>
  <div class="hm-card version-panel" data-test="version-panel">
    <div class="section">
      <div class="section-head">
        <div class="section-title">当前生效版本</div>
        <span class="hm-muted meta-time" data-test="version-current-updated">
          <el-icon><Clock /></el-icon>
          <span>最近更新：</span>
          <TimeText v-if="detail.updatedAt" :value="detail.updatedAt" />
          <span v-else>未知</span>
        </span>
      </div>
      <div class="current-row">
        <span class="mono version-pill">{{ detail.version ? `v${detail.version}` : '未载入' }}</span>
        <el-tag type="info" effect="plain" size="small">{{ isLocal ? '本地规则包' : 'Reef 正式包' }}</el-tag>
        <el-tag v-if="detail.ruleDisabled" type="danger" effect="plain" size="small">已停用</el-tag>
        <el-tag v-if="detail.switchedOff" type="danger" effect="plain" size="small">本机已停用</el-tag>
        <span v-if="detail.localVersion && detail.reefVersion" class="hm-muted dual-note">
          本机同时保留{{ isLocal ? `正式包 v${detail.reefVersion}` : `本地包 v${detail.localVersion}` }}
        </span>
      </div>
    </div>

    <div v-if="!isLocal && detail.updateAvailable && detail.latestVersion" class="section update-section" data-test="version-update-section">
      <div class="section-head">
        <div class="section-title">可更新版本</div>
      </div>
      <div class="version-row">
        <div class="version-info">
          <span class="mono version-pill warn">v{{ detail.latestVersion }}</span>
          <div class="version-desc">
            <span>Reef 已发布更新版本，更新前会自动保留当前版以便退回。</span>
            <span v-if="detail.newRequiredCredentials.length" class="hm-muted">
              新版本需要凭证：<span class="mono">{{ detail.newRequiredCredentials.join('、') }}</span>
            </span>
          </div>
        </div>
        <el-button type="primary" size="small" :icon="Upload" :loading="working" data-test="version-update-btn" @click="emit('update')">
          更新到 v{{ detail.latestVersion }}
        </el-button>
      </div>
    </div>

    <div v-if="!isLocal" class="section" data-test="official-rollback-section">
      <div class="section-head">
        <div class="section-title">上一版本与退回</div>
      </div>
      <div v-if="rollbackable" class="version-row">
        <div class="version-info">
          <span class="mono version-pill">v{{ detail.previousVersion }}</span>
          <div class="version-desc">
            <span>更新前保留的上一版，退回后立即生效。</span>
            <span v-if="detail.previousUpdatedAt" class="hm-muted">
              安装于 <TimeText :value="detail.previousUpdatedAt" />
            </span>
          </div>
        </div>
        <el-button
          size="small"
          :icon="RefreshLeft"
          :loading="working"
          data-test="rollback"
          @click="emit('rollback')"
        >退回 v{{ detail.previousVersion }}</el-button>
      </div>
      <el-alert
        v-else-if="blockedNote"
        type="info"
        show-icon
        :closable="false"
        :title="blockedNote"
        data-test="previous-note"
      />
      <p v-else class="hm-muted empty-note" data-test="official-rollback-empty">
        暂无可退回的上一版本。下次从 Reef 更新规则包后，Crab 会自动保留最近换下的一版。
      </p>
    </div>

    <div v-else class="section" data-test="local-history-section">
      <div class="section-head">
        <div class="section-title">本地历史备份</div>
        <span class="hm-muted section-hint">覆盖或保存本地规则包后自动保留最近 2 份</span>
      </div>
      <div v-if="historyLoading" class="history-skeleton">
        <el-skeleton :rows="2" animated />
      </div>
      <LocalHistoryList
        v-else
        :entries="localHistory"
        :error="historyError"
        :loading-id="restoringId"
        :show-title="false"
        @restore="emit('restore', $event)"
      />
    </div>
  </div>
</template>

<style scoped>
.version-panel {
  display: flex;
  flex-direction: column;
  gap: 20px;
}

.section {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.section + .section {
  padding-top: 18px;
  border-top: 1px solid var(--hm-border);
}

.section-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px 16px;
}

.section-title {
  font-size: 14px;
  font-weight: 600;
}

.section-hint {
  font-size: 12.5px;
}

.meta-time {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 12.5px;
}

.current-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 10px;
}

.dual-note {
  font-size: 12.5px;
}

.version-pill {
  display: inline-flex;
  align-items: center;
  padding: 2px 10px;
  border-radius: 999px;
  font-size: 13px;
  font-weight: 600;
  background: var(--hm-subtle);
  border: 1px solid var(--hm-border);
}

.version-pill.warn {
  color: var(--hm-warning);
  background: var(--el-color-warning-light-9);
  border-color: var(--el-color-warning-light-7);
}

.version-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px 16px;
  padding: 12px 14px;
  border: 1px solid var(--hm-border);
  border-radius: 10px;
  background: var(--hm-subtle);
}

.version-info {
  display: flex;
  align-items: center;
  gap: 12px;
  min-width: 0;
  flex: 1 1 240px;
}

.version-desc {
  display: flex;
  flex-direction: column;
  gap: 3px;
  font-size: 13px;
  line-height: 1.45;
}

.empty-note {
  margin: 0;
  font-size: 13px;
  line-height: 1.55;
}

.history-skeleton {
  padding: 4px 0;
}
</style>
