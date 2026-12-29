<script setup lang="ts">
import {
  ArrowRight,
  Bell,
  Clock,
  Refresh,
  Search,
  Upload,
  WarningFilled,
} from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { computed, nextTick, onMounted, onUnmounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import ConchAvatar from '@shared/components/ConchAvatar.vue'
import CountdownText from '@shared/components/CountdownText.vue'
import HmEmptyState from '@shared/components/HmEmptyState.vue'
import HmSegmented, { type HmSegmentOption } from '@shared/components/HmSegmented.vue'
import KindBadge from '@shared/components/KindBadge.vue'
import PageHeader from '@shared/components/PageHeader.vue'
import { errorText, formatTime, notifyError } from '@shared/format'
import { ApiError } from '@shared/http'
import {
  api,
  type ConsoleTasksResponse,
  type LoginInput,
  type SessionContention,
  type TaskAccountIssue,
  type TaskConchIssue,
  type TaskConsoleApproval,
  type TaskLocalOverwrite,
  type TaskLoginInput,
  type TaskTlsIssue,
  type TaskUpdate,
} from '../api'
import { disabledReasonOnly } from '../disabled'
import { syncReasonLabels } from '../labels'
import { reefConnectedSeq } from '../reef-guide'
import { notifySameSite } from '../same-site'
import * as statusStore from '../status'
import { plainFailure, transportKindLabels } from '../tls'
import { repairConch, updateConch } from '../update'

const router = useRouter()
const route = useRoute()

type TaskCategory = 'all' | 'realtime' | 'attention' | 'updates'

function parseCategory(raw: unknown): TaskCategory {
  const val = Array.isArray(raw) ? raw[0] : raw
  if (val === 'realtime' || val === 'attention' || val === 'updates') {
    return val
  }
  return 'all'
}

const activeCategory = ref<TaskCategory>(parseCategory(route.query.tab))
const keyword = ref('')

const loading = ref(true)
const loadFailed = ref(false)
const consoleApprovals = ref<TaskConsoleApproval[]>([])
const loginInputs = ref<TaskLoginInput[]>([])
const localOverwrites = ref<TaskLocalOverwrite[]>([])
const accountIssues = ref<TaskAccountIssue[]>([])
const conchIssues = ref<TaskConchIssue[]>([])
const contentions = ref<SessionContention[]>([])
const tlsIssues = ref<TaskTlsIssue[]>([])
const updates = ref<TaskUpdate[]>([])
const counts = ref({ realtime: 0, attention: 0, updates: 0, badge: 0 })

const acting = ref<string | null>(null)
const rememberChoice = reactive<Record<string, boolean>>({})
const overwriteConflicts = reactive<Record<string, string>>({})
const overwriteDropped = ref('')

const now = ref(Date.now())
let clockTimer: ReturnType<typeof setInterval> | null = null
let mounted = true

const ACCOUNT_REASON_LABELS: Record<string, string> = {
  NO_ACCOUNT: '未建账号',
  MISSING_CONFIG: '缺少必填配置',
  MISSING_CREDENTIALS: '缺少必填凭证',
  CREDENTIALS_UNREADABLE: '凭证无法解密',
  AUTH_BINDING_ISSUE: '授权器绑定未就绪',
  OAUTH_DISCONNECTED: 'OAuth 未连接',
  LOGIN_PAUSED: '自动登录已暂停',
}

function reasonLabel(code: string): string {
  return ACCOUNT_REASON_LABELS[code] ?? code
}

const hasAnyTask = computed(
  () =>
    consoleApprovals.value.length > 0 ||
    loginInputs.value.length > 0 ||
    localOverwrites.value.length > 0 ||
    accountIssues.value.length > 0 ||
    conchIssues.value.length > 0 ||
    contentions.value.length > 0 ||
    tlsIssues.value.length > 0 ||
    updates.value.length > 0,
)

const normalizedKeyword = computed(() => keyword.value.trim().toLowerCase())

function matchesKeyword(fields: Array<string | null | undefined>): boolean {
  const q = normalizedKeyword.value
  if (!q) return true
  return fields.some((field) => (field ?? '').toLowerCase().includes(q))
}

const filteredConsoleApprovals = computed(() =>
  consoleApprovals.value.filter((row) =>
    matchesKeyword([
      row.conch,
      row.title,
      row.action,
      row.actionTitle,
      row.account,
      row.apiKeyName,
      row.channel,
      row.reason,
      row.actionManual,
    ]),
  ),
)

const filteredLoginInputs = computed(() =>
  loginInputs.value.filter((row) =>
    matchesKeyword([row.conch, row.title, row.account, row.label, row.hint]),
  ),
)

const filteredLocalOverwrites = computed(() =>
  localOverwrites.value.filter((row) =>
    matchesKeyword([row.conch, row.keyName, ...(row.addedDestinations ?? [])]),
  ),
)

const filteredAccountIssues = computed(() =>
  accountIssues.value.filter((row) =>
    matchesKeyword([
      row.conch,
      row.title,
      ...row.reasons,
      ...row.reasons.map((code) => reasonLabel(code)),
    ]),
  ),
)

const filteredConchIssues = computed(() =>
  conchIssues.value.filter((row) =>
    matchesKeyword([
      row.conch,
      row.title,
      row.reason,
      row.reason ? syncReasonLabels[row.reason] : null,
      row.message,
      row.fixHint,
    ]),
  ),
)

const filteredContentions = computed(() =>
  contentions.value.filter((pair) => matchesKeyword([pair.site, ...pair.conches])),
)

const filteredTlsIssues = computed(() =>
  tlsIssues.value.filter((row) =>
    matchesKeyword([
      row.host,
      `${row.host}:${row.port}`,
      row.kind,
      transportKindLabels[row.kind],
      row.issuer,
      row.subject,
      row.message,
      'https',
      'tls',
      '证书',
    ]),
  ),
)

const filteredUpdates = computed(() =>
  updates.value.filter((row) =>
    matchesKeyword([
      row.conch,
      row.title,
      row.installedVersion,
      row.latestVersion,
      ...(row.newRequiredCredentials ?? []),
    ]),
  ),
)

const realtimeTotal = computed(
  () => consoleApprovals.value.length + loginInputs.value.length + localOverwrites.value.length,
)
const attentionTotal = computed(
  () =>
    accountIssues.value.length +
    conchIssues.value.length +
    contentions.value.length +
    tlsIssues.value.length,
)
const updatesTotal = computed(() => updates.value.length)
const allTotal = computed(() => realtimeTotal.value + attentionTotal.value + updatesTotal.value)

const categoryOptions = computed<HmSegmentOption<TaskCategory>[]>(() => [
  { value: 'all', label: '全部', count: allTotal.value },
  {
    value: 'realtime',
    label: '实时等待',
    count: realtimeTotal.value,
    dot: realtimeTotal.value > 0 ? 'danger' : undefined,
  },
  {
    value: 'attention',
    label: '异常与待配置',
    count: attentionTotal.value,
    dot: attentionTotal.value > 0 ? 'warn' : undefined,
  },
  {
    value: 'updates',
    label: '可选更新',
    count: updatesTotal.value,
    dot: updatesTotal.value > 0 ? 'brand' : undefined,
  },
])

const filteredRealtimeCount = computed(
  () =>
    filteredConsoleApprovals.value.length +
    filteredLoginInputs.value.length +
    filteredLocalOverwrites.value.length,
)
const filteredAttentionCount = computed(
  () =>
    filteredAccountIssues.value.length +
    filteredConchIssues.value.length +
    filteredContentions.value.length +
    filteredTlsIssues.value.length,
)
const filteredUpdatesCount = computed(() => filteredUpdates.value.length)

const showRealtimeSection = computed(
  () =>
    (activeCategory.value === 'all' || activeCategory.value === 'realtime') &&
    filteredRealtimeCount.value > 0,
)
const showAttentionSection = computed(
  () =>
    (activeCategory.value === 'all' || activeCategory.value === 'attention') &&
    filteredAttentionCount.value > 0,
)
const showUpdatesSection = computed(
  () =>
    (activeCategory.value === 'all' || activeCategory.value === 'updates') &&
    filteredUpdatesCount.value > 0,
)

const hasFilteredTask = computed(
  () => showRealtimeSection.value || showAttentionSection.value || showUpdatesSection.value,
)

const filterEmptyDescription = computed(() => {
  if (normalizedKeyword.value) {
    return `没有找到包含「${keyword.value.trim()}」的待办事项，可以换个关键词或切换分类。`
  }
  const label =
    activeCategory.value === 'realtime'
      ? '实时等待'
      : activeCategory.value === 'attention'
        ? '异常与待配置'
        : '可选更新'
  return `当前「${label}」分类下没有待办事项，可切换到「全部」查看其它项。`
})

function onCategoryChange(next: string | number) {
  const cat = parseCategory(next)
  activeCategory.value = cat
  const current = parseCategory(route.query.tab)
  if (cat !== current) {
    const query = { ...route.query }
    if (cat === 'all') {
      delete query.tab
    } else {
      query.tab = cat
    }
    void router.replace({ query })
  }
}

function clearFilters() {
  keyword.value = ''
  if (activeCategory.value !== 'all') {
    onCategoryChange('all')
  }
}

watch(
  () => route.query.tab,
  (val) => {
    activeCategory.value = parseCategory(val)
  },
)

function versionLabel(version: string | null | undefined): string {
  return version ? `v${version}` : '读不出来'
}

function secondsUntil(iso: string | null | undefined): number {
  if (!iso) return 0
  const ts = Date.parse(iso)
  if (Number.isNaN(ts)) return 0
  return Math.max(0, Math.ceil((ts - now.value) / 1000))
}

function formatRemain(seconds: number): string {
  if (seconds <= 0) return '已过期'
  const minutes = Math.floor(seconds / 60)
  const rest = seconds % 60
  if (minutes <= 0) return `还剩 ${rest} 秒`
  return `还剩 ${minutes} 分 ${rest.toString().padStart(2, '0')} 秒`
}

function syncOverwriteChoices(rows: TaskLocalOverwrite[]) {
  const prev = new Map(localOverwrites.value.map((r) => [r.conch, r.sha256]))
  const still = new Set(rows.map((r) => r.conch))
  for (const row of rows) {
    if (prev.get(row.conch) !== row.sha256) {
      delete overwriteConflicts[row.conch]
      rememberChoice[row.conch] = false
    } else if (rememberChoice[row.conch] === undefined) {
      rememberChoice[row.conch] = false
    }
  }
  for (const name of Object.keys(overwriteConflicts)) {
    if (!still.has(name)) delete overwriteConflicts[name]
  }
  for (const name of Object.keys(rememberChoice)) {
    if (!still.has(name)) delete rememberChoice[name]
  }
}

function applyResponse(data: ConsoleTasksResponse) {
  now.value = Date.now()
  consoleApprovals.value = Array.isArray(data.consoleApprovals) ? data.consoleApprovals : []
  loginInputs.value = Array.isArray(data.loginInputs) ? data.loginInputs : []
  const nextOverwrites = Array.isArray(data.localOverwrites) ? data.localOverwrites : []
  syncOverwriteChoices(nextOverwrites)
  localOverwrites.value = nextOverwrites
  accountIssues.value = Array.isArray(data.accountIssues) ? data.accountIssues : []
  conchIssues.value = Array.isArray(data.conchIssues) ? data.conchIssues : []
  contentions.value = Array.isArray(data.contentions) ? data.contentions : []
  tlsIssues.value = Array.isArray(data.tlsIssues) ? data.tlsIssues : []
  updates.value = Array.isArray(data.updates) ? data.updates : []
  const nextCounts = data.counts ?? {
    realtime: consoleApprovals.value.length + loginInputs.value.length + localOverwrites.value.length,
    attention:
      accountIssues.value.length +
      conchIssues.value.length +
      contentions.value.length +
      tlsIssues.value.length,
    updates: updates.value.length,
    badge:
      consoleApprovals.value.length +
      loginInputs.value.length +
      localOverwrites.value.length +
      accountIssues.value.length +
      conchIssues.value.length +
      contentions.value.length +
      tlsIssues.value.length,
  }
  counts.value = nextCounts
  if (typeof statusStore.applyTaskCounts === 'function') {
    statusStore.applyTaskCounts(nextCounts)
  }
}

async function load(silent = false) {
  const connection = reefConnectedSeq.value
  if (!silent) {
    loading.value = true
    overwriteDropped.value = ''
  }
  try {
    const data = typeof statusStore.fetchTasks === 'function' ? await statusStore.fetchTasks() : await api.tasks()
    if (!mounted || connection !== reefConnectedSeq.value) return
    applyResponse(data)
    loadFailed.value = false
  } catch (error) {
    if (!mounted || connection !== reefConnectedSeq.value) return
    if (!silent) {
      loadFailed.value = true
      notifyError(error)
    }
  } finally {
    if (!silent && connection === reefConnectedSeq.value) loading.value = false
  }
}

// ---------- 原地输入验证码弹窗 ----------

const codeInputRef = ref<{ focus: () => void } | null>(null)
const captcha = reactive({
  open: false,
  conch: '',
  title: '',
  account: '',
  isAuthenticator: false,
  loading: false,
  prompt: null as LoginInput | null,
  imageUrl: null as string | null,
  imageFailed: false,
  value: '',
  submitting: false,
  resending: false,
  abandoning: false,
  resendReadyAt: 0,
  ticket: 0,
  error: '' as string,
})

function revokeCaptchaImage() {
  if (captcha.imageUrl) {
    URL.revokeObjectURL(captcha.imageUrl)
    captcha.imageUrl = null
  }
}

const captchaExpirySeconds = computed(() => secondsUntil(captcha.prompt?.expiresAt))
const captchaResendSeconds = computed(() => Math.max(0, Math.ceil((captcha.resendReadyAt - now.value) / 1000)))
const captchaResendLabel = computed(() => {
  const verb = captcha.prompt?.kind === 'code' ? '重新发送' : '换一张'
  return captchaResendSeconds.value > 0 ? `${verb}（${captchaResendSeconds.value} 秒）` : verb
})
const captchaResendReady = computed(
  () =>
    !!captcha.prompt &&
    captcha.prompt.canResend &&
    captchaResendSeconds.value === 0 &&
    captchaExpirySeconds.value > 0 &&
    !captcha.loading &&
    !captcha.submitting &&
    !captcha.resending &&
    !captcha.abandoning,
)

function applyCaptchaPrompt(prompt: LoginInput) {
  const ts = Date.now()
  now.value = ts
  captcha.prompt = prompt
  captcha.resendReadyAt = ts + Math.max(0, prompt.resendAfter) * 1000
  captcha.value = ''
  captcha.error = ''
  captcha.imageFailed = false
}

async function loadCaptchaImage(ticket: number) {
  revokeCaptchaImage()
  try {
    const blob = await api.loginInputImage(captcha.conch, captcha.account)
    if (captcha.ticket !== ticket) return
    captcha.imageUrl = URL.createObjectURL(blob)
    captcha.imageFailed = false
  } catch (error) {
    if (captcha.ticket !== ticket) return
    captcha.imageFailed = true
    notifyError(error)
  }
}

async function reloadCaptchaPrompt(conch: string, account: string) {
  const ticket = ++captcha.ticket
  const prompt = await api.loginInput(conch, account)
  if (captcha.ticket !== ticket || captcha.conch !== conch || captcha.account !== account) return
  applyCaptchaPrompt(prompt)
  if (prompt.kind === 'image' && prompt.hasImage) {
    await loadCaptchaImage(ticket)
  } else {
    revokeCaptchaImage()
  }
}

async function openCaptchaDialog(row: TaskLoginInput) {
  captcha.open = true
  captcha.conch = row.conch
  captcha.title = row.title || row.conch
  captcha.account = row.account
  captcha.isAuthenticator = row.isAuthenticator
  captcha.loading = true
  captcha.prompt = null
  captcha.value = ''
  captcha.error = ''
  captcha.imageFailed = false
  revokeCaptchaImage()
  try {
    await reloadCaptchaPrompt(row.conch, row.account)
  } catch (error) {
    if (error instanceof ApiError && error.status === 404) {
      captcha.open = false
      void load(true)
    }
    notifyError(error)
  } finally {
    captcha.loading = false
  }
  if (captcha.open && captcha.prompt) {
    await nextTick()
    codeInputRef.value?.focus()
  }
}

function onCaptchaClosed() {
  captcha.ticket += 1
  revokeCaptchaImage()
  captcha.prompt = null
  captcha.value = ''
  captcha.error = ''
  captcha.loading = false
}

function hasControlChars(value: string): boolean {
  return /[\u0000-\u001F\u007F-\u009F]/.test(value)
}

async function submitCaptcha() {
  if (captcha.submitting || captcha.loading || !captcha.prompt) return
  if (captchaExpirySeconds.value <= 0) {
    ElMessage.warning('验证码已过期，请重新触发登录')
    return
  }
  const value = captcha.value
  if (value.length < 1) {
    ElMessage.warning('请输入验证码')
    return
  }
  if (hasControlChars(value)) {
    ElMessage.warning('验证码不能包含控制字符')
    return
  }
  if (value.length > 64) {
    ElMessage.warning('验证码最长 64 个字符')
    return
  }
  const conch = captcha.conch
  const account = captcha.account
  captcha.submitting = true
  captcha.error = ''
  try {
    await api.submitLoginInput(conch, account, value)
    ElMessage.success(`${captcha.title}（${account}）验证成功，已建立登录态`)
    captcha.open = false
    await load(true)
  } catch (error) {
    if (error instanceof ApiError && error.code === 'LOGIN_INPUT_REQUIRED') {
      try {
        await reloadCaptchaPrompt(conch, account)
        ElMessage.info('上一步已通过，请继续输入下一步验证码')
        await nextTick()
        codeInputRef.value?.focus()
        void load(true)
      } catch (reloadError) {
        if (reloadError instanceof ApiError && reloadError.status === 404) {
          captcha.open = false
        }
        notifyError(reloadError)
        void load(true)
      }
      return
    }
    captcha.error = errorText(error)
    if (!(error instanceof ApiError && error.code === 'INVALID_INPUT')) {
      captcha.prompt = null
      revokeCaptchaImage()
      void load(true)
    }
  } finally {
    captcha.submitting = false
  }
}

async function resendCaptcha() {
  if (!captchaResendReady.value) return
  const conch = captcha.conch
  const account = captcha.account
  captcha.resending = true
  captcha.error = ''
  try {
    await api.resendLoginInput(conch, account)
    await reloadCaptchaPrompt(conch, account)
    void load(true)
  } catch (error) {
    if (error instanceof ApiError && error.status === 404) {
      captcha.open = false
      void load(true)
    }
    notifyError(error)
  } finally {
    captcha.resending = false
  }
}

async function abandonCaptcha() {
  if (captcha.abandoning || !captcha.conch || !captcha.account) return
  try {
    await ElMessageBox.confirm(
      `放弃 ${captcha.title}（${captcha.account}）本次登录验证后，当前验证码会立即失效。`,
      '放弃本次登录',
      { confirmButtonText: '放弃', cancelButtonText: '继续输入', type: 'warning' },
    )
  } catch {
    return
  }
  captcha.abandoning = true
  try {
    await api.abandonLoginInput(captcha.conch, captcha.account)
    ElMessage.info('已放弃本次登录验证')
    captcha.open = false
    await load(true)
  } catch (error) {
    notifyError(error)
  } finally {
    captcha.abandoning = false
  }
}

// ---------- 原地批准/拒绝高风险能力调用（mcp.console_confirm: true） ----------

function formatApprovalInput(input: Record<string, unknown> | null | undefined): string {
  if (!input || Object.keys(input).length === 0) {
    return '（无入参）'
  }
  try {
    return JSON.stringify(input, null, 2)
  } catch {
    return String(input)
  }
}

function approvalAvailable(row: TaskConsoleApproval) {
  return acting.value === null && Date.parse(row.expiresAt) > now.value
}

// 后台标签页或主线程繁忙时倒计时可能迟到，提交前再按当前时间核对一次。
function beginApproval(row: TaskConsoleApproval) {
  now.value = Date.now()
  return approvalAvailable(row)
}

async function approveCall(row: TaskConsoleApproval) {
  if (!beginApproval(row)) return
  const key = `approve:${row.id}`
  acting.value = key
  try {
    await api.approveConsoleCall(row.id)
    ElMessage.success(
      `已批准 ${row.conch} / ${row.action} 的一次性放行票据（5 分钟内有效，请让调用方以原参数重试）`,
    )
    await load(true)
  } catch (error) {
    if (error instanceof ApiError && error.status === 404) {
      ElMessage.warning('该审批单已过期或已处理')
      await load(true)
      return
    }
    notifyError(error)
  } finally {
    if (acting.value === key) acting.value = null
  }
}

async function rejectCall(row: TaskConsoleApproval) {
  if (!beginApproval(row)) return
  const key = `reject:${row.id}`
  acting.value = key
  try {
    await api.rejectConsoleCall(row.id)
    ElMessage.info(`已拒绝 ${row.conch} / ${row.action} 的调用请求`)
    await load(true)
  } catch (error) {
    if (error instanceof ApiError && error.status === 404) {
      ElMessage.warning('该审批单已过期或已处理')
      await load(true)
      return
    }
    notifyError(error)
  } finally {
    if (acting.value === key) acting.value = null
  }
}

// ---------- 原地确认/拒绝本地覆盖 ----------

async function confirmOverwrite(row: TaskLocalOverwrite) {
  if (!row.sha256) return
  const key = `confirm:${row.conch}`
  acting.value = key
  overwriteConflicts[row.conch] = ''
  try {
    const remember = !row.boundIdentity && rememberChoice[row.conch] === true
    const done = await api.confirmPendingOverwrite(row.conch, row.sha256, remember)
    ElMessage.success(`已确认覆盖 ${row.conch} ${versionLabel(row.toVersion)}`)
    notifySameSite(row.conch, done)
    await load(true)
  } catch (error) {
    if (error instanceof ApiError && error.status === 409) {
      const msg = error.message || '确认没有完成。'
      await load(true)
      if (localOverwrites.value.some((item) => item.conch === row.conch)) {
        overwriteConflicts[row.conch] = msg
      } else {
        overwriteDropped.value = msg
      }
      return
    }
    notifyError(error)
  } finally {
    if (acting.value === key) acting.value = null
  }
}

async function rejectOverwrite(row: TaskLocalOverwrite) {
  const key = `reject:${row.conch}`
  acting.value = key
  try {
    await api.rejectPendingOverwrite(row.conch)
    ElMessage.success(`已拒绝覆盖 ${row.conch}`)
    await load(true)
  } catch (error) {
    notifyError(error)
  } finally {
    if (acting.value === key) acting.value = null
  }
}

// ---------- 原地修复 & 更新 ----------

async function repairIssue(row: TaskConchIssue) {
  const key = `repair:${row.conch}`
  acting.value = key
  try {
    if (await repairConch(row.conch, row.reason)) {
      await load(true)
    }
  } finally {
    if (acting.value === key) acting.value = null
  }
}

async function applyUpdate(row: TaskUpdate) {
  const key = `update:${row.conch}`
  try {
    const updated = await updateConch(
      {
        conch: row.conch,
        installedVersion: row.installedVersion,
        latestVersion: row.latestVersion,
        newRequiredCredentials: row.newRequiredCredentials ?? [],
      },
      () => {
        acting.value = key
      },
    )
    if (updated) {
      await load(true)
    }
  } finally {
    if (acting.value === key) acting.value = null
  }
}

function stopClockTimer() {
  if (clockTimer !== null) {
    clearInterval(clockTimer)
    clockTimer = null
  }
}

function syncClockTimer() {
  // 卡片倒计时由 CountdownText 叶子组件各自维护，页面级定时器只在打开验证码弹窗时运行。
  const needsClock = mounted && !document.hidden && captcha.open
  if (needsClock) {
    now.value = Date.now()
    if (clockTimer === null) {
      clockTimer = setInterval(() => {
        now.value = Date.now()
      }, 1000)
    }
  } else {
    stopClockTimer()
  }
}

function handleVisibility() {
  syncClockTimer()
  if (mounted && document.visibilityState === 'visible') {
    void load(true)
  }
}

watch(() => captcha.open, syncClockTimer)

onMounted(() => {
  void load()
  syncClockTimer()
  document.addEventListener('visibilitychange', handleVisibility)
})

onUnmounted(() => {
  mounted = false
  revokeCaptchaImage()
  stopClockTimer()
  document.removeEventListener('visibilitychange', handleVisibility)
})

watch(reefConnectedSeq, () => {
  void load()
})
</script>

<template>
  <div v-loading="loading" class="tasks-page">
    <PageHeader title="待办事项" description="集中处理需人工介入的验证、异常与待更新项">
      <el-button :icon="Refresh" :loading="loading" data-test="tasks-refresh" @click="load(false)">刷新</el-button>
    </PageHeader>

    <el-alert
      v-if="loadFailed"
      type="error"
      show-icon
      :closable="false"
      title="待办事项加载失败，请重试。"
      class="notice"
      data-test="tasks-load-failed"
    />

    <el-alert
      v-if="overwriteDropped"
      type="warning"
      show-icon
      :closable="true"
      :title="overwriteDropped"
      class="notice"
      data-test="overwrite-dropped"
      @close="overwriteDropped = ''"
    />

    <HmEmptyState
      v-if="!loading && !loadFailed && !hasAnyTask"
      scene="calm"
      title="全部就绪，当前没有需要处理的事项"
      description="高风险调用强确认、登录验证码、账号异常、HTTPS 证书待信任与规则包更新都会实时汇总到这里。"
      data-test="tasks-empty"
    >
      <el-button @click="router.push('/')">返回概览</el-button>
      <el-button type="primary" plain @click="router.push('/conches')">查看规则包与账号</el-button>
    </HmEmptyState>

    <!-- 筛选栏（仅在存在待办事项时出现） -->
    <div
      v-if="!loading && !loadFailed && hasAnyTask"
      class="tasks-filter-bar"
      data-test="tasks-filter-bar"
    >
      <HmSegmented
        v-model="activeCategory"
        :options="categoryOptions"
        aria-label="按待办类型筛选"
        data-test="tasks-filter-tabs"
        @change="onCategoryChange"
      />
      <el-input
        v-model="keyword"
        clearable
        :prefix-icon="Search"
        placeholder="搜索规则包、能力、账号、站点或说明…"
        class="tasks-search"
        data-test="tasks-search"
      />
    </div>

    <HmEmptyState
      v-if="!loading && !loadFailed && hasAnyTask && !hasFilteredTask"
      scene="search"
      compact
      title="没有匹配的待办事项"
      :description="filterEmptyDescription"
      data-test="tasks-filter-empty"
    >
      <el-button data-test="tasks-clear-filter" @click="clearFilters">清除筛选</el-button>
    </HmEmptyState>

    <!-- 一、实时等待 -->
    <section
      v-if="showRealtimeSection"
      class="task-section"
      data-test="section-realtime"
    >
      <div class="section-head">
        <div class="section-title">
          <el-icon class="icon-danger"><Bell /></el-icon>
          <h2>实时等待</h2>
          <el-tag type="danger" effect="dark" size="small" round>{{ filteredRealtimeCount }}</el-tag>
        </div>
      </div>

      <div class="task-list">
        <!-- 高风险能力调用：带外控制台强确认 -->
        <article
          v-for="row in filteredConsoleApprovals"
          :key="`approval:${row.id}`"
          class="hm-card task-card urgent approval-card"
          data-test="task-console-approval"
        >
          <div class="approval-top">
            <div class="task-main">
              <ConchAvatar :name="row.conch" :title="row.title" />
              <div class="task-body">
                <div class="task-title-row">
                  <strong>{{ row.actionTitle || row.action }}</strong>
                  <span class="mono hm-muted">{{ row.conch }} / {{ row.action }}</span>
                  <el-tag type="danger" effect="dark" size="small">控制台强确认</el-tag>
                  <el-tag v-if="row.source === 'LOCAL'" type="info" effect="plain" size="small">本地</el-tag>
                  <el-tag type="info" effect="plain" size="small" class="mono">{{ row.channel }}</el-tag>
                </div>
                <div class="task-detail">
                  规则包 <b>{{ row.title || row.conch }}</b>
                  <span class="mono hm-muted"> v{{ row.version }}</span>
                  <span class="dot">·</span>
                  账号 <b class="mono">{{ row.account }}</b>
                  <span class="dot">·</span>
                  调用 Key <b>{{ row.apiKeyName || 'API Key' }}</b>
                </div>
                <p v-if="row.actionManual" class="approval-manual hm-muted">{{ row.actionManual }}</p>
                <div v-if="row.reason" class="approval-reason-box" data-test="approval-reason">
                  <div class="approval-reason-head">
                    <span class="approval-reason-title">调用方说明</span>
                    <span class="approval-reason-badge">AI 提供 · 仅供参考，请以实际参数为准</span>
                  </div>
                  <p class="approval-reason-text">{{ row.reason }}</p>
                </div>
                <div class="approval-input-box">
                  <div class="approval-input-head">
                    <span>调用参数（已脱敏，批准后仅对完全一致的参数生效一次）</span>
                    <span class="mono hm-muted">#{{ row.id.slice(0, 8) }}</span>
                  </div>
                  <pre class="approval-input-pre" data-test="approval-input">{{ formatApprovalInput(row.input) }}</pre>
                </div>
                <div class="task-meta hm-muted">
                  <el-icon><Clock /></el-icon>
                  <CountdownText :expires-at="row.expiresAt" prefix="审批剩余 " expired-text="已过期" @expired="now = Date.now()" />
                  <span class="dot">·</span>
                  <span>批准后生成 5 分钟有效的一次性放行票据，供调用方原样重试</span>
                </div>
              </div>
            </div>
            <div class="task-actions approval-actions">
              <el-button
                type="danger"
                :loading="acting === `approve:${row.id}`"
                :disabled="!approvalAvailable(row)"
                data-test="task-approval-approve"
                @click="approveCall(row)"
              >
                批准本次调用
              </el-button>
              <el-button
                :loading="acting === `reject:${row.id}`"
                :disabled="!approvalAvailable(row)"
                data-test="task-approval-reject"
                @click="rejectCall(row)"
              >
                拒绝
              </el-button>
            </div>
          </div>
        </article>

        <!-- 待输入验证码 -->
        <article
          v-for="row in filteredLoginInputs"
          :key="`captcha:${row.source}:${row.conch}:${row.account}`"
          class="hm-card task-card urgent"
          data-test="task-login-input"
        >
          <div class="task-main">
            <ConchAvatar :name="row.conch" :title="row.title" />
            <div class="task-body">
              <div class="task-title-row">
                <strong>{{ row.title || row.conch }}</strong>
                <span class="mono hm-muted">{{ row.conch }}</span>
                <el-tag type="danger" effect="light" size="small">
                  {{ row.kind === 'image' ? '图形验证码' : '短信 / 动态码' }}
                </el-tag>
                <el-tag v-if="row.isAuthenticator" type="warning" effect="plain" size="small">授权器</el-tag>
                <el-tag v-if="row.source === 'LOCAL'" type="info" effect="plain" size="small">本地</el-tag>
              </div>
              <div class="task-detail">
                账号 <b class="mono">{{ row.account }}</b>
                <span class="dot">·</span>
                <span>{{ row.label }}</span>
                <template v-if="row.hint">
                  <span class="dot">·</span>
                  <span class="hm-muted">{{ row.hint }}</span>
                </template>
              </div>
              <div class="task-meta hm-muted">
                <el-icon><Clock /></el-icon>
                <CountdownText :expires-at="row.expiresAt" prefix="还剩 " expired-text="已过期" />
              </div>
            </div>
          </div>
          <div class="task-actions">
            <el-button
              type="primary"
              data-test="open-login-input"
              @click="openCaptchaDialog(row)"
            >
              输入验证码
            </el-button>
            <el-button
              text
              @click="router.push({ path: `/conches/${encodeURIComponent(row.conch)}`, query: { tab: 'accounts' } })"
            >
              查看账号
            </el-button>
          </div>
        </article>

        <!-- 开发模式待确认本地覆盖 -->
        <article
          v-for="row in filteredLocalOverwrites"
          :key="`overwrite:${row.conch}:${row.sha256}`"
          class="hm-card task-card urgent overwrite-card"
          data-test="task-local-overwrite"
        >
          <div class="overwrite-top">
            <div class="task-main">
              <ConchAvatar :name="row.conch" />
              <div class="task-body">
                <div class="task-title-row">
                  <strong>{{ row.conch }}</strong>
                  <el-tag type="warning" effect="light" size="small">待确认本地覆盖</el-tag>
                  <span class="mono hm-muted">
                    {{ versionLabel(row.fromVersion) }} → {{ versionLabel(row.toVersion) }}
                  </span>
                </div>
                <div class="task-detail">
                  <template v-if="row.addedDestinations?.length">
                    新增目标地址：
                    <span
                      v-for="addr in row.addedDestinations"
                      :key="addr"
                      class="mono addr-chip"
                      data-test="task-overwrite-addr"
                    >{{ addr }}</span>
                  </template>
                  <span v-else class="hm-muted">没有新增目标地址</span>
                  <span v-if="row.undetermined" class="hm-muted">（含无法事先确定的地址）</span>
                </div>
                <div
                  v-if="row.authChanged || row.boundIdentity || row.willUnbindAuth || row.boundOfficialAuth"
                  class="overwrite-callouts"
                >
                  <span v-if="row.authChanged" class="callout warn">认证方式或授权器配置有变化</span>
                  <span v-if="row.boundIdentity" class="callout bad">确认后会自动移出共享身份</span>
                  <span v-else-if="row.willUnbindAuth" class="callout bad">确认后会自动解除授权器绑定</span>
                  <span v-else-if="row.boundOfficialAuth" class="callout ok">同源同授权器修改，确认后保留现有授权器绑定</span>
                </div>
                <div class="task-meta hm-muted">
                  <span>提交 Key：<b>{{ row.keyName || '—' }}</b></span>
                  <span class="dot">·</span>
                  <span>{{ formatTime(row.expiresAt) }} 到期</span>
                </div>
                <p v-if="overwriteConflicts[row.conch]" class="conflict-text" data-test="task-overwrite-conflict">
                  {{ overwriteConflicts[row.conch] }}
                </p>
                <div v-if="!row.boundIdentity" class="remember-row">
                  <el-checkbox
                    v-model="rememberChoice[row.conch]"
                    data-test="task-overwrite-remember"
                  >
                    本次开发者模式内不再询问
                  </el-checkbox>
                </div>
              </div>
            </div>
            <div class="task-actions">
              <el-button
                type="primary"
                :loading="acting === `confirm:${row.conch}`"
                :disabled="!row.sha256"
                data-test="task-overwrite-confirm"
                @click="confirmOverwrite(row)"
              >
                确认覆盖
              </el-button>
              <el-button
                :loading="acting === `reject:${row.conch}`"
                data-test="task-overwrite-reject"
                @click="rejectOverwrite(row)"
              >
                拒绝
              </el-button>
            </div>
          </div>
        </article>
      </div>
    </section>

    <!-- 二、异常与待配置 -->
    <section
      v-if="showAttentionSection"
      class="task-section"
      data-test="section-attention"
    >
      <div class="section-head">
        <div class="section-title">
          <el-icon class="icon-warn"><WarningFilled /></el-icon>
          <h2>异常与待配置</h2>
          <el-tag type="warning" effect="dark" size="small" round>{{ filteredAttentionCount }}</el-tag>
        </div>
      </div>

      <div class="task-list">
        <!-- 账号与配置异常 -->
        <article
          v-for="row in filteredAccountIssues"
          :key="`account:${row.source}:${row.conch}`"
          class="hm-card task-card warn"
          data-test="task-account-issue"
        >
          <div class="task-main">
            <ConchAvatar :name="row.conch" :title="row.title" />
            <div class="task-body">
              <div class="task-title-row">
                <strong>{{ row.title || row.conch }}</strong>
                <span class="mono hm-muted">{{ row.conch }}</span>
                <KindBadge :kind="row.driver" />
                <el-tag v-if="row.isAuthenticator && row.driver !== 'auth'" type="warning" effect="plain" size="small">授权器</el-tag>
                <el-tag v-if="row.source === 'LOCAL'" type="info" effect="plain" size="small">本地</el-tag>
              </div>
              <div class="reason-chips">
                <el-tag
                  v-for="reason in row.reasons"
                  :key="reason"
                  :type="reason === 'LOGIN_PAUSED' || reason === 'CREDENTIALS_UNREADABLE' ? 'danger' : 'warning'"
                  effect="light"
                  size="small"
                >
                  {{ reasonLabel(reason) }}
                </el-tag>
              </div>
            </div>
          </div>
          <div class="task-actions">
            <el-button
              type="warning"
              plain
              data-test="task-account-go"
              @click="router.push({ path: `/conches/${encodeURIComponent(row.conch)}`, query: { tab: row.targetTab } })"
            >
              前往处理
              <el-icon class="el-icon--right"><ArrowRight /></el-icon>
            </el-button>
          </div>
        </article>

        <!-- 规则包需修复 / 校验停用 / 本地损坏 -->
        <article
          v-for="row in filteredConchIssues"
          :key="`issue:${row.kind}:${row.source}:${row.conch}`"
          class="hm-card task-card warn"
          data-test="task-conch-issue"
        >
          <div class="task-main">
            <ConchAvatar :name="row.conch" :title="row.title" />
            <div class="task-body">
              <div class="task-title-row">
                <strong>{{ row.title || row.conch }}</strong>
                <span class="mono hm-muted">{{ row.conch }}{{ row.version ? ` · v${row.version}` : '' }}</span>
                <el-tag type="danger" effect="light" size="small">
                  {{
                    row.kind === 'REPAIR_REQUIRED'
                      ? '需要修复'
                      : row.kind === 'RULE_DISABLED'
                        ? '校验停用'
                        : '本地文件损坏'
                  }}
                </el-tag>
                <el-tag v-if="row.isAuthenticator" type="warning" effect="plain" size="small">授权器</el-tag>
              </div>
              <div v-if="row.reason || disabledReasonOnly(row.message) || row.message" class="task-detail">
                {{
                  row.reason
                    ? (syncReasonLabels[row.reason] ?? row.reason)
                    : (disabledReasonOnly(row.message) || row.message)
                }}
              </div>
              <div v-if="row.fixHint" class="task-meta hm-muted">{{ row.fixHint }}</div>
            </div>
          </div>
          <div class="task-actions">
            <el-button
              v-if="row.kind === 'REPAIR_REQUIRED'"
              type="warning"
              :loading="acting === `repair:${row.conch}`"
              data-test="task-repair-btn"
              @click="repairIssue(row)"
            >
              修复
            </el-button>
            <el-button
              v-else-if="row.kind === 'RULE_DISABLED'"
              plain
              @click="router.push(`/conches/${encodeURIComponent(row.conch)}`)"
            >
              查看详情
            </el-button>
            <el-button
              v-else
              plain
              @click="router.push('/conches')"
            >
              前往规则包页
            </el-button>
          </div>
        </article>

        <!-- 登录互踢告警 -->
        <article
          v-for="pair in filteredContentions"
          :key="`contention:${pair.site}:${pair.conches.join('|')}`"
          class="hm-card task-card warn"
          data-test="task-contention"
        >
          <div class="task-main">
            <div class="task-body">
              <div class="task-title-row">
                <strong>疑似登录互踢</strong>
                <el-tag type="warning" effect="light" size="small">同站 / 同认证源</el-tag>
              </div>
              <div class="task-detail">
                规则包
                <template v-for="(name, idx) in pair.conches" :key="name">
                  <span v-if="idx > 0">、</span>
                  <router-link
                    :to="`/conches/${encodeURIComponent(name)}`"
                    class="mono conch-link"
                  >
                    {{ name }}
                  </router-link>
                </template>
                均访问 <span class="mono">{{ pair.site }}</span>，近期轮流互顶登录；若是同一人账号可绑定为共享身份共用 Cookie。
              </div>
            </div>
          </div>
          <div class="task-actions">
            <el-button
              type="warning"
              plain
              data-test="task-contention-go"
              @click="router.push('/identities')"
            >
              前往授权与身份
            </el-button>
          </div>
        </article>

        <!-- 待信任的 HTTPS 证书 -->
        <article
          v-for="row in filteredTlsIssues"
          :key="`tls:${row.host}:${row.port}`"
          class="hm-card task-card warn"
          data-test="task-tls-issue"
        >
          <div class="task-main">
            <div class="task-body">
              <div class="task-title-row">
                <strong>HTTPS 证书待信任</strong>
                <span class="mono">{{ row.port === 443 ? row.host : `${row.host}:${row.port}` }}</span>
                <el-tag type="warning" effect="light" size="small">
                  {{ transportKindLabels[row.kind] ?? row.kind }}
                </el-tag>
              </div>
              <div class="task-detail">
                {{ plainFailure({ kind: row.kind, host: row.host }) }}
              </div>
              <div class="task-meta hm-muted">
                <template v-if="row.issuer">
                  <span>颁发者：{{ row.issuer }}</span>
                  <span class="dot">·</span>
                </template>
                <span>最近失败：{{ formatTime(row.at) }}</span>
              </div>
            </div>
          </div>
          <div class="task-actions">
            <el-button
              type="warning"
              plain
              data-test="task-tls-go"
              @click="router.push({ path: '/settings/trust', query: { host: row.host, port: String(row.port) } })"
            >
              前往信任
              <el-icon class="el-icon--right"><ArrowRight /></el-icon>
            </el-button>
          </div>
        </article>
      </div>
    </section>

    <!-- 三、可选更新（不计入侧栏红点） -->
    <section v-if="showUpdatesSection" class="task-section" data-test="section-updates">
      <div class="section-head">
        <div class="section-title">
          <el-icon class="icon-info"><Upload /></el-icon>
          <h2>可选更新</h2>
          <el-tag type="info" effect="plain" size="small" round>{{ filteredUpdatesCount }}</el-tag>
        </div>
        <span class="hm-muted section-hint">按需手动更新，不影响当前使用</span>
      </div>

      <div class="task-list">
        <article
          v-for="row in filteredUpdates"
          :key="`update:${row.conch}`"
          class="hm-card task-card"
          data-test="task-update"
        >
          <div class="task-main">
            <ConchAvatar :name="row.conch" :title="row.title" />
            <div class="task-body">
              <div class="task-title-row">
                <strong>{{ row.title || row.conch }}</strong>
                <span class="mono hm-muted">{{ row.conch }}</span>
                <KindBadge :kind="row.driver" />
                <el-tag v-if="row.isAuthenticator && row.driver !== 'auth'" type="warning" effect="plain" size="small">授权器</el-tag>
              </div>
              <div class="task-detail">
                版本 <span class="mono">{{ versionLabel(row.installedVersion) }}</span>
                →
                <b class="mono">{{ versionLabel(row.latestVersion) }}</b>
                <template v-if="row.newRequiredCredentials?.length">
                  <span class="dot">·</span>
                  <span class="warn-text">新增必填凭证：{{ row.newRequiredCredentials.join('、') }}</span>
                </template>
              </div>
            </div>
          </div>
          <div class="task-actions">
            <el-button
              type="primary"
              plain
              :loading="acting === `update:${row.conch}`"
              data-test="task-update-btn"
              @click="applyUpdate(row)"
            >
              更新到 {{ versionLabel(row.latestVersion) }}
            </el-button>
            <el-button
              text
              @click="router.push({ path: `/conches/${encodeURIComponent(row.conch)}`, query: { tab: 'versions' } })"
            >
              版本详情
            </el-button>
          </div>
        </article>
      </div>
    </section>

    <!-- 原地验证码提交弹窗 -->
    <el-dialog
      v-model="captcha.open"
      :title="`输入登录验证码 · ${captcha.title}`"
      width="min(440px, 94vw)"
      destroy-on-close
      data-test="login-input-dialog"
      @closed="onCaptchaClosed"
    >
      <div v-loading="captcha.loading" class="captcha-dialog-body">
        <div class="captcha-meta hm-muted">
          <span>账号：<b class="mono">{{ captcha.account }}</b></span>
          <span v-if="captcha.prompt" :class="{ expired: captchaExpirySeconds <= 0 }">
            {{ formatRemain(captchaExpirySeconds) }}
          </span>
        </div>

        <template v-if="captcha.prompt">
          <div v-if="captcha.prompt.kind === 'image' && captcha.prompt.hasImage" class="captcha-img-box">
            <img
              v-if="captcha.imageUrl && !captcha.imageFailed"
              :src="captcha.imageUrl"
              alt="验证码图片"
              class="captcha-img"
              data-test="login-input-img"
            />
            <p v-else-if="captcha.imageFailed" class="hm-muted">图片加载失败，请点下方「换一张」重试。</p>
          </div>

          <div class="captcha-label">{{ captcha.prompt.label }}</div>
          <p v-if="captcha.prompt.hint" class="hm-muted captcha-hint">{{ captcha.prompt.hint }}</p>

          <el-input
            ref="codeInputRef"
            v-model="captcha.value"
            :placeholder="captcha.prompt.kind === 'image' ? '请输入图中验证码' : '请输入收到的验证码'"
            maxlength="64"
            autocomplete="off"
            data-test="login-input-field"
            @keyup.enter="submitCaptcha"
          />
        </template>

        <el-alert
          v-if="captcha.error"
          type="error"
          show-icon
          :closable="false"
          :title="captcha.error"
          class="captcha-err"
          data-test="login-input-error"
        />
      </div>

      <template #footer>
        <div class="captcha-footer">
          <div class="captcha-footer-left">
            <el-button
              v-if="captcha.prompt?.canResend"
              size="small"
              :disabled="!captchaResendReady"
              :loading="captcha.resending"
              data-test="login-input-resend"
              @click="resendCaptcha"
            >
              {{ captchaResendLabel }}
            </el-button>
            <el-button
              v-if="captcha.prompt"
              size="small"
              type="danger"
              plain
              :loading="captcha.abandoning"
              data-test="login-input-abandon"
              @click="abandonCaptcha"
            >
              放弃登录
            </el-button>
          </div>
          <div class="captcha-footer-right">
            <el-button @click="captcha.open = false">取消</el-button>
            <el-button
              type="primary"
              :disabled="!captcha.prompt || captcha.loading || captchaExpirySeconds <= 0"
              :loading="captcha.submitting"
              data-test="login-input-submit"
              @click="submitCaptcha"
            >
              提交验证
            </el-button>
          </div>
        </div>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.tasks-page :deep(.page-header) {
  margin-bottom: 0;
}

.tasks-page {
  display: flex;
  flex-direction: column;
  gap: 20px;
}

.notice {
  margin: 0;
}

.tasks-filter-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 12px;
}

.tasks-search {
  width: 280px;
  max-width: 100%;
}

@media (max-width: 720px) {
  .tasks-search {
    width: 100%;
  }

  .tasks-filter-bar :deep(.hm-segmented) {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    width: 100%;
    gap: 4px;
  }

  .tasks-filter-bar :deep(.hm-seg-btn) {
    height: auto;
    min-height: 36px;
    padding: 6px 4px;
    white-space: normal;
    line-height: 1.4;
  }
}

.empty-state {
  text-align: center;
  padding: 44px 24px;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 10px;
}

.empty-icon {
  color: var(--hm-success, var(--el-color-success));
}

.empty-title {
  font-size: 16px;
  font-weight: 600;
  color: var(--hm-text);
}

.empty-sub {
  margin: 0;
  max-width: 480px;
  font-size: 13px;
  line-height: 1.6;
}

.empty-actions {
  margin-top: 8px;
  display: flex;
  gap: 10px;
}

.task-section {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
}

.section-title {
  display: flex;
  align-items: center;
  gap: 8px;
}

.section-title h2 {
  margin: 0;
  font-size: 15px;
  font-weight: 600;
  color: var(--hm-text);
}

.section-hint {
  font-size: 12.5px;
}

.icon-danger {
  color: var(--el-color-danger);
}

.icon-warn {
  color: var(--el-color-warning);
}

.icon-info {
  color: var(--el-color-primary);
}

.task-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.task-card {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
  margin-top: 0 !important;
}

.task-card.urgent {
  border-left: 3px solid var(--el-color-danger);
}

.task-card.warn {
  border-left: 3px solid var(--el-color-warning);
}

.overwrite-card,
.approval-card {
  display: block;
}

.overwrite-top,
.approval-top {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}

.approval-card {
  border-left: 3px solid var(--el-color-danger);
  background:
    linear-gradient(135deg, color-mix(in srgb, var(--el-color-danger) 5%, transparent), transparent 46%),
    var(--hm-surface);
}

.approval-manual {
  margin: 2px 0 0;
  font-size: 12.5px;
  line-height: 1.55;
  white-space: pre-line;
}

.approval-reason-box {
  margin-top: 4px;
  border-radius: 10px;
  border: 1px solid color-mix(in srgb, var(--el-color-warning) 35%, var(--hm-border));
  background: color-mix(in srgb, var(--el-color-warning) 7%, var(--hm-surface));
  overflow: hidden;
}

.approval-reason-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
  padding: 6px 12px;
  font-size: 11.5px;
  border-bottom: 1px solid color-mix(in srgb, var(--el-color-warning) 24%, var(--hm-border));
  background: color-mix(in srgb, var(--el-color-warning) 11%, var(--hm-subtle));
}

.approval-reason-title {
  font-weight: 600;
  color: var(--hm-text);
}

.approval-reason-badge {
  font-size: 11px;
  color: var(--hm-muted);
}

.approval-reason-text {
  margin: 0;
  padding: 9px 12px;
  font-size: 13px;
  line-height: 1.6;
  color: var(--hm-text);
  white-space: pre-wrap;
  word-break: break-word;
}

.approval-input-box {
  margin-top: 4px;
  border-radius: 10px;
  border: 1px solid var(--hm-border);
  background: var(--hm-code-bg);
  overflow: hidden;
}

.approval-input-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 6px 12px;
  font-size: 11.5px;
  font-weight: 500;
  color: var(--hm-muted);
  border-bottom: 1px solid var(--hm-border);
  background: var(--hm-subtle);
}

.approval-input-pre {
  margin: 0;
  padding: 10px 12px;
  max-height: 220px;
  overflow: auto;
  font-family: var(--hm-mono);
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--hm-code-text);
  white-space: pre-wrap;
  word-break: break-word;
}

.approval-actions {
  align-self: flex-start;
}

.task-main {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  min-width: 0;
  flex: 1 1 360px;
}

.task-body {
  display: flex;
  flex-direction: column;
  gap: 6px;
  min-width: 0;
  flex: 1;
}

.task-title-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.task-detail {
  font-size: 13px;
  line-height: 1.55;
  color: var(--hm-text);
  overflow-wrap: anywhere;
}

.task-meta {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  font-size: 12px;
}

.task-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.dot {
  margin: 0 4px;
}

.expired {
  color: var(--el-color-danger);
  font-weight: 600;
}

.addr-chip {
  display: inline-block;
  margin-right: 6px;
  padding: 1px 6px;
  border-radius: 4px;
  font-size: 12px;
  background: var(--el-fill-color-light);
}

.overwrite-callouts {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.callout {
  font-size: 12px;
  padding: 2px 8px;
  border-radius: 6px;
}

.callout.warn {
  background: var(--el-color-warning-light-9);
  color: var(--el-color-warning-dark-2);
}

.callout.bad {
  background: var(--el-color-danger-light-9);
  color: var(--el-color-danger-dark-2);
}

.callout.ok {
  background: var(--el-color-success-light-9);
  color: var(--el-color-success-dark-2);
}

.conflict-text {
  margin: 4px 0 0;
  font-size: 12.5px;
  color: var(--el-color-danger);
}

.remember-row {
  margin-top: 2px;
}

.reason-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.conch-link {
  margin: 0 4px;
  text-decoration: none;
  color: var(--el-color-primary);
}

.warn-text {
  color: var(--el-color-warning-dark-2);
}

.captcha-dialog-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
  min-height: 80px;
}

.captcha-meta {
  display: flex;
  justify-content: space-between;
  font-size: 12.5px;
}

.captcha-img-box {
  text-align: center;
  padding: 10px 12px;
  border-radius: 8px;
  background: #ffffff;
  color: #475569;
  border: 1px solid var(--hm-border);
}

.captcha-img-box .hm-muted {
  color: #475569;
}

.captcha-img {
  max-width: 100%;
  max-height: 120px;
  border-radius: 6px;
}

.captcha-label {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--hm-text);
}

.captcha-hint {
  margin: -6px 0 0;
  font-size: 12.5px;
}

.captcha-err {
  margin-top: 4px;
}

.captcha-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
}

.captcha-footer-left,
.captcha-footer-right {
  display: flex;
  align-items: center;
  gap: 8px;
}
</style>
