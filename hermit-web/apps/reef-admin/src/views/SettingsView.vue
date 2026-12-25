<script setup lang="ts">
import { CopyDocument, Delete, Download, Refresh } from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import PageHeader from '@shared/components/PageHeader.vue'
import { copyText, notifyError, relativeTime } from '@shared/format'
import { api, type CrabVersionImpact, type PurgeCounts, type RetentionPolicy } from '../api'
import { isAdmin } from '../auth'
import { setSiteMetaAuthor, siteMeta } from '../meta'

const SEMVER_PATTERN = /^\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?(?:\+[0-9A-Za-z.-]+)?$/

const loading = ref(true)
const loadFailed = ref(false)
const publicKey = ref('')

const settingsLoading = ref(false)
const settingsLoaded = ref(false)
const settingsLoadFailed = ref(false)
const savingSettings = ref(false)
const savedSettings = reactive({
  author: siteMeta.author ?? '',
  latestCrabVersion: '',
  minCrabVersion: '',
  offlineGraceHours: 8,
})
const form = reactive({
  author: siteMeta.author ?? '',
  latestCrabVersion: '',
  minCrabVersion: '',
  offlineGraceHours: 8,
})

const impact = ref<CrabVersionImpact | null>(null)
const impactLoading = ref(false)
const impactFailed = ref(false)
const impactDays = ref<7 | 30>(7)
let impactSeq = 0
let impactTimer: ReturnType<typeof setTimeout> | null = null
let suppressNextImpactWatch = false

const supportsVersionImpact = computed(() => typeof api.crabVersionImpact === 'function')
const supportsRetention = computed(
  () => typeof api.retentionPolicy === 'function' || typeof api.purgeRetention === 'function',
)
const retentionLoading = ref(false)
const retentionLoadFailed = ref(false)
const retentionPolicy = ref<RetentionPolicy | null>(null)
const purgingRetention = ref(false)
const lastPurgeResult = ref<PurgeCounts | null>(null)
const trimmedMinInput = computed(() => form.minCrabVersion.trim())
const minInputSyntaxInvalid = computed(
  () => trimmedMinInput.value.length > 0 && !SEMVER_PATTERN.test(trimmedMinInput.value),
)
const impactMatchesInput = computed(() => {
  if (!impact.value) return false
  const expected = trimmedMinInput.value || null
  return impact.value.candidateMinVersion === expected && impact.value.activeDays === impactDays.value
})

const settingsDirty = computed(
  () =>
    settingsLoaded.value &&
    !settingsLoadFailed.value &&
    (form.author.trim() !== savedSettings.author ||
      form.latestCrabVersion.trim() !== savedSettings.latestCrabVersion ||
      form.minCrabVersion.trim() !== savedSettings.minCrabVersion ||
      form.offlineGraceHours !== savedSettings.offlineGraceHours),
)

function formatRetentionDays(days: number): string {
  return days > 0 ? `${days} 天` : '不自动清理（0）'
}

function purgeTotal(counts: PurgeCounts): number {
  return (
    counts.failureReports +
    counts.rollbackEvents +
    counts.loginFailures +
    counts.hourlyCounts +
    counts.auditLogs +
    counts.alerts +
    counts.issueReports
  )
}

async function loadRetentionPolicy() {
  if (!isAdmin.value || typeof api.retentionPolicy !== 'function') return
  retentionLoading.value = true
  try {
    retentionPolicy.value = await api.retentionPolicy()
    retentionLoadFailed.value = false
  } catch (error) {
    retentionLoadFailed.value = true
    notifyError(error)
  } finally {
    retentionLoading.value = false
  }
}

async function purgeNow() {
  if (!isAdmin.value || purgingRetention.value || typeof api.purgeRetention !== 'function') return
  try {
    await ElMessageBox.confirm(
      '将按当前保留策略立即删除已超过保留期的失败报告、回滚事件、登录失败、小时统计、审计日志、已确认告警及已关闭故障报告（未确认告警与处理中故障报告不会被删除）。操作会记入审计日志。',
      '确认立即清理过期数据？',
      {
        confirmButtonText: '确认清理',
        cancelButtonText: '取消',
        type: 'warning',
      },
    )
  } catch {
    return
  }
  purgingRetention.value = true
  try {
    const counts = await api.purgeRetention()
    lastPurgeResult.value = counts
    const total = purgeTotal(counts)
    ElMessage.success(total > 0 ? `已清理 ${total} 条过期记录` : '当前没有符合清理条件的过期数据')
  } catch (error) {
    notifyError(error)
  } finally {
    purgingRetention.value = false
  }
}

async function loadImpact(minVersion: string, days = impactDays.value): Promise<CrabVersionImpact | null> {
  if (!isAdmin.value || !supportsVersionImpact.value) return null
  const trimmed = minVersion.trim()
  if (trimmed && !SEMVER_PATTERN.test(trimmed)) return null
  const seq = ++impactSeq
  impactLoading.value = true
  try {
    const query: { minVersion?: string; activeDays?: number } = { activeDays: days }
    if (trimmed) {
      query.minVersion = trimmed
    }
    const data = await api.crabVersionImpact(query)
    if (seq !== impactSeq) return null
    impact.value = data
    impactFailed.value = false
    return data
  } catch {
    if (seq !== impactSeq) return null
    impactFailed.value = true
    return null
  } finally {
    if (seq === impactSeq) {
      impactLoading.value = false
    }
  }
}

function scheduleImpactRefresh() {
  if (impactTimer) {
    clearTimeout(impactTimer)
    impactTimer = null
  }
  if (!isAdmin.value || !settingsLoaded.value || !supportsVersionImpact.value) return
  if (minInputSyntaxInvalid.value) return
  impactTimer = setTimeout(() => {
    impactTimer = null
    void loadImpact(form.minCrabVersion, impactDays.value)
  }, 200)
}

function setImpactDays(days: 7 | 30) {
  if (impactDays.value === days) return
  impactDays.value = days
  if (!minInputSyntaxInvalid.value) {
    void loadImpact(form.minCrabVersion, days)
  }
}

async function loadSettings() {
  if (!isAdmin.value || typeof api.siteSettings !== 'function') return
  settingsLoading.value = true
  try {
    const data = await api.siteSettings()
    savedSettings.author = data.author ?? ''
    savedSettings.latestCrabVersion = data.latestCrabVersion ?? ''
    savedSettings.minCrabVersion = data.minCrabVersion ?? ''
    savedSettings.offlineGraceHours = typeof data.offlineGraceHours === 'number' ? data.offlineGraceHours : 8
    form.author = savedSettings.author
    form.latestCrabVersion = savedSettings.latestCrabVersion
    if (form.minCrabVersion !== savedSettings.minCrabVersion) {
      suppressNextImpactWatch = true
      form.minCrabVersion = savedSettings.minCrabVersion
    }
    form.offlineGraceHours = savedSettings.offlineGraceHours
    setSiteMetaAuthor(data.author)
    settingsLoaded.value = true
    settingsLoadFailed.value = false
    void loadImpact(savedSettings.minCrabVersion, impactDays.value)
  } catch (error) {
    settingsLoadFailed.value = true
    notifyError(error)
  } finally {
    settingsLoading.value = false
  }
}

async function load() {
  loading.value = true
  const settingsTask = loadSettings()
  const retentionTask = loadRetentionPolicy()
  try {
    publicKey.value = (await api.signingKey()).publicKey
    loadFailed.value = false
  } catch (error) {
    loadFailed.value = true
    notifyError(error)
  } finally {
    await Promise.all([settingsTask, retentionTask])
    loading.value = false
  }
}

async function confirmMinVersionGateIfNeeded(trimmedMinVersion: string): Promise<boolean> {
  if (!trimmedMinVersion || trimmedMinVersion === savedSettings.minCrabVersion) return true
  if (!supportsVersionImpact.value || !SEMVER_PATTERN.test(trimmedMinVersion)) return true
  const current =
    impactMatchesInput.value && impact.value
      ? impact.value
      : await loadImpact(trimmedMinVersion, impactDays.value)
  if (!current) return true
  if (current.affectedActiveCount <= 0 && current.unknownVersionActiveCount <= 0) return true

  const lines: string[] = []
  if (current.affectedActiveCount > 0) {
    lines.push(
      `近 ${current.activeDays} 天内有 ${current.affectedActiveCount} 台活跃 Crab 客户端低于 v${trimmedMinVersion}（历史累计 ${current.affectedTotalCount} 台），保存后将在下次续期租约时立即停用业务调用与本地开发能力。`,
    )
  }
  if (current.unknownVersionActiveCount > 0) {
    lines.push(
      `另有 ${current.unknownVersionActiveCount} 台近 ${current.activeDays} 天活跃客户端未上报版本号，无法确认是否满足要求。`,
    )
  }
  lines.push('请确认已通知相关用户或准备好新版 Crab 下载包。')

  try {
    await ElMessageBox.confirm(lines.join('\n'), `确认将最低版本门禁设为 v${trimmedMinVersion}？`, {
      confirmButtonText: '确认启用门禁',
      cancelButtonText: '取消',
      type: 'warning',
    })
    return true
  } catch {
    return false
  }
}

async function saveSettings() {
  if (!settingsLoaded.value || settingsLoadFailed.value || savingSettings.value || !settingsDirty.value) return
  const trimmedAuthor = form.author.trim()
  const trimmedVersion = form.latestCrabVersion.trim()
  const trimmedMinVersion = form.minCrabVersion.trim()
  const graceHours = Math.trunc(Number(form.offlineGraceHours))
  if (trimmedAuthor.length > 64) {
    ElMessage.warning('作者署名最多 64 个字符')
    return
  }
  if (!Number.isInteger(graceHours) || graceHours < 1 || graceHours > 720) {
    ElMessage.warning('离线最大宽限时间必须是 1 到 720 之间的整数（小时）')
    return
  }
  if (!(await confirmMinVersionGateIfNeeded(trimmedMinVersion))) {
    return
  }
  savingSettings.value = true
  try {
    const saved = await api.updateSiteSettings({
      author: trimmedAuthor || null,
      latestCrabVersion: trimmedVersion || null,
      minCrabVersion: trimmedMinVersion || null,
      offlineGraceHours: graceHours,
    })
    savedSettings.author = saved.author ?? ''
    savedSettings.latestCrabVersion = saved.latestCrabVersion ?? ''
    savedSettings.minCrabVersion = saved.minCrabVersion ?? ''
    savedSettings.offlineGraceHours = typeof saved.offlineGraceHours === 'number' ? saved.offlineGraceHours : graceHours
    form.author = savedSettings.author
    form.latestCrabVersion = savedSettings.latestCrabVersion
    form.minCrabVersion = savedSettings.minCrabVersion
    form.offlineGraceHours = savedSettings.offlineGraceHours
    setSiteMetaAuthor(saved.author)
    ElMessage.success('设置已保存')
    void loadImpact(savedSettings.minCrabVersion, impactDays.value)
  } catch (error) {
    notifyError(error)
  } finally {
    savingSettings.value = false
  }
}

function download() {
  const url = URL.createObjectURL(new Blob([publicKey.value], { type: 'application/x-pem-file' }))
  const link = document.createElement('a')
  link.href = url
  link.download = 'reef-signing-public.pem'
  document.body.appendChild(link)
  link.click()
  link.remove()
  window.setTimeout(() => URL.revokeObjectURL(url), 10_000)
}

function shortInstance(id: string): string {
  return id.length > 14 ? `${id.slice(0, 12)}…` : id
}

watch(
  () => form.minCrabVersion,
  () => {
    if (suppressNextImpactWatch) {
      suppressNextImpactWatch = false
      return
    }
    scheduleImpactRefresh()
  },
)

watch(isAdmin, (admin) => {
  if (admin) {
    void loadSettings()
    void loadRetentionPolicy()
  }
})

onBeforeUnmount(() => {
  if (impactTimer) {
    clearTimeout(impactTimer)
    impactTimer = null
  }
})

onMounted(load)
</script>

<template>
  <div>
    <PageHeader
      :title="isAdmin ? '系统设置' : '签名公钥'"
      :description="
        isAdmin
          ? '站点署名、客户端版本与租约策略，以及验签公钥'
          : 'Reef 规则包签名验签公钥'
      "
    >
      <el-button :icon="Refresh" :loading="loading" @click="load">刷新</el-button>
    </PageHeader>

    <div v-if="isAdmin" v-loading="settingsLoading" class="hm-card" data-test="site-settings-card">
      <div class="hm-card-title">
        <span>站点与客户端管控设置</span>
      </div>
      <el-alert
        v-if="settingsLoadFailed"
        type="error"
        show-icon
        :closable="false"
        class="load-failed"
        title="站点设置读取失败，请先重试加载后再修改保存"
        data-test="site-settings-load-failed"
      >
        <el-button size="small" :loading="settingsLoading" @click="loadSettings">重试</el-button>
      </el-alert>
      <el-form
        v-if="settingsLoaded"
        class="settings-form"
        label-position="top"
        :disabled="settingsLoadFailed"
        @submit.prevent="saveSettings"
      >
        <div class="setting-section-head">站点展示</div>
        <el-form-item label="作者署名">
          <el-input
            v-model="form.author"
            maxlength="64"
            show-word-limit
            clearable
            placeholder="例如：平台团队"
            class="setting-input"
            data-test="author-input"
          />
          <div class="field-hint">
            展示在登录页、侧栏底部与「关于 Hermit」，留空即隐藏。
          </div>
        </el-form-item>

        <div class="setting-section-head divided">客户端版本与租约管控</div>
        <el-form-item label="客户端推荐版本">
          <el-input
            v-model="form.latestCrabVersion"
            maxlength="64"
            clearable
            placeholder="例如：1.18.0"
            class="setting-input mono"
            data-test="latest-version-input"
          />
          <div class="field-hint">
            支持语义化版本号（如 <code class="mono">1.18.0</code> 或 <code class="mono">1.18.0-alpha.1</code>）；高于本机时在 Crab 提示升级，留空关闭。
          </div>
        </el-form-item>

        <el-form-item label="最低要求 Crab 版本（强制更新门禁）">
          <el-input
            v-model="form.minCrabVersion"
            maxlength="64"
            clearable
            placeholder="例如：1.19.0"
            class="setting-input mono"
            data-test="min-version-input"
          />
          <div class="field-hint">
            低于此版本的受控 Crab 将停用业务调用与本地开发，不可高于推荐版本，留空不限制。
          </div>

          <div
            v-if="supportsVersionImpact && (impact || impactLoading || impactFailed || minInputSyntaxInvalid)"
            v-loading="impactLoading"
            class="impact-panel"
            data-test="version-impact-panel"
          >
            <div class="impact-head">
              <span class="impact-title">
                客户端版本分布
                <template v-if="impact">
                  （近 {{ impact.activeDays }} 天活跃 <strong>{{ impact.activeInstances }}</strong> 台 / 历史累计 {{ impact.totalInstances }} 台）
                </template>
              </span>
              <div class="impact-window">
                <el-button
                  link
                  size="small"
                  :type="impactDays === 7 ? 'primary' : 'info'"
                  data-test="impact-days-7"
                  @click="setImpactDays(7)"
                >
                  近 7 天
                </el-button>
                <span class="hm-muted">/</span>
                <el-button
                  link
                  size="small"
                  :type="impactDays === 30 ? 'primary' : 'info'"
                  data-test="impact-days-30"
                  @click="setImpactDays(30)"
                >
                  近 30 天
                </el-button>
              </div>
            </div>

            <div v-if="minInputSyntaxInvalid" class="impact-hint hm-muted" data-test="version-impact-invalid">
              请输入合法的语义化版本号（如 <code class="mono">1.18.0</code>）后查看受影响客户端预览。
            </div>
            <div v-else-if="impactFailed" class="impact-hint hm-muted" data-test="version-impact-failed">
              暂时无法读取客户端版本分布，不影响手动保存。
            </div>
            <template v-else-if="impact">
              <div v-if="impact.versionDistribution.length" class="version-chips" data-test="version-dist-chips">
                <el-tag
                  v-for="bucket in impact.versionDistribution"
                  :key="bucket.version ?? '__unknown__'"
                  size="small"
                  :type="bucket.belowMin ? 'danger' : bucket.unknown ? 'warning' : 'info'"
                  :effect="bucket.belowMin ? 'light' : 'plain'"
                >
                  <span class="mono">{{ bucket.unknown ? '未上报版本' : `v${bucket.version}` }}</span>
                  <span class="chip-count"> · 活跃 {{ bucket.activeCount }} / 共 {{ bucket.totalCount }}</span>
                </el-tag>
              </div>
              <div v-else class="impact-hint hm-muted" data-test="version-dist-empty">
                暂无 Crab 客户端上报记录。
              </div>

              <template v-if="trimmedMinInput && impactMatchesInput">
                <el-alert
                  v-if="impact.affectedActiveCount > 0"
                  type="error"
                  show-icon
                  :closable="false"
                  class="impact-alert"
                  data-test="version-impact-warning"
                  :title="`设为 v${impact.candidateMinVersion} 后，近 ${impact.activeDays} 天有 ${impact.affectedActiveCount} 台活跃 Crab 将被门禁锁定（历史累计 ${impact.affectedTotalCount} 台）`"
                >
                  <div v-if="impact.unknownVersionActiveCount > 0" class="impact-sub">
                    另有 {{ impact.unknownVersionActiveCount }} 台活跃客户端未上报版本号，无法确认是否达标。
                  </div>
                  <details v-if="impact.affectedSamples.length" class="impact-samples" data-test="affected-samples">
                    <summary>查看受影响实例清单（前 {{ impact.affectedSamples.length }} 台）</summary>
                    <ul class="sample-list">
                      <li v-for="inst in impact.affectedSamples" :key="inst.instanceId">
                        <span class="mono">{{ inst.owner }}</span>
                        <span class="hm-muted"> · </span>
                        <span class="mono">{{ shortInstance(inst.instanceId) }}</span>
                        <el-tag
                          size="small"
                          :type="inst.reason === 'UNKNOWN_VERSION' ? 'warning' : 'danger'"
                          effect="plain"
                          class="sample-tag"
                        >
                          {{ inst.crabVersion ? `v${inst.crabVersion}` : '未上报版本' }}
                        </el-tag>
                        <el-tag v-if="inst.active" size="small" type="danger" effect="light" class="sample-tag">近期活跃</el-tag>
                        <el-tag v-else size="small" type="info" effect="plain" class="sample-tag">超过 {{ impact.activeDays }} 天未活跃</el-tag>
                        <span class="hm-muted sample-time">{{ relativeTime(inst.lastSeenAt) }}</span>
                      </li>
                    </ul>
                  </details>
                </el-alert>

                <el-alert
                  v-else-if="impact.unknownVersionActiveCount > 0"
                  type="warning"
                  show-icon
                  :closable="false"
                  class="impact-alert"
                  data-test="version-impact-unknown"
                  :title="`近 ${impact.activeDays} 天活跃客户端未发现低于 v${impact.candidateMinVersion} 的版本，但有 ${impact.unknownVersionActiveCount} 台未上报版本号`"
                >
                  <div v-if="impact.affectedTotalCount > 0" class="impact-sub">
                    历史累计有 {{ impact.affectedTotalCount }} 台超过 {{ impact.activeDays }} 天未活跃的旧版实例。
                  </div>
                </el-alert>

                <el-alert
                  v-else-if="impact.activeInstances > 0"
                  type="success"
                  show-icon
                  :closable="false"
                  class="impact-alert"
                  data-test="version-impact-safe"
                  :title="`近 ${impact.activeDays} 天内 ${impact.activeInstances} 台活跃 Crab 均满足 v${impact.candidateMinVersion} 要求，保存后不会锁定活跃客户端`"
                >
                  <div v-if="impact.affectedTotalCount > 0" class="impact-sub">
                    历史累计有 {{ impact.affectedTotalCount }} 台超过 {{ impact.activeDays }} 天未活跃的旧版实例（重新上线时需升级）。
                  </div>
                </el-alert>
              </template>
            </template>
          </div>
        </el-form-item>

        <el-form-item label="离线最大宽限时间（小时）">
          <el-input-number
            v-model="form.offlineGraceHours"
            :min="1"
            :max="720"
            :step="1"
            :precision="0"
            data-test="offline-grace-input"
          />
          <div class="field-hint">
            受控 Crab 离线超时（1–720 小时，默认 8 小时）将自动停用，重连 Reef 后恢复。
          </div>
        </el-form-item>

        <div class="form-actions">
          <el-button
            type="primary"
            native-type="submit"
            :loading="savingSettings"
            :disabled="!settingsDirty || settingsLoadFailed"
            data-test="settings-save"
          >
            保存设置
          </el-button>
        </div>
      </el-form>
    </div>

    <div
      v-if="isAdmin && supportsRetention"
      v-loading="retentionLoading"
      class="hm-card"
      data-test="retention-card"
    >
      <div class="hm-card-title">
        <span>数据保留与清理</span>
        <el-button
          type="warning"
          plain
          :icon="Delete"
          :loading="purgingRetention"
          data-test="retention-purge-btn"
          @click="purgeNow"
        >
          立即清理过期数据
        </el-button>
      </div>
      <el-alert
        v-if="retentionLoadFailed"
        type="warning"
        show-icon
        :closable="false"
        class="load-failed"
        title="保留策略读取失败，仍可手动触发清理或重试读取"
        data-test="retention-load-failed"
      >
        <el-button size="small" :loading="retentionLoading" @click="loadRetentionPolicy">重试</el-button>
      </el-alert>
      <div v-if="retentionPolicy" class="retention-grid" data-test="retention-policy-grid">
        <div class="retention-item">
          <span class="retention-label">定时清理计划</span>
          <span class="retention-value mono">{{ retentionPolicy.cron }}（{{ retentionPolicy.zone }}）</span>
        </div>
        <div class="retention-item">
          <span class="retention-label">失败报告与版本回滚</span>
          <span class="retention-value">{{ formatRetentionDays(retentionPolicy.reportRetentionDays) }}</span>
        </div>
        <div class="retention-item">
          <span class="retention-label">Tide 小时统计</span>
          <span class="retention-value">{{ formatRetentionDays(retentionPolicy.hourlyCountRetentionDays) }}</span>
        </div>
        <div class="retention-item">
          <span class="retention-label">管理审计日志</span>
          <span class="retention-value">{{ formatRetentionDays(retentionPolicy.auditRetentionDays) }}</span>
        </div>
        <div class="retention-item">
          <span class="retention-label">已确认告警</span>
          <span class="retention-value">{{ formatRetentionDays(retentionPolicy.alertRetentionDays) }}</span>
          <span class="retention-note">未确认告警不清理</span>
        </div>
        <div class="retention-item">
          <span class="retention-label">已关闭故障报告</span>
          <span class="retention-value">{{ formatRetentionDays(retentionPolicy.issueReportRetentionDays) }}</span>
          <span class="retention-note">处理中报告不清理</span>
        </div>
        <div class="retention-item">
          <span class="retention-label">登录失败记录</span>
          <span class="retention-value">{{ retentionPolicy.loginFailureLockMinutes }} 分钟锁定窗口外清理</span>
        </div>
      </div>
      <div class="field-hint">
        保留天数与定时计划由 Reef 启动配置（<code>hermit.reef.*-retention-days</code> / <code>hermit.reef.retention-cron</code>）控制，设为 <code>0</code> 表示该表不自动清理。
      </div>
      <el-alert
        v-if="lastPurgeResult"
        type="success"
        show-icon
        :closable="false"
        class="retention-result"
        data-test="retention-purge-result"
        :title="
          purgeTotal(lastPurgeResult) > 0
            ? `本次共清理 ${purgeTotal(lastPurgeResult)} 条过期记录`
            : '本次清理完成，没有符合条件的过期记录'
        "
      >
        <div class="retention-result-detail">
          失败报告 {{ lastPurgeResult.failureReports }} · 版本回滚 {{ lastPurgeResult.rollbackEvents }} · 登录失败
          {{ lastPurgeResult.loginFailures }} · 小时统计 {{ lastPurgeResult.hourlyCounts }} · 审计日志
          {{ lastPurgeResult.auditLogs }} · 已确认告警 {{ lastPurgeResult.alerts }} · 已关闭故障报告
          {{ lastPurgeResult.issueReports }}
        </div>
      </el-alert>
    </div>

    <el-alert
      v-if="loadFailed"
      type="error"
      show-icon
      :closable="false"
      class="load-failed"
      :title="publicKey ? '签名公钥刷新失败，下面是上一次读到的内容' : '签名公钥读取失败'"
      data-test="signing-key-load-failed"
    >
      <el-button size="small" :loading="loading" @click="load">重试</el-button>
    </el-alert>

    <div v-loading="loading" class="hm-card">
      <div class="hm-card-title">
        <span>签名公钥（PEM）</span>
        <div class="key-actions">
          <el-button :icon="CopyDocument" :disabled="!publicKey" @click="copyText(publicKey, '公钥已复制')">复制</el-button>
          <el-button :icon="Download" :disabled="!publicKey" @click="download">下载</el-button>
        </div>
      </div>
      <pre class="hm-pre">{{ publicKey }}</pre>
      <details class="hm-details legacy-pem">
        <summary>手工在 Crab config.yml 中配置公钥（不使用初始化 JSON 时）</summary>
        <ol class="steps">
          <li>将公钥保存到 Crab 机器的 <code>~/.hermit/reef.pub</code>（通过带外渠道分发）。</li>
          <li>在 <code>~/.hermit/config.yml</code> 配置 <code>reef.url</code> 与 <code>reef.public_key: reef.pub</code>。</li>
          <li>同步时签名不匹配的规则包会被拒绝，本地已安装版本不受影响。</li>
        </ol>
      </details>
    </div>
  </div>
</template>

<style scoped>
.load-failed {
  margin-bottom: 16px;
}

.settings-form {
  max-width: 680px;
}

.setting-section-head {
  font-size: 12px;
  font-weight: 700;
  letter-spacing: 0.04em;
  color: var(--el-color-primary);
  margin-bottom: 12px;
}

.setting-section-head.divided {
  margin-top: 20px;
  padding-top: 18px;
  border-top: 1px solid var(--hm-border);
}

.key-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.key-actions :deep(.el-button + .el-button) {
  margin-left: 0;
}

.setting-input {
  max-width: 420px;
}

.field-hint {
  margin-top: 6px;
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--hm-muted);
}

.impact-panel {
  margin-top: 10px;
  padding: 12px 14px;
  border-radius: 8px;
  border: 1px solid var(--hm-border);
  background: var(--hm-subtle);
  width: 100%;
}

.impact-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 12.5px;
}

.impact-title {
  color: var(--hm-text);
}

.impact-window {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.impact-hint {
  margin-top: 8px;
  font-size: 12.5px;
  line-height: 1.5;
}

.version-chips {
  margin-top: 8px;
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.chip-count {
  font-size: 11.5px;
}

.impact-alert {
  margin-top: 10px;
}

.impact-sub {
  margin-top: 4px;
  font-size: 12px;
  line-height: 1.5;
}

.impact-samples {
  margin-top: 6px;
  font-size: 12px;
}

.impact-samples summary {
  cursor: pointer;
  color: var(--el-color-danger);
}

.sample-list {
  margin: 6px 0 0;
  padding-left: 16px;
  line-height: 1.9;
}

.sample-tag {
  margin-left: 6px;
}

.sample-time {
  margin-left: 6px;
  font-size: 11.5px;
}

.form-actions {
  margin-top: 4px;
}

.legacy-pem {
  margin-top: 12px;
}

.steps {
  margin: 8px 0 0;
  padding-left: 20px;
  line-height: 1.9;
}

.retention-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(220px, 1fr));
  gap: 10px 16px;
  margin-bottom: 10px;
}

.retention-item {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 10px 12px;
  border-radius: 8px;
  border: 1px solid var(--hm-border);
  background: var(--hm-subtle);
}

.retention-label {
  font-size: 12px;
  color: var(--hm-muted);
}

.retention-value {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--hm-text);
}

.retention-note {
  font-size: 11.5px;
  color: var(--hm-muted);
}

.retention-result {
  margin-top: 12px;
}

.retention-result-detail {
  margin-top: 4px;
  font-size: 12px;
  line-height: 1.6;
}
</style>
