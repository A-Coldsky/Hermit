<script setup lang="ts">
import { isAdmin } from '../auth'
import { ArrowRight, Grid, List, Refresh, Search, Upload } from '@element-plus/icons-vue'
import { computed, nextTick, onMounted, ref, shallowRef, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import PageHeader from '@shared/components/PageHeader.vue'
import ConchAvatar from '@shared/components/ConchAvatar.vue'
import HmEmptyState from '@shared/components/HmEmptyState.vue'
import KindShell from '@shared/components/KindShell.vue'
import { reefConchIconPath as conchIconPath } from '@shared/conch-icon'
import { formatTime, notifyError, relativeTime } from '@shared/format'
import { api, type ConchSummary } from '../api'
import DriverBadge from '../components/DriverBadge.vue'
import { isMcp, pullCountHint, pullInstanceCountHint, upstreamHost } from '../labels'

const route = useRoute()
const router = useRouter()
const loading = ref(true)
/** 读取失败和目录为空要分开：失败时不能让人以为规则包没了。 */
const loadFailed = ref(false)
const conches = shallowRef<ConchSummary[]>([])

const queryString = (val: unknown) => (typeof val === 'string' ? val : '')
const initTab = queryString(route.query.tab) === 'authenticators' ? 'authenticators' : 'packages'
const initKindRaw = queryString(route.query.kind)
const initKind = initKindRaw === 'mcp' || initKindRaw === 'http' ? initKindRaw : 'all'
const initSortRaw = queryString(route.query.sort)
const initSort =
  initSortRaw === 'pulls' || initSortRaw === 'clients' || initSortRaw === 'published' ? initSortRaw : 'name'

const keyword = ref(queryString(route.query.q))
const kind = ref<'all' | 'mcp' | 'http'>(initKind)
const sortBy = ref<'name' | 'pulls' | 'clients' | 'published'>(initSort)
function readViewMode(): 'cards' | 'table' {
  try {
    return localStorage.getItem('hermit.reef.conchesView') === 'table' ? 'table' : 'cards'
  } catch {
    return 'cards'
  }
}

const mode = ref<'cards' | 'table'>(readViewMode())
watch(mode, (value) => {
  try {
    localStorage.setItem('hermit.reef.conchesView', value)
  } catch {
    // 隐私模式写不进去只影响下次打开
  }
})

/** 页签：可调用的规则包，或只负责登录的授权器。类型筛选只在规则包页签里。 */
const tab = ref<'packages' | 'authenticators'>(initTab)

const pageSize = 24
const page = ref(1)
const pageStart = ref<HTMLElement>()
const initialPage = Number(queryString(route.query.page))
if (Number.isSafeInteger(initialPage) && initialPage > 1) page.value = initialPage

watch([tab, kind, sortBy, keyword], () => { page.value = 1 })
watch([tab, kind, sortBy, keyword, page], () => {
  const nextQuery: Record<string, string> = {}
  if (tab.value !== 'packages') nextQuery.tab = tab.value
  if (tab.value === 'packages' && kind.value !== 'all') nextQuery.kind = kind.value
  if (sortBy.value !== 'name') nextQuery.sort = sortBy.value
  const q = keyword.value.trim()
  if (q) nextQuery.q = q
  if (page.value > 1) nextQuery.page = String(page.value)
  const curTab = queryString(route.query.tab)
  const curKind = queryString(route.query.kind)
  const curSort = queryString(route.query.sort)
  const curQ = queryString(route.query.q)
  if (
    (nextQuery.page ?? '') !== queryString(route.query.page) ||
    (nextQuery.tab ?? '') !== curTab ||
    (nextQuery.kind ?? '') !== curKind ||
    (nextQuery.sort ?? '') !== curSort ||
    (nextQuery.q ?? '') !== curQ
  ) {
    void router.replace({ query: nextQuery })
  }
})

const isAuthenticator = (s: ConchSummary) => s.driver === 'auth'

interface IndexedConch {
  row: ConchSummary
  host: string | null
  search: string
  publishedMs: number
}

const indexed = computed<IndexedConch[]>(() =>
  conches.value.map((row) => {
    const host = upstreamHost(row.upstream?.url)
    const search = [row.conch, row.title, row.description, row.owner ?? '', host ?? '', ...row.tags]
      .join('\0')
      .toLowerCase()
    const parsed = row.publishedAt ? Date.parse(row.publishedAt) : 0
    return { row, host, search, publishedMs: Number.isNaN(parsed) ? 0 : parsed }
  }),
)

const hostMap = computed(() => new Map(indexed.value.map((item) => [item.row.conch, item.host])))
function hostOf(row: ConchSummary): string | null {
  return hostMap.value.get(row.conch) ?? null
}

const packages = computed(() => indexed.value.filter((item) => !isAuthenticator(item.row)))
const authenticators = computed(() => indexed.value.filter((item) => isAuthenticator(item.row)))

/** 引用每个授权器的规则包，预计算避免模板里 O(N²) 过滤。 */
const consumersMap = computed(() => {
  const map = new Map<string, string[]>()
  for (const { row } of packages.value) {
    if (!row.authUse) continue
    const list = map.get(row.authUse)
    if (list) list.push(row.conch)
    else map.set(row.authUse, [row.conch])
  }
  return map
})
function consumersOf(name: string): string[] {
  return consumersMap.value.get(name) ?? []
}

const filtered = computed(() => {
  const q = keyword.value.trim().toLowerCase()
  const byKind = tab.value === 'authenticators'
    ? authenticators.value
    : kind.value === 'all'
      ? packages.value
      : packages.value.filter((item) => isMcp(item.row) === (kind.value === 'mcp'))
  const matched = !q ? byKind : byKind.filter((item) => item.search.includes(q))
  if (sortBy.value === 'name') {
    return matched.map((item) => item.row)
  }
  const sorted = [...matched]
  sorted.sort((a, b) => {
    if (sortBy.value === 'pulls') {
      const diff = (b.row.pullCount ?? 0) - (a.row.pullCount ?? 0)
      return diff !== 0 ? diff : a.row.conch.localeCompare(b.row.conch)
    }
    if (sortBy.value === 'clients') {
      const diff = (b.row.pullInstanceCount ?? 0) - (a.row.pullInstanceCount ?? 0)
      return diff !== 0 ? diff : (b.row.pullCount ?? 0) - (a.row.pullCount ?? 0) || a.row.conch.localeCompare(b.row.conch)
    }
    return b.publishedMs - a.publishedMs || a.row.conch.localeCompare(b.row.conch)
  })
  return sorted.map((item) => item.row)
})

// 卡片和表格使用同一页，翻页时只挂载当页的图标和组件。
const pageRows = computed(() => filtered.value.slice((page.value - 1) * pageSize, page.value * pageSize))
watch(filtered, rows => {
  page.value = Math.min(page.value, Math.max(1, Math.ceil(rows.length / pageSize)))
})

async function turnPage(value: number) {
  page.value = value
  await nextTick()
  pageStart.value?.focus({ preventScroll: true })
  pageStart.value?.scrollIntoView?.({ block: 'start' })
}

/** 目录本身为空才提示上传；筛选零匹配用另一句，两种视图共用。 */
const emptyText = computed(() => {
  if (loadFailed.value && !conches.value.length) {
    return '没有读到规则包目录'
  }
  if (!conches.value.length) {
    return isAdmin.value ? '还没有规则包，先上传一个 YAML' : '还没有规则包，可点「提交规则包」发起审批'
  }
  if (tab.value === 'authenticators') {
    return keyword.value.trim() ? `没有匹配「${keyword.value}」的授权器` : '暂无授权器'
  }
  if (kind.value === 'all') {
    return keyword.value.trim() ? `没有匹配「${keyword.value}」的规则包` : '暂无业务规则包'
  }
  return `没有符合筛选条件的${kind.value === 'mcp' ? '原生 MCP 规则包' : 'HTTP 规则包'}`
})

async function load() {
  loading.value = true
  try {
    conches.value = await api.conches()
    loadFailed.value = false
  } catch (error) {
    loadFailed.value = true
    notifyError(error)
  } finally {
    loading.value = false
  }
}

function open(row: ConchSummary) {
  void router.push(`/conches/${encodeURIComponent(row.conch)}`)
}

onMounted(load)
</script>

<template>
  <div>
    <PageHeader title="规则包目录" description="团队共享的规则包与授权器目录">
      <el-button :icon="Refresh" @click="load">刷新</el-button>
      <el-button v-if="isAdmin" type="primary" :icon="Upload" @click="router.push('/conches/upload')">上传规则包</el-button>
      <el-button v-else type="primary" :icon="Upload" data-test="user-submit-btn" @click="router.push('/submissions')">提交规则包</el-button>
    </PageHeader>

    <div ref="pageStart" class="hm-toolbar directory" tabindex="-1">
      <el-radio-group v-model="tab" class="tabs" data-test="kind-tabs">
        <el-radio-button value="packages">规则包 {{ packages.length }}</el-radio-button>
        <el-radio-button value="authenticators">授权器 {{ authenticators.length }}</el-radio-button>
      </el-radio-group>
      <span class="spacer" />
      <span v-if="!loading && !(loadFailed && !conches.length)" class="hm-muted count-pill" data-test="conch-count">共 {{ filtered.length }} 个</span>
      <el-radio-group v-model="mode" data-test="view-switch">
        <el-radio-button value="cards" aria-label="卡片视图"><el-icon><Grid /></el-icon></el-radio-button>
        <el-radio-button value="table" aria-label="列表视图"><el-icon><List /></el-icon></el-radio-button>
      </el-radio-group>
    </div>

    <div class="hm-toolbar bar">
      <el-input v-model="keyword" aria-label="筛选规则包或授权器" :prefix-icon="Search" placeholder="按名称、标题、负责人或标签筛选" clearable class="search" />
      <el-radio-group v-if="tab === 'packages'" v-model="kind" data-test="kind-filter">
        <el-radio-button value="all">全部</el-radio-button>
        <el-radio-button value="mcp">原生 MCP</el-radio-button>
        <el-radio-button value="http">HTTP 规则</el-radio-button>
      </el-radio-group>
      <el-select v-model="sortBy" class="sort-pick" data-test="sort-select" aria-label="排序方式">
        <el-option value="name" label="按名称" />
        <el-option value="pulls" label="最多拉取" />
        <el-option value="clients" label="最多客户端" />
        <el-option value="published" label="最近发布" />
      </el-select>
      <span class="spacer" />
      <el-pagination
        v-if="filtered.length > pageSize" v-model:current-page="page" size="small"
        layout="prev, pager, next" :pager-count="5" :page-size="pageSize" :total="filtered.length"
        data-test="conch-pages"
      />
    </div>

    <el-alert
      v-if="loadFailed"
      type="error"
      show-icon
      :closable="false"
      class="load-failed"
      :title="conches.length ? '规则包目录刷新失败，下面是上一次读到的内容' : '规则包目录读取失败'"
      data-test="catalog-load-failed"
    >
      <el-button size="small" :loading="loading" @click="load">重试</el-button>
    </el-alert>

    <template v-if="loading && !conches.length">
      <div v-if="mode === 'cards'" data-test="catalog-loading">
        <p class="loading-label">加载中</p>
        <div class="cards">
          <div v-for="n in 3" :key="n" class="hm-card"><el-skeleton :rows="3" animated /></div>
        </div>
      </div>
      <div v-else class="hm-card" data-test="catalog-loading">
        <p class="loading-label">加载中</p>
        <el-skeleton :rows="4" animated />
      </div>
    </template>

    <template v-else-if="mode === 'cards'">
      <div v-if="filtered.length" class="cards">
        <RouterLink v-for="row in pageRows" :key="row.conch" :to="`/conches/${encodeURIComponent(row.conch)}`" class="hm-card conch" :class="{ off: row.disabled }">
          <div class="top">
            <ConchAvatar :name="row.conch" :title="row.title" :icon-path="conchIconPath(row.conch)" :icon-hash="row.iconSha256" />
            <div class="name">
              <strong :title="row.title || row.conch">{{ row.title || row.conch }}</strong>
              <div class="identifier">
                <span class="mono hm-muted" :title="row.conch">{{ row.conch }}</span>
                <span v-if="row.version" class="version" :title="row.version">v{{ row.version }}</span>
              </div>
            </div>
            <DriverBadge :driver="row.driver" />
          </div>
          <div class="kind">
            <el-tag v-if="row.disabled" type="warning" size="small">已停用</el-tag>
            <el-tag v-if="!row.version" type="info" size="small">未发布</el-tag>
            <el-tag
              v-if="(row.openIssueCount ?? 0) > 0"
              type="warning"
              size="small"
              effect="light"
              round
              data-test="open-issues-badge"
              :title="`有 ${row.openIssueCount} 条待处理故障反馈`"
            >
              {{ row.openIssueCount }} 条反馈待处理
            </el-tag>
            <span v-if="isMcp(row)" class="mono hm-muted host" data-test="upstream-host">{{ hostOf(row) ?? '上游地址未填' }}</span>
            <span v-if="row.authUse" class="mono hm-muted host" data-test="auth-use">授权器：{{ row.authUse }}</span>
            <span v-if="row.driver === 'auth' && consumersOf(row.conch).length" class="mono hm-muted host" data-test="used-by">被引用：{{ consumersOf(row.conch).join('、') }}</span>
          </div>
          <p class="desc">{{ row.description || '暂无简介' }}</p>
          <div v-if="row.tags.length" class="tags">
            <el-tag v-for="tag in row.tags" :key="tag" size="small" type="info" effect="light">{{ tag }}</el-tag>
          </div>
          <KindShell :kind="row.driver" :size="34" class="hm-kind-water" aria-hidden="true" />
          <div class="foot hm-muted">
            <div class="foot-stats">
              <span v-if="row.driver !== 'auth'"><b class="num">{{ row.capabilityCount }}</b> 个{{ isMcp(row) ? '工具' : '能力' }}</span>
              <span :title="`${pullCountHint}，各版本合计`">拉取次数 <b class="num">{{ row.pullCount }}</b></span>
              <span :title="pullInstanceCountHint" data-test="pull-instance-count">客户端 <b class="num">{{ row.pullInstanceCount ?? 0 }}</b></span>
            </div>
            <div class="foot-meta">
              <span class="foot-owner" :title="row.owner ?? undefined">{{ row.owner ?? '未指定负责人' }}</span>
              <span class="foot-right">
                <span v-if="row.publishedAt">{{ relativeTime(row.publishedAt) }}发布</span>
                <el-icon class="go"><ArrowRight /></el-icon>
              </span>
            </div>
          </div>
        </RouterLink>
      </div>
      <HmEmptyState
        v-else-if="!loading"
        :scene="keyword.trim() ? 'search' : 'shell'"
        :title="emptyText"
      >
        <el-button v-if="isAdmin && !conches.length && !loadFailed" type="primary" :icon="Upload" @click="router.push('/conches/upload')">上传规则包</el-button>
      </HmEmptyState>
    </template>

    <div v-else class="hm-card directory-table">
      <el-table v-loading="loading" :data="pageRows" row-key="conch" row-class-name="clickable" @row-click="open">
        <template #empty>{{ emptyText }}</template>
        <el-table-column label="规则包" min-width="165">
          <template #default="{ row }">
            <div class="row-name">
              <ConchAvatar :name="row.conch" :title="row.title" :size="32" :icon-path="conchIconPath(row.conch)" :icon-hash="row.iconSha256" />
              <div class="name">
                <strong :title="row.title || row.conch">{{ row.title || row.conch }}</strong>
                <span class="mono hm-muted" :title="row.conch">{{ row.conch }}</span>
              </div>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="类型" min-width="106" show-overflow-tooltip>
          <template #default="{ row }">
            <DriverBadge :driver="row.driver" />
            <div v-if="isMcp(row)" class="mono hm-muted host">{{ hostOf(row) ?? '上游地址未填' }}</div>
            <div v-if="row.driver === 'auth' && consumersOf(row.conch).length" class="mono hm-muted host">被引用：{{ consumersOf(row.conch).join('、') }}</div>
          </template>
        </el-table-column>
        <el-table-column label="当前版本" min-width="98">
          <template #default="{ row }">
            <span v-if="row.version" class="mono">v{{ row.version }}</span>
            <el-tag v-else type="info" effect="plain">未发布</el-tag>
            <el-tag v-if="row.disabled" type="warning" effect="plain" class="off">已停用</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="能力/工具" width="78" align="right">
          <template #default="{ row }">{{ row.driver === 'auth' ? '—' : row.capabilityCount }}</template>
        </el-table-column>
        <el-table-column prop="pullCount" label="拉取" min-width="59" align="right">
          <template #header><span :title="`${pullCountHint}，各版本合计`">拉取</span></template>
        </el-table-column>
        <el-table-column label="客户端" min-width="59" align="right">
          <template #header><span :title="pullInstanceCountHint">客户端</span></template>
          <template #default="{ row }">{{ row.pullInstanceCount ?? 0 }}</template>
        </el-table-column>
        <el-table-column label="待处理" min-width="59" align="right">
          <template #default="{ row }">
            <el-tag v-if="(row.openIssueCount ?? 0) > 0" type="warning" size="small" effect="light" round>{{ row.openIssueCount }}</el-tag>
            <span v-else class="hm-muted">0</span>
          </template>
        </el-table-column>
        <el-table-column label="负责人" min-width="80" show-overflow-tooltip>
          <template #default="{ row }">{{ row.owner ?? '—' }}</template>
        </el-table-column>
        <el-table-column label="标签" min-width="96">
          <template #default="{ row }">
            <el-tag v-for="tag in row.tags" :key="tag" size="small" class="tag">{{ tag }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="发布时间" min-width="99">
          <template #default="{ row }">
            <span :title="formatTime(row.publishedAt)">{{ row.publishedAt ? relativeTime(row.publishedAt) : '—' }}</span>
          </template>
        </el-table-column>
      </el-table>
    </div>
    <el-pagination
      v-if="filtered.length > pageSize" class="pager-bottom" size="small"
      layout="prev, pager, next" :pager-count="5" :page-size="pageSize" :total="filtered.length"
      :current-page="page" @update:current-page="turnPage"
    />
  </div>
</template>

<style scoped>
.directory {
  scroll-margin-top: 72px;
  margin-bottom: 10px;
}

.pager-bottom {
  justify-content: center;
  margin-top: 16px;
}

.tabs :deep(.el-radio-button__inner) {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.load-failed {
  margin-bottom: 12px;
}
.search {
  flex: 1 1 250px;
  max-width: 390px;
}

.sort-pick {
  width: 128px;
}

.bar {
  margin-bottom: 16px;
}

.cards {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(min(320px, 100%), 1fr));
  gap: 16px;
}

.conch {
  position: relative;
  display: flex;
  flex-direction: column;
  gap: 10px;
  min-width: 0;
  color: inherit;
}

.conch > .hm-kind-water {
  position: absolute;
  bottom: 88px;
  right: 18px;
  opacity: .17;
}

.identifier {
  display: flex;
  align-items: center;
  gap: 8px;
}

.version {
  flex: none;
  font-size: 12px;
  max-width: 48%;
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
  color: var(--el-color-primary);
}

.conch .kind:empty { display: none; }

.top {
  display: flex;
  align-items: flex-start;
  gap: 12px;
}

.top .name {
  flex: 1;
  min-width: 0;
}

.top strong {
  font-size: 16px;
}

/* 卡片上名字和包标识各占一行，放不下的用省略号，全名在 title 里。 */
.conch .name strong,
.conch .name .mono {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.desc {
  margin: 0;
  color: var(--hm-muted);
  line-height: 1.6;
  font-size: 13px;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  padding-right: 34px;
}

.kind {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

/* 卡片里类型行放不下时，上游地址或授权器名折到徽标下面一行，不截断成省略号。 */
.conch .kind {
  flex-wrap: wrap;
  align-content: flex-start;
  gap: 4px 8px;
}

.host {
  max-width: 100%;
  font-size: 12px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.tags {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  padding-right: 36px;
}

.foot {
  margin-top: auto;
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding-top: 10px;
  border-top: 1px solid var(--hm-border);
  font-size: 12.5px;
}

.foot-stats {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 12px;
}

.foot-meta {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  font-size: 12px;
}

.foot-owner {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  min-width: 0;
}

.foot-right {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
  white-space: nowrap;
}

.foot b {
  color: var(--hm-text);
}

.spacer {
  flex: 1;
}

.go {
  color: var(--el-color-primary);
  transition: transform 0.15s;
}

html.dark .go {
  color: var(--hm-brand-soft);
}

.conch.off {
  background: var(--hm-subtle);
  opacity: 0.78;
}

.conch:hover .go {
  transform: translateX(3px);
}

.empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 14px;
  padding: 48px 20px;
  color: var(--hm-muted);
}

.loading-label {
  margin: 0 0 12px;
  color: var(--hm-muted);
}

.directory-table {
  padding: 12px;
}

.directory-table :deep(.el-table .cell) {
  padding-inline: 7px;
  line-height: 20px;
}

.directory-table :deep(.el-table td.el-table__cell) {
  padding-block: 9px;
}

.row-name strong,
.row-name .mono {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.row-name strong {
  color: var(--hm-text);
}

.row-name {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}

.name {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.name .mono {
  font-size: 12px;
}

.tag {
  margin: 2px 4px 2px 0;
}

.count-pill {
  font-size: 12.5px;
}

:deep(.clickable) {
  cursor: pointer;
}

.el-tag.off {
  margin-left: 2px;
}
</style>
