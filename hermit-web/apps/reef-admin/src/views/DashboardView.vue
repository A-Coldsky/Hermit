<script setup lang="ts">
import { isAdmin } from '../auth'
import {
  CircleCheckFilled,
  Delete,
  Edit,
  Plus,
  Refresh,
  Upload,
  Warning,
} from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { computed, onMounted, reactive, ref, shallowRef } from 'vue'
import { IconAlerts, IconConches, IconTide } from '@shared/icons'
import ConchAvatar from '@shared/components/ConchAvatar.vue'
import OverviewTrend from '../components/OverviewTrend.vue'
import PageHeader from '@shared/components/PageHeader.vue'
import StatCard from '@shared/components/StatCard.vue'
import { errorCodeLabels, notifyError, percent, relativeTime } from '@shared/format'
import {
  api,
  type Alert,
  type Announcement,
  type AnnouncementLevel,
  type ConchSummary,
  type IssueReport,
  type RollbackEvent,
  type TideSummary,
} from '../api'
import { refreshOpenAlerts } from '../alerts'
import { alertKindLabels, announcementLevelLabels, crabLabel, isoDaysAgo, versionChangeReasons } from '../labels'
import { refreshPendingSubmissions } from '../submissions'
import { toBars, totals } from '../tide'

const loading = ref(true)
const loadFailed = ref(false)
const conches = shallowRef<ConchSummary[]>([])
const tide = shallowRef<TideSummary | null>(null)
const alerts = ref<Alert[]>([])
const rollbacks = ref<RollbackEvent[]>([])
const announcements = ref<Announcement[]>([])
const openIssues = ref<IssueReport[]>([])
const openIssueTotal = ref(0)

const noticeDialog = ref(false)
const noticeSaving = ref(false)
const noticeError = ref('')
const editingId = ref<number | null>(null)
const noticeForm = reactive<{
  title: string
  body: string
  level: AnnouncementLevel
  pinned: boolean
}>({
  title: '',
  body: '',
  level: 'INFO',
  pinned: false,
})

const published = computed(() => conches.value.filter((s) => s.version).length)
const week = computed(() => totals(tide.value?.series ?? []))
const bars = computed(() => toBars(tide.value?.series ?? [], 'day', tide.value?.from, tide.value?.to))
const ranking = computed(() => {
  const meta = new Map(conches.value.map(s => [s.conch, s.title]))
  const counts = new Map<string, number>()
  const byFailure = week.value.failures > 0
  for (const point of tide.value?.series ?? []) {
    const n = byFailure ? point.failure : point.success + point.failure
    if (n) counts.set(point.conch, (counts.get(point.conch) ?? 0) + n)
  }
  return [...counts].sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0])).slice(0, 4)
    .map(([name, count]) => ({ name, count, title: meta.get(name) || name, known: meta.has(name) }))
})
const showNoticeCard = computed(() => announcements.value.length > 0)

function rollbackKey(row: RollbackEvent): string {
  return `${row.occurredAt}-${row.conch}-${row.instanceId ?? ''}-${row.toVersion}`
}

function levelTagType(level: AnnouncementLevel): 'info' | 'warning' | 'danger' {
  if (level === 'IMPORTANT') return 'danger'
  if (level === 'WARNING') return 'warning'
  return 'info'
}

async function load() {
  loading.value = true
  try {
    const from = isoDaysAgo(7)
    const [s, t, a, r, n, issues] = await Promise.all([
      api.conches(),
      api.tideSummary({ from, bucket: 'day' }),
      api.alerts('open').then((data) => {
        void refreshOpenAlerts(data.alerts.length)
        return data
      }),
      api.tideRollbacks({ from }),
      typeof api.announcements === 'function' ? api.announcements().catch(() => [] as Announcement[]) : Promise.resolve([] as Announcement[]),
      typeof api.issueReports === 'function'
        ? api.issueReports({ status: 'OPEN', limit: 5 }).catch(() => ({ items: [] as IssueReport[], total: 0, openCount: 0 }))
        : Promise.resolve({ items: [] as IssueReport[], total: 0, openCount: 0 }),
    ])
    conches.value = s
    tide.value = t
    alerts.value = a.alerts
    rollbacks.value = r.events
    announcements.value = n
    openIssues.value = issues.items
    openIssueTotal.value = issues.openCount ?? issues.total
    loadFailed.value = false
    void refreshPendingSubmissions({ maxAgeMs: 3000 })
  } catch (error) {
    loadFailed.value = true
    notifyError(error)
  } finally {
    loading.value = false
  }
}

function openCreateNotice() {
  editingId.value = null
  noticeForm.title = ''
  noticeForm.body = ''
  noticeForm.level = 'INFO'
  noticeForm.pinned = false
  noticeError.value = ''
  noticeDialog.value = true
}

function openEditNotice(item: Announcement) {
  editingId.value = item.id
  noticeForm.title = item.title
  noticeForm.body = item.body
  noticeForm.level = item.level
  noticeForm.pinned = item.pinned
  noticeError.value = ''
  noticeDialog.value = true
}

async function saveNotice() {
  const title = noticeForm.title.trim()
  const body = noticeForm.body.trim()
  if (!title) {
    noticeError.value = '请填写公告标题'
    return
  }
  if (title.length > 128) {
    noticeError.value = '公告标题不能超过 128 个字符'
    return
  }
  if (!body) {
    noticeError.value = '请填写公告正文'
    return
  }
  if (body.length > 8000) {
    noticeError.value = '公告正文不能超过 8000 个字符'
    return
  }
  noticeError.value = ''
  noticeSaving.value = true
  try {
    const payload = {
      title,
      body,
      level: noticeForm.level,
      pinned: noticeForm.pinned,
    }
    if (editingId.value === null) {
      await api.createAnnouncement(payload)
      ElMessage.success('公告已发布')
    } else {
      await api.updateAnnouncement(editingId.value, payload)
      ElMessage.success('公告已更新')
    }
    noticeDialog.value = false
    announcements.value = await api.announcements()
  } catch (error) {
    notifyError(error)
  } finally {
    noticeSaving.value = false
  }
}

async function removeNotice(item: Announcement) {
  try {
    await ElMessageBox.confirm(`确认删除公告「${item.title}」？删除后所有用户将不再看到这条通知。`, '删除公告', {
      confirmButtonText: '删除',
      cancelButtonText: '取消',
      type: 'warning',
    })
  } catch {
    return
  }
  try {
    await api.deleteAnnouncement(item.id)
    ElMessage.success('公告已删除')
    announcements.value = await api.announcements()
  } catch (error) {
    notifyError(error)
  }
}

onMounted(load)
</script>

<template>
  <div v-loading="loading">
    <PageHeader title="运行概览" description="近 7 天的规则包发布与调用情况">
      <el-button :icon="Refresh" @click="load">刷新</el-button>
      <el-button
        v-if="isAdmin && !announcements.length"
        :icon="Plus"
        data-test="create-notice-btn"
        @click="openCreateNotice"
      >
        发布公告
      </el-button>
      <el-button v-if="isAdmin" type="primary" :icon="Upload" @click="$router.push('/conches/upload')">上传规则包</el-button>
      <el-button v-else type="primary" :icon="Upload" @click="$router.push('/submissions')">提交规则包</el-button>
    </PageHeader>

    <el-alert
      v-if="loadFailed"
      type="error"
      show-icon
      :closable="false"
      class="load-failed"
      :title="tide ? '概览数据刷新失败，下面是上一次读到的内容' : '概览数据读取失败'"
      data-test="dashboard-load-failed"
    >
      <el-button size="small" :loading="loading" @click="load">重试</el-button>
    </el-alert>

    <div v-if="showNoticeCard" class="hm-card notice-card" data-test="announcements-card">
      <div class="hm-card-title">
        <span>公共公告</span>
        <el-button
          v-if="isAdmin"
          size="small"
          type="primary"
          plain
          :icon="Plus"
          data-test="create-notice-btn"
          @click="openCreateNotice"
        >
          发布公告
        </el-button>
      </div>
      <div class="notice-list">
        <article
          v-for="item in announcements"
          :key="item.id"
          class="notice-item"
          :class="`level-${item.level.toLowerCase()}`"
          data-test="notice-item"
        >
          <div class="notice-head">
            <div class="notice-title-wrap">
              <el-tag v-if="item.pinned" size="small" type="primary" effect="dark">置顶</el-tag>
              <el-tag size="small" :type="levelTagType(item.level)" effect="plain">
                {{ announcementLevelLabels[item.level] ?? item.level }}
              </el-tag>
              <strong class="notice-title">{{ item.title }}</strong>
            </div>
            <div class="notice-meta">
              <span class="hm-muted">{{ item.updatedBy }} · {{ relativeTime(item.updatedAt) }}</span>
              <template v-if="isAdmin">
                <el-button text size="small" :icon="Edit" data-test="edit-notice-btn" @click="openEditNotice(item)">
                  编辑
                </el-button>
                <el-button
                  text
                  size="small"
                  type="danger"
                  :icon="Delete"
                  data-test="delete-notice-btn"
                  @click="removeNotice(item)"
                >
                  删除
                </el-button>
              </template>
            </div>
          </div>
          <p class="notice-body">{{ item.body }}</p>
        </article>
      </div>
    </div>

    <div class="hm-grid cols-4">
      <StatCard label="规则包总数" :value="tide ? conches.length : '—'" :hint="tide ? `已发布 ${published} 个` : ''" :icon="IconConches" to="/conches" />
      <StatCard label="7 天调用" :value="tide ? week.calls.toLocaleString('zh-CN') : '—'" hint="各 Crab 汇总上报" tone="info" :icon="IconTide" to="/tide" />
      <StatCard
        label="7 天失败率"
        :value="week.calls ? percent(week.rate) : '—'"
        :hint="!tide ? '' : week.calls ? `失败 ${week.failures} 次` : '暂无调用'"
        :tone="!week.calls ? 'neutral' : week.rate > 0.1 ? 'danger' : week.rate > 0.02 ? 'warn' : 'ok'"
        :icon="Warning"
        to="/tide"
      />
      <StatCard
        label="未处理告警"
        :value="tide ? alerts.length : '—'"
        :tone="loadFailed || loading ? 'neutral' : alerts.length ? 'danger' : 'ok'"
        :hint="loadFailed ? '读取失败' : loading ? '加载中…' : alerts.length ? '待人工确认' : '一切正常'"
        :icon="IconAlerts"
        to="/alerts"
      />
    </div>

    <div class="hm-grid row trend-row">
      <OverviewTrend :points="bars" :loading="loading" :failed="loadFailed" />
      <section class="hm-card ranking" data-test="dashboard-ranking">
        <div class="hm-card-title">
          <span>{{ week.failures ? '失败次数排行' : '调用量排行' }}</span>
          <router-link to="/conches" class="more">规则包目录</router-link>
        </div>
        <div v-if="!ranking.length" class="no-ranking hm-muted">
          {{ loading ? '正在汇总…' : loadFailed ? '未能读取排行' : '暂无调用记录' }}
        </div>
        <component
          :is="item.known ? 'router-link' : 'div'"
          v-for="item in ranking" :key="item.name"
          :to="item.known ? '/conches/' + encodeURIComponent(item.name) : undefined"
          class="rank-item"
        >
          <ConchAvatar :name="item.name" :title="item.title" :size="34" />
          <div class="rank-info">
            <div>
              <span :title="item.title">{{ item.title }}</span>
              <b>{{ item.count.toLocaleString('zh-CN') }} 次</b>
            </div>
            <div class="track"><span :style="{ width: (100 * item.count / ranking[0].count) + '%' }" /></div>
          </div>
        </component>
      </section>
    </div>

    <div v-if="!alerts.length && !loading" class="hm-card quiet row">
      <span v-if="loadFailed" class="hm-muted">没有读到告警数据</span>
      <span v-else><el-icon class="ok-icon"><CircleCheckFilled /></el-icon>当前没有未处理的告警</span>
      <span v-if="!loadFailed && !rollbacks.length" class="hm-muted">7 天内没有 Crab 切换版本</span>
      <router-link to="/alerts" class="more">全部告警</router-link>
    </div>
    <div v-if="alerts.length" class="hm-card row">
        <div class="hm-card-title">
          <span>未处理告警</span>
          <router-link to="/alerts" class="more">全部告警</router-link>
        </div>
        <ul class="list">
          <li v-for="alert in alerts.slice(0, 6)" :key="alert.id">
            <el-tag type="danger" size="small" effect="plain">{{ alertKindLabels[alert.kind] ?? alert.kind }}</el-tag>
            <router-link :to="`/conches/${encodeURIComponent(alert.conch)}`" class="mono">{{ alert.conch }}</router-link>
            <span v-if="alert.conchVersion" class="hm-muted mono">v{{ alert.conchVersion }}</span>
            <span class="spacer" />
            <span class="hm-muted">{{ relativeTime(alert.createdAt) }}</span>
          </li>
        </ul>
    </div>
    <div v-if="alerts.length && !rollbacks.length && !loading && !loadFailed" class="hm-muted no-switch row">
      7 天内没有 Crab 切换版本
    </div>

    <div v-if="openIssues.length" class="hm-card row" data-test="dashboard-open-issues">
      <div class="hm-card-title">
        <span class="issue-card-title">
          待处理故障反馈
          <el-tag type="warning" size="small" effect="light" round>{{ openIssueTotal }} 条待处理</el-tag>
        </span>
        <span class="hm-muted more">待处理用户反馈</span>
      </div>
      <ul class="issue-list">
        <li v-for="issue in openIssues" :key="issue.id" data-test="dashboard-issue-item">
          <router-link :to="`/conches/${encodeURIComponent(issue.conch)}?tab=issues`" class="issue-link">
            <div class="issue-main">
              <div class="issue-head">
                <span class="mono strong">{{ issue.conch }}.{{ issue.action }}</span>
                <span class="mono hm-muted small">v{{ issue.conchVersion }}</span>
                <el-tag type="danger" size="small" effect="plain">
                  {{ errorCodeLabels[issue.errorCode] ?? issue.errorCode }}
                </el-tag>
              </div>
              <p class="issue-summary">
                {{ issue.userNote || issue.errorMessage || '查看详情' }}
              </p>
            </div>
            <div class="issue-meta">
              <span class="hm-muted small">{{ issue.reporterUsername ?? '匿名客户端' }} · {{ relativeTime(issue.createdAt) }}</span>
              <span class="issue-go">查看处理 →</span>
            </div>
          </router-link>
        </li>
      </ul>
    </div>

    <div v-if="rollbacks.length" class="hm-card row">
      <div class="hm-card-title"><span>最近的版本切换</span></div>
      <table class="switches">
        <thead><tr><th>规则包</th><th>版本变化</th><th>原因</th><th>Crab</th><th>时间</th></tr></thead>
        <tbody>
          <tr v-for="event in rollbacks.slice(0, 10)" :key="rollbackKey(event)">
            <td><router-link :to="`/conches/${encodeURIComponent(event.conch)}`" class="mono">{{ event.conch }}</router-link></td>
            <td class="mono">{{ event.fromVersion }} → {{ event.toVersion }}</td>
            <td>{{ versionChangeReasons[event.reason] ?? event.reason }}</td>
            <td>{{ crabLabel(event) }}</td>
            <td>{{ relativeTime(event.occurredAt) }}</td>
          </tr>
        </tbody>
      </table>
    </div>

    <el-dialog
      v-model="noticeDialog"
      :title="editingId === null ? '发布公共公告' : '编辑公共公告'"
      width="min(560px, 92vw)"
      destroy-on-close
    >
      <el-alert v-if="noticeError" :title="noticeError" type="error" show-icon :closable="false" class="dialog-alert" />
      <el-form label-position="top">
        <el-form-item label="标题" required>
          <el-input
            v-model="noticeForm.title"
            maxlength="128"
            show-word-limit
            placeholder="例如：Crab 1.19.0 独立 JAR 包已更新，支持审批规则"
            data-test="notice-title-input"
          />
        </el-form-item>
        <el-form-item label="正文" required>
          <el-input
            v-model="noticeForm.body"
            type="textarea"
            :rows="6"
            maxlength="8000"
            show-word-limit
            placeholder="填写希望同步给所有使用者的更新内容、操作指引或维护安排"
            data-test="notice-body-input"
          />
        </el-form-item>
        <div class="dialog-row">
          <el-form-item label="提醒级别">
            <el-radio-group v-model="noticeForm.level">
              <el-radio-button value="INFO">通知</el-radio-button>
              <el-radio-button value="WARNING">提醒</el-radio-button>
              <el-radio-button value="IMPORTANT">重要</el-radio-button>
            </el-radio-group>
          </el-form-item>
          <el-form-item label="展示顺序">
            <el-checkbox v-model="noticeForm.pinned">置顶展示</el-checkbox>
          </el-form-item>
        </div>
      </el-form>
      <template #footer>
        <el-button @click="noticeDialog = false">取消</el-button>
        <el-button type="primary" :loading="noticeSaving" data-test="save-notice-btn" @click="saveNotice">
          {{ editingId === null ? '发布' : '保存' }}
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.load-failed {
  margin-bottom: 16px;
}

.notice-card {
  margin-bottom: 16px;
}

.notice-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.notice-item {
  padding: 12px 14px;
  border-radius: 10px;
  border: 1px solid var(--hm-border);
  background: var(--hm-subtle);
  border-left: 3px solid var(--el-color-primary);
}

.notice-item.level-warning {
  border-left-color: var(--hm-accent);
}

.notice-item.level-important {
  border-left-color: var(--hm-danger);
}

.notice-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.notice-title-wrap {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  min-width: 0;
  flex: 1 1 200px;
}

.notice-title {
  font-size: 14px;
  color: var(--hm-text);
  overflow-wrap: anywhere;
}

.notice-meta {
  display: flex;
  align-items: center;
  gap: 4px;
  font-size: 12px;
}

.notice-body {
  margin: 8px 0 0;
  white-space: pre-wrap;
  word-break: break-word;
  line-height: 1.65;
  font-size: 13.5px;
  color: var(--hm-text);
}

.notice-empty {
  margin: 0;
  font-size: 13px;
}

.dialog-alert {
  margin-bottom: 12px;
}

.dialog-row {
  display: flex;
  flex-wrap: wrap;
  gap: 20px;
}

.row {
  margin-top: 16px;
}

.more {
  font-size: 13px;
  font-weight: 400;
}

.list {
  list-style: none;
  margin: 0;
  padding: 0;
}

.list li {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px 8px;
  padding: 10px 6px;
  border-radius: 8px;
  border-bottom: 1px solid var(--hm-border);
  transition: background-color 0.14s var(--hm-ease);
}

.list li:hover {
  background: var(--hm-row-hover);
}

.list li > a {
  min-width: 0;
  overflow-wrap: anywhere;
}

.list li:last-child {
  border-bottom: none;
}

.spacer {
  flex: 1;
}

.trend-row { grid-template-columns: minmax(0, 1.78fr) minmax(282px, 1fr); }
.ranking { display: flex; flex-direction: column; min-width: 0; }
.ranking .hm-card-title { margin-block: 4px 11px; }
.rank-item { display: flex; gap: 12px; align-items: center; padding: 10px 0; color: var(--hm-text); }
a.rank-item:hover { color: var(--el-color-primary); }
.rank-info { min-width: 0; flex: 1; display: grid; gap: 8px; }
.rank-info > div:first-child { display: flex; justify-content: space-between; align-items: baseline; gap: 12px; font-size: 13px; }
.rank-info b { flex: none; font-weight: 600; }
.rank-info span { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.track { height: 6px; border-radius: 6px; background: var(--hm-subtle); }
.track span { display: block; height: 100%; border-radius: inherit; background: var(--hm-data-bright); }
.no-ranking { margin: auto; font-size: 13px; }
.quiet, .quiet span { display: flex; flex-wrap: wrap; align-items: center; gap: 9px; font-size: 13px; }
.quiet { gap: 12px 26px; padding-block: 15px; }
.quiet .more { margin-left: auto; }
.ok-icon { color: var(--hm-success); font-size: 17px; }
.no-switch { font-size: 13px; }
.switches { width: 100%; border-collapse: collapse; text-align: left; table-layout: fixed; font-size: 13px; }
.switches th { color: var(--hm-muted); background: var(--hm-surface-2); font-size: 12px; font-weight: 550; }
.switches th, .switches td { padding: 11px; overflow-wrap: anywhere; }
.switches tr + tr { border-top: 1px solid var(--hm-border); }
.switches tbody tr:hover { background: var(--hm-row-hover); }
@media (max-width: 800px) { .trend-row { grid-template-columns: minmax(0, 1fr); } }

.issue-card-title {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}

.issue-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.issue-link {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 12px 14px;
  border-radius: 10px;
  border: 1px solid var(--hm-border);
  background: var(--hm-subtle);
  color: inherit;
  text-decoration: none;
  transition: border-color 0.16s var(--hm-ease), background-color 0.16s var(--hm-ease), transform 0.16s var(--hm-ease);
}

.issue-link:hover {
  border-color: var(--el-color-primary-light-5);
  background: var(--hm-row-hover);
  transform: translateY(-1px);
}

.issue-main {
  min-width: 0;
  flex: 1;
}

.issue-head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px 8px;
}

.issue-head .strong {
  font-weight: 600;
  color: var(--hm-text);
  overflow-wrap: anywhere;
}

.issue-summary {
  margin: 4px 0 0;
  font-size: 13px;
  color: var(--hm-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.issue-meta {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  gap: 4px;
  flex-shrink: 0;
}

@media (max-width: 640px) {
  .issue-link {
    flex-direction: column;
    align-items: flex-start;
    gap: 8px;
  }

  .issue-meta {
    width: 100%;
    flex-direction: row;
    align-items: center;
    justify-content: space-between;
  }
}

.issue-go {
  font-size: 12.5px;
  color: var(--el-color-primary);
  font-weight: 500;
}

.small {
  font-size: 12px;
}
</style>
