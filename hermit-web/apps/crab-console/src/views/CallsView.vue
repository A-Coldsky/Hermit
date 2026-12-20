<script setup lang="ts">
import TimeText from '@shared/components/TimeText.vue'
import { CopyDocument, Refresh, Search, Warning } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import PageHeader from '@shared/components/PageHeader.vue'
import { copyText, errorCodeLabels, errorText, formatTime, millis, notifyError } from '@shared/format'
import { useNarrow } from '@shared/narrow'
import { api, type CallDetail, type CallSummary, type ConchSummary, type IssueReportPreview } from '../api'
import DevTracePanel from '../components/DevTracePanel.vue'
import TrustJump from '../components/TrustJump.vue'
import { channelLabels, originLabels, sourceLabels, stepTypeLabels } from '../labels'
import { firstTlsTransport } from '../tls'

const route = useRoute()
const router = useRouter()
const narrow = useNarrow()

const loading = ref(true)
const loadFailed = ref(false)
const calls = ref<CallSummary[]>([])
const conches = ref<ConchSummary[]>([])
const filter = reactive({
  conch: '',
  action: '',
  channel: '' as '' | CallSummary['channel'],
  traceId: '',
  limit: 100,
  failedOnly: route.query.failed === '1',
})
const page = reactive({ current: 1, size: 20 })
const drawer = reactive({
  open: false,
  loading: false,
  traceId: '',
  error: '',
  call: null as CallDetail | null,
})
const issuePreview = reactive({
  loading: false,
  data: null as IssueReportPreview | null,
})
const reportDialog = reactive({
  open: false,
  submitting: false,
  userNote: '',
})
const reportedIds = reactive<Record<string, number>>({})
let loadSeq = 0
let traceSeq = 0

const visible = computed(() => (filter.failedOnly ? calls.value.filter((c) => !c.success) : calls.value))
const paged = computed(() => visible.value.slice((page.current - 1) * page.size, page.current * page.size))

const summary = computed(() => {
  const list = calls.value
  const failed = list.filter((c) => !c.success).length
  const durations = list.map((c) => c.durationMs).sort((a, b) => a - b)
  const avg = durations.length ? durations.reduce((a, b) => a + b, 0) / durations.length : null
  const p95 = durations.length ? durations[Math.min(durations.length - 1, Math.ceil(durations.length * 0.95) - 1)] : null
  return { total: list.length, ok: list.length - failed, failed, avg, p95 }
})

const slowest = computed(() => Math.max(1, ...visible.value.map((c) => c.durationMs)))

const currentReportedId = computed<number | null>(() => {
  const traceId = drawer.call?.traceId
  if (!traceId) return null
  if (reportedIds[traceId]) return reportedIds[traceId]
  if (issuePreview.data?.alreadyReported && issuePreview.data.reportedIssueId) {
    return issuePreview.data.reportedIssueId
  }
  return null
})

function stripStepPath(rawPath: string | null | undefined): string {
  if (!rawPath) return ''
  let value = rawPath.trim()
  const q = value.indexOf('?')
  if (q >= 0) value = value.slice(0, q)
  const f = value.indexOf('#')
  if (f >= 0) value = value.slice(0, f)
  return value
}

function buildLocalDiagnosticMarkdown(note?: string): string {
  const call = drawer.call
  if (!call) return ''
  const payload = issuePreview.data?.payload
  const conch = payload?.conch ?? call.conch
  const version = payload?.conchVersion ?? call.conchVersion ?? '未知'
  const action = payload?.action ?? call.action
  const errorCode = payload?.errorCode ?? call.errorCode ?? 'UNKNOWN'
  const errorMessage = payload?.errorMessage ?? call.errorMessage
  const traceId = payload?.traceId ?? call.traceId
  const occurredAt = payload?.occurredAt ?? call.at
  const sourceText = call.source === 'REEF' ? 'Reef 官方规则包' : '本地规则包'
  const steps = payload
    ? payload.steps.map((s) => ({
        index: s.index,
        type: s.type,
        method: s.method,
        path: stripStepPath(s.path),
        status: s.status,
        extractCount: s.extractCount,
        durationMs: s.durationMillis,
      }))
    : call.steps.map((s) => ({
        index: s.index,
        type: s.type,
        method: s.method,
        path: stripStepPath(s.path),
        status: s.status,
        extractCount: s.extractCount,
        durationMs: s.durationMs,
      }))

  const lines: string[] = [
    '# Hermit 调用故障脱敏诊断',
    '',
    '以下为脱敏诊断摘要（不含账号名、API Key、凭证、Cookie、请求头、查询参数或业务正文）：',
    '',
    `- 规则包：\`${conch}\`（\`v${version}\`，${sourceText}）`,
    `- 能力：\`${action}\``,
    `- 调用渠道：${channelLabels[call.channel] ?? call.channel ?? '—'}`,
  ]
  if (payload?.crabVersion) {
    lines.push(`- Crab 版本：\`v${payload.crabVersion}\``)
  }
  lines.push(
    `- 错误码：\`${errorCode}\`（${errorCodeLabels[errorCode] ?? errorCode}）`,
    `- 追踪编号：\`${traceId}\``,
    `- 发生时间：${occurredAt}`,
  )
  if (errorMessage) {
    lines.push('', '## 脱敏错误摘要', '```text', errorMessage, '```')
  }
  const trimmedNote = note?.trim()
  if (trimmedNote) {
    lines.push('', '## 补充说明', trimmedNote)
  }
  if (steps.length) {
    lines.push(
      '',
      '## 执行步骤轨迹（不含查询串与响应体）',
      '| # | 步骤类型 | 请求 | HTTP 状态 | 提取数 | 耗时 |',
      '| --- | --- | --- | --- | --- | --- |',
    )
    for (const s of steps) {
      const req = s.method ? `${s.method} ${s.path}`.trim() : '—'
      const st = s.status !== null ? String(s.status) : '—'
      const ext = s.extractCount !== null ? String(s.extractCount) : '—'
      lines.push(`| ${s.index} | ${s.type} | ${req} | ${st} | ${ext} | ${s.durationMs}ms |`)
    }
  }
  return lines.join('\n')
}

async function copyLocalDiagnostic(includeNote = false) {
  const md = buildLocalDiagnosticMarkdown(includeNote ? reportDialog.userNote : undefined)
  if (!md) return
  await copyText(md, '已复制脱敏诊断（不含账号与敏感信息）')
}

const previewJson = computed(() => {
  if (!reportDialog.open) return ''
  const payload = issuePreview.data?.payload
  if (!payload) return ''
  const body: Record<string, unknown> = { ...payload }
  const note = reportDialog.userNote.trim()
  if (note) {
    body.userNote = note
  }
  return JSON.stringify(body, null, 2)
})

async function load() {
  const seq = ++loadSeq
  loading.value = true
  try {
    const trace = filter.traceId.trim()
    const query: Parameters<typeof api.calls>[0] = {
      conch: filter.conch || undefined,
      action: filter.action.trim() || undefined,
      channel: filter.channel || undefined,
      limit: filter.limit,
    }
    if (trace) {
      query.traceId = trace
    }
    const result = await api.calls(query)
    if (seq !== loadSeq) return
    calls.value = result.calls
    loadFailed.value = false
  } catch (error) {
    if (seq !== loadSeq) return
    loadFailed.value = true
    notifyError(error)
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

function openSearchedTrace() {
  const id = filter.traceId.trim()
  if (!id) return
  void router.replace({ query: { ...route.query, trace: id } })
}

async function openTrace(traceId: string) {
  const seq = ++traceSeq
  drawer.open = true
  drawer.loading = true
  drawer.traceId = traceId
  drawer.error = ''
  drawer.call = null
  issuePreview.loading = false
  issuePreview.data = null
  try {
    const result = await api.call(traceId)
    if (seq !== traceSeq) return
    drawer.call = result
    drawer.loading = false
    if (!result.success && result.source === 'REEF' && typeof api.callIssuePreview === 'function') {
      issuePreview.loading = true
      try {
        const preview = await api.callIssuePreview(traceId)
        if (seq === traceSeq) {
          issuePreview.data = preview
        }
      } catch {
        // 预览拉取失败不干扰调用详情展示
      } finally {
        if (seq === traceSeq) {
          issuePreview.loading = false
        }
      }
    }
  } catch (error) {
    if (seq !== traceSeq) return
    drawer.error = errorText(error)
    notifyError(error)
  } finally {
    if (seq === traceSeq) drawer.loading = false
  }
}

function openReportDialog() {
  reportDialog.userNote = ''
  reportDialog.open = true
}

async function submitIssueReport() {
  const traceId = drawer.call?.traceId
  if (!traceId) return
  reportDialog.submitting = true
  try {
    const submitted = await api.reportCallIssue(traceId, reportDialog.userNote)
    reportedIds[traceId] = submitted.id
    if (issuePreview.data) {
      issuePreview.data = {
        ...issuePreview.data,
        alreadyReported: true,
        reportedIssueId: submitted.id,
      }
    }
    reportDialog.open = false
    ElMessage.success(`已提交故障反馈给规则作者（#${submitted.id}），感谢反馈`)
  } catch (error) {
    notifyError(error)
  } finally {
    reportDialog.submitting = false
  }
}

function failureTitle(code: string | null): string {
  return errorCodeLabels[code ?? ''] ?? '调用失败'
}

function tlsJump(call: CallDetail) {
  const transport = firstTlsTransport(call.devTrace)
  return {
    message: call.errorMessage,
    kind: transport?.kind ?? null,
    host: transport?.host ?? null,
    port: transport?.port ?? null,
  }
}

function onRow(row: CallSummary) {
  void router.replace({ query: { ...route.query, trace: row.traceId } })
}

watch(
  () => route.query.trace,
  (trace) => {
    if (typeof trace === 'string' && trace) {
      void openTrace(trace)
    } else {
      traceSeq++
      drawer.open = false
      drawer.loading = false
      drawer.error = ''
      drawer.call = null
      issuePreview.loading = false
      issuePreview.data = null
    }
  },
  { immediate: true },
)

watch(
  () => route.query.failed,
  (failed) => {
    filter.failedOnly = failed === '1'
  },
)

watch(
  () => drawer.open,
  (open) => {
    if (!open) {
      traceSeq++
      drawer.loading = false
      issuePreview.loading = false
      if (route.query.trace) {
        const { trace: _trace, ...rest } = route.query
        void router.replace({ query: rest })
      }
    }
  },
)

watch(() => [filter.conch, filter.channel, filter.limit], load)
watch(() => [filter.failedOnly, calls.value], () => (page.current = 1))

onMounted(async () => {
  void load()
  try {
    conches.value = (await api.conches()).conches
  } catch {
    // 下拉选项缺失不影响列表
  }
})
</script>

<template>
  <div>
    <PageHeader title="调用记录" description="本机最近的能力调用（凭证与 Cookie 已脱敏）">
      <el-button :icon="Refresh" @click="load">刷新</el-button>
    </PageHeader>

    <div class="hm-card">
      <el-alert
        v-if="loadFailed"
        type="error"
        show-icon
        :closable="false"
        class="load-failed"
        :title="calls.length ? '调用记录刷新失败，下面是上一次读到的内容' : '调用记录读取失败'"
        data-test="calls-load-failed"
      >
        <el-button size="small" :loading="loading" @click="load">重试</el-button>
      </el-alert>
      <div class="hm-toolbar">
        <el-select v-model="filter.conch" placeholder="全部规则包" clearable class="pick">
          <el-option v-for="s in conches" :key="s.conch" :label="s.conch" :value="s.conch" />
        </el-select>
        <el-input v-model="filter.action" placeholder="能力名" clearable class="pick" @keyup.enter="load" @clear="load" />
        <el-input
          v-model="filter.traceId"
          placeholder="追踪编号 traceId"
          clearable
          class="pick trace-pick"
          data-test="trace-filter"
          @keyup.enter="load"
          @clear="load"
        />
        <el-select v-model="filter.channel" placeholder="全部渠道" clearable class="limit" data-test="channel-filter">
          <el-option v-for="(label, key) in channelLabels" :key="key" :label="label" :value="key" />
        </el-select>
        <el-select v-model="filter.limit" class="limit">
          <el-option v-for="n in [50, 100, 200, 500]" :key="n" :label="`最近 ${n} 条`" :value="n" />
        </el-select>
        <el-checkbox v-model="filter.failedOnly">只看失败</el-checkbox>
        <el-button :icon="Search" data-test="search-calls" @click="load">查询</el-button>
      </div>

      <div v-if="summary.total" class="summary">
        <div><span class="hm-muted">共</span><b class="num">{{ summary.total }}</b><span class="hm-muted">次</span></div>
        <div class="ok"><i />成功 <b class="num">{{ summary.ok }}</b></div>
        <div class="bad"><i />失败 <b class="num">{{ summary.failed }}</b></div>
        <div><span class="hm-muted">平均耗时</span><b class="num">{{ millis(summary.avg) }}</b></div>
        <div><span class="hm-muted">P95</span><b class="num">{{ millis(summary.p95) }}</b></div>
      </div>

      <el-table v-loading="loading" :data="paged" row-key="traceId" row-class-name="clickable" @row-click="onRow">
        <template #empty>
          <span v-if="loading" />
          <span v-else-if="loadFailed">没有读到调用记录</span>
          <div v-else-if="filter.traceId.trim()" class="empty-trace" data-test="empty-trace">
            <span>没有匹配的调用记录</span>
            <el-button
              link
              type="primary"
              data-test="open-searched-trace"
              @click="openSearchedTrace"
            >按该编号直接查看追踪详情</el-button>
          </div>
          <span v-else>没有调用记录</span>
        </template>
        <el-table-column label="时间" width="210">
          <template #default="{ row }"><TimeText :value="row.at" /></template>
        </el-table-column>
        <el-table-column label="结果" width="84">
          <template #default="{ row }">
            <span class="result" :class="row.success ? 'ok' : 'bad'"><i />{{ row.success ? '成功' : '失败' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="能力" min-width="190">
          <template #default="{ row }">
            <span class="mono">{{ row.conch }}.{{ row.action }}</span>
            <span class="mono hm-muted"> v{{ row.conchVersion }}</span>
            <el-tag v-if="row.source === 'LOCAL'" type="info" effect="plain" size="small" class="local">本地</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="追踪编号" width="150">
          <template #default="{ row }">
            <span class="trace-cell" @click.stop>
              <span class="mono trace-id" :title="row.traceId">{{ row.traceId }}</span>
              <el-button
                link
                size="small"
                :icon="CopyDocument"
                title="复制 traceId"
                @click="copyText(row.traceId, 'traceId 已复制')"
              />
            </span>
          </template>
        </el-table-column>
        <el-table-column label="渠道" width="90">
          <template #default="{ row }">{{ channelLabels[row.channel] ?? row.channel ?? '—' }}</template>
        </el-table-column>
        <el-table-column label="账号" width="110">
          <template #default="{ row }"><span class="mono">{{ row.account ?? '—' }}</span></template>
        </el-table-column>
        <el-table-column label="耗时" width="140">
          <template #default="{ row }">
            <div class="dur">
              <span class="bar"><span :class="{ slow: row.durationMs >= 1000 }" :style="{ width: `${(row.durationMs / slowest) * 100}%` }" /></span>
              <span class="num">{{ millis(row.durationMs) }}</span>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="错误" min-width="200">
          <template #default="{ row }">
            <div v-if="!row.success" class="err-cell">
              <span class="err">{{ errorCodeLabels[row.errorCode ?? ''] ?? row.errorCode }}</span>
              <span v-if="row.errorMessage" class="hm-muted err-msg" :title="row.errorMessage">{{ row.errorMessage }}</span>
              <span class="err-jump" @click.stop>
                <TrustJump :message="row.errorMessage" />
              </span>
            </div>
          </template>
        </el-table-column>
      </el-table>
      <div v-if="visible.length > page.size" class="pager">
        <el-pagination
          v-model:current-page="page.current"
          v-model:page-size="page.size"
          :total="visible.length"
          :page-sizes="[20, 50, 100]"
          :layout="narrow ? 'prev, pager, next' : 'total, sizes, prev, pager, next'"
          background
          size="small"
        />
      </div>
    </div>

    <el-drawer v-model="drawer.open" size="min(560px, 100vw)" title="调用详情" data-test="call-drawer">
      <div v-loading="drawer.loading">
        <el-alert
          v-if="drawer.error"
          type="error"
          show-icon
          :closable="false"
          title="调用详情读取失败"
          class="notice"
          data-test="call-drawer-error"
        >
          <div>{{ drawer.error }}</div>
          <el-button size="small" class="retry-btn" :loading="drawer.loading" @click="openTrace(drawer.traceId)">重试</el-button>
        </el-alert>
        <template v-else-if="drawer.call">
          <el-alert
            v-if="!drawer.call.success"
            type="error"
            :closable="false"
            show-icon
            :title="failureTitle(drawer.call.errorCode)"
            :description="drawer.call.errorMessage ?? ''"
            class="notice"
          />
          <div
            v-if="!drawer.call.success"
            class="issue-bar"
            data-test="issue-report-bar"
          >
            <div class="issue-actions">
              <template v-if="drawer.call.source === 'REEF'">
                <el-tag v-if="currentReportedId" type="success" effect="light" round data-test="issue-reported-tag">
                  已反馈给规则作者 #{{ currentReportedId }}
                </el-tag>
                <el-button
                  v-else-if="issuePreview.data?.canReport"
                  type="warning"
                  plain
                  size="small"
                  :icon="Warning"
                  data-test="open-report-issue"
                  @click="openReportDialog"
                >
                  向规则作者反馈
                </el-button>
              </template>
              <el-button
                size="small"
                :icon="CopyDocument"
                data-test="copy-local-diagnostic"
                @click="copyLocalDiagnostic(false)"
              >
                复制脱敏诊断
              </el-button>
            </div>
            <span v-if="drawer.call.source === 'REEF' && currentReportedId" class="hm-muted issue-hint">
              规则维护者可在 Reef 规则包详情的「故障反馈」页签查看脱敏诊断。
            </span>
            <span v-else-if="drawer.call.source === 'REEF' && issuePreview.data?.canReport" class="hm-muted issue-hint">
              系统自动上报不含错误详情与步骤；此处可主动发送脱敏诊断，供规则作者排查修复。
            </span>
            <span
              v-else-if="drawer.call.source === 'REEF' && issuePreview.data?.reason"
              class="hm-muted issue-hint"
              data-test="issue-report-ineligible"
            >
              无法提交至 Reef：{{ issuePreview.data.reason }}（仍可点击上方按钮复制脱敏诊断）
            </span>
            <span v-else-if="drawer.call.source !== 'REEF'" class="hm-muted issue-hint" data-test="local-diagnostic-hint">
              本地规则包不会发送到 Reef；可复制脱敏诊断发给 AI 或开发者排查。
            </span>
          </div>
          <TrustJump v-bind="tlsJump(drawer.call)" />
          <dl class="hm-kv">
            <template v-if="drawer.call.errorCode">
              <dt>错误码</dt>
              <dd class="mono" data-test="error-code">{{ drawer.call.errorCode }}</dd>
            </template>
            <dt>追踪编号</dt>
            <dd>
              <code>{{ drawer.call.traceId }}</code>
              <el-button link :icon="CopyDocument" aria-label="复制追踪编号" @click="copyText(drawer.call.traceId, '追踪编号已复制')" />
            </dd>
            <dt>时间</dt>
            <dd>{{ formatTime(drawer.call.at) }}</dd>
            <dt>能力</dt>
            <dd class="mono">
              {{ drawer.call.conch }}.{{ drawer.call.action }}<template v-if="drawer.call.conchVersion"> v{{ drawer.call.conchVersion }}</template>
            </dd>
            <dt>渠道</dt>
            <dd>{{ channelLabels[drawer.call.channel] ?? drawer.call.channel ?? '—' }}</dd>
            <dt>来源</dt>
            <dd>{{ sourceLabels[drawer.call.source] ?? originLabels[drawer.call.origin] ?? drawer.call.origin }}</dd>
            <dt>账号</dt>
            <dd class="mono">{{ drawer.call.account ?? '—' }}</dd>
            <dt>API Key</dt>
            <dd class="mono">{{ drawer.call.apiKeyId ?? '—' }}</dd>
            <dt>总耗时</dt>
            <dd>{{ millis(drawer.call.durationMs) }}</dd>
          </dl>

          <h4>执行步骤</h4>
          <el-empty v-if="!drawer.call.steps.length" :image-size="48" description="没有步骤记录" />
          <el-timeline v-else>
            <el-timeline-item
              v-for="step in drawer.call.steps"
              :key="step.index"
              :timestamp="millis(step.durationMs)"
              placement="top"
              :type="step.status !== null && step.status >= 400 ? 'danger' : 'primary'"
            >
              <div class="step">
                <strong>#{{ step.index }} {{ stepTypeLabels[step.type] ?? step.type }}</strong>
                <span v-if="step.method" class="mono">{{ step.method }} {{ step.path }}</span>
                <el-tag v-if="step.status !== null" size="small" :type="step.status >= 400 ? 'danger' : 'success'" effect="plain">
                  HTTP {{ step.status }}
                </el-tag>
                <span v-if="step.extractCount !== null" class="hm-muted">提取 {{ step.extractCount }} 个字段</span>
              </div>
            </el-timeline-item>
          </el-timeline>
          <DevTracePanel v-if="drawer.call.devTrace" :trace="drawer.call.devTrace" />
        </template>
      </div>
    </el-drawer>

    <el-dialog
      v-model="reportDialog.open"
      title="向规则作者反馈此故障（所见即所发）"
      width="620px"
      top="6vh"
      data-test="report-issue-dialog"
    >
      <template v-if="issuePreview.data?.payload">
        <el-alert type="info" show-icon :closable="false" class="notice" title="隐私边界说明（与系统自动上报相互独立）">
          系统自动上报不含错误详情与步骤。以下预览即是你主动发给规则作者的全部数据：仅含规则包版本、能力名、错误码、已脱敏错误摘要、不含查询串的步骤轨迹及你填写的补充说明，绝不发送账号名、API Key、凭证、Cookie、请求头、查询参数或业务正文。
        </el-alert>

        <div class="report-field">
          <div class="report-label">补充说明（选填，最多 500 字）</div>
          <el-input
            v-model="reportDialog.userNote"
            type="textarea"
            :rows="3"
            maxlength="500"
            show-word-limit
            placeholder="例如：今天老系统刚升级了审批页面，查询接口结构可能变了（请勿填写密码、Cookie 或敏感业务数据）"
            data-test="report-user-note"
          />
        </div>

        <div class="preview-box" data-test="report-preview-box">
          <div class="report-label">即将发送的脱敏诊断内容</div>
          <dl class="hm-kv preview-kv">
            <dt>规则包</dt>
            <dd class="mono">{{ issuePreview.data.payload.conch }} v{{ issuePreview.data.payload.conchVersion }}</dd>
            <dt>能力</dt>
            <dd class="mono">{{ issuePreview.data.payload.action }}</dd>
            <dt>Crab 版本</dt>
            <dd class="mono">v{{ issuePreview.data.payload.crabVersion }}</dd>
            <dt>追踪编号</dt>
            <dd class="mono">{{ issuePreview.data.payload.traceId }}</dd>
            <dt>错误码</dt>
            <dd class="mono">{{ issuePreview.data.payload.errorCode }}</dd>
            <dt>发生时间</dt>
            <dd>{{ formatTime(issuePreview.data.payload.occurredAt) }}</dd>
          </dl>
          <div v-if="issuePreview.data.payload.errorMessage" class="preview-err">
            <span class="hm-muted">错误摘要：</span>
            <span class="mono">{{ issuePreview.data.payload.errorMessage }}</span>
          </div>
          <el-table v-if="issuePreview.data.payload.steps.length" :data="issuePreview.data.payload.steps" size="small" border class="preview-steps">
            <el-table-column prop="index" label="#" width="48" align="center" />
            <el-table-column label="步骤" width="96">
              <template #default="{ row: step }">{{ stepTypeLabels[step.type] ?? step.type }}</template>
            </el-table-column>
            <el-table-column label="方法与路径（无查询串）" min-width="180">
              <template #default="{ row: step }">
                <span v-if="step.method" class="mono">{{ step.method }} {{ step.path ?? '' }}</span>
                <span v-else class="hm-muted">—</span>
              </template>
            </el-table-column>
            <el-table-column label="状态" width="70" align="center">
              <template #default="{ row: step }">{{ step.status ?? '—' }}</template>
            </el-table-column>
            <el-table-column label="耗时" width="84" align="right">
              <template #default="{ row: step }">{{ millis(step.durationMillis) }}</template>
            </el-table-column>
          </el-table>
          <details class="raw-json">
            <summary>查看即将发送的原始 JSON</summary>
            <pre class="hm-pre raw-pre">{{ previewJson }}</pre>
          </details>
        </div>
      </template>
      <template #footer>
        <div class="dialog-footer">
          <el-button :icon="CopyDocument" data-test="dialog-copy-diagnostic" @click="copyLocalDiagnostic(true)">
            复制脱敏诊断
          </el-button>
          <span class="dialog-spacer" />
          <el-button @click="reportDialog.open = false">取消</el-button>
          <el-button
            type="primary"
            :loading="reportDialog.submitting"
            data-test="confirm-report-issue"
            @click="submitIssueReport"
          >
            确认并提交反馈
          </el-button>
        </div>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.load-failed {
  margin-bottom: 12px;
}

.retry-btn {
  margin-top: 8px;
}

.pick {
  width: 200px;
}

.trace-pick {
  width: 220px;
}

.limit {
  width: 140px;
}

@media (max-width: 640px) {
  .pick,
  .trace-pick,
  .limit {
    width: 100%;
  }
}

.trace-cell {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  max-width: 100%;
}

.trace-id {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 12.5px;
}

.empty-trace {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  justify-content: center;
}

.err-cell {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 8px;
}

.err {
  color: var(--hm-danger);
}

.local {
  margin-left: 6px;
}

.err-msg {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 100%;
}

.err-jump {
  display: inline-flex;
}

.notice {
  margin-bottom: 16px;
}

.issue-bar {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 8px;
  padding: 10px 12px;
  margin-bottom: 16px;
  border-radius: 8px;
  background: var(--hm-subtle);
  border: 1px solid var(--hm-border);
}

.issue-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.issue-hint {
  font-size: 12.5px;
  line-height: 1.5;
}

.dialog-footer {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  width: 100%;
}

.dialog-spacer {
  flex: 1;
}

.report-field {
  margin-bottom: 14px;
}

.report-label {
  font-size: 13px;
  font-weight: 600;
  margin-bottom: 8px;
}

.preview-box {
  padding: 12px 14px;
  border-radius: 8px;
  background: var(--hm-subtle);
  border: 1px solid var(--hm-border);
}

.preview-kv {
  margin-bottom: 8px;
}

.preview-err {
  font-size: 12.5px;
  line-height: 1.5;
  word-break: break-word;
  margin-bottom: 10px;
}

.preview-steps {
  margin-top: 8px;
}

.raw-json {
  margin-top: 10px;
  font-size: 12.5px;
}

.raw-json summary {
  cursor: pointer;
  color: var(--hm-muted);
}

.raw-pre {
  margin: 8px 0 0;
  max-height: 200px;
  overflow: auto;
  font-size: 12px;
}

h4 {
  margin: 24px 0 12px;
}

.step {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
}

:deep(.clickable) {
  cursor: pointer;
}

.summary {
  display: flex;
  flex-wrap: wrap;
  gap: 8px 22px;
  padding: 10px 14px;
  margin-bottom: 12px;
  border-radius: 10px;
  background: var(--hm-subtle);
  border: 1px solid var(--hm-border);
  font-size: 13px;
}

.summary > div {
  display: flex;
  align-items: center;
  gap: 6px;
}

.summary b {
  font-weight: 650;
}

.summary i,
.result i {
  display: inline-block;
  width: 7px;
  height: 7px;
  border-radius: 50%;
}

.summary .ok i,
.result.ok i {
  background: var(--hm-success);
}

.summary .bad i,
.result.bad i {
  background: var(--hm-danger);
}

.result {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
}

.result.bad {
  color: var(--hm-danger);
  font-weight: 500;
}

.dur {
  display: flex;
  align-items: center;
  gap: 8px;
}

.dur .bar {
  flex: 1;
  height: 4px;
  border-radius: 2px;
  background: var(--hm-bar-track);
  overflow: hidden;
}

.dur .bar span {
  display: block;
  height: 100%;
  border-radius: 2px;
  background: var(--hm-chart-ok);
}

.dur .bar span.slow {
  background: var(--hm-accent);
}

.dur .num {
  width: 56px;
  flex-shrink: 0;
  text-align: right;
  font-size: 12.5px;
}

.pager {
  display: flex;
  justify-content: flex-end;
  margin-top: 14px;
}
</style>
