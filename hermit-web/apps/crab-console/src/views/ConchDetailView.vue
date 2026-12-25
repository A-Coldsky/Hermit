<script setup lang="ts">
import { CircleCheck, Clock, Delete, Document, Download, Picture, Refresh, Upload, User } from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import PageHeader from '@shared/components/PageHeader.vue'
import ConchAvatar from '@shared/components/ConchAvatar.vue'
import KindBadge from '@shared/components/KindBadge.vue'
import MarkdownView from '@shared/components/MarkdownView.vue'
import TimeText from '@shared/components/TimeText.vue'
import { ICON_ACCEPT, crabConchIconPath as conchIconPath, validateIconFileClient } from '@shared/conch-icon'
import { ApiError } from '@shared/http'
import { notifyError } from '@shared/format'
import {
  api,
  type Account,
  type ConfigValue,
  type ConchDetail,
  type DebugState,
  type LocalConchHistoryEntry,
} from '../api'
import AccountsPanel from '../components/AccountsPanel.vue'
import CapabilityToggles from '../components/CapabilityToggles.vue'
import ConfigPanel from '../components/ConfigPanel.vue'
import DeveloperPanel from '../components/DeveloperPanel.vue'
import ShellSwapLoader from '../components/ShellSwapLoader.vue'
import VersionHistoryPanel from '../components/VersionHistoryPanel.vue'
import { refreshPending } from '../status'
import { reefConnectedSeq } from '../reef-guide'
import { unsubscribeAuthenticatorMessage, unsubscribeMessage } from '../copy'
import { canRollback, previousBlockedNote } from '../previous'
import { repairConch, updateConch } from '../update'
import { disabledReasonOnly } from '../disabled'
import { notifySameSite } from '../same-site'

const props = defineProps<{ conch: string }>()
const route = useRoute()
const router = useRouter()

type DetailTab = 'capabilities' | 'accounts' | 'config' | 'versions' | 'developer'

const tab = ref<DetailTab>('capabilities')
/** 详情和账号都到齐之后才把标签写进地址，避免先写上「能力」再被待处理账号改掉。 */
const tabsReady = ref(false)

const loading = ref(true)
const missing = ref(false)
const detail = ref<ConchDetail | null>(null)
const accounts = ref<Account[]>([])
const accountsPanelRef = ref<{ runHealthCheck: (account: Account) => Promise<void> } | null>(null)
const healthChecking = ref(false)
const config = ref<Record<string, ConfigValue>>({})
const partsFailed = ref(false)
const localHistory = ref<LocalConchHistoryEntry[]>([])
const historyLoading = ref(false)
const historyError = ref<string | null>(null)
const restoringId = ref<string | null>(null)
const iconInputRef = ref<HTMLInputElement | null>(null)
const iconBusy = ref(false)
const readmeState = reactive({ loading: false, failed: false, expanded: false, markdown: '' })

const canRunHealthCheck = computed(
  () =>
    !!detail.value &&
    !detail.value.isAuthenticator &&
    detail.value.driver !== 'mcp' &&
    !detail.value.ruleDisabled &&
    !detail.value.switchedOff &&
    !detail.value.repairRequired &&
    (detail.value.healthChecks?.length ?? 0) > 0 &&
    typeof api.healthCheck === 'function',
)

async function runDefaultHealthCheck() {
  if (!canRunHealthCheck.value || healthChecking.value) return
  if (!accounts.value.length) {
    tab.value = 'accounts'
    ElMessage.info('请先新建账号并配置凭证，再运行健康检查')
    return
  }
  const target = accounts.value.find((a) => a.default) ?? (accounts.value.length === 1 ? accounts.value[0] : null)
  if (!target) {
    tab.value = 'accounts'
    ElMessage.info('请在下方账号列表选择要检查的账号')
    return
  }
  healthChecking.value = true
  try {
    await accountsPanelRef.value?.runHealthCheck(target)
  } finally {
    healthChecking.value = false
  }
}

const missingConfig = computed(() => Object.entries(config.value).filter(([, f]) => f.missing).map(([name]) => name))
const incompleteAccounts = computed(() =>
  detail.value?.authUse
    ? []
    : accounts.value.filter((a) => a.needsConfiguration && !a.credentialsUnreadable).map((a) => a.name),
)
const unreadableAccounts = computed(() => accounts.value.filter((a) => a.credentialsUnreadable).map((a) => a.name))
const pausedAccounts = computed(() => accounts.value.filter((a) => a.loginPaused))
/** 业务包里还没绑到授权器账号的账号。 */
const unboundAccounts = computed(() => (detail.value?.authUse ? accounts.value.filter((a) => !a.authBinding) : []))
/** 业务包里已绑定授权器账号、但授权器侧尚未就绪的账号。 */
const unreadyBoundAccounts = computed(() =>
  detail.value?.authUse ? accounts.value.filter((a) => a.authBinding && a.authBinding.ready === false) : [],
)
const pausedBoundAccounts = computed(() =>
  detail.value?.authUse ? accounts.value.filter((a) => a.authBinding?.loginPaused) : [],
)
const needsAccount = computed(() => accounts.value.length === 0)
const disabledReason = computed(() => disabledReasonOnly(detail.value?.message))
const rollbackable = computed(() => (detail.value ? canRollback(detail.value) : false))
const previousNote = computed(() => (detail.value ? previousBlockedNote(detail.value) : null))
const ready = computed(
  () =>
    !missingConfig.value.length &&
    !incompleteAccounts.value.length &&
    !unreadableAccounts.value.length &&
    !pausedAccounts.value.length &&
    !pausedBoundAccounts.value.length &&
    !needsAccount.value &&
    !unboundAccounts.value.length &&
    !unreadyBoundAccounts.value.length &&
    (!detail.value?.authUse || detail.value.authUse.installed),
)

/** 互相顶掉登录的包按原因分开：同网站的，和经同一个认证地址登录的。 */
const sameSiteContending = computed(() =>
  (detail.value?.contendingWith ?? []).filter((name) => detail.value?.sameSite?.includes(name)),
)
const sameAuthContending = computed(() =>
  (detail.value?.contendingWith ?? []).filter((name) => detail.value?.sameAuth?.includes(name)),
)
const sameAuthTitle = computed(() => {
  if (sameAuthContending.value.length) return '可能在和经同一个认证地址登录的规则包互相顶掉登录'
  // 门户或认证中心自己的包：它没有认证地址，是别的包登录时要访问它的网站。
  return detail.value?.authOrigins?.length ? '登录时还会访问认证地址' : '本机有规则包经这个网站登录'
})
const mcp = computed(() => detail.value?.driver === 'mcp')
const capabilityCount = computed(() => detail.value?.capabilities.length ?? 0)
const capabilityLabel = computed(() => `${mcp.value ? '工具' : '能力'}（${capabilityCount.value}）`)

/**
 * 账号标签上的红点，也是「没有指定标签时改开账号」的条件：
 * 声明了必填凭证但还没填（一个账号都没有也算）、有账号在等验证码，或自动登录已暂停。
 * 凭证解不开不算「尚未填写」。账号或配置没加载出来时不猜。
 */
const accountAttention = computed(() => {
  const current = detail.value
  if (!current || partsFailed.value || current.repairRequired) return false
  if (accounts.value.some((account) => account.loginPaused || account.loginInputRequired)) return true
  if (current.authUse) {
    if (!current.authUse.installed || accounts.value.length === 0) return true
    return accounts.value.some(
      (account) =>
        !account.authBinding ||
        account.authBinding.ready === false ||
        account.authBinding.loginPaused ||
        account.authBinding.loginInputRequired,
    )
  }
  const required = new Set(current.credentials.filter((field) => field.required).map((field) => field.name))
  if (required.size === 0) return false
  if (accounts.value.length === 0) return true
  return accounts.value.some((account) => {
    if (account.credentialsUnreadable) return false
    if (account.needsConfiguration) return true
    return (account.missingFields ?? []).some((name) => required.has(name))
  })
})

function tabChoices(): DetailTab[] {
  if (detail.value?.isAuthenticator) return ['accounts', 'config', 'versions']
  const names: DetailTab[] = ['capabilities', 'accounts', 'config', 'versions']
  if (detail.value?.source === 'LOCAL') names.push('developer')
  return names
}

function fallbackTab(): DetailTab {
  if (detail.value?.isAuthenticator) return 'accounts'
  return accountAttention.value ? 'accounts' : 'capabilities'
}

function resolvedTab(): DetailTab {
  const raw = route.query.tab
  const requested = typeof raw === 'string' ? raw : ''
  return tabChoices().includes(requested as DetailTab) ? (requested as DetailTab) : fallbackTab()
}

let unmounted = false
let loadSeq = 0
onBeforeUnmount(() => {
  unmounted = true
})

watch(tab, (value) => {
  if (unmounted || !tabsReady.value || route.query.tab === value) return
  void router.replace({ query: { ...route.query, tab: value } })
})

watch(
  () => route.query.tab,
  () => {
    if (!tabsReady.value || !detail.value || detail.value.repairRequired) return
    const next = resolvedTab()
    if (tab.value !== next) tab.value = next
  },
)

function settleTabs() {
  if (unmounted || !detail.value || detail.value.repairRequired) return
  const next = resolvedTab()
  tabsReady.value = true
  if (tab.value !== next) tab.value = next
  else if (route.query.tab !== next) void router.replace({ query: { ...route.query, tab: next } })
}

function historyStamp(entry: LocalConchHistoryEntry): string {
  const prefix = /^(\d{17})/.exec(entry.id)
  if (prefix) return prefix[1]
  return entry.savedAt ?? ''
}

function sortHistory(rows: LocalConchHistoryEntry[]): LocalConchHistoryEntry[] {
  return [...rows].sort((a, b) => historyStamp(b).localeCompare(historyStamp(a)) || a.id.localeCompare(b.id))
}

async function loadLocalHistory(target: string, seq: number) {
  if (typeof api.localConchHistory !== 'function') {
    localHistory.value = []
    historyError.value = null
    historyLoading.value = false
    return
  }
  historyLoading.value = true
  historyError.value = null
  try {
    const body = await api.localConchHistory(target)
    if (unmounted || seq !== loadSeq) return
    localHistory.value = sortHistory(Array.isArray(body?.history) ? body.history : [])
  } catch (error) {
    if (unmounted || seq !== loadSeq) return
    localHistory.value = []
    historyError.value = error instanceof Error ? error.message : '历史版本没有载入'
  } finally {
    if (!unmounted && seq === loadSeq) historyLoading.value = false
  }
}

async function restoreLocalHistory(entry: LocalConchHistoryEntry) {
  const target = props.conch
  try {
    await ElMessageBox.confirm(
      `回退 ${target} 到 v${entry.version}。回退前会先备份当前版本。地址变化时会清空登录会话。要回退吗？`,
      `回退 ${target}`,
      { confirmButtonText: '回退', cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  }
  restoringId.value = entry.id
  try {
    const done = await api.restoreLocalConch(target, entry.id)
    ElMessage.success(`已回退 ${target} 到 v${entry.version}`)
    notifySameSite(target, done)
    if (!unmounted && props.conch === target) await load()
  } catch (error) {
    notifyError(error)
  } finally {
    if (restoringId.value === entry.id) restoringId.value = null
  }
}

function blockReason(account: Account): string | null {
  if (detail.value?.authUse) {
    if (!account.authBinding) return '还没有绑定授权器账号'
    if (account.authBinding.problem) return account.authBinding.problem
    if (account.authBinding.loginPaused) return '绑定的授权器账号已暂停自动登录'
    if (account.loginPaused) return '已暂停换票登录'
    return null
  }
  if (account.credentialsUnreadable) return '凭证无法解密'
  if (account.needsConfiguration) return '缺少凭证'
  if (account.loginPaused) return '已暂停自动登录'
  return null
}

const defaultAccount = computed(() => accounts.value.find((a) => a.default) ?? null)

/** 停用包不在调用路径上，账号是否齐全都不能调用，横幅要先说这一点。 */
const RULE_DISABLED_BANNER = '这版已停用，所有账号暂时都不能调用'

/** 整包停用时账号的状态只说明启用之后的事，不能读成现在可以调用。 */
const SWITCHED_OFF_BANNER = '规则包已停用。重新启用前，下面这些账号和配置还需要处理'

const bannerTitle = computed(() => {
  if (detail.value?.ruleDisabled) return RULE_DISABLED_BANNER
  if (detail.value?.switchedOff) return SWITCHED_OFF_BANNER
  if (detail.value?.isAuthenticator) {
    if (missingConfig.value.length) return '缺少必填配置，绑到它的业务包暂时无法登录'
    if (needsAccount.value) return '还没有账号，先新建账号并填好凭证后再给业务包绑定'
    return '部分授权器账号需要处理，绑到它的业务包可能无法登录'
  }
  if (missingConfig.value.length) return '缺少必填配置，调用会返回「待配置」'
  if (needsAccount.value) return '还没有账号，调用会返回「待配置」'
  if (detail.value?.authUse && !detail.value.authUse.installed) return '本机没有授权器，调用会返回「待配置」'
  const account = defaultAccount.value
  if (account && unboundAccounts.value.some((a) => a.name === account.name)) {
    return `默认账号 ${account.name} 还没有绑定授权器账号，调用会返回「待配置」`
  }
  const reason = account && blockReason(account)
  if (account && reason) return `默认账号 ${account.name} ${reason}，不带 X-Hermit-Account 的调用会失败`
  return '默认账号可以调用，部分账号需要处理'
})

async function fetchParts(conch: string = props.conch): Promise<[Account[], Record<string, ConfigValue>]> {
  const [a, c] = await Promise.all([api.accounts(conch), api.config(conch)])
  return [a.accounts, c.fields]
}

async function reloadParts() {
  const seq = loadSeq
  const target = props.conch
  try {
    const [nextAccounts, nextConfig] = await fetchParts(target)
    if (unmounted || seq !== loadSeq) return
    accounts.value = nextAccounts
    config.value = nextConfig
    partsFailed.value = false
    void refreshPending()
  } catch (error) {
    if (unmounted || seq !== loadSeq) return
    partsFailed.value = true
    notifyError(error)
  }
}

/** 改完配置后连带刷新详情，让 site / sameSite / authOrigins / sameAuth / contendingWith 立即更新且不切走当前标签。 */
async function reloadDetailAndParts() {
  const seq = loadSeq
  const target = props.conch
  const [detailResult, partsResult] = await Promise.allSettled([api.conch(target), fetchParts(target)])
  if (unmounted || seq !== loadSeq) return
  if (detailResult.status === 'fulfilled') {
    detail.value = detailResult.value
  } else {
    notifyError(detailResult.reason)
  }
  if (partsResult.status === 'fulfilled') {
    const [nextAccounts, nextConfig] = partsResult.value
    accounts.value = nextAccounts
    config.value = nextConfig
    partsFailed.value = false
    void refreshPending()
  } else {
    partsFailed.value = true
    if (detailResult.status === 'fulfilled') {
      notifyError(partsResult.reason)
    }
  }
}

async function loadConchReadme(target: string, source: 'LOCAL' | 'REEF', sha: string | null | undefined, seq: number) {
  if (!sha || source === 'LOCAL') {
    readmeState.markdown = ''
    readmeState.failed = false
    readmeState.loading = false
    return
  }
  readmeState.loading = true
  readmeState.failed = false
  try {
    const res = await api.conchReadme(target, source)
    if (unmounted || seq !== loadSeq) return
    readmeState.markdown = res.markdown ?? ''
  } catch {
    if (unmounted || seq !== loadSeq) return
    readmeState.markdown = ''
    readmeState.failed = true
    readmeState.expanded = true
  } finally {
    if (!unmounted && seq === loadSeq) {
      readmeState.loading = false
    }
  }
}

async function load() {
  const seq = ++loadSeq
  const target = props.conch
  loading.value = true
  missing.value = false
  let next: ConchDetail
  try {
    next = await api.conch(target)
  } catch (error) {
    if (unmounted || seq !== loadSeq) return
    detail.value = null
    readmeState.markdown = ''
    readmeState.failed = false
    readmeState.loading = false
    localHistory.value = []
    historyError.value = null
    if (error instanceof ApiError && error.status === 404) {
      missing.value = true
    } else {
      notifyError(error)
    }
    loading.value = false
    return
  }
  if (unmounted || seq !== loadSeq) return
  if (next.repairRequired) {
    accounts.value = []
    config.value = {}
    partsFailed.value = false
    localHistory.value = []
    historyError.value = null
    detail.value = next
    void loadConchReadme(target, next.source, next.readmeSha256, seq)
    loading.value = false
    return
  }
  void loadConchReadme(target, next.source, next.readmeSha256, seq)
  if (next.source === 'LOCAL' || (!next.isAuthenticator && next.capabilities.length > 0)) {
    void loadDebug(seq)
  } else {
    debug.value = { enabled: false, expiresAt: null }
  }
  if (next.source === 'LOCAL') {
    void loadLocalHistory(target, seq)
  } else {
    localHistory.value = []
    historyError.value = null
    historyLoading.value = false
  }
  try {
    const [nextAccounts, nextConfig] = await fetchParts(target)
    if (unmounted || seq !== loadSeq) return
    accounts.value = nextAccounts
    config.value = nextConfig
    partsFailed.value = false
    void refreshPending()
  } catch (error) {
    if (unmounted || seq !== loadSeq) return
    partsFailed.value = true
    notifyError(error)
  }
  detail.value = next
  settleTabs()
  loading.value = false
}

const local = computed(() => detail.value?.source === 'LOCAL')
const debug = ref<DebugState>({ enabled: false, expiresAt: null })
const working = ref(false)
/** 更新确认之后、安装进行中显示换壳动画。 */
const swap = ref<string | null>(null)

async function loadDebug(seq = loadSeq) {
  if (typeof api.debug !== 'function') {
    debug.value = { enabled: false, expiresAt: null }
    return
  }
  try {
    const next = await api.debug()
    if (unmounted || seq !== loadSeq) return
    debug.value = next ?? { enabled: false, expiresAt: null }
  } catch {
    if (unmounted || seq !== loadSeq) return
    debug.value = { enabled: false, expiresAt: null }
  }
}

async function exportYaml() {
  if (!detail.value) return
  working.value = true
  try {
    const text = await api.exportLocalConch(props.conch)
    const url = URL.createObjectURL(new Blob([text], { type: 'application/yaml' }))
    const link = document.createElement('a')
    link.href = url
    const version = detail.value.version
    link.download = version ? `${props.conch}-${version}.yaml` : `${props.conch}.yaml`
    link.click()
    URL.revokeObjectURL(url)
  } catch (error) {
    notifyError(error)
  } finally {
    working.value = false
  }
}

async function confirmThen(message: string, title: string, confirm: string): Promise<boolean> {
  try {
    await ElMessageBox.confirm(message, title, {
      confirmButtonText: confirm,
      cancelButtonText: '保留',
      type: 'warning',
      confirmButtonType: 'danger',
    })
    return true
  } catch {
    return false
  }
}

async function removeLocal() {
  const ok = await confirmThen(
    `删除后 ${props.conch} 将移入回收站（3 天内可在「规则包与账号 → 回收站」随时恢复），期间调用会失败。账号、凭证和配置会保留。`,
    `删除本地规则包 ${props.conch}`,
    '移入回收站',
  )
  if (!ok) return
  working.value = true
  try {
    await api.deleteLocalConch(props.conch)
    ElMessage.success(`已将本地规则包 ${props.conch} 移入回收站（3 天内可恢复）`)
    void refreshPending()
    void router.push('/conches')
  } catch (error) {
    notifyError(error)
  } finally {
    working.value = false
  }
}

async function repair() {
  if (!detail.value?.repairRequired) return
  working.value = true
  try {
    if (await repairConch(props.conch, detail.value.repairReason ?? null)) {
      void refreshPending()
      await load()
    }
  } finally {
    working.value = false
  }
}

async function setEnabled(enabled: boolean) {
  if (!enabled) {
    try {
      await ElMessageBox.confirm(
        '停用后这个规则包的所有能力都不能调用，也不出现在 MCP 工具列表和 OpenAPI 里。账号、凭证和配置保持不变，可以随时重新启用。正在执行的调用不会被打断。',
        `停用 ${props.conch}`,
        { confirmButtonText: '停用', cancelButtonText: '取消', type: 'warning' },
      )
    } catch {
      return
    }
  }
  working.value = true
  try {
    const done = await api.setConchEnabled(props.conch, enabled)
    ElMessage.success(enabled ? '已启用规则包' : '已停用规则包')
    if (enabled) notifySameSite(props.conch, done)
    await load()
  } catch (error) {
    notifyError(error)
  } finally {
    working.value = false
  }
}

const twoSources = computed(() => !!detail.value?.localVersion && !!detail.value?.reefVersion)

/** 切到正式包/本地包的确认框。复制会覆盖目标来源已有的值，所以默认不勾选。 */
const toReef = reactive({ open: false, copy: false })
const toLocal = reactive({ open: false, copy: false })
const submitDialog = reactive({
  open: false,
  note: '',
  readme: '',
  readmeMode: 'write' as 'write' | 'preview',
  submitting: false,
})

function switchSource(target: 'LOCAL' | 'REEF') {
  if (target === 'REEF') {
    Object.assign(toReef, { open: true, copy: false })
    return
  }
  Object.assign(toLocal, { open: true, copy: false })
}

async function confirmToReef() {
  toReef.open = false
  await applySource('REEF', toReef.copy)
}

async function confirmToLocal() {
  toLocal.open = false
  await applySource('LOCAL', toLocal.copy)
}

async function applySource(target: 'LOCAL' | 'REEF', copy: boolean) {
  working.value = true
  try {
    const done = await api.setConchSource(props.conch, target, copy)
    ElMessage.success(
      target === 'LOCAL'
        ? done.copied
          ? `已切到本地包，复制了 ${done.copiedAccounts} 个账号、${done.copiedConfigKeys} 项配置`
          : '已切到本地包，没有复制凭证和配置'
        : done.copied
          ? `已切到正式包，复制了 ${done.copiedAccounts} 个账号、${done.copiedConfigKeys} 项配置`
          : '已切到正式包，没有复制凭证和配置',
    )
    notifySameSite(props.conch, done)
    void refreshPending()
    await load()
  } catch (error) {
    notifyError(error)
  } finally {
    working.value = false
  }
}

function openSubmitToReef() {
  Object.assign(submitDialog, { open: true, note: '', readme: '', readmeMode: 'write', submitting: false })
}

async function confirmSubmitToReef() {
  submitDialog.submitting = true
  try {
    const res = submitDialog.readme.trim()
      ? await api.submitLocalConch(props.conch, submitDialog.note, submitDialog.readme)
      : await api.submitLocalConch(props.conch, submitDialog.note)
    submitDialog.open = false
    const warn = res.warnings?.length ? `（提示：${res.warnings.join('；')}）` : ''
    ElMessage.success(`已提交 ${res.conch} v${res.version} 到 Reef 待审批队列${warn}`)
  } catch (error) {
    notifyError(error)
  } finally {
    submitDialog.submitting = false
  }
}

async function rollback() {
  if (!detail.value || !canRollback(detail.value)) return
  try {
    await ElMessageBox.confirm(
      `退回 v${detail.value.previousVersion}。当前版本会留作下一次可退回的版本。`,
      `退回 ${props.conch}`,
      { confirmButtonText: '退回', cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  }
  working.value = true
  try {
    await api.rollback(props.conch)
    ElMessage.success(`已退回 v${detail.value.previousVersion}`)
    void refreshPending()
    await load()
  } catch (error) {
    notifyError(error)
  } finally {
    working.value = false
  }
}

async function update() {
  if (!detail.value) return
  working.value = true
  try {
    const switched = await updateConch(
      {
        conch: props.conch,
        installedVersion: detail.value.version,
        latestVersion: detail.value.latestVersion,
        newRequiredCredentials: detail.value.newRequiredCredentials,
      },
      () => (swap.value = '正在换上新壳…'),
    )
    if (switched) {
      void refreshPending()
      await load()
    }
  } finally {
    swap.value = null
    working.value = false
  }
}

/** 绑在这个正式授权器上的业务包账号，形如 `corp_oa/default`。 */
async function boundAccounts(): Promise<string[]> {
  try {
    const found = (await api.authenticators()).authenticators.find((a) => a.conch === props.conch && a.source !== 'LOCAL')
    return (found?.accounts ?? []).flatMap((a) => a.consumers.map((c) => `${c.conch}/${c.account}`))
  } catch {
    return []
  }
}

async function unsubscribe() {
  const ok = await confirmThen(
    detail.value?.isAuthenticator
      ? unsubscribeAuthenticatorMessage(props.conch, await boundAccounts())
      : unsubscribeMessage(props.conch),
    `取消订阅 ${detail.value?.title || props.conch}`,
    '取消订阅',
  )
  if (!ok) return
  working.value = true
  try {
    await api.unsubscribe(props.conch)
    ElMessage.success(`已取消订阅 ${props.conch}`)
    void refreshPending()
    void router.push('/catalog')
  } catch (error) {
    notifyError(error)
  } finally {
    working.value = false
  }
}

function triggerLocalIconUpload() {
  iconInputRef.value?.click()
}

async function onLocalIconSelected(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file) return
  const problem = validateIconFileClient(file)
  if (problem) {
    ElMessage.warning(problem)
    return
  }
  iconBusy.value = true
  try {
    const saved = await api.uploadLocalConchIcon(props.conch, file)
    if (detail.value) {
      detail.value = { ...detail.value, iconSha256: saved.iconSha256 }
    }
    ElMessage.success('本地规则包图标已更新；提交到 Reef 审批时将一并附带')
  } catch (error) {
    notifyError(error)
  } finally {
    iconBusy.value = false
  }
}

async function removeLocalIcon() {
  if (!detail.value?.iconSha256) return
  try {
    await ElMessageBox.confirm('确认移除本地自定义图标并恢复为默认字母头像？', '恢复默认图标', {
      confirmButtonText: '移除图标',
      cancelButtonText: '取消',
      type: 'warning',
    })
  } catch {
    return
  }
  iconBusy.value = true
  try {
    await api.deleteLocalConchIcon(props.conch)
    if (detail.value) {
      detail.value = { ...detail.value, iconSha256: null }
    }
    ElMessage.success('已恢复默认字母图标')
  } catch (error) {
    notifyError(error)
  } finally {
    iconBusy.value = false
  }
}

watch(
  () => props.conch,
  () => {
    tabsReady.value = false
    tab.value = 'capabilities'
    detail.value = null
    accounts.value = []
    config.value = {}
    partsFailed.value = false
    readmeState.markdown = ''
    readmeState.failed = false
    readmeState.loading = false
    localHistory.value = []
    historyError.value = null
    historyLoading.value = false
    restoringId.value = null
    toReef.open = false
    toLocal.open = false
    submitDialog.open = false
    void load()
  },
  { immediate: true },
)

watch(reefConnectedSeq, () => {
  if (!unmounted && !working.value) {
    void load()
  }
})
</script>

<template>
  <div v-loading="loading" class="detail">
    <PageHeader :title="detail?.title || conch" :description="detail?.description ?? undefined">
      <template #crumbs>
        <router-link to="/conches">规则包与账号</router-link>
        <span class="hm-muted"> / {{ conch }}</span>
      </template>
      <template #icon>
        <ConchAvatar
          :name="conch"
          :title="detail?.title"
          :size="48"
          :icon-path="conchIconPath(conch, detail?.source)"
          :icon-hash="detail?.iconSha256"
        />
      </template>
      <template #badge>
        <KindBadge v-if="detail" :kind="detail.isAuthenticator ? 'auth' : detail.driver ?? 'http'" large />
        <el-tag v-if="detail?.version && !detail.repairRequired" type="info" effect="light" round class="mono">v{{ detail.version }}</el-tag>
        <el-tag
          v-if="detail && !detail.repairRequired && !partsFailed && ready && !detail.ruleDisabled"
          type="success"
          effect="light"
          round
          data-test="ready"
        >配置完整</el-tag>
        <span v-if="detail?.updatedAt && !detail.repairRequired" class="hm-muted header-updated" data-test="detail-updated-at">
          <el-icon><Clock /></el-icon>
          <span>更新于 <TimeText :value="detail.updatedAt" /></span>
        </span>
        <span v-if="detail?.owner" class="hm-muted header-updated" data-test="detail-owner">
          <el-icon><User /></el-icon>
          <span>负责人 {{ detail.owner }}</span>
        </span>
        <el-tag v-if="local" type="info" effect="plain" round>本地</el-tag>
        <el-tag v-if="detail?.officialOffline" type="info" effect="plain" round data-test="official-offline-tag">已离线（不上报）</el-tag>
        <el-tag v-if="detail?.ruleDisabled" type="danger" effect="plain" round>已停用</el-tag>
        <el-tag v-if="detail?.switchedOff" type="danger" effect="plain" round data-test="switched-off-tag">本机已停用</el-tag>
        <el-tag v-if="detail?.reefDisabled" type="warning" effect="plain" round>Reef 已停用</el-tag>
        <el-tag v-if="detail?.updateAvailable" type="warning" effect="plain" round class="mono">有新版本 v{{ detail.latestVersion }}</el-tag>
      </template>
      <input
        ref="iconInputRef"
        type="file"
        :accept="ICON_ACCEPT"
        style="display: none"
        data-test="local-icon-input"
        @change="onLocalIconSelected"
      />
      <el-button :icon="Refresh" @click="load">刷新</el-button>
      <el-button
        v-if="canRunHealthCheck"
        type="primary"
        plain
        :icon="CircleCheck"
        :loading="healthChecking"
        :disabled="working"
        data-test="conch-health-check-btn"
        @click="runDefaultHealthCheck"
      >健康检查</el-button>
      <template v-if="detail && detail.switchedOff !== undefined">
        <el-button v-if="detail.switchedOff" type="primary" :disabled="working" data-test="conch-enable" @click="setEnabled(true)">启用规则包</el-button>
        <el-button v-else type="warning" plain :disabled="working" data-test="conch-disable" @click="setEnabled(false)">停用规则包</el-button>
      </template>
      <template v-if="local">
        <el-button
          :icon="Picture"
          :loading="iconBusy"
          :disabled="working"
          data-test="upload-local-icon-btn"
          @click="triggerLocalIconUpload"
        >{{ detail?.iconSha256 ? '更换图标' : '上传图标' }}</el-button>
        <el-button
          v-if="detail?.iconSha256"
          plain
          :icon="Delete"
          :loading="iconBusy"
          :disabled="working"
          data-test="delete-local-icon-btn"
          @click="removeLocalIcon"
        >恢复默认图标</el-button>
        <el-button
          v-if="detail && !detail.ruleDisabled && detail.reefConnected"
          type="primary"
          plain
          :icon="Upload"
          :disabled="working"
          data-test="submit-to-reef"
          @click="openSubmitToReef"
        >提交到 Reef 审批</el-button>
        <el-button :icon="Download" :loading="working" @click="exportYaml">导出 YAML</el-button>
        <el-button type="danger" plain :icon="Delete" :disabled="working" @click="removeLocal">删除</el-button>
      </template>
      <el-button v-else-if="detail" type="danger" plain :disabled="working" @click="unsubscribe">取消订阅</el-button>
    </PageHeader>

    <el-result v-if="missing" icon="warning" title="规则包未安装" :sub-title="`本机没有名为 ${conch} 的规则包`">
      <template #extra>
        <el-button type="primary" @click="router.push('/conches')">返回列表</el-button>
      </template>
    </el-result>

    <template v-else-if="detail?.repairRequired">
      <el-alert
        type="error"
        show-icon
        :closable="false"
        :title="detail.message || ''"
        data-test="repair-message"
      >
        <template #default>
          <el-button type="primary" class="update-btn" :loading="working" data-test="repair" @click="repair">修复</el-button>
        </template>
      </el-alert>
    </template>

    <template v-else-if="detail">
      <el-alert
        v-if="detail.officialOffline"
        type="info"
        show-icon
        :closable="false"
        title="该正式规则包当前处于离线模式"
        data-test="official-offline-alert"
      >
        <template #default>
          本机已安装版本已通过原 Reef 签名校验，仍可正常调用；因当前未连接原 Reef<template v-if="detail.sourceReefLabel">（{{ detail.sourceReefLabel }}）</template>，同步更新与 Tide 上报已暂停。
          <router-link to="/settings/reef">前往「系统设置 → 连接 Reef」</router-link>
        </template>
      </el-alert>
      <el-alert
        v-if="detail.ruleDisabled"
        type="error"
        show-icon
        :closable="false"
        title="已停用。这版规则暂时不能调用。"
        data-test="rule-disabled"
      >
        <template #default>
          <div v-if="disabledReason">{{ disabledReason }}</div>
          <div v-if="detail.fixHint" data-test="fix-hint">{{ detail.fixHint }}</div>
          <div v-if="previousNote" data-test="previous-note">{{ previousNote }}</div>
          <el-button
            v-if="rollbackable"
            class="update-btn neutral"
            data-test="rollback"
            :loading="working"
            @click="rollback"
          >退回 v{{ detail.previousVersion }}</el-button>
        </template>
      </el-alert>
      <el-alert
        v-if="twoSources"
        type="info"
        show-icon
        :closable="false"
        :title="local ? '本机有同名的正式包，当前生效的是本地包' : '本机有同名的本地包，当前生效的是正式包'"
        data-test="two-sources"
      >
        <template #default>
          本地包 v{{ detail.localVersion }}，正式包 v{{ detail.reefVersion }}。两份都留在本机，同一时刻只有一份被调用；账号、凭证和配置各自保存。
          <el-button
            v-if="local"
            link
            type="primary"
            :disabled="working"
            data-test="source-to-reef"
            @click="switchSource('REEF')"
          >切到正式包</el-button>
          <el-button
            v-else
            link
            type="primary"
            :disabled="working"
            data-test="source-to-local"
            @click="switchSource('LOCAL')"
          >切到本地包</el-button>
        </template>
      </el-alert>
      <el-alert
        v-if="detail.authUse"
        :type="detail.authUse.installed ? 'info' : 'warning'"
        show-icon
        :closable="false"
        :title="detail.authUse.installed ? '登录由授权器提供' : '缺少授权器'"
        data-test="auth-use-note"
      >
        <template #default>
          <template v-if="detail.authUse.installed">
            使用授权器
            <router-link :to="`/conches/${encodeURIComponent(detail.authUse.conch)}`">{{ detail.authUse.conch }}</router-link>
            （{{ detail.authUse.version }}，{{ detail.authUse.source === 'LOCAL' ? '本地包' : '正式包' }}）登录，在「账号」页绑定后即可调用。
          </template>
          <template v-else>
            需要授权器 <span class="mono">{{ detail.authUse.conch }}</span><template v-if="detail.authUse.minVersion">（≥ {{ detail.authUse.minVersion }}）</template>，安装前暂无法调用。
          </template>
        </template>
      </el-alert>
      <el-alert
        v-if="detail.sameSite?.length"
        :type="sameSiteContending.length ? 'warning' : 'info'"
        show-icon
        :closable="false"
        :title="sameSiteContending.length ? '可能在和同网站的规则包互相顶掉登录' : '本机还有规则包访问同一个网站'"
        data-test="same-site"
      >
        <template #default>
          <template v-for="(name, index) in detail.sameSite" :key="name">
            <template v-if="index > 0">、</template>
            <router-link :to="`/conches/${encodeURIComponent(name)}`" data-test="same-site-link">{{ name }}</router-link>
          </template>
          也访问 {{ detail.site }}。
          <template v-if="sameSiteContending.length">
            最近与 {{ sameSiteContending.join('、') }} 交替互顶登录；同一人账号可在<router-link to="/identities" data-test="identity-link">授权与身份</router-link>绑定共用 Cookie，否则请使用不同网站账号。
          </template>
          <template v-else>
            未绑定账号各自登录，单会话站点可能互相顶掉；同一人账号可在<router-link to="/identities" data-test="identity-link">授权与身份</router-link>绑定共用 Cookie。
          </template>
        </template>
      </el-alert>
      <el-alert
        v-if="detail.authOrigins?.length || detail.sameAuth?.length"
        :type="sameAuthContending.length ? 'warning' : 'info'"
        show-icon
        :closable="false"
        :title="sameAuthTitle"
        data-test="same-auth"
      >
        <template #default>
          <template v-if="detail.authOrigins?.length">
            登录时会访问 {{ detail.authOrigins.join('、') }}（账号密码会提交到那里）；能力步骤仅访问 {{ detail.site || '配置的站点地址' }}。
          </template>
          <template v-if="detail.sameAuth?.length">
            本机
            <template v-for="(name, index) in detail.sameAuth" :key="name">
              <template v-if="index > 0">、</template>
              <router-link :to="`/conches/${encodeURIComponent(name)}`" data-test="same-auth-link">{{ name }}</router-link>
            </template>
            <template v-if="detail.authOrigins?.length">也经同一认证地址登录。</template>
            <template v-else>登录时也访问 {{ detail.site || '此站点' }}（门户/认证中心）。</template>
            <template v-if="sameAuthContending.length">
              最近与 {{ sameAuthContending.join('、') }} 交替互顶登录；同一人账号可在<router-link to="/identities" data-test="identity-link">授权与身份</router-link>绑定共用 Cookie，否则可改用不同账号。
            </template>
            <template v-else>
              同一人账号可在<router-link to="/identities" data-test="identity-link">授权与身份</router-link>绑定共用 Cookie。
            </template>
          </template>
        </template>
      </el-alert>
      <el-alert
        v-if="detail.switchedOff"
        type="error"
        show-icon
        :closable="false"
        title="这个规则包已在本机停用"
        data-test="switched-off"
      >
        <template #default>
          所有能力都不能调用，也不出现在 MCP 和 OpenAPI 里；账号和配置保留，点「启用规则包」即可恢复。
        </template>
      </el-alert>
      <el-alert
        v-if="detail.reefDisabled"
        type="warning"
        show-icon
        :closable="false"
        title="Reef 已停用这个规则包"
        data-test="reef-disabled"
      >
        <template #default>
          本机 v{{ detail.version }} 仍可正常调用，但不能再更新。
          <template v-if="detail.reefDisabledAt">（<TimeText :value="detail.reefDisabledAt" /> 发现）</template>
        </template>
      </el-alert>
      <el-alert
        v-if="detail.updateAvailable"
        type="warning"
        show-icon
        :closable="false"
        :title="`Reef 有新版本 v${detail.latestVersion}，本机仍是 v${detail.version}`"
        data-test="update-available"
      >
        <template #default>
          <div v-if="detail.ruleDisabled">当前版本已停用，更新后才能继续调用。</div>
          <div v-else>当前版本仍可正常使用；更新后会自动保留上一版供「版本」页退回。</div>
          <div v-if="detail.newRequiredCredentials.length">
            新版本新增必填凭证：<span class="mono">{{ detail.newRequiredCredentials.join('、') }}</span>，请先在「账号」页填写后再更新。
          </div>
          <div class="update-row">
            <el-button type="primary" class="update-btn" :loading="working" @click="update">更新到 v{{ detail.latestVersion }}</el-button>
            <ShellSwapLoader v-if="swap" compact :label="swap" class="update-swap" data-test="version-swap" />
          </div>
        </template>
      </el-alert>
      <el-alert
        v-if="local"
        type="info"
        show-icon
        :closable="false"
        :title="detail.isAuthenticator ? '本地授权器：未经 Reef 签名，只在本机可用' : '本地规则包：未经 Reef 签名，只在本机可用'"
      >
        <template #default>
          <template v-if="detail.isAuthenticator">
            不会上报 Reef；已连接 Reef 时可点上方「提交到 Reef 审批」，或导出 YAML 上传。
          </template>
          <template v-else>
            <template v-if="!detail.switchedOff">全部权限的 Key 可以调用这个本地规则包。</template><template v-else>启用后全部权限的 Key 可以调用这个本地规则包。</template>范围里点名了它的 Key 也可调用；不会上报 Reef，已连接 Reef 时可直接「提交到 Reef 审批」。
          </template>
        </template>
      </el-alert>
      <el-alert v-if="partsFailed" type="error" show-icon :closable="false" title="账号或配置没有加载出来，下面的状态可能不完整">
        <template #default>
          <el-button size="small" @click="reloadParts">重新加载</el-button>
        </template>
      </el-alert>
      <el-alert
        v-else-if="!ready || detail.ruleDisabled"
        type="warning"
        show-icon
        :closable="false"
        :title="bannerTitle"
        data-test="setup-banner"
      >
        <template #default>
          <div v-if="needsAccount">先新建一个账号。</div>
          <div v-if="missingConfig.length">缺少必填配置：<span class="mono">{{ missingConfig.join('、') }}</span></div>
          <div v-if="unreadableAccounts.length">
            凭证无法解密，需全部重新填写：<span class="mono">{{ unreadableAccounts.join('、') }}</span>
          </div>
          <div v-if="unboundAccounts.length" data-test="unbound-accounts">
            账号还没有绑定授权器账号：<span class="mono">{{ unboundAccounts.map((a) => a.name).join('、') }}</span>
          </div>
          <div v-for="a in unreadyBoundAccounts" :key="`unready-${a.name}`" data-test="unready-bound-account">
            账号 <span class="mono">{{ a.name }}</span> 绑定的授权器暂不可用：{{ a.authBinding?.problem || '请前往授权器检查账号与配置' }}
          </div>
          <div v-for="a in pausedBoundAccounts" :key="`paused-bound-${a.name}`" data-test="paused-bound-account">
            账号 <span class="mono">{{ a.name }}</span> 绑定的授权器账号已暂停自动登录，请前往
            <router-link v-if="detail.authUse?.conch" :to="`/conches/${encodeURIComponent(detail.authUse.conch)}?tab=accounts`">授权器「账号」页签</router-link>
            <template v-else>授权器「账号」页签</template>填写凭证并点「测试登录」恢复。
          </div>
          <div v-if="incompleteAccounts.length">账号缺少凭证：<span class="mono">{{ incompleteAccounts.join('、') }}</span></div>
          <div v-for="a in pausedAccounts" :key="a.name">
            账号 <span class="mono">{{ a.name }}</span> 已暂停自动登录<template v-if="a.loginPauseReason">：{{ a.loginPauseReason }}</template>。{{ detail.authUse ? '核对授权器绑定后在下方账号列表点「测试登录」，换票成功即恢复。' : '重新填写凭证后在下方账号列表点「测试登录」，登录成功即恢复。' }}
          </div>
        </template>
      </el-alert>

      <div
        v-if="!local && detail.readmeSha256"
        v-loading="readmeState.loading"
        class="hm-card conch-readme-card"
        :class="{ collapsed: !readmeState.expanded }"
        data-test="conch-readme-card"
      >
        <div
          class="conch-readme-head"
          role="button"
          tabindex="0"
          :aria-expanded="readmeState.expanded"
          @click="readmeState.expanded = !readmeState.expanded"
          @keydown.enter.prevent="readmeState.expanded = !readmeState.expanded"
          @keydown.space.prevent="readmeState.expanded = !readmeState.expanded"
        >
          <div class="conch-readme-title">
            <el-icon><Document /></el-icon>
            <strong>使用说明</strong>
            <span class="hm-muted small">仅人工阅读</span>
          </div>
          <el-button link type="primary" size="small" data-test="toggle-conch-readme" @click.stop="readmeState.expanded = !readmeState.expanded">
            {{ readmeState.expanded ? '收起' : '展开查看' }}
          </el-button>
        </div>
        <div v-show="readmeState.expanded" class="conch-readme-body">
          <el-alert
            v-if="readmeState.failed"
            type="error"
            :closable="false"
            show-icon
            title="使用说明读取失败"
            data-test="conch-readme-failed"
          >
            <el-button
              size="small"
              :loading="readmeState.loading"
              @click="detail && loadConchReadme(conch, detail.source, detail.readmeSha256, loadSeq)"
            >重试</el-button>
          </el-alert>
          <MarkdownView v-else :markdown="readmeState.markdown" :empty-text="readmeState.loading ? '说明加载中…' : '暂无使用说明'" />
        </div>
      </div>

      <div class="tab-block">
        <el-tabs v-model="tab" class="tabs" :class="{ 'resident-open': tab === 'accounts' }" data-test="detail-tabs">
          <el-tab-pane v-if="!detail.isAuthenticator" :label="capabilityLabel" name="capabilities">
            <CapabilityToggles
              :conch="conch"
              :capabilities="detail.capabilities"
              :groups="detail.groups"
              :rule-disabled="detail.ruleDisabled === true"
              :dev-mode="debug.enabled"
              :source="detail.source"
              :version="detail.version"
              :empty-text="detail.ruleDisabled && detail.declarationsLoaded !== true && !detail.capabilities.length ? '这版已停用，能力先不展示' : '没有能力'"
            />
          </el-tab-pane>
          <el-tab-pane name="accounts">
            <template #label>
              <span class="tab-label" data-test="tab-accounts">
                账号
                <span v-if="accountAttention" class="attention-dot" data-test="accounts-dot" role="img" aria-label="需要处理" />
              </span>
            </template>
          </el-tab-pane>
          <el-tab-pane label="配置" name="config">
            <ConfigPanel
              :conch="conch"
              :fields="config"
              :empty-text="detail.ruleDisabled && detail.declarationsLoaded !== true && !detail.config.length ? '这版已停用，配置项先不展示' : '这个规则包没有配置项'"
              @changed="reloadDetailAndParts"
            />
          </el-tab-pane>
          <el-tab-pane label="版本" name="versions">
            <VersionHistoryPanel
              :detail="detail"
              :working="working"
              :local-history="localHistory"
              :history-loading="historyLoading"
              :history-error="historyError"
              :restoring-id="restoringId"
              @update="update"
              @rollback="rollback"
              @restore="restoreLocalHistory"
            />
          </el-tab-pane>
          <el-tab-pane v-if="local && !detail.isAuthenticator" label="开发者" name="developer">
            <DeveloperPanel
              :conch="conch"
              :driver="detail.driver === 'mcp' ? 'mcp' : 'http'"
              :debug-enabled="debug.enabled"
              :capabilities="detail.capabilities"
              :groups="detail.groups"
              :accounts="accounts"
              @changed="load"
            />
          </el-tab-pane>
        </el-tabs>
        <!-- 账号面板不放进标签页：未选中的页是 display:none，会把验证码弹窗一起藏起来。卡片自己按标签显隐，弹窗一直挂着。 -->
        <AccountsPanel
          ref="accountsPanelRef"
          :conch="conch"
          :driver="detail.driver"
          :accounts="accounts"
          :credentials="detail.credentials"
          :rule-disabled="detail.ruleDisabled === true"
          :shown="tab === 'accounts'"
          :auth-use="detail.authUse ?? null"
          :is-authenticator="detail.isAuthenticator === true"
          :health-checks="detail.healthChecks ?? []"
          @changed="reloadParts"
        />
      </div>
    </template>
    <el-dialog v-model="toReef.open" :title="`切到正式包 ${props.conch}`" width="min(520px, 94vw)" data-test="to-reef-dialog">
      <p class="to-reef-text">
        切换后调用的是从 Reef 订阅的正式包，包名、API Key 和工具名都不变。正式包的账号、凭证和配置与本地包分开保存。
      </p>
      <el-checkbox v-model="toReef.copy" data-test="to-reef-copy">同时把本地包的账号、凭证和配置复制到正式包</el-checkbox>
      <p class="to-reef-note">
        只复制正式包声明了的字段。<strong>正式包已有的同名值会被覆盖</strong>，OAuth 连接不复制，需要在正式包上重新连接。
      </p>
      <template #footer>
        <el-button data-test="to-reef-cancel" @click="toReef.open = false">取消</el-button>
        <el-button type="primary" data-test="to-reef-confirm" @click="confirmToReef">{{ toReef.copy ? '复制并切换' : '切换' }}</el-button>
      </template>
    </el-dialog>
    <el-dialog v-model="toLocal.open" :title="`切到本地包 ${props.conch}`" width="min(520px, 94vw)" data-test="to-local-dialog">
      <p class="to-reef-text">
        切换后调用的是本机的本地包，包名、API Key 和工具名都不变。本地包的账号、凭证和配置与正式包分开保存。
      </p>
      <el-checkbox v-model="toLocal.copy" data-test="to-local-copy">同时把正式包的账号、凭证和配置复制到本地包</el-checkbox>
      <p class="to-reef-note">
        注意：<strong>本地规则包未经 Reef 签名</strong>，勾选后会把正式包的凭证写入本地包（覆盖本地包已有的同名值）。仅复制本地包声明了的字段，OAuth 连接不复制。
      </p>
      <template #footer>
        <el-button data-test="to-local-cancel" @click="toLocal.open = false">取消</el-button>
        <el-button type="primary" data-test="to-local-confirm" @click="confirmToLocal">{{ toLocal.copy ? '复制并切换' : '切换' }}</el-button>
      </template>
    </el-dialog>
    <el-dialog v-model="submitDialog.open" :title="`提交到 Reef 审批：${props.conch}`" width="min(640px, 94vw)" data-test="submit-reef-dialog">
      <p class="to-reef-text">
        将当前本地规则包（<span class="mono">v{{ detail?.version }}</span>）上传至已连接的 Reef 待审批队列。管理员审核通过后才会签名并发布给订阅方。
      </p>
      <div v-if="detail?.iconSha256" class="submit-icon-chip" data-test="submit-reef-icon-preview">
        <ConchAvatar
          :name="conch"
          :title="detail.title"
          :size="36"
          :icon-path="conchIconPath(conch, 'LOCAL')"
          :icon-hash="detail.iconSha256"
        />
        <span class="hm-muted">将一并附带当前本地自定义图标，管理员审批时可同步预览</span>
      </div>
      <div class="submit-field-label">变更说明（可选）</div>
      <el-input
        v-model="submitDialog.note"
        type="textarea"
        :rows="2"
        maxlength="500"
        show-word-limit
        placeholder="可选：填写本次变更说明或测试备注"
        data-test="submit-reef-note"
      />
      <div class="submit-readme-head">
        <span class="submit-field-label">使用说明（可选，支持 Markdown）</span>
        <el-radio-group v-model="submitDialog.readmeMode" size="small">
          <el-radio-button value="write">编写</el-radio-button>
          <el-radio-button value="preview">预览</el-radio-button>
        </el-radio-group>
      </div>
      <el-input
        v-if="submitDialog.readmeMode === 'write'"
        v-model="submitDialog.readme"
        type="textarea"
        :rows="5"
        maxlength="32000"
        show-word-limit
        placeholder="留空则保持线上原有说明不变。可写前置条件、账号申请方式、注意事项等…"
        data-test="submit-reef-readme"
      />
      <div v-else class="submit-readme-preview">
        <MarkdownView :markdown="submitDialog.readme" empty-text="暂未填写使用说明（留空则保持线上已有说明不变）" />
      </div>
      <template #footer>
        <el-button data-test="submit-reef-cancel" :disabled="submitDialog.submitting" @click="submitDialog.open = false">取消</el-button>
        <el-button type="primary" :loading="submitDialog.submitting" data-test="submit-reef-confirm" @click="confirmSubmitToReef">提交审批</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.conch-readme-card {
  margin-bottom: 0;
}

.conch-readme-card.collapsed {
  padding-top: 12px;
  padding-bottom: 12px;
}

.conch-readme-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  cursor: pointer;
  user-select: none;
}

.conch-readme-title {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.conch-readme-body {
  margin-top: 10px;
  padding-top: 10px;
  border-top: 1px solid var(--hm-border);
}

.submit-field-label {
  font-size: 13px;
  font-weight: 500;
  margin-bottom: 6px;
}

.submit-readme-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
  margin: 14px 0 6px;
}

.submit-readme-head .submit-field-label {
  margin-bottom: 0;
}

.submit-readme-preview {
  min-height: 112px;
  padding: 10px 12px;
  border-radius: 8px;
  border: 1px solid var(--hm-border);
  background: var(--hm-subtle);
}

.small {
  font-size: 12px;
}

.to-reef-text {
  margin: 0 0 14px;
  line-height: 1.6;
}
.submit-icon-chip {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 12px;
  margin-bottom: 12px;
  border-radius: 10px;
  border: 1px solid var(--hm-border);
  background: var(--hm-subtle);
  font-size: 12.5px;
}
.to-reef-note {
  margin: 6px 0 0;
  font-size: 12px;
  line-height: 1.6;
  color: var(--hm-muted);
}
.detail {
  display: flex;
  flex-direction: column;
  gap: 16px;
  min-width: 0;
}

.header-updated {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 12.5px;
}

/* 标签条跟着内容区变窄，放不下时由 Element Plus 在条内横向滚动，不把页面撑出去。 */
.tabs {
  min-width: 0;
  max-width: 100%;
}

.tabs :deep(.el-tabs__header),
.tabs :deep(.el-tabs__nav-wrap) {
  min-width: 0;
}

.tabs :deep(.el-tabs__header) {
  margin-bottom: 16px;
}

/* 账号卡片在标签页外面。选中账号时收起空的页内容，间距和其它标签对齐。 */
.tab-block {
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.tabs.resident-open :deep(.el-tabs__header) {
  margin-bottom: 0;
}

.tabs.resident-open :deep(.el-tabs__content) {
  display: none;
}

.tab-block > :deep(.hm-card) {
  margin-top: 16px;
}

.tab-label {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.attention-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--hm-danger);
  flex: none;
}

.update-btn {
  margin-top: 8px;
}

/* 换壳动画排在按钮右边、不高过按钮，出现和消失都不推动下方内容。 */
.update-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 14px;
  min-height: 32px;
  margin-top: 8px;
}

.update-row .update-btn {
  margin-top: 0;
}

/* 宽度记为 0 再撑开，窄屏时动画不会把提示条撑宽、改变文字换行。 */
.update-swap {
  flex: 1 1 0;
  width: 0;
  min-width: 0;
  white-space: nowrap;
}

.update-swap :deep(.label) {
  overflow: hidden;
  text-overflow: ellipsis;
}

/* 红条里的「退回」不用灰字灰框：跟随正文色和边框色，在红底上也看得清。 */
.update-btn.neutral {
  --el-button-text-color: var(--hm-text);
  --el-button-border-color: var(--hm-border);
  --el-button-bg-color: var(--hm-surface);
}

.detail :deep(.hm-card + .hm-card) {
  margin-top: 0;
}
</style>
