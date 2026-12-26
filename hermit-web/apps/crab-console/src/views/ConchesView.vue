<script setup lang="ts">
import {
  ArrowRight,
  CircleCheckFilled,
  CircleCloseFilled,
  Clock,
  Delete,
  Download,
  FolderOpened,
  Grid,
  List,
  Refresh,
  RefreshLeft,
  Search,
  Upload,
  User,
  WarningFilled,
} from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, shallowRef, watch } from 'vue'
import { useRouter } from 'vue-router'
import PageHeader from '@shared/components/PageHeader.vue'
import ConchAvatar from '@shared/components/ConchAvatar.vue'
import HmEmptyState from '@shared/components/HmEmptyState.vue'
import KindBadge from '@shared/components/KindBadge.vue'
import KindShell from '@shared/components/KindShell.vue'
import TimeText from '@shared/components/TimeText.vue'
import { crabConchIconPath as conchIconPath } from '@shared/conch-icon'
import { ApiError } from '@shared/http'
import { formatTime, notifyError } from '@shared/format'
import {
  api,
  type AuthenticatorView,
  type ConchSummary,
  type LocalConchEntry,
  type LocalConchHistoryEntry,
  type LocalConchTrashConflict,
  type LocalConchTrashEntry,
  type LocalFileResult,
  type LocalImportConflict,
  type LocalOverrideGrant,
  type PendingLocalOverwrite,
  type ValidationIssue,
} from '../api'
import { notifySameSite, sameAuthText, sameSiteText } from '../same-site'
import LocalHistoryList from '../components/LocalHistoryList.vue'
import { formatImportIssue } from '../import-issue'
import { reefConnectedSeq } from '../reef-guide'
import { refreshPending } from '../status'
import { disabledReasonOnly } from '../disabled'
import { updateConch } from '../update'

const router = useRouter()
const loading = ref(true)
const loadFailed = ref(false)
const conches = shallowRef<ConchSummary[]>([])
const broken = shallowRef<LocalConchEntry[]>([])
/** 第一层页签：从 Reef 订阅的，还是只在本机的。 */
const tab = ref<'reef' | 'local'>('reef')
/** 第二层筛选：三种类型。 */
const kind = ref<'all' | 'http' | 'mcp' | 'auth'>('all')
const keyword = ref('')
const authenticators = shallowRef<AuthenticatorView[]>([])
/** 第一次读到数据时，订阅是空的而本地有内容就直接落在「本地」。之后不替使用者切换。 */
let tabChosen = false

/** 同名的本地包和订阅包并存时列表里只有生效的那一份，两个页签都显示它。 */
const inTab = (row: ConchSummary, source: 'reef' | 'local') =>
  Boolean(row.localVersion && row.reefVersion) || (row.source === 'LOCAL') === (source === 'local')
const authInTab = (row: AuthenticatorView, source: 'reef' | 'local') =>
  Boolean(row.localVersion && row.reefVersion) || (row.source === 'LOCAL') === (source === 'local')
const driverOf = (row: ConchSummary) => (row.driver === 'mcp' ? 'mcp' : 'http')

const tabConches = computed(() => conches.value.filter((row) => inTab(row, tab.value)))
const tabAuthenticators = computed(() => authenticators.value.filter((row) => authInTab(row, tab.value)))
const tabBroken = computed(() => (tab.value === 'local' ? broken.value : []))
const normalizedKeyword = computed(() => keyword.value.trim().toLowerCase())

const indexedConches = computed(() =>
  tabConches.value.map((row) => ({
    row,
    driver: driverOf(row),
    search: `${row.conch} ${row.title ?? ''}`.toLowerCase(),
  })),
)
const indexedAuthenticators = computed(() =>
  tabAuthenticators.value.map((row) => ({
    row,
    search: `${row.conch} ${row.title ?? ''}`.toLowerCase(),
  })),
)
const indexedBroken = computed(() =>
  tabBroken.value.map((row) => ({
    row,
    search: `${row.conch} ${row.file ?? ''}`.toLowerCase(),
  })),
)

const shownConches = computed(() => {
  if (kind.value === 'auth') return []
  const q = normalizedKeyword.value
  return indexedConches.value
    .filter((entry) => (kind.value === 'all' || entry.driver === kind.value) && (!q || entry.search.includes(q)))
    .map((entry) => entry.row)
})
const shownAuthenticators = computed(() => {
  if (kind.value !== 'all' && kind.value !== 'auth') return []
  const q = normalizedKeyword.value
  return indexedAuthenticators.value
    .filter((entry) => !q || entry.search.includes(q))
    .map((entry) => entry.row)
})
/** 解析失败读不出类型的坏包只在「全部」里；能读出类型的校验停用本地包也归入对应类型页签。 */
const shownBroken = computed(() => {
  const q = normalizedKeyword.value
  return indexedBroken.value
    .filter(
      (entry) =>
        (kind.value === 'all' || (Boolean(entry.row.driver) && entry.row.driver === kind.value)) &&
        (!q || entry.search.includes(q)),
    )
    .map((entry) => entry.row)
})
const shownCount = computed(() =>
  shownConches.value.length + shownAuthenticators.value.length + shownBroken.value.length)
// 三组共用一套分页，先在完整列表中搜索，再截取当前页。
const pageSize = 24
const page = ref(1)
const pageStart = ref<HTMLElement>()
async function turnPage(value: number) {
  page.value = value
  await nextTick()
  pageStart.value?.focus({ preventScroll: true })
  pageStart.value?.scrollIntoView?.({ block: 'start' })
}

const searchInput = ref<{ focus: () => void }>()
const layoutKey = 'hermit.crab.conches.layout'
const layout = ref<'cards' | 'compact' | null>(null)
const compact = computed(() => layout.value ? layout.value === 'compact' : conches.value.length + authenticators.value.length + broken.value.length > pageSize)

function toggleLayout() {
  layout.value = compact.value ? 'cards' : 'compact'
  try {
    localStorage.setItem(layoutKey, layout.value)
  } catch {
    // 禁用本地存储时仍可在当前页面切换。
  }
}

function focusSearch(event: KeyboardEvent) {
  if (event.defaultPrevented || event.isComposing || event.ctrlKey || event.metaKey || event.altKey || event.key !== '/') return
  if (event.target instanceof HTMLElement && (event.target.isContentEditable || event.target.closest('input, textarea, select, [role="dialog"]'))) return
  if (document.body.classList.contains('el-popup-parent--hidden')) return
  event.preventDefault()
  searchInput.value?.focus()
}

watch([tab, kind, normalizedKeyword], () => { page.value = 1 })
watch(shownCount, (count) => { page.value = Math.min(page.value, Math.max(1, Math.ceil(count / pageSize))) })

function pageRows<T>(rows: T[], offset: number) {
  const start = (page.value - 1) * pageSize - offset
  return rows.slice(Math.max(0, start), Math.max(0, start + pageSize))
}
const pageConches = computed(() => pageRows(shownConches.value, 0))
const pageAuthenticators = computed(() => pageRows(shownAuthenticators.value, shownConches.value.length))
const pageBroken = computed(() => pageRows(shownBroken.value, shownConches.value.length + shownAuthenticators.value.length))

const sourceCounts = computed(() => {
  let reef = 0
  let local = broken.value.length
  for (const row of conches.value) {
    if (inTab(row, 'reef')) reef += 1
    if (inTab(row, 'local')) local += 1
  }
  for (const row of authenticators.value) {
    if (authInTab(row, 'reef')) reef += 1
    if (authInTab(row, 'local')) local += 1
  }
  return { reef, local }
})
const sourceCount = (source: 'reef' | 'local') => sourceCounts.value[source]
const kindCounts = computed(() => {
  let http = 0
  let mcp = 0
  let auth = tabAuthenticators.value.length
  for (const row of tabConches.value) {
    if (driverOf(row) === 'mcp') mcp += 1
    else http += 1
  }
  for (const row of tabBroken.value) {
    if (row.driver === 'http') http += 1
    else if (row.driver === 'mcp') mcp += 1
    else if (row.driver === 'auth') auth += 1
  }
  return { http, mcp, auth }
})
const kindCount = (value: 'http' | 'mcp') => kindCounts.value[value]
const authKindCount = computed(() => kindCounts.value.auth)
const updateDots = computed(() => ({
  reef: authenticators.value.some((row) => row.updateAvailable && authInTab(row, 'reef')),
  local: authenticators.value.some((row) => row.updateAvailable && authInTab(row, 'local')),
}))
const updateDot = (source: 'reef' | 'local') => updateDots.value[source]
const deleting = ref<string | null>(null)
const fileInput = ref<HTMLInputElement | null>(null)
const importing = ref(false)
const reloading = ref(false)
const acting = ref<string | null>(null)
const pendingOverwrites = ref<PendingLocalOverwrite[]>([])
const grants = ref<LocalOverrideGrant[]>([])
const rememberChoice = reactive<Record<string, boolean>>({})
const histories = ref<Record<string, LocalConchHistoryEntry[]>>({})
const historyErrors = ref<Record<string, string>>({})
const historyDialog = reactive({ open: false, conch: '' })
const pendingConflicts = reactive<Record<string, string>>({})
/** 磁盘已变的 409 会丢掉待确认。卡片随之消失，这句话留在列表上方。 */
const pendingDropped = ref('')
const supportsTrash = computed(() => typeof api.localConchTrash === 'function')
const trashItems = ref<LocalConchTrashEntry[]>([])
const trashRetentionDays = ref(3)
const trashOpen = ref(false)
const trashLoading = ref(false)
const trashEmptying = ref(false)
const trashConflict = reactive({
  open: false,
  entry: null as LocalConchTrashEntry | null,
  detail: null as LocalConchTrashConflict | null,
  message: '',
})

const report = reactive({
  open: false,
  title: '',
  summary: '',
  errors: [] as ValidationIssue[],
  warnings: [] as ValidationIssue[],
  files: [] as LocalFileResult[],
})

function shown(issues: ValidationIssue[]) {
  return issues.map(formatImportIssue)
}

function showReport(next: Partial<Omit<typeof report, 'open'>>) {
  Object.assign(report, { title: '', summary: '', errors: [], warnings: [], files: [] }, next, { open: true })
}

function issuesOf(data: unknown): { errors: ValidationIssue[]; warnings: ValidationIssue[] } | null {
  if (!data || typeof data !== 'object') return null
  const { errors, warnings } = data as { errors?: ValidationIssue[]; warnings?: ValidationIssue[] }
  if (!Array.isArray(errors) && !Array.isArray(warnings)) return null
  return { errors: errors ?? [], warnings: warnings ?? [] }
}

function pickFile() {
  fileInput.value?.click()
}

async function importFile(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file) return
  importing.value = true
  try {
    await upload(file, false)
  } finally {
    importing.value = false
  }
}

function overwriteConflict(error: unknown): LocalImportConflict | null {
  if (!(error instanceof ApiError) || error.status !== 409 || error.code !== 'CONFLICT') return null
  const data = error.data as Partial<LocalImportConflict> | null
  return data && data.confirm === true && typeof data.conch === 'string' ? (data as LocalImportConflict) : null
}

async function confirmOverwrite(conch: string): Promise<boolean> {
  try {
    await ElMessageBox.confirm(
      `本机已有本地规则包 ${conch}。覆盖后以这次导入的文件为准，账号、凭证和配置保留。地址变化时会清空登录会话，并且可以回退。要覆盖吗？`,
      '已有同名本地规则包',
      { confirmButtonText: '覆盖', cancelButtonText: '取消', type: 'warning' },
    )
    return true
  } catch {
    return false
  }
}

async function upload(file: File, confirm: boolean) {
  try {
    const result = await api.importLocalConch(file, confirm)
    const verb = result.replaced ? '已覆盖' : '已导入'
    if (result.warnings.length) {
      showReport({
        title: `${verb}本地规则包 ${result.conch}`,
        summary: `v${result.version} 已可调用，有 ${result.warnings.length} 条警告。`,
        warnings: result.warnings,
      })
    } else {
      ElMessage.success(`${verb}本地规则包 ${result.conch} v${result.version}`)
    }
    notifySameSite(result.conch, result)
    await load()
  } catch (error) {
    const conflict = confirm ? null : overwriteConflict(error)
    if (conflict) {
      if (await confirmOverwrite(conflict.conch)) await upload(file, true)
      return
    }
    const issues = error instanceof ApiError ? issuesOf(error.data) : null
    if (issues) {
      showReport({ title: '导入失败', summary: error instanceof Error ? error.message : '', ...issues })
    } else {
      notifyError(error)
    }
  }
}

async function removeBroken(row: LocalConchEntry) {
  try {
    await ElMessageBox.confirm(
      `删除后 ${row.file} 将移入回收站（3 天内可在「回收站」导出或恢复）。账号、凭证和配置会保留。`,
      `删除本地规则包 ${row.conch}`,
      { confirmButtonText: '移入回收站', cancelButtonText: '保留', type: 'warning', confirmButtonType: 'danger' },
    )
  } catch {
    return
  }
  deleting.value = row.conch
  try {
    await api.deleteLocalConch(row.conch)
    ElMessage.success(`已将本地规则包 ${row.conch} 移入回收站（3 天内可恢复）`)
    await load()
  } catch (error) {
    notifyError(error)
  } finally {
    deleting.value = null
  }
}

async function reloadLocal() {
  reloading.value = true
  try {
    const { results } = await api.reloadLocalConches()
    const failed = results.filter((r) => !r.ok).length
    const warned = results.filter((r) => r.ok && (r.issues?.length ?? 0) > 0).length
    if (failed || warned) {
      const bits = [`${results.length} 个文件`]
      if (failed) bits.push(`${failed} 个没有加载`)
      if (warned) bits.push(`${warned} 个有校验警告`)
      showReport({ title: '重新加载本地规则包', summary: `${bits.join('，')}。`, files: results })
    } else {
      ElMessage.success(results.length ? `已重新加载 ${results.length} 个本地规则包` : '本地规则包目录是空的')
    }
    await load()
  } catch (error) {
    notifyError(error)
  } finally {
    reloading.value = false
  }
}

function versionLabel(version: string | null | undefined): string {
  return version ? `v${version}` : '读不出来'
}

function addedAddresses(row: PendingLocalOverwrite): string[] {
  return Array.isArray(row.addedDestinations) ? row.addedDestinations : []
}

function historyStamp(entry: LocalConchHistoryEntry): string {
  const prefix = /^(\d{17})/.exec(entry.id)
  if (prefix) return prefix[1]
  return entry.savedAt ?? ''
}

function sortHistory(rows: LocalConchHistoryEntry[]): LocalConchHistoryEntry[] {
  return [...rows].sort((a, b) => historyStamp(b).localeCompare(historyStamp(a)) || a.id.localeCompare(b.id))
}

function historyOf(conch: string): LocalConchHistoryEntry[] {
  return histories.value[conch] ?? []
}

function brokenNames(brokenRows: LocalConchEntry[]): string[] {
  const names = new Set<string>()
  for (const row of brokenRows) {
    if (!row.ruleDisabled) names.add(row.conch)
  }
  return [...names]
}

async function loadHistories(names: string[]) {
  if (!names.length || typeof api.localConchHistory !== 'function') {
    histories.value = {}
    historyErrors.value = {}
    return
  }
  const entries: Record<string, LocalConchHistoryEntry[]> = {}
  const errors: Record<string, string> = {}
  await Promise.all(names.map(async (conch) => {
    try {
      const body = await api.localConchHistory(conch)
      entries[conch] = sortHistory(Array.isArray(body?.history) ? body.history : [])
    } catch (error) {
      entries[conch] = []
      errors[conch] = error instanceof Error ? error.message : '历史版本没有载入'
    }
  }))
  histories.value = entries
  historyErrors.value = errors
}

function openBrokenHistory(conch: string) {
  historyDialog.conch = conch
  historyDialog.open = true
}

function rememberPending(rows: PendingLocalOverwrite[]) {
  const previous = new Map(pendingOverwrites.value.map((row) => [row.conch, row.sha256]))
  const still = new Set(rows.map((row) => row.conch))
  for (const row of rows) {
    if (previous.get(row.conch) !== row.sha256) {
      delete pendingConflicts[row.conch]
      rememberChoice[row.conch] = false
    } else if (rememberChoice[row.conch] === undefined) {
      rememberChoice[row.conch] = false
    }
  }
  for (const name of Object.keys(pendingConflicts)) {
    if (!still.has(name)) delete pendingConflicts[name]
  }
  for (const name of Object.keys(rememberChoice)) {
    if (!still.has(name)) delete rememberChoice[name]
  }
  pendingOverwrites.value = rows
}

async function loadTrash(silent = false) {
  if (!supportsTrash.value) {
    trashItems.value = []
    return
  }
  trashLoading.value = true
  try {
    const res = await api.localConchTrash()
    trashItems.value = Array.isArray(res?.items) ? res.items : []
    if (typeof res?.retentionDays === 'number' && res.retentionDays > 0) {
      trashRetentionDays.value = res.retentionDays
    }
  } catch (error) {
    if (!silent) notifyError(error)
  } finally {
    trashLoading.value = false
  }
}

async function openTrash() {
  trashOpen.value = true
  await loadTrash(false)
}

function trashRestoreKey(id: string) {
  return `trash-restore:${id}`
}

function trashPurgeKey(id: string) {
  return `trash-purge:${id}`
}

function trashConflictOf(error: unknown): LocalConchTrashConflict | null {
  if (!(error instanceof ApiError) || error.status !== 409 || error.code !== 'CONFLICT') return null
  const data = error.data as Partial<LocalConchTrashConflict> | null
  if (!data || data.confirm !== true || typeof data.conch !== 'string' || typeof data.trashId !== 'string') {
    return null
  }
  return data as LocalConchTrashConflict
}

function remainingLabel(expiresAt: string): string {
  const diffMs = new Date(expiresAt).getTime() - Date.now()
  if (!Number.isFinite(diffMs) || diffMs <= 0) return '即将到期自动清理'
  const totalMinutes = Math.floor(diffMs / 60000)
  const days = Math.floor(totalMinutes / (60 * 24))
  const hours = Math.floor((totalMinutes % (60 * 24)) / 60)
  const minutes = totalMinutes % 60
  if (days > 0) return `剩余 ${days} 天 ${hours} 小时到期`
  if (hours > 0) return `剩余 ${hours} 小时 ${minutes} 分钟到期`
  return `剩余 ${Math.max(1, minutes)} 分钟到期`
}

function conflictSideEffects(detail: LocalConchTrashConflict): string[] {
  const notes: string[] = []
  if (detail.willClearSessions || detail.widened) notes.push('清空登录会话')
  if (detail.boundIdentity) notes.push('移出共享身份')
  if (detail.willUnbindAuth) notes.push('解除不兼容的授权器绑定')
  if (detail.upstreamHostChanged) notes.push('清除已保存的上游 OAuth 令牌')
  return notes
}

async function performTrashRestore(entry: LocalConchTrashEntry, confirm: boolean, expectedBaseSha?: string) {
  const key = trashRestoreKey(entry.id)
  acting.value = key
  try {
    const result = await api.restoreLocalConchTrash(entry.id, { confirm, expectedBaseSha })
    trashConflict.open = false
    trashConflict.entry = null
    trashConflict.detail = null
    const iconHint = result.iconRestored ? '（含自定义图标）' : ''
    const movedHint = result.replacedTrashId ? '，原本地版本已移入回收站（保留 3 天）' : ''
    const officialHint = result.coexistsWithOfficial
      ? `；本机已有同名正式包（v${result.officialVersion ?? ''}）正在生效，未自动切换来源`
      : ''
    if (result.warnings.length) {
      showReport({
        title: `已恢复本地规则包 ${result.conch}`,
        summary: `v${result.version}${iconHint} 已恢复${movedHint}，有 ${result.warnings.length} 条警告。${officialHint}`,
        warnings: result.warnings,
      })
    } else {
      ElMessage.success(`已恢复本地规则包 ${result.conch} v${result.version}${iconHint}${movedHint}${officialHint}`)
    }
    notifySameSite(result.conch, result)
    await load()
  } catch (error) {
    const conflict = confirm ? null : trashConflictOf(error)
    if (conflict) {
      trashConflict.entry = entry
      trashConflict.detail = conflict
      trashConflict.message = error instanceof Error ? error.message : ''
      trashConflict.open = true
      return
    }
    const issues = error instanceof ApiError ? issuesOf(error.data) : null
    if (issues) {
      showReport({
        title: `恢复失败 · ${entry.conch}`,
        summary: '这份规则包未通过当前校验，已保留在回收站中，可先点「导出 YAML」修复后再导入。',
        ...issues,
      })
      return
    }
    notifyError(error)
    if (error instanceof ApiError && (error.status === 404 || error.status === 409)) {
      trashConflict.open = false
      await loadTrash(true)
    }
  } finally {
    if (acting.value === key) acting.value = null
  }
}

async function restoreTrash(entry: LocalConchTrashEntry) {
  await performTrashRestore(entry, false)
}

async function confirmTrashConflict() {
  if (!trashConflict.entry || !trashConflict.detail) return
  await performTrashRestore(
    trashConflict.entry,
    true,
    trashConflict.detail.baseSha || undefined,
  )
}

async function exportTrash(entry: LocalConchTrashEntry) {
  try {
    const text = await api.exportLocalConchTrash(entry.id)
    const blob = new Blob([text], { type: 'application/yaml;charset=utf-8' })
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = `${entry.conch}-${entry.version ?? 'trash'}.yaml`
    document.body.appendChild(link)
    link.click()
    link.remove()
    URL.revokeObjectURL(url)
    ElMessage.success(`已导出 ${entry.conch} 的 YAML`)
  } catch (error) {
    notifyError(error)
  }
}

async function purgeTrash(entry: LocalConchTrashEntry) {
  try {
    await ElMessageBox.confirm(
      `彻底删除后将无法从回收站恢复 ${entry.conch}${entry.version ? ` v${entry.version}` : ''}。确定继续吗？`,
      `彻底删除 ${entry.conch}`,
      { confirmButtonText: '彻底删除', cancelButtonText: '取消', type: 'warning', confirmButtonType: 'danger' },
    )
  } catch {
    return
  }
  const key = trashPurgeKey(entry.id)
  acting.value = key
  try {
    await api.purgeLocalConchTrash(entry.id)
    ElMessage.success(`已彻底删除 ${entry.conch}`)
    await loadTrash(true)
  } catch (error) {
    notifyError(error)
  } finally {
    if (acting.value === key) acting.value = null
  }
}

async function emptyTrash() {
  if (!trashItems.value.length) return
  try {
    await ElMessageBox.confirm(
      `清空后回收站里的 ${trashItems.value.length} 份已删除本地规则包将永久移除，无法再恢复。确定清空吗？`,
      '清空回收站',
      { confirmButtonText: '全部彻底删除', cancelButtonText: '取消', type: 'warning', confirmButtonType: 'danger' },
    )
  } catch {
    return
  }
  trashEmptying.value = true
  try {
    const res = await api.emptyLocalConchTrash()
    ElMessage.success(`已清空回收站（共彻底删除 ${res.purgedCount} 份）`)
    trashItems.value = []
  } catch (error) {
    notifyError(error)
  } finally {
    trashEmptying.value = false
  }
}

async function load(refreshBadge = true) {
  loading.value = true
  pendingDropped.value = ''
  try {
    const [installed, authResult, local, pendingResult, grantResult] = await Promise.all([
      api.conches(),
      api.authenticators().catch((error: unknown) => {
        notifyError(error)
        return null
      }),
      api.localConches().catch((error: unknown) => {
        notifyError(error)
        return null
      }),
      api.pendingLocalOverwrites().catch((error: unknown) => {
        notifyError(error)
        return null
      }),
      api.localOverrideGrants().catch((error: unknown) => {
        notifyError(error)
        return null
      }),
    ])
    const nextConches = installed.conches
    const nextAuth = authResult ? (authResult.authenticators ?? []) : authenticators.value
    const nextBroken = local ? local.conches.filter((row) => row.broken) : []
    const nextPending = Array.isArray(pendingResult?.pending) ? pendingResult.pending : []
    grants.value = Array.isArray(grantResult?.grants) ? grantResult.grants : []
    await loadHistories(brokenNames(nextBroken))
    void loadTrash(true)
    conches.value = nextConches
    if (authResult) authenticators.value = nextAuth
    broken.value = nextBroken
    if (!tabChosen) {
      tabChosen = true
      if (!sourceCount('reef') && sourceCount('local')) tab.value = 'local'
    }
    rememberPending(nextPending)
    loadFailed.value = false
    if (refreshBadge) void refreshPending()
  } catch (error) {
    loadFailed.value = true
    notifyError(error)
  } finally {
    loading.value = false
  }
}

function confirmKey(conch: string) {
  return `confirm:${conch}`
}

function rejectKey(conch: string) {
  return `reject:${conch}`
}

function restoreKey(conch: string, id: string) {
  return `restore:${conch}:${id}`
}

function updateKey(conch: string) {
  return `update:${conch}`
}

function restoreLoadingId(conch: string): string | null {
  const prefix = `restore:${conch}:`
  const current = acting.value
  return current?.startsWith(prefix) ? current.slice(prefix.length) : null
}

async function confirmPending(row: PendingLocalOverwrite) {
  if (!row.sha256) return
  const key = confirmKey(row.conch)
  const conch = row.conch
  acting.value = key
  pendingConflicts[conch] = ''
  try {
    const remember = !row.boundIdentity && rememberChoice[conch] === true
    const done = await api.confirmPendingOverwrite(conch, row.sha256, remember)
    ElMessage.success(`已确认覆盖 ${conch} ${versionLabel(row.toVersion)}`)
    notifySameSite(conch, done)
    await load()
  } catch (error) {
    if (error instanceof ApiError && error.status === 409) {
      const message = error.message || '确认没有完成。'
      await load()
      // 磁盘已变时服务端丢掉这条待确认；内容变了时较新的那条还在。
      if (pendingOverwrites.value.some((item) => item.conch === conch)) {
        pendingConflicts[conch] = message
      } else {
        pendingDropped.value = message
      }
      return
    }
    notifyError(error)
  } finally {
    if (acting.value === key) acting.value = null
  }
}

function grantKey(conch: string) {
  return `grant:${conch}`
}

async function revokeGrant(grant: LocalOverrideGrant) {
  const key = grantKey(grant.conch)
  acting.value = key
  try {
    await api.revokeLocalOverrideGrant(grant.conch)
    ElMessage.success(`已取消 ${grant.conch} 的自动确认`)
    await load()
  } catch (error) {
    notifyError(error)
  } finally {
    if (acting.value === key) acting.value = null
  }
}

async function rejectPending(row: PendingLocalOverwrite) {
  const key = rejectKey(row.conch)
  acting.value = key
  try {
    await api.rejectPendingOverwrite(row.conch)
    ElMessage.success(`已拒绝覆盖 ${row.conch}`)
    await load()
  } catch (error) {
    notifyError(error)
  } finally {
    if (acting.value === key) acting.value = null
  }
}

async function restoreHistory(conch: string, entry: LocalConchHistoryEntry) {
  try {
    await ElMessageBox.confirm(
      `回退 ${conch} 到 v${entry.version}。回退前会先备份当前版本。地址变化时会清空登录会话。要回退吗？`,
      `回退 ${conch}`,
      { confirmButtonText: '回退', cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  }
  const key = restoreKey(conch, entry.id)
  acting.value = key
  try {
    const done = await api.restoreLocalConch(conch, entry.id)
    ElMessage.success(`已回退 ${conch} 到 v${entry.version}`)
    notifySameSite(conch, done)
    historyDialog.open = false
    await load()
  } catch (error) {
    notifyError(error)
  } finally {
    if (acting.value === key) acting.value = null
  }
}

const authConsumersMap = computed(() => {
  const map = new Map<string, string[]>()
  for (const row of authenticators.value) {
    const key = `${row.source}/${row.conch}`
    map.set(key, [...new Set(row.accounts.flatMap((a) => a.consumers.map((c) => c.conch)))].sort())
  }
  return map
})

function consumerNames(row: AuthenticatorView): string[] {
  return authConsumersMap.value.get(`${row.source}/${row.conch}`) ?? []
}

function consumerCount(row: AuthenticatorView): number {
  return consumerNames(row).length
}

async function updateAuthenticator(row: AuthenticatorView) {
  const key = updateKey(row.conch)
  acting.value = key
  try {
    if (await updateConch({
      conch: row.conch,
      installedVersion: row.version,
      latestVersion: row.latestVersion,
      newRequiredCredentials: row.newRequiredCredentials ?? [],
    })) {
      await load()
    }
  } finally {
    if (acting.value === key) acting.value = null
  }
}

function open(row: { conch: string }) {
  void router.push(`/conches/${encodeURIComponent(row.conch)}`)
}

function openBroken(row: LocalConchEntry) {
  if (!row.ruleDisabled) return
  void router.push(`/conches/${encodeURIComponent(row.conch)}`)
}

async function updateListed(row: ConchSummary) {
  const key = updateKey(row.conch)
  acting.value = key
  try {
    if (await updateConch({
      conch: row.conch,
      installedVersion: row.version,
      latestVersion: row.latestVersion,
      newRequiredCredentials: row.newRequiredCredentials,
    })) {
      await load()
    }
  } finally {
    if (acting.value === key) acting.value = null
  }
}

function offlineTooltip(row: { sourceReefLabel?: string | null }): string {
  return row.sourceReefLabel
    ? `来自其他或已断开的 Reef（${row.sourceReefLabel}）：本机验签通过仍可调用，暂不同步与上报`
    : '当前未连接原 Reef：本机验签通过仍可调用，暂不同步与上报'
}

// 初次进入和切换 Reef 时 App 会刷新待办，仅手动刷新和修改后在本页发起。
onMounted(() => {
  try {
    const saved = localStorage.getItem(layoutKey)
    if (saved === 'cards' || saved === 'compact') layout.value = saved
  } catch {
    // 采用默认布局。
  }
  window.addEventListener('keydown', focusSearch)
  void load(false)
})
onBeforeUnmount(() => window.removeEventListener('keydown', focusSearch))
watch(reefConnectedSeq, () => {
  void load(false)
})
</script>

<template>
  <div>
    <PageHeader title="规则包与账号" description="管理已安装的规则包与账号凭证">
      <el-button :icon="Refresh" @click="load()">刷新</el-button>
      <el-button
        v-if="supportsTrash"
        :icon="Delete"
        data-test="open-trash-btn"
        @click="openTrash"
      >
        回收站<span v-if="trashItems.length" class="trash-count" data-test="trash-count">（{{ trashItems.length }}）</span>
      </el-button>
      <el-button :icon="FolderOpened" :loading="reloading" @click="reloadLocal">重新加载本地目录</el-button>
      <el-button type="primary" :icon="Upload" :loading="importing" @click="pickFile">导入本地规则包</el-button>
      <input ref="fileInput" type="file" accept=".yaml,.yml" class="file" data-test="local-file" @change="importFile" />
    </PageHeader>

    <el-alert
      v-if="loadFailed"
      type="error"
      show-icon
      :closable="false"
      class="load-failed"
      :title="conches.length || broken.length ? '规则包列表刷新失败，下面是上一次读到的内容' : '规则包列表读取失败'"
      data-test="conches-load-failed"
    >
      <el-button size="small" :loading="loading" @click="load()">重试</el-button>
    </el-alert>

    <p v-if="pendingDropped" class="pending-conflict pending-dropped" data-test="pending-dropped" role="alert">
      {{ pendingDropped }}
    </p>

    <div v-if="grants.length" class="grant-list" data-test="override-grants">
      <article v-for="grant in grants" :key="grant.conch" class="hm-card grant" data-test="override-grant">
        <div class="grant-meta">
          <strong data-test="override-grant-conch">{{ grant.conch }}</strong>
          <span class="hm-muted" data-test="override-grant-since">{{ formatTime(grant.since) }} 起不再询问</span>
        </div>
        <el-button
          data-test="override-grant-revoke"
          :loading="acting === grantKey(grant.conch)"
          @click="revokeGrant(grant)"
        >撤销</el-button>
      </article>
    </div>

    <div v-if="pendingOverwrites.length" class="pending-list" data-test="pending-overwrites">
      <article v-for="row in pendingOverwrites" :key="row.conch" class="hm-card pending" data-test="pending-overwrite">
        <div class="hm-card-title">
          <span>待确认覆盖</span>
          <el-tag type="warning" effect="plain" size="small">需要确认</el-tag>
        </div>
        <div class="top">
          <ConchAvatar :name="row.conch" />
          <div class="name">
            <strong>{{ row.conch }}</strong>
            <span class="mono hm-muted">本地规则包</span>
          </div>
        </div>
        <div class="versions" data-test="pending-versions">
          <span>当前版本 <b class="mono">{{ versionLabel(row.fromVersion) }}</b></span>
          <span>新版本 <b class="mono">{{ versionLabel(row.toVersion) }}</b></span>
        </div>
        <div>
          <div class="address-label">新增地址</div>
          <ul v-if="addedAddresses(row).length" class="addresses">
            <li v-for="address in addedAddresses(row)" :key="address" class="mono" data-test="pending-address">{{ address }}</li>
          </ul>
          <p v-else class="hm-muted address-empty">没有新增地址</p>
          <p v-if="row.undetermined" class="pending-note" data-test="pending-undetermined">还有无法事先确定的地址。</p>
        </div>
        <div v-if="row.authChanged || row.boundIdentity || row.willUnbindAuth || row.boundOfficialAuth" class="pending-callouts">
          <p v-if="row.authChanged" class="pending-callout warn" data-test="pending-auth-changed">
            认证方式或授权器配置有变化（新增、更换或放宽授权器配置时均需重新确认）。
          </p>
          <p v-if="row.boundIdentity" class="pending-callout bad" data-test="pending-identity-unbind">
            该包已绑定共享身份，确认覆盖后会自动将其移出共享身份。
          </p>
          <p v-else-if="row.willUnbindAuth" class="pending-callout bad" data-test="pending-auth-unbind">
            本次修改会使现有授权器绑定失效，确认覆盖后会自动解除授权器绑定，需重新绑定后才可调用。
          </p>
          <p v-else-if="row.boundOfficialAuth" class="pending-callout ok" data-test="pending-auth-keep">
            该包绑定了正式授权器账号；本次同源同授权器修改确认覆盖后会保留现有授权器绑定，无需重新绑定。
          </p>
        </div>
        <p class="pending-meta">
          提交的 Key <b data-test="pending-key">{{ row.keyName || '—' }}</b>
          <span class="dot">·</span>
          <span data-test="pending-expiry">{{ formatTime(row.expiresAt) }} 到期</span>
        </p>
        <p class="pending-note">确认后才会写入。地址变化会清空这个包的登录会话，并且可以回退。</p>
        <p v-if="pendingConflicts[row.conch]" class="pending-conflict" data-test="pending-conflict" role="alert">
          {{ pendingConflicts[row.conch] }}
        </p>
        <div v-if="!row.boundIdentity" class="remember-wrap">
          <el-checkbox
            v-model="rememberChoice[row.conch]"
            class="remember"
            data-test="pending-remember"
          >本次开发者模式内不再询问</el-checkbox>
          <p v-if="row.boundOfficialAuth || row.authChanged" class="pending-note remember-hint">
            勾选后后续同源、同授权器迭代免重复确认；若新增或更换授权器、扩大目标地址仍会重新确认。
          </p>
        </div>
        <div class="pending-actions">
          <el-button
            type="primary"
            data-test="pending-confirm"
            :disabled="!row.sha256"
            :loading="acting === confirmKey(row.conch)"
            @click="confirmPending(row)"
          >确认覆盖</el-button>
          <el-button
            data-test="pending-reject"
            :loading="acting === rejectKey(row.conch)"
            @click="rejectPending(row)"
          >拒绝</el-button>
        </div>
      </article>
    </div>

    <div class="filters">
      <el-radio-group v-model="tab" class="tabs" data-test="source-tabs">
        <el-radio-button value="reef">
          订阅 {{ sourceCount('reef') }}
          <span v-if="updateDot('reef')" class="tab-dot" data-test="authenticator-update-dot" />
        </el-radio-button>
        <el-radio-button value="local">
          本地 {{ sourceCount('local') }}
          <span v-if="updateDot('local')" class="tab-dot" data-test="authenticator-update-dot" />
        </el-radio-button>
      </el-radio-group>
      <el-radio-group v-model="kind" size="small" class="kinds" data-test="kind-tabs">
        <el-radio-button value="all">全部 {{ tabConches.length + tabAuthenticators.length + tabBroken.length }}</el-radio-button>
        <el-radio-button value="http">HTTP 规则 {{ kindCount('http') }}</el-radio-button>
        <el-radio-button value="mcp">原生 MCP {{ kindCount('mcp') }}</el-radio-button>
        <el-radio-button value="auth">授权器 {{ authKindCount }}</el-radio-button>
      </el-radio-group>
      <el-input
        ref="searchInput"
        v-model="keyword"
        aria-label="搜索规则包或标识"
        aria-keyshortcuts="/"
        clearable
        :prefix-icon="Search"
        placeholder="搜索规则包或标识…"
        class="search-input"
        data-test="conches-search"
      >
        <template #suffix><kbd v-if="!keyword" class="search-key">/</kbd></template>
      </el-input>
      <el-button
        :icon="compact ? Grid : List"
        data-test="layout-toggle"
        :aria-label="compact ? '切换到卡片视图' : '切换到紧凑视图'"
        @click="toggleLayout"
      >{{ compact ? '卡片' : '紧凑' }}</el-button>
    </div>

    <div v-if="shownCount > pageSize" ref="pageStart" class="list-pager" tabindex="-1">
      <span class="hm-muted" aria-live="polite">共 {{ shownCount }} 项</span>
      <el-pagination
        v-model:current-page="page"
        size="small"
        layout="prev, pager, next"
        :pager-count="5"
        :page-size="pageSize"
        :total="shownCount"
        data-test="conch-pages"
      />
    </div>

    <p v-if="kind === 'auth'" class="hm-muted tab-hint">
      授权器只负责统一登录，无调用能力，供业务包绑定使用。
    </p>

    <div v-if="loading && !conches.length && !broken.length" class="cards">
      <div v-for="n in 2" :key="n" class="hm-card"><el-skeleton :rows="3" animated /></div>
    </div>
    <div v-else-if="shownCount" class="cards" :class="{ compact }" data-test="conch-cards">
      <div
        v-for="row in pageConches"
        :key="row.conch"
        class="hm-card conch clickable"
        :class="{ warn: row.needsConfiguration && !row.ruleDisabled, broken: row.ruleDisabled }"
        role="link"
        tabindex="0"
        @click="open(row)"
        @keyup.enter="open(row)"
      >
        <div class="top">
          <ConchAvatar
            :name="row.conch"
            :title="row.title"
            :icon-path="conchIconPath(row.conch, row.source)"
            :icon-hash="row.iconSha256"
          />
          <div class="name">
            <strong :title="row.title || row.conch">{{ row.title || row.conch }}</strong>
            <span class="mono hm-muted">{{ row.conch }} · v{{ row.version }}</span>
          </div>
        </div>
        <div class="marks">
          <KindBadge :kind="row.driver" />
          <el-tag v-if="row.source === 'LOCAL' && tab !== 'local'" type="info" effect="plain" size="small" class="local" data-test="local-tag">本地</el-tag>
          <el-tag v-if="row.localVersion && row.reefVersion" type="info" effect="plain" size="small" class="local" data-test="two-sources-tag">{{ row.source === 'LOCAL' ? '本地这份在生效' : '订阅这份在生效' }}</el-tag>
          <el-tag v-if="row.ruleDisabled" type="danger" effect="plain" size="small" class="local" data-test="rule-disabled-tag">已停用</el-tag>
          <el-tag v-if="row.switchedOff" type="danger" effect="plain" size="small" class="local" data-test="switched-off-tag">本机已停用</el-tag>
          <el-tooltip v-if="row.sameSite?.length" :content="`${sameSiteText(row.sameSite)}`" placement="top">
            <el-tag type="info" effect="plain" size="small" class="local" data-test="same-site-tag">同网站 {{ row.sameSite.length }} 个包</el-tag>
          </el-tooltip>
          <el-tooltip v-if="row.sameAuth?.length" :content="`${sameAuthText(row.sameAuth)}`" placement="top">
            <el-tag type="info" effect="plain" size="small" class="local" data-test="same-auth-tag">共用认证 {{ row.sameAuth.length }} 个包</el-tag>
          </el-tooltip>
          <el-tag v-if="row.reefDisabled" type="warning" effect="plain" size="small" class="local reef-off">Reef 已停用</el-tag>
          <el-tooltip v-if="row.officialOffline" :content="offlineTooltip(row)" placement="top">
            <el-tag type="info" effect="plain" size="small" class="local" data-test="official-offline-tag">已离线（不上报）</el-tag>
          </el-tooltip>
          <el-tag v-if="row.updateAvailable" type="warning" effect="plain" size="small" class="local mono">有新版本 v{{ row.latestVersion }}</el-tag>
        </div>
        <div class="hm-kind-body">
          <div class="hm-kind-main">
            <div class="status" :class="row.ruleDisabled || row.switchedOff ? 'bad' : row.needsConfiguration || row.loginPaused ? 'warn' : row.accountCount ? 'ok' : 'idle'">
              <el-icon><component :is="row.ruleDisabled || row.switchedOff ? CircleCloseFilled : row.needsConfiguration || row.loginPaused ? WarningFilled : row.accountCount ? CircleCheckFilled : User" /></el-icon>
              <span v-if="row.ruleDisabled">这版规则暂时不能调用</span>
              <span v-else-if="row.switchedOff" data-test="switched-off-status">本机已停用，不能调用（进入详情可重新启用）</span>
              <span v-else-if="row.loginPaused">有账号暂停自动登录，进入详情恢复</span>
              <span v-else-if="!row.accountCount">未建账号：先新建一个账号</span>
              <span v-else-if="row.needsConfiguration">{{ row.usesAuthenticator ? '待配置：账号未绑定授权器或缺少配置' : '待配置：还缺凭证或配置项' }}</span>
              <span v-else>{{ compact ? '可用' : '可用：可以通过 OpenAPI 和 MCP 调用' }}</span>
            </div>
            <p v-if="row.ruleDisabled && disabledReasonOnly(row.message)" class="broken-reason" data-test="rule-message">{{ disabledReasonOnly(row.message) }}</p>
            <p v-if="row.fixHint" class="broken-reason" data-test="fix-hint">{{ row.fixHint }}</p>
            <p v-if="row.officialOffline" class="offline-note" data-test="official-offline-note">
              未连原 Reef<template v-if="row.sourceReefLabel">（{{ row.sourceReefLabel }}）</template>：本机版本仍可调用，暂不同步与上报
            </p>
            <p v-if="row.reefDisabled" class="reef-off-note">Reef 已停用：本机版本仍可调用，不再接收更新</p>
            <p v-else-if="row.updateAvailable && row.newRequiredCredentials.length" class="update-note">
              v{{ row.latestVersion }} 新增必填凭证：{{ row.newRequiredCredentials.join('、') }}
            </p>
            <p v-if="row.updatedAt" class="updated-meta hm-muted" data-test="conch-updated-at">
              <el-icon><Clock /></el-icon>
              <span>更新于 <TimeText :value="row.updatedAt" /></span>
            </p>
          </div>
          <KindShell v-if="!compact" :kind="row.driver" :size="30" class="hm-kind-water" aria-hidden="true" />
        </div>
        <div class="foot hm-muted">
          <span v-if="!(row.ruleDisabled && row.capabilityCount === 0)"><b class="num">{{ row.capabilityCount }}</b> 个能力</span>
          <span><b class="num">{{ row.accountCount }}</b> 个账号</span>
          <span class="spacer" />
          <el-button
            v-if="row.updateAvailable"
            link
            type="primary"
            class="card-action"
            :loading="acting === updateKey(row.conch)"
            @click.stop="updateListed(row)"
            @keyup.enter.stop
          >更新到 v{{ row.latestVersion }}</el-button>
          <span class="manage">管理<el-icon><ArrowRight /></el-icon></span>
        </div>
      </div>
      <div
        v-for="row in pageAuthenticators"
        :key="`${row.source}/${row.conch}`"
        class="hm-card conch clickable"
        :class="{ warn: Boolean(row.needsConfiguration) && !row.ruleDisabled, broken: Boolean(row.ruleDisabled) }"
        role="link"
        tabindex="0"
        data-test="authenticator-card"
        @click="open(row)"
        @keyup.enter="open(row)"
      >
        <div class="top">
          <ConchAvatar
            :name="row.conch"
            :title="row.title"
            :icon-path="conchIconPath(row.conch, row.source)"
            :icon-hash="row.iconSha256"
          />
          <div class="name">
            <strong :title="row.title || row.conch">{{ row.title || row.conch }}</strong>
            <span class="mono hm-muted">{{ row.conch }} · {{ versionLabel(row.version) }}</span>
          </div>
        </div>
        <div class="marks">
          <KindBadge kind="auth" />
          <el-tag v-if="row.source === 'LOCAL' && tab !== 'local'" type="info" effect="plain" size="small" class="local" data-test="local-tag">本地</el-tag>
          <el-tag v-if="row.localVersion && row.reefVersion" type="info" effect="plain" size="small" class="local" data-test="two-sources-tag">{{ row.source === 'LOCAL' ? '本地这份在生效' : '订阅这份在生效' }}</el-tag>
          <el-tag v-if="row.ruleDisabled" type="danger" effect="plain" size="small" class="local" data-test="rule-disabled-tag">已停用</el-tag>
          <el-tag v-if="row.switchedOff" type="danger" effect="plain" size="small" class="local" data-test="switched-off-tag">本机已停用</el-tag>
          <el-tag v-if="row.reefDisabled" type="warning" effect="plain" size="small" class="local reef-off">Reef 已停用</el-tag>
          <el-tooltip v-if="row.officialOffline" :content="offlineTooltip(row)" placement="top">
            <el-tag type="info" effect="plain" size="small" class="local" data-test="official-offline-tag">已离线（不上报）</el-tag>
          </el-tooltip>
          <el-tag v-if="row.updateAvailable" type="warning" effect="plain" size="small" class="local mono">有新版本 v{{ row.latestVersion }}</el-tag>
        </div>
        <div class="hm-kind-body">
          <div class="hm-kind-main">
            <div
              class="status"
              :class="row.ruleDisabled || row.switchedOff ? 'bad' : row.needsConfiguration ? 'warn' : (row.accountCount ?? row.accounts.length) ? 'ok' : 'idle'"
            >
              <el-icon>
                <component
                  :is="row.ruleDisabled || row.switchedOff ? CircleCloseFilled : row.needsConfiguration ? WarningFilled : (row.accountCount ?? row.accounts.length) ? CircleCheckFilled : User"
                />
              </el-icon>
              <span v-if="row.ruleDisabled">这版授权器暂时不能使用</span>
              <span v-else-if="row.switchedOff" data-test="switched-off-status">本机已停用，绑定已作废（进入详情可恢复）</span>
              <span v-else-if="row.loginPaused">有授权器账号暂停自动登录，进入详情恢复</span>
              <span v-else-if="!(row.accountCount ?? row.accounts.length)">未建账号：先新建一个账号</span>
              <span v-else-if="row.needsConfiguration">待配置：还缺凭证或配置项</span>
              <span v-else-if="consumerCount(row)" data-test="authenticator-used-by">被 {{ consumerNames(row).join('、') }} 使用</span>
              <span v-else>尚无业务包绑定</span>
            </div>
            <p v-if="row.ruleDisabled && disabledReasonOnly(row.message)" class="broken-reason" data-test="rule-message">{{ disabledReasonOnly(row.message) }}</p>
            <p v-if="row.fixHint" class="broken-reason" data-test="fix-hint">{{ row.fixHint }}</p>
            <p v-if="row.officialOffline" class="offline-note" data-test="official-offline-note">
              未连原 Reef<template v-if="row.sourceReefLabel">（{{ row.sourceReefLabel }}）</template>：本机版本仍可使用，暂不同步与上报
            </p>
            <p v-if="row.reefDisabled" class="reef-off-note">Reef 已停用：本机版本仍可使用，不再接收更新</p>
            <p v-else-if="row.updateAvailable && row.newRequiredCredentials?.length" class="update-note">
              v{{ row.latestVersion }} 新增必填凭证：{{ row.newRequiredCredentials.join('、') }}
            </p>
            <p v-if="row.updatedAt" class="updated-meta hm-muted" data-test="conch-updated-at">
              <el-icon><Clock /></el-icon>
              <span>更新于 <TimeText :value="row.updatedAt" /></span>
            </p>
          </div>
          <KindShell v-if="!compact" kind="auth" :size="30" class="hm-kind-water" aria-hidden="true" />
        </div>
        <div class="foot hm-muted">
          <span><b class="num">{{ row.accountCount ?? row.accounts.length }}</b> 个账号</span>
          <span><b class="num">{{ consumerCount(row) }}</b> 个业务包在用</span>
          <span class="spacer" />
          <el-button
            v-if="row.updateAvailable"
            link
            type="primary"
            class="card-action"
            data-test="authenticator-update"
            :loading="acting === updateKey(row.conch)"
            @click.stop="updateAuthenticator(row)"
            @keyup.enter.stop
          >更新到 v{{ row.latestVersion }}</el-button>
          <span class="manage">管理<el-icon><ArrowRight /></el-icon></span>
        </div>
      </div>
      <div
        v-for="row in pageBroken"
        :key="`broken-${row.conch}`"
        class="hm-card conch broken"
        :class="{ clickable: row.ruleDisabled }"
        data-test="broken-conch"
        @click="openBroken(row)"
      >
        <div class="top">
          <ConchAvatar
            :name="row.conch"
            :icon-path="conchIconPath(row.conch, 'LOCAL')"
            :icon-hash="row.iconSha256"
          />
          <div class="name">
            <strong :title="row.conch">{{ row.conch }}</strong>
            <span class="mono hm-muted">{{ row.file }}</span>
          </div>
        </div>
        <div class="marks">
          <el-tag type="danger" effect="plain" size="small" class="local" data-test="broken-tag">{{ row.ruleDisabled ? '已停用' : '文件损坏，无法加载' }}</el-tag>
        </div>
        <div class="hm-kind-main">
          <div class="status bad">
            <el-icon><CircleCloseFilled /></el-icon>
            <span v-if="row.ruleDisabled">这版规则暂时不能调用</span>
            <span v-else>未载入，不能调用。修好文件后重新导入覆盖，或先删除再导入</span>
          </div>
          <p v-if="row.ruleDisabled ? disabledReasonOnly(row.reason) : row.reason" class="broken-reason" data-test="broken-reason">
            {{ row.ruleDisabled ? disabledReasonOnly(row.reason) : row.reason }}
          </p>
          <p v-if="row.fixHint" class="broken-reason" data-test="fix-hint">{{ row.fixHint }}</p>
          <p v-if="row.updatedAt" class="updated-meta hm-muted" data-test="conch-updated-at">
            <el-icon><Clock /></el-icon>
            <span>更新于 <TimeText :value="row.updatedAt" /></span>
          </p>
        </div>
        <div class="foot hm-muted">
          <span class="spacer" />
          <el-button
            v-if="!row.ruleDisabled && (historyOf(row.conch).length || historyErrors[row.conch])"
            size="small"
            :icon="RefreshLeft"
            data-test="broken-history-btn"
            @click.stop="openBrokenHistory(row.conch)"
            @keyup.enter.stop
          >历史版本{{ historyOf(row.conch).length ? `（${historyOf(row.conch).length}）` : '' }}</el-button>
          <el-button
            type="danger"
            plain
            size="small"
            :icon="Delete"
            :loading="deleting === row.conch"
            @click.stop="removeBroken(row)"
            @keyup.enter.stop
          >删除</el-button>
        </div>
      </div>
    </div>
    <HmEmptyState
      v-else-if="!loading && !loadFailed && normalizedKeyword"
      scene="search"
      :title="`没有匹配「${keyword.trim()}」的规则包`"
      data-test="conches-search-empty"
    />
    <HmEmptyState
      v-else-if="!loading && kind === 'auth'"
      scene="shell"
      :title="tab === 'reef' ? '还没有订阅授权器。' : '本机还没有本地授权器。'"
      data-test="authenticators-empty"
    >
      <span v-if="tab === 'reef'" class="hm-muted">
        到<router-link to="/catalog">可订阅规则包</router-link>的「授权器」页签订阅
      </span>
      <span v-else class="hm-muted">可以导入本地授权器</span>
    </HmEmptyState>
    <HmEmptyState
      v-else-if="!loading && !loadFailed && (kind !== 'all' || !pendingOverwrites.length)"
      scene="shell"
      :title="
        kind !== 'all'
          ? `这里没有${kind === 'mcp' ? '原生 MCP' : 'HTTP 规则'}包`
          : tab === 'reef'
            ? '还没有订阅规则包。'
            : '还没有本地规则包。'
      "
      data-test="conches-empty"
    >
      <span v-if="kind === 'all' && tab === 'reef'" class="hm-muted">
        到<router-link to="/catalog">可订阅规则包</router-link>订阅 Reef 上的规则包
      </span>
      <span v-else-if="kind === 'all'" class="hm-muted">可以导入本地规则包</span>
    </HmEmptyState>

    <div v-if="shownCount > pageSize" class="list-pager bottom">
      <el-pagination
        :current-page="page"
        layout="prev, pager, next"
        :pager-count="5"
        :page-size="pageSize"
        :total="shownCount"
        @update:current-page="turnPage"
      />
    </div>

    <el-dialog v-model="historyDialog.open" :title="`历史版本 · ${historyDialog.conch}`" width="min(520px, 94vw)" destroy-on-close data-test="broken-history-dialog">
      <LocalHistoryList
        v-if="historyDialog.conch"
        :entries="historyOf(historyDialog.conch)"
        :error="historyErrors[historyDialog.conch] ?? null"
        :loading-id="restoreLoadingId(historyDialog.conch)"
        :show-title="false"
        @restore="restoreHistory(historyDialog.conch, $event)"
      />
      <template #footer>
        <el-button @click="historyDialog.open = false">关闭</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="report.open" :title="report.title" width="min(600px, 94vw)" destroy-on-close>
      <p v-if="report.summary" class="summary">{{ report.summary }}</p>
      <h4 v-if="report.errors.length" class="issue-title">错误</h4>
      <ul v-if="report.errors.length" class="issues bad">
        <li v-for="(view, i) in shown(report.errors)" :key="`e${i}`" data-test="import-error">
          <el-icon class="mark"><CircleCloseFilled /></el-icon>
          <span class="code">{{ view.code }}</span>
          <span v-if="view.label" class="gloss">{{ view.label }}</span>
          <span v-if="view.location" class="where">{{ view.location }}</span>
          <span class="reason">{{ view.reason }}</span>
        </li>
      </ul>
      <h4 v-if="report.warnings.length" class="issue-title">警告</h4>
      <p v-if="report.warnings.length && !report.errors.length && !report.files.length" class="hm-muted warn-note">警告不阻止保存。</p>
      <ul v-if="report.warnings.length" class="issues warn">
        <li v-for="(view, i) in shown(report.warnings)" :key="`w${i}`" data-test="import-warning">
          <el-icon class="mark"><WarningFilled /></el-icon>
          <span class="code">{{ view.code }}</span>
          <span v-if="view.label" class="gloss">{{ view.label }}</span>
          <span v-if="view.location" class="where">{{ view.location }}</span>
          <span class="reason">{{ view.reason }}</span>
        </li>
      </ul>
      <el-table v-if="report.files.length" :data="report.files" size="small">
        <el-table-column label="文件" min-width="180">
          <template #default="{ row }"><span class="mono">{{ row.file }}</span></template>
        </el-table-column>
        <el-table-column label="结果" min-width="260">
          <template #default="{ row }">
            <template v-if="row.ok">
              <span class="ok">已加载 {{ row.conch }} v{{ row.version }}</span>
              <ul v-if="row.issues?.length" class="issues warn file-warnings">
                <li v-for="(view, i) in shown(row.issues)" :key="`${row.file}-${i}`" data-test="file-warning">
                  <el-icon class="mark"><WarningFilled /></el-icon>
                  <span class="code">{{ view.code }}</span>
                  <span v-if="view.label" class="gloss">{{ view.label }}</span>
                  <span v-if="view.location" class="where">{{ view.location }}</span>
                  <span class="reason">{{ view.reason }}</span>
                </li>
              </ul>
            </template>
            <span v-else class="err">{{ (row.issues ?? []).map((i: ValidationIssue) => i.message).join('；') || '没有加载' }}</span>
          </template>
        </el-table-column>
      </el-table>
      <template #footer>
        <el-button type="primary" @click="report.open = false">知道了</el-button>
      </template>
    </el-dialog>

    <el-drawer
      v-model="trashOpen"
      title="本地规则包回收站"
      size="min(640px, 94vw)"
      destroy-on-close
      data-test="local-trash-drawer"
    >
      <div v-loading="trashLoading" class="trash-drawer">
        <div class="trash-intro-row">
          <p class="hm-muted trash-intro">
            已删除的本地规则包保留 <strong>{{ trashRetentionDays }} 天</strong>，到期自动清理；账号、凭证和配置仍保留。
          </p>
          <el-button
            v-if="trashItems.length"
            type="danger"
            plain
            size="small"
            :loading="trashEmptying"
            data-test="empty-trash-btn"
            @click="emptyTrash"
          >清空回收站</el-button>
        </div>

        <div v-if="!trashLoading && trashItems.length === 0" class="trash-empty hm-muted" data-test="trash-empty">
          回收站是空的。
        </div>

        <div v-else class="trash-list" data-test="trash-list">
          <article
            v-for="item in trashItems"
            :key="item.id"
            class="hm-card trash-item"
            :class="{ 'has-conflict': item.localConflict }"
            :data-test="`trash-item-${item.id}`"
          >
            <div class="trash-head">
              <div class="trash-title-col">
                <div class="trash-title-line">
                  <strong>{{ item.title || item.conch }}</strong>
                  <span class="mono hm-muted">{{ item.conch }}</span>
                  <el-tag v-if="item.version" size="small" effect="plain" class="mono">v{{ item.version }}</el-tag>
                  <KindBadge v-if="item.driver" :kind="item.driver" />
                  <el-tag v-if="item.broken" type="danger" size="small" effect="plain">删除时未通过校验</el-tag>
                  <el-tag v-if="item.hasIcon" type="info" size="small" effect="plain">含自定义图标</el-tag>
                </div>
                <div class="trash-meta hm-muted">
                  <span>删除于 <TimeText :value="item.deletedAt" /></span>
                  <span class="dot">·</span>
                  <span class="trash-remaining" data-test="trash-remaining">{{ remainingLabel(item.expiresAt) }}</span>
                </div>
              </div>
            </div>

            <div v-if="item.localConflict || item.officialExists" class="trash-notices">
              <p v-if="item.localConflict" class="trash-notice warn" data-test="trash-local-conflict">
                <template v-if="item.localBroken">
                  本机已有同名损坏文件；恢复时可选择保留哪一份。
                </template>
                <template v-else-if="item.sameAsCurrentLocal">
                  本机已有同名且内容完全一致的本地包（当前 v{{ item.currentLocalVersion }}）。
                </template>
                <template v-else>
                  本机已有同名本地包（当前 v{{ item.currentLocalVersion ?? '未知' }}）；恢复时可选择保留哪一份。
                </template>
              </p>
              <p v-if="item.officialExists" class="trash-notice info" data-test="trash-official-coexist">
                本机已有同名正式包（v{{ item.officialVersion }}）：恢复后以本地来源并存，不会自动切换生效来源。
              </p>
            </div>

            <div class="trash-actions">
              <el-button
                :type="item.localConflict ? 'warning' : 'primary'"
                size="small"
                :icon="RefreshLeft"
                :loading="acting === trashRestoreKey(item.id)"
                :data-test="`trash-restore-${item.id}`"
                @click="restoreTrash(item)"
              >{{ item.localConflict ? '选择恢复' : '恢复' }}</el-button>
              <el-button
                size="small"
                :icon="Download"
                :data-test="`trash-export-${item.id}`"
                @click="exportTrash(item)"
              >导出 YAML</el-button>
              <el-button
                text
                type="danger"
                size="small"
                :icon="Delete"
                :loading="acting === trashPurgeKey(item.id)"
                :data-test="`trash-purge-${item.id}`"
                @click="purgeTrash(item)"
              >彻底删除</el-button>
            </div>
          </article>
        </div>
      </div>
    </el-drawer>

    <el-dialog
      v-model="trashConflict.open"
      title="本机已有同名规则包"
      width="min(520px, 94vw)"
      destroy-on-close
      data-test="trash-conflict-dialog"
    >
      <div v-if="trashConflict.detail && trashConflict.entry" class="conflict-body">
        <p class="conflict-lead">
          本机已存在同名本地规则包 <strong class="mono">{{ trashConflict.detail.conch }}</strong>，请选择要保留哪一份：
        </p>

        <div class="conflict-choices" data-test="trash-conflict-versions">
          <div class="conflict-choice">
            <div class="conflict-choice-head">
              <span class="conflict-choice-label">当前本地版本</span>
              <el-tag
                :type="trashConflict.detail.localBroken ? 'danger' : 'info'"
                size="small"
                effect="plain"
                class="mono"
              >
                {{ trashConflict.detail.localBroken ? '损坏文件' : versionLabel(trashConflict.detail.currentVersion) }}
              </el-tag>
            </div>
            <p v-if="trashConflict.detail.currentTitle" class="conflict-choice-title">
              {{ trashConflict.detail.currentTitle }}
            </p>
            <p class="hm-muted conflict-choice-desc">
              保持现状，回收站里的旧版本继续留存。
            </p>
          </div>

          <div class="conflict-choice highlight">
            <div class="conflict-choice-head">
              <span class="conflict-choice-label">回收站版本</span>
              <el-tag type="warning" size="small" effect="plain" class="mono">
                {{ versionLabel(trashConflict.detail.restoreVersion) }}
              </el-tag>
            </div>
            <p v-if="trashConflict.detail.restoreTitle || trashConflict.entry.title" class="conflict-choice-title">
              {{ trashConflict.detail.restoreTitle || trashConflict.entry.title }}
            </p>
            <p class="hm-muted conflict-choice-desc">
              恢复此版本生效，当前本地版本自动移入回收站（保留 {{ trashRetentionDays }} 天）。
            </p>
          </div>
        </div>

        <p
          v-if="trashConflict.detail.sameContent"
          class="conflict-note info"
          data-test="trash-conflict-same-content"
        >
          两份 YAML 内容完全一致。
        </p>

        <p
          v-if="conflictSideEffects(trashConflict.detail).length"
          class="conflict-note warn"
          data-test="trash-conflict-effects"
        >
          提示：切换为回收站版本后将自动{{ conflictSideEffects(trashConflict.detail).join('、') }}。
        </p>

        <p
          v-if="trashConflict.detail.officialExists"
          class="hm-muted conflict-tip"
          data-test="trash-conflict-official"
        >
          仅影响本地版本，不影响本机同名正式包（v{{ trashConflict.detail.officialVersion }}）。
        </p>
      </div>
      <template #footer>
        <el-button data-test="trash-conflict-keep-current" @click="trashConflict.open = false">
          保留当前版本
        </el-button>
        <el-button
          type="warning"
          :loading="trashConflict.entry ? acting === trashRestoreKey(trashConflict.entry.id) : false"
          data-test="trash-conflict-confirm"
          @click="confirmTrashConflict"
        >
          恢复此版本
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.load-failed {
  margin-bottom: 16px;
}

/* 卡片上的「更新到」和正文同一字号。 */
.card-action {
  font-size: 12.5px;
}

.updated-meta {
  margin: 0;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 12px;
}

.filters {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px 16px;
  margin-bottom: 14px;
}

.kinds {
  max-width: 100%;
  overflow-x: auto;
}

.search-input {
  width: 220px;
  max-width: 100%;
  margin-left: auto;
}

@media (max-width: 720px) {
  .search-input {
    margin-left: 0;
    width: 100%;
  }
}

.filters :deep(.el-radio-button__inner) {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.tab-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--el-color-warning);
}

.search-key {
  border: 1px solid var(--hm-border);
  padding: 0 5px;
  border-radius: 4px;
  font: 12px/18px monospace;
}

.list-pager.bottom {
  margin: 16px 0 0;
  justify-content: center;
}

.list-pager {
  scroll-margin-top: 72px;
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  align-items: center;
  gap: 6px;
  margin-bottom: 12px;
  font-size: 13px;
}

@media (max-width: 720px) {
  .filters {
    gap: 10px;
  }

  .filters .search-input {
    width: auto;
    flex: 1 1 54%;
  }

  .filters .kinds {
    display: grid;
    width: 100%;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 4px;
  }

  .kinds :deep(.el-radio-button__inner) {
    width: 100%;
    min-height: 32px;
    justify-content: center;
  }

  .search-key {
    display: none;
  }
}

.cards.compact {
  grid-template-columns: minmax(0, 1fr);
  gap: 6px;
}

.compact .conch {
  padding: 10px 16px;
  border-radius: 11px;
  gap: 10px;
}

/* 只有类型标签时放在标题右侧，异常和来源提示较多时整组另起一行。 */
.cards:not(.compact) .conch:has(> .marks > .kind-badge:only-child) {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  grid-template-rows: auto 1fr auto;
}

.cards:not(.compact) .hm-kind-body,
.cards:not(.compact) .foot {
  grid-column: 1 / -1;
}

.conch .hm-kind-water {
  opacity: .17;
  align-self: center;
}

.compact .status {
  width: fit-content;
  padding: 5px 9px;
}

@media (min-width: 1000px) {
  .compact .conch {
    display: grid;
    align-items: center;
    grid-template-columns: minmax(0, 1.25fr) minmax(108px, .8fr) minmax(0, 1.25fr) minmax(180px, 1fr);
    gap: 16px;
  }

  .compact .name strong { font-size: 14px; }

  .compact .top,
  .compact .hm-kind-body,
  .compact .hm-kind-main {
    min-width: 0;
  }

  .compact .foot {
    margin: 0;
    padding: 0;
    border: none;
    justify-content: flex-end;
  }
}

.tab-hint {
  margin: 0 0 12px;
  font-size: 12.5px;
}

.cards {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(min(316px, 100%), 1fr));
  gap: 16px;
}

.conch {
  display: flex;
  flex-direction: column;
  gap: 12px;
  --hm-kind-gap: 8px;
  min-width: 0;
}

.top {
  display: flex;
  align-items: center;
  gap: 12px;
}

.conch > .top {
  align-items: flex-start;
}

.name {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.name strong {
  font-size: 16px;
}

/* 包名过长时省略，类型和异常提示保持可见。 */
.conch .name {
  flex: 1;
}

.conch .name strong,
.conch .name .mono {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.marks {
  display: flex;
  flex-wrap: wrap;
  align-content: flex-start;
  align-items: center;
  gap: 6px;
}

.marks .local {
  margin-left: 0;
  vertical-align: 0;
}

.name .mono {
  font-size: 12px;
}

.status {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 9px 12px;
  border-radius: 9px;
  font-size: 13px;
}

.status.ok {
  padding: 4px 0;
  color: var(--hm-muted);
  font-size: 12.5px;
}

.status.ok .el-icon {
  color: var(--hm-success);
  font-size: 15px;
  flex-shrink: 0;
}

.status.warn {
  background: var(--el-color-warning-light-9);
  color: var(--el-color-warning-dark-2);
}

.status.bad {
  background: var(--el-color-danger-light-9);
  color: var(--el-color-danger-dark-2);
}

.conch.warn {
  border-color: var(--el-color-warning-light-5);
}

.broken {
  border-color: var(--el-color-danger-light-7);
}

.broken-reason {
  margin: -4px 0 0;
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--hm-danger);
  word-break: break-all;
}

.status.idle {
  background: var(--hm-subtle);
  color: var(--hm-muted);
}

.foot {
  margin-top: auto;
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 14px;
  padding-top: 12px;
  border-top: 1px solid var(--hm-border);
  font-size: 12.5px;
}

.foot b {
  color: var(--hm-text);
}

.spacer {
  flex: 1;
}

.manage {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  color: var(--el-color-primary);
  font-weight: 500;
}

html.dark .manage {
  color: var(--hm-brand-soft);
}

.empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 12px;
  padding: 44px 20px;
  text-align: center;
  color: var(--hm-muted);
}

.file {
  display: none;
}

.grant-list,
.pending-list {
  display: flex;
  flex-direction: column;
  gap: 16px;
  margin-bottom: 16px;
}

.grant {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  justify-content: space-between;
  gap: 12px;
}

.grant-meta {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
  overflow-wrap: anywhere;
}

.remember {
  align-self: flex-start;
  margin: 0;
}

.grant-list > .hm-card + .hm-card,
.pending-list > .hm-card + .hm-card,
.trash-list > .hm-card + .hm-card {
  margin-top: 0;
}

.pending {
  display: flex;
  flex-direction: column;
  gap: 12px;
  border-color: var(--el-color-warning-light-5);
}

.versions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px 18px;
  font-size: 13px;
}

.versions b {
  font-weight: 600;
}

.address-label {
  margin-bottom: 6px;
  font-size: 12.5px;
  font-weight: 600;
}

.address-empty {
  margin: 0;
  font-size: 12.5px;
}

.addresses {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.addresses li {
  padding: 6px 10px;
  border-radius: 8px;
  background: var(--hm-subtle);
  word-break: break-all;
}

.pending-meta {
  margin: 0;
  font-size: 13px;
}

.pending-meta b {
  color: var(--hm-text);
  font-weight: 600;
}

.dot {
  margin: 0 6px;
  color: var(--hm-muted);
}

.pending-note {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--hm-muted);
}

.pending-callouts {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.pending-callout {
  margin: 0;
  padding: 8px 11px;
  border-radius: 8px;
  font-size: 12.5px;
  line-height: 1.55;
  border-left: 3px solid transparent;
}

.pending-callout.ok {
  background: var(--el-color-success-light-9);
  color: var(--el-color-success-dark-2);
  border-left-color: var(--el-color-success);
}

.pending-callout.warn {
  background: var(--el-color-warning-light-9);
  color: var(--el-color-warning-dark-2);
  border-left-color: var(--el-color-warning);
}

.pending-callout.bad {
  background: var(--el-color-danger-light-9);
  color: var(--el-color-danger-dark-2);
  border-left-color: var(--el-color-danger);
}

.remember-wrap {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.remember-hint {
  padding-left: 22px;
  font-size: 12px;
}

.pending-conflict {
  margin: 0;
  font-size: 13px;
  line-height: 1.6;
  color: var(--hm-danger);
}

.pending-dropped {
  margin-bottom: 16px;
}

.pending-actions {
  display: flex;
  gap: 8px;
}

.local {
  margin-left: 6px;
  vertical-align: 2px;
}

.reef-off-note,
.update-note {
  margin: -4px 0 0;
  font-size: 12.5px;
  color: var(--hm-warning);
}

.offline-note {
  margin: -4px 0 0;
  font-size: 12.5px;
  color: var(--hm-muted);
}

.summary {
  margin: 0 0 12px;
}

.issue-title {
  margin: 4px 0 8px;
  font-size: 14px;
}

.warn-note {
  margin: -4px 0 8px;
}

.file-warnings {
  margin-top: 8px;
}

.issues {
  list-style: none;
  margin: 0 0 12px;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.issues li {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px 10px;
  padding: 8px 12px;
  border-radius: 8px;
  line-height: 1.55;
  border-left: 3px solid transparent;
}

.issues .mark {
  font-size: 16px;
}

.issues .code,
.issues .where {
  font-family: var(--hm-mono);
  font-size: 12px;
}

.issues .code {
  font-weight: 600;
}

.issues .gloss {
  font-size: 13px;
  font-weight: 600;
}

.issues .reason {
  flex: 1 0 100%;
  font-size: 13px;
}

.issues.bad li {
  color: var(--hm-danger);
  background: var(--el-color-danger-light-9);
  border-left-color: var(--hm-danger);
}

.issues.warn li {
  color: var(--hm-warning);
  background: var(--el-color-warning-light-9);
  border-left-color: var(--hm-warning);
}

.err {
  color: var(--hm-danger);
}

.ok {
  color: var(--el-color-success-dark-2);
}

.trash-count {
  font-weight: 600;
}

.trash-drawer {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.trash-intro-row {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
}

.trash-intro {
  margin: 0;
  font-size: 13px;
  line-height: 1.6;
}

.trash-empty {
  padding: 28px 16px;
  text-align: center;
  border: 1px dashed var(--hm-border);
  border-radius: 10px;
  font-size: 13px;
}

.trash-list {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.trash-item {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 14px 16px;
}

.trash-item.has-conflict {
  border-color: var(--el-color-warning-light-5);
}

.trash-title-line {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px 8px;
}

.trash-meta {
  margin-top: 4px;
  font-size: 12.5px;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px;
}

.trash-remaining {
  color: var(--hm-warning);
  font-weight: 500;
}

.trash-notices {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.trash-notice {
  margin: 0;
  padding: 7px 10px;
  border-radius: 8px;
  font-size: 12.5px;
  line-height: 1.5;
  border-left: 3px solid transparent;
}

.trash-notice.warn {
  background: var(--el-color-warning-light-9);
  color: var(--el-color-warning-dark-2);
  border-left-color: var(--hm-warning);
}

.trash-notice.info {
  background: var(--el-color-info-light-9);
  color: var(--hm-muted);
  border-left-color: var(--el-color-info);
}

.trash-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.conflict-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.conflict-lead {
  margin: 0;
  font-size: 13.5px;
  line-height: 1.6;
}

.conflict-choices {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}

@media (max-width: 520px) {
  .conflict-choices {
    grid-template-columns: 1fr;
  }
}

.conflict-choice {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 12px;
  border-radius: 10px;
  border: 1px solid var(--hm-border);
  background: var(--hm-surface-2);
}

.conflict-choice.highlight {
  border-color: var(--el-color-warning-light-5);
  background: var(--el-color-warning-light-9);
}

.conflict-choice-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.conflict-choice-label {
  font-size: 13px;
  font-weight: 600;
}

.conflict-choice-title {
  margin: 0;
  font-size: 13px;
  font-weight: 500;
}

.conflict-choice-desc {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.5;
}

.conflict-note {
  margin: 0;
  padding: 8px 10px;
  border-radius: 8px;
  font-size: 12.5px;
  line-height: 1.5;
}

.conflict-note.warn {
  background: var(--el-color-warning-light-9);
  color: var(--el-color-warning-dark-2);
}

.conflict-note.info {
  background: var(--el-color-info-light-9);
  color: var(--hm-muted);
}

.conflict-tip {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.5;
}
</style>
