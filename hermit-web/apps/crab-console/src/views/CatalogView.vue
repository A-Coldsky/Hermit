<script setup lang="ts">
import { Document, Refresh, Search } from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import PageHeader from '@shared/components/PageHeader.vue'
import ConchAvatar from '@shared/components/ConchAvatar.vue'
import HermitDuet from '@shared/components/HermitDuet.vue'
import KindBadge from '@shared/components/KindBadge.vue'
import MarkdownView from '@shared/components/MarkdownView.vue'
import TimeText from '@shared/components/TimeText.vue'
import { crabCatalogIconPath as catalogIconPath } from '@shared/conch-icon'
import { notifyError } from '@shared/format'
import { useNarrow } from '@shared/narrow'
import { api, type Catalog, type CatalogConch } from '../api'
import { notifySameSite } from '../same-site'
import { outcomeLabels, syncReasonLabels } from '../labels'
import { reefConnectedSeq } from '../reef-guide'
import { refreshPending } from '../status'
import ShellSwapLoader from '../components/ShellSwapLoader.vue'
import { subscribeWithAuthenticatorMessage, unsubscribeAuthenticatorMessage, unsubscribeMessage } from '../copy'
import { repairConch, updateConch } from '../update'

/** 手机上不固定操作列：固定列会盖住大半张表，前面几列读不到。 */
const narrow = useNarrow()
const router = useRouter()
const loading = ref(true)
const loadFailed = ref(false)
const syncing = ref(false)
const busy = ref<string | null>(null)
/** 正在订阅安装的那一行，用来显示换壳动画。 */
const installing = ref<string | null>(null)
const catalog = ref<Catalog | null>(null)
/** 同步标为需要修复、但目录还没有 repairRequired 的包（例如指针丢失）。 */
const repairs = ref(new Map<string, string | null>())

const readmeDrawer = reactive({
  open: false,
  loading: false,
  failed: false,
  row: null as CatalogConch | null,
  markdown: '',
})
let readmeSeq = 0

async function openReadme(row: CatalogConch) {
  const seq = ++readmeSeq
  readmeDrawer.row = row
  readmeDrawer.markdown = ''
  readmeDrawer.failed = false
  readmeDrawer.loading = true
  readmeDrawer.open = true
  try {
    const res = await api.catalogReadme(row.conch)
    if (seq !== readmeSeq) return
    readmeDrawer.markdown = res.markdown ?? ''
  } catch (error) {
    if (seq !== readmeSeq) return
    readmeDrawer.failed = true
    notifyError(error)
  } finally {
    if (seq === readmeSeq) {
      readmeDrawer.loading = false
    }
  }
}

async function subscribeFromDrawer() {
  const target = readmeDrawer.row
  if (!target) return
  await subscribe(target)
  const latest = all.value.find((r) => r.conch === target.conch)
  if (latest) {
    readmeDrawer.row = latest
  }
}

function needsRepair(row: CatalogConch): boolean {
  if (row.ruleDisabled) return false
  return row.repairRequired || repairs.value.has(row.conch)
}

function repairReason(row: CatalogConch): string | null {
  return row.repairReason ?? repairs.value.get(row.conch) ?? null
}

/** 页签：可调用的规则包，或只负责登录的授权器。 */
const tab = ref<'packages' | 'authenticators'>('packages')
const subFilter = ref<'all' | 'unsubscribed' | 'subscribed'>('all')
const keyword = ref('')
const all = computed(() => catalog.value?.conches ?? [])
const isAuthenticator = (row: CatalogConch) => row.driver === 'auth'
const packages = computed(() => all.value.filter((r) => !isAuthenticator(r)))
const authenticators = computed(() => all.value.filter(isAuthenticator))
const rows = computed(() => (tab.value === 'authenticators' ? authenticators.value : packages.value))
const filteredRows = computed(() => {
  const q = keyword.value.trim().toLowerCase()
  return rows.value.filter((r) => {
    if (subFilter.value === 'subscribed' && !r.subscribed) return false
    if (subFilter.value === 'unsubscribed' && r.subscribed) return false
    if (!q) return true
    return (
      r.conch.toLowerCase().includes(q) ||
      (r.title ?? '').toLowerCase().includes(q) ||
      (r.description ?? '').toLowerCase().includes(q) ||
      (r.owner ?? '').toLowerCase().includes(q) ||
      (r.authUse ?? '').toLowerCase().includes(q)
    )
  })
})
const subscribedCount = computed(() => rows.value.filter((r) => r.subscribed).length)
const consumersByAuth = computed(() => {
  const map = new Map<string, string[]>()
  for (const pkg of packages.value) {
    if (!pkg.authUse) continue
    const list = map.get(pkg.authUse) ?? []
    list.push(pkg.conch)
    map.set(pkg.authUse, list)
  }
  return map
})

/** 这个包引用的授权器在目录里的那一行；不引用授权器、或目录里没有它时为 null。 */
function authenticatorOf(row: CatalogConch): CatalogConch | null {
  return row.authUse ? authenticators.value.find((r) => r.conch === row.authUse) ?? null : null
}

/** 本机现在生效的授权器（正式的和本地的都算）。 */
const effective = ref<Set<string>>(new Set())

/** 引用的授权器本机还没有：没订阅，也没有同名的授权器（包括本地包）在生效。 */
function missingAuthenticator(row: CatalogConch): CatalogConch | null {
  const target = authenticatorOf(row)
  return target && !target.subscribed && !target.installed && !target.localConflict && !effective.value.has(target.conch)
    ? target
    : null
}

function consumersOf(row: CatalogConch): string[] {
  return consumersByAuth.value.get(row.conch) ?? []
}

function showAuthenticator(name?: string) {
  tab.value = 'authenticators'
  subFilter.value = 'all'
  if (name) {
    keyword.value = name
  }
}

async function load() {
  loading.value = true
  try {
    const [result, status, local] = await Promise.all([
      api.catalog(),
      api.syncStatus().catch(() => null),
      api.authenticators().catch(() => null),
    ])
    catalog.value = result
    effective.value = new Set((local?.authenticators ?? []).map((a) => a.conch))
    repairs.value = new Map(
      (status?.report?.conches ?? []).filter((s) => s.kind === 'REPAIR_REQUIRED').map((s) => [s.conch, s.reason] as const),
    )
    loadFailed.value = false
  } catch (error) {
    loadFailed.value = true
    notifyError(error)
  } finally {
    loading.value = false
  }
}

async function refreshFromReef() {
  syncing.value = true
  try {
    await api.sync()
    await load()
    void refreshPending()
  } catch (error) {
    notifyError(error)
  } finally {
    syncing.value = false
  }
}

async function subscribe(row: CatalogConch) {
  const needed = missingAuthenticator(row)
  if (needed) {
    try {
      await ElMessageBox.confirm(
        subscribeWithAuthenticatorMessage(row.conch, needed.conch),
        `一起订阅授权器 ${needed.title || needed.conch}`,
        { confirmButtonText: '一起订阅', cancelButtonText: '先不订阅', type: 'info' },
      )
    } catch {
      return
    }
  }
  busy.value = row.conch
  installing.value = row.conch
  try {
    if (needed) {
      const first = await api.subscribe(needed.conch)
      if (!first.subscribed) {
        ElMessage.warning(`没有订阅授权器 ${needed.conch}：Reef 上当前不能订阅它，${row.conch} 也没有订阅`)
        await load()
        return
      }
      const firstKind = first.outcome?.kind
      if (firstKind !== 'INSTALLED' && firstKind !== 'SKIPPED_SAME') {
        const firstReason = first.outcome?.reason
        const why = firstKind
          ? `${outcomeLabels[firstKind]?.text ?? firstKind}${firstReason ? `：${syncReasonLabels[firstReason] ?? firstReason}` : ''}`
          : null
        ElMessage.warning(
          `已订阅授权器 ${needed.conch}，但没有安装到本机${why ? `（${why}）` : ''}；${row.conch} 没有订阅，授权器装好后再订阅它`,
        )
        await load()
        return
      }
    }
    const result = await api.subscribe(row.conch)
    const kind = result.outcome?.kind
    const label = kind ? outcomeLabels[kind] : null
    notifySameSite(row.conch, result)
    if (!result.subscribed) {
      ElMessage.warning(`没有订阅 ${row.conch}：Reef 上当前不能订阅这个规则包`)
    } else if (kind === 'INSTALLED' || kind === 'SKIPPED_SAME') {
      ElMessage.success(`已订阅 ${row.conch}，已安装到本机`)
    } else if (!kind) {
      ElMessage.warning(`已订阅 ${row.conch}，但这次没有安装`)
    } else {
      const rawReason = result.outcome?.reason
      const reason = rawReason ? `：${syncReasonLabels[rawReason] ?? rawReason}` : ''
      ElMessage.warning(`已订阅 ${row.conch}，但这次没有安装（${label?.text ?? kind}${reason}）`)
    }
    await load()
    void refreshPending()
  } catch (error) {
    notifyError(error)
    await load()
  } finally {
    busy.value = null
    installing.value = null
  }
}

/** 绑在这个授权器上的业务包账号。读不到时当作没有，不拦着退订。 */
async function boundAccounts(conch: string): Promise<string[]> {
  try {
    const found = (await api.authenticators()).authenticators.find((a) => a.conch === conch && a.source !== 'LOCAL')
    return (found?.accounts ?? []).flatMap((a) => a.consumers.map((c) => `${c.conch}/${c.account}`))
  } catch {
    return []
  }
}

async function unsubscribe(row: CatalogConch) {
  const message = isAuthenticator(row)
    ? unsubscribeAuthenticatorMessage(row.conch, await boundAccounts(row.conch))
    : unsubscribeMessage(row.conch)
  try {
    await ElMessageBox.confirm(
      message,
      `取消订阅 ${row.title || row.conch}`,
      { confirmButtonText: '取消订阅', cancelButtonText: '保留', type: 'warning', confirmButtonType: 'danger' },
    )
  } catch {
    return
  }
  busy.value = row.conch
  try {
    await api.unsubscribe(row.conch)
    ElMessage.success(`已取消订阅 ${row.conch}`)
    await load()
    void refreshPending()
  } catch (error) {
    notifyError(error)
  } finally {
    busy.value = null
  }
}

async function update(row: CatalogConch) {
  busy.value = row.conch
  try {
    if (await updateConch(row)) void refreshPending()
    await load()
  } finally {
    busy.value = null
  }
}

async function repair(row: CatalogConch) {
  busy.value = row.conch
  try {
    if (await repairConch(row.conch, repairReason(row))) void refreshPending()
    await load()
  } finally {
    busy.value = null
  }
}

function open(row: CatalogConch) {
  void router.push(`/conches/${encodeURIComponent(row.conch)}`)
}

onMounted(load)
watch(reefConnectedSeq, () => {
  void load()
})
</script>

<template>
  <div>
    <PageHeader title="可订阅规则包" description="订阅 Reef 上已发布的规则包与授权器；取消订阅时保留本机账号凭证">
      <el-button :icon="Refresh" :loading="syncing" :disabled="catalog?.configured === false" @click="refreshFromReef">从 Reef 刷新</el-button>
    </PageHeader>

    <el-result
      v-if="catalog && !catalog.configured"
      title="还没有连接 Reef"
      sub-title="在「系统设置 → 连接 Reef」导入初始化 JSON 后即可查看；本地规则包不受影响"
    >
      <template #icon>
        <HermitDuet variant="scene" :size="96" status="disconnected" />
      </template>
      <template #extra>
        <el-button type="primary" @click="router.push('/settings/reef')">连接 Reef</el-button>
      </template>
    </el-result>

    <div v-else class="hm-card">
      <el-alert
        v-if="loadFailed"
        type="error"
        show-icon
        :closable="false"
        class="load-failed"
        :title="catalog ? '目录刷新失败，下面是上一次读到的内容' : '目录读取失败'"
        data-test="catalog-load-failed"
      >
        <el-button size="small" :loading="loading" @click="load">重试</el-button>
      </el-alert>
      <div v-if="catalog" class="toolbar">
        <el-radio-group v-model="tab" class="tabs" data-test="kind-tabs">
          <el-radio-button value="packages">规则包 {{ packages.length }}</el-radio-button>
          <el-radio-button value="authenticators">授权器 {{ authenticators.length }}</el-radio-button>
        </el-radio-group>
        <el-radio-group v-model="subFilter" size="small" data-test="catalog-sub-filter">
          <el-radio-button value="all">全部</el-radio-button>
          <el-radio-button value="unsubscribed">未订阅</el-radio-button>
          <el-radio-button value="subscribed">已订阅</el-radio-button>
        </el-radio-group>
        <el-input
          v-model="keyword"
          clearable
          :prefix-icon="Search"
          placeholder="搜索名称、标识、负责人…"
          class="search-input"
          data-test="catalog-search"
        />
      </div>
      <p v-if="catalog && tab === 'authenticators'" class="hm-muted tab-hint">
        授权器只负责统一登录，无调用能力，供业务包绑定使用。
      </p>
      <div v-if="catalog" class="meta hm-muted">
        <span>共 <b class="num">{{ rows.length }}</b> 个，已订阅 <b class="num">{{ subscribedCount }}</b> 个</span>
        <span v-if="catalog.syncedAt">目录更新于 <TimeText :value="catalog.syncedAt" /></span>
        <span v-else>还没有从 Reef 取到目录</span>
      </div>
      <ShellSwapLoader v-if="syncing" label="正在从 Reef 拉取目录…" class="swap" />
      <el-table v-loading="loading" :data="filteredRows" row-key="conch">
        <template #empty>
          {{
            loading
              ? ''
              : loadFailed
                ? '没有读到可订阅目录'
                : keyword.trim() || subFilter !== 'all'
                  ? '没有匹配当前筛选条件的规则包'
                  : catalog?.syncedAt
                    ? tab === 'authenticators' ? 'Reef 上还没有已发布的授权器' : 'Reef 上还没有已发布的规则包'
                    : '点「从 Reef 刷新」获取可订阅的规则包'
          }}
        </template>
        <el-table-column :label="tab === 'authenticators' ? '授权器' : '规则包'" min-width="260">
          <template #default="{ row }">
            <div class="name">
              <ConchAvatar
                :name="row.conch"
                :title="row.title"
                :size="32"
                :icon-path="catalogIconPath(row.conch)"
                :icon-hash="row.iconSha256"
              />
              <div class="text">
                <strong>{{ row.title || row.conch }} <KindBadge :kind="row.driver" /></strong>
                <div class="conch-subline">
                  <span class="mono hm-muted">{{ row.conch }}</span>
                  <span v-if="row.owner" class="hm-muted owner-badge" data-test="catalog-owner">· 负责人 {{ row.owner }}</span>
                </div>
                <span v-if="row.description" class="desc hm-muted">{{ row.description }}</span>
                <span v-if="row.authUse" class="desc" data-test="needs-authenticator">
                  需要授权器
                  <el-button link type="primary" class="mono" @click="showAuthenticator(row.authUse)">{{ row.authUse }}</el-button>
                  <el-tag v-if="missingAuthenticator(row)" type="warning" effect="plain" size="small">本机还没有</el-tag>
                </span>
                <span v-if="isAuthenticator(row) && consumersOf(row).length" class="desc hm-muted" data-test="used-by">
                  关联业务包：{{ consumersOf(row).join('、') }}
                </span>
              </div>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="最新版本" width="110">
          <template #default="{ row }"><span class="mono">{{ row.version ? `v${row.version}` : '—' }}</span></template>
        </el-table-column>
        <el-table-column v-if="tab === 'packages'" label="能力" width="80">
          <template #default="{ row }"><span class="num">{{ row.capabilityCount }}</span></template>
        </el-table-column>
        <el-table-column label="本机状态" min-width="200">
          <template #default="{ row }">
            <ShellSwapLoader v-if="installing === row.conch" compact label="正在换上新壳…" data-test="row-swap" />
            <div v-else class="tags">
              <el-tag v-if="row.localConflict" type="warning" effect="plain" size="small" data-test="local-active-tag">本机同名的本地包生效中</el-tag>
              <el-tag v-if="row.otherReefConflict" type="warning" effect="plain" size="small" data-test="other-reef-conflict-tag">来自其他 Reef</el-tag>
              <el-tag v-if="row.subscribed" type="success" effect="plain" size="small">已订阅</el-tag>
              <el-tag v-else-if="!row.localConflict && !row.otherReefConflict" type="info" effect="plain" size="small">未订阅</el-tag>
              <el-tag v-if="row.ruleDisabled" type="danger" effect="plain" size="small" data-test="rule-disabled-tag">已停用</el-tag>
              <el-tag v-else-if="row.installed && !row.localConflict && !row.repairRequired && !row.otherReefConflict" type="info" effect="plain" size="small" class="mono">
                已安装 v{{ row.installedVersion }}
              </el-tag>
              <span v-if="row.otherReefConflict" class="conflict-hint" data-test="other-reef-conflict-hint">
                本机已安装其他 Reef 的同名包，请先取消订阅后再订阅此包
              </span>
              <span v-if="row.message" class="damage" data-test="repair-message">{{ row.message }}</span>
              <span v-if="row.fixHint" class="damage" data-test="fix-hint">{{ row.fixHint }}</span>
              <el-tag
                v-if="needsRepair(row) && !row.message"
                type="warning"
                effect="plain"
                size="small"
                :title="syncReasonLabels[repairReason(row) ?? ''] ?? repairReason(row) ?? ''"
                data-test="repair-tag"
              >
                需要修复
              </el-tag>
              <el-tag v-if="!needsRepair(row) && row.updateAvailable" type="warning" effect="plain" size="small" class="mono">有新版本 v{{ row.latestVersion }}</el-tag>
              <el-tag v-if="row.disabled" type="warning" effect="plain" size="small">Reef 已停用，本机仍可调用</el-tag>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="236" align="right" :fixed="narrow ? false : 'right'">
          <template #default="{ row }">
            <el-button
              v-if="row.readmeSha256"
              link
              type="info"
              :icon="Document"
              data-test="catalog-readme-btn"
              @click="openReadme(row)"
            >使用说明</el-button>
            <el-button v-if="row.installed && !needsRepair(row)" link type="primary" @click="open(row)">管理</el-button>
            <el-button v-if="needsRepair(row)" link type="warning" :loading="busy === row.conch" data-test="repair" @click="repair(row)">修复</el-button>
            <el-button v-else-if="row.updateAvailable" link type="primary" :loading="busy === row.conch" @click="update(row)">更新</el-button>
            <el-button v-if="row.subscribed" link type="danger" :loading="busy === row.conch" @click="unsubscribe(row)">取消订阅</el-button>
            <el-button v-else link type="primary" :disabled="Boolean(row.otherReefConflict)" :loading="busy === row.conch" data-test="catalog-subscribe" @click="subscribe(row)">订阅</el-button>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <el-drawer
      v-model="readmeDrawer.open"
      :title="readmeDrawer.row ? `${readmeDrawer.row.title || readmeDrawer.row.conch} · 使用说明` : '使用说明'"
      size="min(640px, 94vw)"
      destroy-on-close
      data-test="catalog-readme-drawer"
    >
      <div v-if="readmeDrawer.row" v-loading="readmeDrawer.loading" class="readme-drawer-body">
        <div class="readme-drawer-header">
          <ConchAvatar
            :name="readmeDrawer.row.conch"
            :title="readmeDrawer.row.title"
            :size="40"
            :icon-path="catalogIconPath(readmeDrawer.row.conch)"
            :icon-hash="readmeDrawer.row.iconSha256"
          />
          <div class="readme-drawer-meta">
            <div class="readme-drawer-title">
              <strong>{{ readmeDrawer.row.title || readmeDrawer.row.conch }}</strong>
              <KindBadge :kind="readmeDrawer.row.driver" />
            </div>
            <div class="hm-muted small">
              <span class="mono">{{ readmeDrawer.row.conch }}</span>
              <span v-if="readmeDrawer.row.version" class="mono"> · v{{ readmeDrawer.row.version }}</span>
              <span v-if="readmeDrawer.row.owner"> · 负责人 {{ readmeDrawer.row.owner }}</span>
            </div>
          </div>
          <el-button
            v-if="readmeDrawer.row.subscribed && readmeDrawer.row.installed && !needsRepair(readmeDrawer.row)"
            size="small"
            plain
            type="primary"
            @click="open(readmeDrawer.row)"
          >去管理</el-button>
          <el-button
            v-else-if="!readmeDrawer.row.subscribed"
            size="small"
            type="primary"
            :disabled="Boolean(readmeDrawer.row.otherReefConflict)"
            :loading="busy === readmeDrawer.row.conch"
            data-test="catalog-readme-subscribe"
            @click="subscribeFromDrawer"
          >订阅</el-button>
        </div>

        <p class="hm-muted small readme-drawer-note">仅人工阅读</p>

        <el-alert
          v-if="readmeDrawer.failed"
          type="error"
          :closable="false"
          show-icon
          title="读取使用说明失败，请稍后重试"
        />
        <MarkdownView v-else :markdown="readmeDrawer.markdown" empty-text="暂无使用说明" />
      </div>
    </el-drawer>
  </div>
</template>

<style scoped>
.conch-subline {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.owner-badge {
  font-size: 12px;
}

.readme-drawer-body {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.readme-drawer-header {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
  padding-bottom: 12px;
  border-bottom: 1px solid var(--hm-border);
}

.readme-drawer-meta {
  flex: 1 1 200px;
  min-width: 0;
}

.readme-drawer-title {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.readme-drawer-note {
  margin-bottom: 2px;
}

.small {
  font-size: 12px;
}

.load-failed {
  margin-bottom: 12px;
}

.toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
  margin-bottom: 10px;
}

.tabs {
  margin-bottom: 0;
}

.search-input {
  width: 240px;
  max-width: 100%;
}

.tabs :deep(.el-radio-button__inner) {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.tab-hint {
  margin: 0 0 8px;
  font-size: 12.5px;
}

.meta {
  display: flex;
  flex-wrap: wrap;
  gap: 16px;
  margin-bottom: 8px;
  font-size: 12.5px;
}

.swap {
  margin-bottom: 8px;
}

.meta b {
  color: var(--hm-text);
}

.name {
  display: flex;
  align-items: flex-start;
  gap: 10px;
}

.text {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.text .mono {
  font-size: 12px;
}

.desc {
  font-size: 12px;
  line-height: 1.5;
}

.tags {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  align-items: center;
}

.damage {
  flex-basis: 100%;
  color: var(--el-color-danger);
  font-size: 12px;
  line-height: 1.5;
}

.conflict-hint {
  flex-basis: 100%;
  color: var(--el-color-warning-dark-2);
  font-size: 12px;
  line-height: 1.5;
}
</style>
