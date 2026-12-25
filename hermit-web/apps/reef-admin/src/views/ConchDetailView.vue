<script setup lang="ts">
import { isAdmin } from '../auth'
import { CircleClose, Delete, EditPen, Picture, Refresh, User, VideoPlay } from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { computed, defineAsyncComponent, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import PageHeader from '@shared/components/PageHeader.vue'
import ConchAvatar from '@shared/components/ConchAvatar.vue'
import MarkdownView from '@shared/components/MarkdownView.vue'
import { ICON_ACCEPT, reefConchIconPath as conchIconPath, validateIconFileClient } from '@shared/conch-icon'
import { ApiError } from '@shared/http'
import { formatTime, notifyError } from '@shared/format'
import { api, type AdminUser, type ConchDetail, type ConchVersion } from '../api'
import FieldTable from '../components/FieldTable.vue'
import CapabilityList from '../components/CapabilityList.vue'
import VersionPanel from '../components/VersionPanel.vue'
import DriverBadge from '../components/DriverBadge.vue'
import McpToolTable from '../components/McpToolTable.vue'
import { authOriginLabel, conchHealth, isMcp, mcpAuthLabels, pullCountHint, pullInstanceCountHint, transportLabels } from '../labels'

const ConchStats = defineAsyncComponent(() => import('../components/ConchStats.vue'))
const IssueReportsPanel = defineAsyncComponent(() => import('../components/IssueReportsPanel.vue'))

const props = defineProps<{ conch: string }>()
const route = useRoute()
const router = useRouter()

const loading = ref(true)
const loadFailed = ref(false)
const detail = ref<ConchDetail | null>(null)
const versions = ref<ConchVersion[]>([])
const missing = ref(false)
const tab = ref(typeof route.query.tab === 'string' && route.query.tab ? route.query.tab : 'overview')
const iconInputRef = ref<HTMLInputElement | null>(null)
const iconBusy = ref(false)
let loadSeq = 0

const readmeState = reactive({
  loading: false,
  saving: false,
  editing: false,
  mode: 'write' as 'write' | 'preview',
  sha256: null as string | null,
  markdown: '',
  draft: '',
  updatedBy: null as string | null,
  updatedAt: null as string | null,
})

const ownerTransfer = reactive({
  open: false,
  loadingUsers: false,
  saving: false,
  users: [] as AdminUser[],
  target: '',
})

const activeUsers = computed(() => ownerTransfer.users.filter((u) => !u.disabled))

const credentialCount = computed(() => Object.keys(detail.value?.credentials ?? {}).length)
const configCount = computed(() => Object.keys(detail.value?.config ?? {}).length)
const capabilityCount = computed(() => Object.keys(detail.value?.actions ?? {}).length)
const mcp = computed(() => (detail.value ? isMcp(detail.value) : false))
const isAuth = computed(() => detail.value?.driver === 'auth')
const toolCount = computed(() => detail.value?.tools?.length ?? 0)
const health = computed(() => conchHealth(detail.value?.calls7d ?? 0, detail.value?.failures7d ?? 0))
const openIssueCount = computed(() => detail.value?.openIssueCount ?? 0)
const issuesTabLabel = computed(() => (openIssueCount.value > 0 ? `故障反馈（${openIssueCount.value}）` : '故障反馈'))
const authLabel = computed(() => {
  const type = detail.value?.upstream?.auth?.type
  return type ? (mcpAuthLabels[type] ?? type) : '未声明'
})
const neverPublished = computed(() => detail.value?.published === false)
const unpublished = computed(() => {
  if (neverPublished.value) {
    return []
  }
  const current = versions.value.find((v) => v.current)
  const currentTime = current ? Date.parse(current.uploadedAt) : Number.NaN
  return versions.value.filter((v) => {
    if (v.current || v.status === 'PUBLISHED') {
      return false
    }
    if (!current || Number.isNaN(currentTime)) {
      return true
    }
    const uploadedTime = Date.parse(v.uploadedAt)
    return Number.isNaN(uploadedTime) ? v.uploadedAt > current.uploadedAt : uploadedTime > currentTime
  })
})

watch(
  () => route.query.tab,
  (value) => {
    const next = typeof value === 'string' && value ? value : 'overview'
    if (tab.value !== next) {
      tab.value = next
    }
  },
)
watch(tab, (value) => {
  if (route.query.tab !== value) {
    void router.replace({ query: { ...route.query, tab: value } })
  }
})

function resetReadmeState() {
  readmeState.loading = false
  readmeState.editing = false
  readmeState.sha256 = null
  readmeState.markdown = ''
  readmeState.draft = ''
  readmeState.updatedBy = null
  readmeState.updatedAt = null
}

function startEditReadme() {
  readmeState.draft = readmeState.markdown
  readmeState.mode = 'write'
  readmeState.editing = true
}

function cancelEditReadme() {
  readmeState.editing = false
  readmeState.draft = ''
}

async function saveReadme(nextMarkdown = readmeState.draft) {
  readmeState.saving = true
  try {
    const saved = await api.saveConchReadme(props.conch, nextMarkdown)
    readmeState.sha256 = saved.sha256
    readmeState.markdown = saved.markdown ?? ''
    readmeState.updatedBy = saved.updatedBy
    readmeState.updatedAt = saved.updatedAt
    readmeState.editing = false
    if (detail.value) {
      detail.value = { ...detail.value, readmeSha256: saved.sha256 }
    }
    ElMessage.success(saved.sha256 ? '使用说明已保存，各 Crab 下次同步时将获取最新说明' : '已清空使用说明')
  } catch (error) {
    notifyError(error)
  } finally {
    readmeState.saving = false
  }
}

async function clearReadme() {
  try {
    await ElMessageBox.confirm('确认清空该规则包的人工使用说明？', '清空使用说明', {
      confirmButtonText: '清空',
      cancelButtonText: '取消',
      type: 'warning',
    })
  } catch {
    return
  }
  await saveReadme('')
}

async function openOwnerTransfer() {
  ownerTransfer.target = detail.value?.ownerClaimed ? (detail.value.owner ?? '') : ''
  ownerTransfer.open = true
  ownerTransfer.loadingUsers = true
  try {
    ownerTransfer.users = await api.users()
  } catch (error) {
    notifyError(error)
    ownerTransfer.users = []
  } finally {
    ownerTransfer.loadingUsers = false
  }
}

async function confirmOwnerTransfer() {
  const target = ownerTransfer.target.trim()
  if (!target) {
    ElMessage.warning('请选择目标负责人')
    return
  }
  ownerTransfer.saving = true
  try {
    const res = await api.transferConchOwner(props.conch, target)
    ownerTransfer.open = false
    ElMessage.success(`已将 ${res.conch} 的负责人变更为 ${res.owner}`)
    await load()
  } catch (error) {
    notifyError(error)
  } finally {
    ownerTransfer.saving = false
  }
}

async function load() {
  const seq = ++loadSeq
  loading.value = true
  missing.value = false
  loadFailed.value = false
  readmeState.editing = false

  let loadedVersions: ConchVersion[]
  try {
    loadedVersions = await api.versions(props.conch)
  } catch (error) {
    if (seq !== loadSeq) return
    if (error instanceof ApiError && error.status === 404) {
      missing.value = true
      versions.value = []
      detail.value = null
      resetReadmeState()
    } else {
      loadFailed.value = true
      notifyError(error)
    }
    readmeState.loading = false
    loading.value = false
    return
  }
  if (seq !== loadSeq) return
  versions.value = loadedVersions

  const hasReadmeApi = typeof api.conchReadme === 'function'
  readmeState.loading = hasReadmeApi

  const [detailRes, readmeRes] = await Promise.allSettled([
    api.conch(props.conch),
    hasReadmeApi ? api.conchReadme(props.conch) : Promise.resolve(null),
  ])
  if (seq !== loadSeq) return

  if (detailRes.status === 'fulfilled') {
    detail.value = detailRes.value
    if (detailRes.value.driver === 'auth' && (tab.value === 'capabilities' || tab.value === 'issues')) {
      tab.value = 'overview'
    }
    if (readmeRes.status === 'fulfilled' && readmeRes.value) {
      readmeState.sha256 = readmeRes.value.sha256
      readmeState.markdown = readmeRes.value.markdown ?? ''
      readmeState.updatedBy = readmeRes.value.updatedBy
      readmeState.updatedAt = readmeRes.value.updatedAt
    } else {
      readmeState.sha256 = null
      readmeState.markdown = ''
      readmeState.updatedBy = null
      readmeState.updatedAt = null
    }
  } else {
    const error = detailRes.reason
    if (error instanceof ApiError && error.status === 404) {
      detail.value = null
      resetReadmeState()
      if (tab.value !== 'stats') {
        tab.value = 'versions'
      }
    } else {
      loadFailed.value = true
      notifyError(error)
    }
  }
  readmeState.loading = false
  loading.value = false
}

/** 故障反馈处理后静默同步概况中的未处理计数，不触发整页重拉和闪烁。 */
async function refreshDetailQuiet() {
  const seq = loadSeq
  try {
    const d = await api.conch(props.conch)
    if (seq !== loadSeq) return
    detail.value = d
  } catch {
    // 静默同步失败不打扰用户
  }
}

function triggerIconUpload() {
  iconInputRef.value?.click()
}

async function onIconFileSelected(event: Event) {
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
    const saved = await api.uploadConchIcon(props.conch, file)
    if (detail.value) {
      detail.value = { ...detail.value, iconSha256: saved.iconSha256 }
    }
    ElMessage.success('图标已更新')
  } catch (error) {
    notifyError(error)
  } finally {
    iconBusy.value = false
  }
}

async function removeIcon() {
  if (!detail.value?.iconSha256) return
  try {
    await ElMessageBox.confirm('确认移除自定义图标并恢复为默认字母头像？', '恢复默认图标', {
      confirmButtonText: '移除图标',
      cancelButtonText: '取消',
      type: 'warning',
    })
  } catch {
    return
  }
  iconBusy.value = true
  try {
    await api.deleteConchIcon(props.conch)
    if (detail.value) {
      detail.value = { ...detail.value, iconSha256: null }
    }
    ElMessage.success('已恢复默认图标')
  } catch (error) {
    notifyError(error)
  } finally {
    iconBusy.value = false
  }
}

const availability = reactive({ open: false, reason: '', saving: false })

function openAvailability() {
  availability.reason = ''
  availability.open = true
}

async function saveAvailability() {
  const reason = availability.reason
    .replace(/[\r\n\t]+/g, ' ')
    .replace(/[\u0000-\u001f\u007f-\u009f]/g, '')
    .trim()
  if (!reason) {
    ElMessage.warning('请填写原因，会记入审计日志')
    return
  }
  const disabling = !detail.value?.disabled
  availability.saving = true
  try {
    if (disabling) {
      await api.disableConch(props.conch, reason)
      ElMessage.success('规则包已停用')
    } else {
      await api.enableConch(props.conch, reason)
      ElMessage.success('规则包已启用')
    }
    availability.open = false
    await load()
  } catch (error) {
    notifyError(error)
  } finally {
    availability.saving = false
  }
}

watch(
  () => props.conch,
  (next, prev) => {
    if (prev !== undefined && next !== prev) {
      detail.value = null
      versions.value = []
      resetReadmeState()
      ownerTransfer.open = false
      availability.open = false
    }
    void load()
  },
  { immediate: true },
)
</script>

<template>
  <div v-loading="loading">
    <PageHeader :title="detail?.title || conch" :description="detail?.description">
      <template #crumbs>
        <router-link to="/conches">规则包目录</router-link>
        <span class="hm-muted"> / {{ conch }}</span>
      </template>
      <template #icon>
        <ConchAvatar :name="conch" :title="detail?.title" :size="48" :icon-path="conchIconPath(conch)" :icon-hash="detail?.iconSha256" />
      </template>
      <template #badge>
        <el-tag v-if="neverPublished" type="info" effect="light" round data-test="unpublished-badge">未发布</el-tag>
        <el-tag v-else-if="detail" :type="detail.disabled ? 'info' : 'success'" effect="light" round class="mono">v{{ detail.version }}</el-tag>
        <el-tag v-if="detail?.disabled" type="warning" effect="light" round class="off">已停用</el-tag>
        <DriverBadge v-if="detail" :driver="detail.driver" size="default" class="off" />
      </template>
      <input
        ref="iconInputRef"
        type="file"
        :accept="ICON_ACCEPT"
        style="display: none"
        data-test="conch-icon-input"
        @change="onIconFileSelected"
      />
      <template v-if="detail?.canEditIcon">
        <el-button :icon="Picture" :loading="iconBusy" data-test="upload-conch-icon-btn" @click="triggerIconUpload">
          {{ detail.iconSha256 ? '更换图标' : '上传图标' }}
        </el-button>
        <el-button
          v-if="detail.iconSha256"
          :icon="Delete"
          plain
          :loading="iconBusy"
          data-test="delete-conch-icon-btn"
          @click="removeIcon"
        >
          恢复默认图标
        </el-button>
      </template>
      <el-button :icon="Refresh" @click="load">刷新</el-button>
      <template v-if="detail && isAdmin">
        <el-button v-if="detail.disabled" type="primary" plain :icon="VideoPlay" @click="openAvailability">启用</el-button>
        <el-button v-else type="danger" plain :icon="CircleClose" @click="openAvailability">停用</el-button>
      </template>
    </PageHeader>

    <el-result v-if="missing" icon="warning" title="规则包不存在" :sub-title="`没有找到名为 ${conch} 的规则包`">
      <template #extra>
        <el-button type="primary" @click="router.push('/conches')">返回目录</el-button>
      </template>
    </el-result>

    <template v-else>
      <el-alert
        v-if="loadFailed"
        type="error"
        show-icon
        :closable="false"
        class="notice"
        :title="detail ? '规则包信息刷新失败，下面是上一次读到的内容' : '规则包信息读取失败'"
        data-test="conch-load-failed"
      >
        <el-button size="small" :loading="loading" @click="load">重试</el-button>
      </el-alert>

      <el-alert v-if="detail?.disabled" type="warning" :closable="false" show-icon class="notice" title="这个规则包已停用">
        <template #default>
          <div>已安装版本仍可调用，但不再下载或更新；停用期间无法发布新版本。</div>
          <div class="reason">
            <template v-if="detail.disabledReason">原因：{{ detail.disabledReason }} · </template>
            {{ detail.disabledBy ?? '—' }} 于 {{ formatTime(detail.disabledAt) }} 停用
          </div>
        </template>
      </el-alert>

      <el-alert
        v-if="!loading && neverPublished"
        type="info"
        :closable="false"
        show-icon
        class="notice"
        data-test="unpublished-notice"
      >
        <template #title>
          这个规则包还未发布。下面是最高的已上传版本
          <span class="mono">v{{ detail?.version }}</span>，Crab 暂时拿不到它。
          <el-button v-if="isAdmin" link type="primary" class="jump" data-test="go-publish" @click="tab = 'versions'">去发布</el-button>
          <template v-else>等管理员发布。</template>
        </template>
      </el-alert>

      <el-alert
        v-if="!loading && !loadFailed && !detail && versions.length"
        type="info"
        :closable="false"
        show-icon
        :title="isAdmin ? '这个规则包还没有发布版本，Crab 暂时拿不到它。在「版本」里发布一个已上传的版本。' : '这个规则包还没有发布版本，Crab 暂时拿不到它，等管理员发布。'"
        class="notice"
      />

      <el-alert
        v-if="!loading && detail && unpublished.length"
        type="warning"
        :closable="false"
        show-icon
        class="notice"
      >
        <template #title>
          有 {{ unpublished.length }} 个新上传的版本还没发布：
          <span class="mono">{{ unpublished.map((v) => `v${v.version}`).join('、') }}</span>
          <el-button v-if="isAdmin" link type="primary" class="jump" data-test="go-publish" @click="tab = 'versions'">去发布</el-button>
        </template>
      </el-alert>

      <el-alert v-if="mcp" type="info" :closable="false" show-icon class="notice" data-test="mcp-notice" title="这是源站提供的原生 MCP">
        <template #default>
          工具与参数均来自源站 MCP，Hermit 只做权限管理和转发；此处展示的是包内快照，源站变更后需更新规则包。
        </template>
      </el-alert>

      <el-tabs v-if="!(loadFailed && !detail)" v-model="tab" class="tabs">
        <el-tab-pane label="概况" name="overview" :disabled="!detail">
          <div v-if="detail" class="hm-grid cols-2">
            <div class="hm-card">
              <div class="hm-card-title"><span>{{ neverPublished ? '尚未发布' : '当前发布版本' }}</span></div>
              <dl class="hm-kv">
                <dt>名称</dt>
                <dd class="mono">{{ detail.conch }}</dd>
                <dt>版本</dt>
                <dd class="mono">v{{ detail.version }}<span v-if="neverPublished" class="hm-muted"> · 最高已上传版本</span></dd>
                <dt>类型</dt>
                <dd><DriverBadge :driver="detail.driver" /></dd>
                <template v-if="detail.authUse">
                  <dt>授权器</dt>
                  <dd data-test="auth-use">
                    <router-link :to="`/conches/${encodeURIComponent(detail.authUse)}`" class="mono">{{ detail.authUse }}</router-link>
                  </dd>
                </template>
                <template v-if="detail.authExports?.length">
                  <dt>导出变量</dt>
                  <dd class="mono" data-test="auth-exports">{{ detail.authExports.join('、') }}</dd>
                </template>
                <dt>最低 Crab 版本</dt>
                <dd class="mono">{{ detail.minCrabVersion }}</dd>
                <template v-if="!mcp">
                  <template v-if="detail.driver !== 'auth'">
                    <dt>老系统地址</dt>
                    <dd class="mono">{{ detail.baseUrl ?? '由 Crab 端配置' }}</dd>
                  </template>
                  <template v-if="detail.authOrigins?.length">
                    <dt>认证地址</dt>
                    <dd data-test="auth-origins">
                      <span class="mono">{{ detail.authOrigins.map(authOriginLabel).join('、') }}</span>
                      <div class="hm-muted">登录步骤还会访问这些地址，账号密码会提交到那里。</div>
                    </dd>
                  </template>
                  <template v-if="detail.authAllowHosts?.length">
                    <dt>允许的业务站点</dt>
                    <dd class="mono" data-test="auth-allow-hosts">{{ detail.authAllowHosts.join('、') }}</dd>
                  </template>
                </template>
                <dt>负责人</dt>
                <dd class="owner-cell" data-test="conch-owner">
                  <span>{{ detail.owner ?? '—' }}</span>
                  <span v-if="!detail.ownerClaimed" class="hm-muted small">（未认领，首位更新者自动成为负责人）</span>
                  <el-button
                    v-if="isAdmin"
                    link
                    type="primary"
                    size="small"
                    :icon="User"
                    data-test="transfer-owner-btn"
                    @click="openOwnerTransfer"
                  >
                    {{ detail.ownerClaimed ? '转让负责人' : '指定负责人' }}
                  </el-button>
                </dd>
                <dt>标签</dt>
                <dd>
                  <el-tag v-for="tag in detail.tags" :key="tag" size="small" class="tag">{{ tag }}</el-tag>
                  <span v-if="!detail.tags.length">—</span>
                </dd>
              </dl>
            </div>
            <div v-if="mcp" class="hm-card" data-test="mcp-upstream">
              <div class="hm-card-title"><span>上游 MCP</span></div>
              <dl class="hm-kv">
                <dt>上游地址</dt>
                <dd class="mono">{{ detail.upstream?.url ?? '—' }}</dd>
                <dt>连接方式</dt>
                <dd>{{ transportLabels[detail.upstream?.transport ?? ''] ?? detail.upstream?.transport ?? '—' }}</dd>
                <dt>认证方式</dt>
                <dd>{{ authLabel }}</dd>
                <dt>允许的主机</dt>
                <dd class="mono">{{ detail.upstream?.allowedHosts.length ? detail.upstream.allowedHosts.join('、') : '—' }}</dd>
                <dt>上游服务</dt>
                <dd>
                  <template v-if="detail.snapshot?.server?.name">
                    {{ detail.snapshot.server.name }}<span v-if="detail.snapshot.server.version" class="mono hm-muted"> v{{ detail.snapshot.server.version }}</span>
                  </template>
                  <template v-else>—</template>
                </dd>
                <dt>协议版本</dt>
                <dd class="mono">{{ detail.snapshot?.protocolVersion ?? '—' }}</dd>
                <dt>工具快照</dt>
                <dd>
                  <template v-if="detail.snapshot?.fetchedAt">
                    {{ formatTime(detail.snapshot.fetchedAt) }}<span class="hm-muted">（写进规则包的时间）</span>
                  </template>
                  <template v-else>未记录</template>
                </dd>
                <dt>工具数</dt>
                <dd>{{ toolCount }}<span v-if="detail.snapshot?.toolsSha256" class="mono hm-muted" :title="detail.snapshot.toolsSha256"> · {{ detail.snapshot.toolsSha256.slice(0, 12) }}</span></dd>
              </dl>
            </div>
            <div class="hm-card" :class="{ 'span-full': mcp }">
              <div class="hm-card-title"><span>更新说明与运行概览</span></div>
              <p v-if="detail.changelog" class="changelog">{{ detail.changelog }}</p>
              <p v-else class="hm-muted">暂无更新说明</p>
              <div class="counts">
                <div v-if="!isAuth" class="metric"><strong>{{ mcp ? toolCount : capabilityCount }}</strong><span class="hm-muted">{{ mcp ? '工具' : '能力' }}</span></div>
                <div class="metric"><strong>{{ credentialCount }}</strong><span class="hm-muted">凭证字段</span></div>
                <div class="metric"><strong>{{ configCount }}</strong><span class="hm-muted">配置项</span></div>
                <div class="metric" :title="`${pullCountHint}，各版本合计`">
                  <strong>{{ detail.pullCount }}</strong><span class="hm-muted">拉取次数</span>
                </div>
                <div class="metric" :title="pullInstanceCountHint" data-test="detail-pull-instances">
                  <strong>{{ detail.pullInstanceCount ?? 0 }}</strong><span class="hm-muted">独立客户端</span>
                </div>
                <template v-if="!isAuth">
                  <button type="button" class="metric metric-btn" data-test="detail-calls-7d" @click="tab = 'stats'">
                    <strong>{{ detail.calls7d ?? 0 }}</strong>
                    <span class="hm-muted metric-label">近 7 天调用<span class="metric-arrow" aria-hidden="true">›</span></span>
                  </button>
                  <button type="button" class="metric metric-btn" data-test="detail-health" @click="tab = 'stats'">
                    <div class="health-val">
                      <strong>{{ health.rateText }}</strong>
                      <el-tag :type="health.tone" size="small" effect="light" round>{{ health.label }}</el-tag>
                    </div>
                    <span class="hm-muted metric-label">近 7 天成功率<span class="metric-arrow" aria-hidden="true">›</span></span>
                  </button>
                  <button
                    type="button"
                    class="metric metric-btn"
                    :class="{ 'metric-warn': openIssueCount > 0 }"
                    :disabled="neverPublished"
                    data-test="detail-open-issues"
                    @click="tab = 'issues'"
                  >
                    <strong>{{ openIssueCount }}</strong>
                    <span class="hm-muted metric-label">待处理反馈<span v-if="!neverPublished" class="metric-arrow" aria-hidden="true">›</span></span>
                  </button>
                </template>
              </div>
              <div
                v-if="!isAuth && !mcp && detail.healthActions?.length"
                class="health-actions-bar"
                data-test="detail-health-actions"
              >
                <span class="hm-muted small">健康检查（只读）：</span>
                <button
                  v-for="(item, idx) in detail.healthActions"
                  :key="`${item.action}-${idx}`"
                  type="button"
                  class="health-action-chip mono"
                  @click="tab = 'capabilities'"
                >
                  <span>{{ item.action }}</span>
                  <span v-if="item.input && Object.keys(item.input).length" class="hm-muted">
                    ({{ JSON.stringify(item.input) }})
                  </span>
                </button>
              </div>
            </div>
          </div>

          <div v-if="detail" v-loading="readmeState.loading" class="hm-card readme-card" data-test="conch-readme-card">
            <div class="hm-card-title">
              <div>
                <span>使用说明</span>
                <span class="hm-muted small readme-sub">仅人工阅读</span>
              </div>
              <el-button
                v-if="detail.canEditReadme && !readmeState.editing"
                size="small"
                plain
                :icon="EditPen"
                data-test="edit-readme-btn"
                @click="startEditReadme"
              >
                {{ readmeState.markdown ? '编辑说明' : '编写说明' }}
              </el-button>
            </div>

            <template v-if="readmeState.editing">
              <div class="readme-editor-bar">
                <el-radio-group v-model="readmeState.mode" size="small" data-test="readme-mode-switch">
                  <el-radio-button value="write">编写</el-radio-button>
                  <el-radio-button value="preview">预览</el-radio-button>
                </el-radio-group>
                <span class="hm-muted small">支持 Markdown（上限 32,000 字符）</span>
              </div>
              <el-input
                v-if="readmeState.mode === 'write'"
                v-model="readmeState.draft"
                type="textarea"
                :rows="10"
                maxlength="32000"
                show-word-limit
                placeholder="例如：&#10;## 使用前准备&#10;- 需要先连接公司 VPN&#10;- 登录凭证填统一认证工号，不是邮箱"
                data-test="readme-editor-input"
              />
              <div v-else class="readme-preview-box" data-test="readme-preview-box">
                <MarkdownView :markdown="readmeState.draft" empty-text="当前预览为空；保存空内容将清空使用说明" />
              </div>
              <div class="readme-editor-actions">
                <el-button
                  v-if="readmeState.markdown"
                  type="danger"
                  plain
                  size="small"
                  :loading="readmeState.saving"
                  data-test="clear-readme-btn"
                  @click="clearReadme"
                >
                  清空说明
                </el-button>
                <span class="spacer" />
                <el-button size="small" :disabled="readmeState.saving" @click="cancelEditReadme">取消</el-button>
                <el-button
                  type="primary"
                  size="small"
                  :loading="readmeState.saving"
                  data-test="save-readme-btn"
                  @click="saveReadme()"
                >
                  保存说明
                </el-button>
              </div>
            </template>

            <template v-else>
              <MarkdownView
                :markdown="readmeState.markdown"
                empty-text="暂未编写使用说明。"
              />
              <div v-if="readmeState.updatedAt" class="hm-muted small readme-meta">
                最近更新：{{ readmeState.updatedBy ?? '—' }} · {{ formatTime(readmeState.updatedAt) }}
              </div>
            </template>
          </div>

          <div v-if="detail" class="hm-card">
            <div class="hm-card-title">
              <span>凭证字段</span>
              <span class="hm-muted small">由各 Crab 账号填写，仅存本地</span>
            </div>
            <FieldTable v-if="credentialCount" :fields="detail.credentials" empty="不需要凭证" />
            <p v-else class="hm-muted empty-inline">不需要凭证</p>
          </div>
          <div v-if="detail" class="hm-card">
            <div class="hm-card-title">
              <span>配置项</span>
              <span class="hm-muted small">在 Crab 端按包填写，所有账号共用</span>
            </div>
            <FieldTable v-if="configCount" :fields="detail.config" empty="没有配置项" with-default />
            <p v-else class="hm-muted empty-inline">暂无配置项</p>
          </div>
        </el-tab-pane>

        <el-tab-pane v-if="!isAuth" :label="mcp ? `工具（${toolCount}）` : `能力（${capabilityCount}）`" name="capabilities" :disabled="!detail">
          <div v-if="detail && mcp" class="hm-card">
            <McpToolTable :tools="detail.tools ?? []" :groups="detail.groups" :actions="detail.actions" />
          </div>
          <CapabilityList v-else-if="detail" :actions="detail.actions" :groups="detail.groups" />
        </el-tab-pane>

        <el-tab-pane :label="`版本（${versions.length}）`" name="versions">
          <VersionPanel :conch="conch" :versions="versions" :loading="loading" :disabled="detail?.disabled" @changed="load" />
        </el-tab-pane>

        <el-tab-pane label="运行统计" name="stats" lazy>
          <ConchStats v-if="!loading && !missing && !loadFailed" :conch="conch" :versions="versions" />
        </el-tab-pane>

        <el-tab-pane
          v-if="!isAuth"
          :label="issuesTabLabel"
          name="issues"
          :disabled="!detail || neverPublished"
          lazy
        >
          <IssueReportsPanel v-if="detail && !neverPublished" :conch="conch" :driver="detail.driver" :current-version="detail.version" @changed="refreshDetailQuiet" />
        </el-tab-pane>
      </el-tabs>
    </template>

    <el-dialog v-model="ownerTransfer.open" :title="`${detail?.ownerClaimed ? '转让' : '指定'}规则包负责人：${conch}`" width="460px" data-test="transfer-owner-dialog">
      <p class="hm-muted owner-dialog-hint">
        变更后仅新负责人可更新此包并管理图标、说明与故障反馈。
      </p>
      <div class="required-label">新负责人 <span class="star">*</span></div>
      <el-select
        v-model="ownerTransfer.target"
        filterable
        :loading="ownerTransfer.loadingUsers"
        placeholder="选择启用中的 Reef 账号"
        style="width: 100%"
        data-test="transfer-owner-select"
      >
        <el-option
          v-for="u in activeUsers"
          :key="u.username"
          :label="`${u.username}（${u.role === 'ADMIN' ? '管理员' : '普通成员'}）`"
          :value="u.username"
        />
      </el-select>
      <template #footer>
        <el-button @click="ownerTransfer.open = false">取消</el-button>
        <el-button type="primary" :loading="ownerTransfer.saving" data-test="transfer-owner-confirm" @click="confirmOwnerTransfer">
          确认变更
        </el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="availability.open" :title="detail?.disabled ? `启用 ${conch}` : `停用 ${conch}`" width="480px">
      <p v-if="detail?.disabled" class="hm-muted">启用后各 Crab 下次同步恢复更新，有新版时由使用者手动更新。</p>
      <p v-else class="hm-muted">
        停用后已安装版本仍可调用，但不再更新，未安装的 Crab 也无法订阅。
      </p>
      <div class="required-label">原因 <span class="star">*</span><span class="hm-muted">必填，会记入审计日志</span></div>
      <el-input
        v-model="availability.reason"
        type="textarea"
        :rows="3"
        maxlength="500"
        show-word-limit
        placeholder="例如：上游系统维护到周五" aria-required="true"
      />
      <template #footer>
        <el-button @click="availability.open = false">取消</el-button>
        <el-button :type="detail?.disabled ? 'primary' : 'danger'" :loading="availability.saving" @click="saveAvailability">
          {{ detail?.disabled ? '启用' : '停用' }}
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.owner-cell {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.owner-dialog-hint {
  margin: 0 0 12px;
  font-size: 13px;
  line-height: 1.6;
}

.readme-card {
  margin-top: 16px;
}

.readme-sub {
  margin-left: 8px;
}

.readme-editor-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 10px;
}

.readme-preview-box {
  min-height: 180px;
  padding: 12px 14px;
  border-radius: 8px;
  border: 1px solid var(--hm-border);
  background: var(--hm-subtle);
}

.readme-editor-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 10px;
}

.spacer {
  flex: 1;
}

.readme-meta {
  margin-top: 12px;
  padding-top: 8px;
  border-top: 1px dashed var(--hm-border);
}

.reason {
  margin-top: 4px;
  color: var(--hm-text);
}

.required-label {
  display: flex;
  gap: 6px;
  align-items: baseline;
  margin: 12px 0 6px;
  font-weight: 500;
}

.required-label .star {
  color: var(--hm-danger);
}

.required-label .hm-muted {
  font-size: 12px;
  font-weight: 400;
}

.off {
  margin-left: 6px;
}

.notice {
  margin-bottom: 12px;
}

.tag {
  margin: 2px 4px 2px 0;
}

.jump {
  margin-left: 8px;
  vertical-align: baseline;
}

.changelog {
  white-space: pre-wrap;
  line-height: 1.7;
  margin: 0;
}

.counts {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(118px, 1fr));
  gap: 10px;
  margin-top: 20px;
  padding-top: 16px;
  border-top: 1px solid var(--hm-border);
}

.metric {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 3px;
  padding: 10px 12px;
  border-radius: 10px;
  background: var(--hm-subtle);
  border: 1px solid var(--hm-border);
}

.metric strong {
  font-size: 21px;
  line-height: 1.25;
  font-variant-numeric: tabular-nums;
}

.metric-btn {
  margin: 0;
  color: inherit;
  font: inherit;
  text-align: left;
  cursor: pointer;
  transition: background-color 0.16s var(--hm-ease), border-color 0.16s var(--hm-ease), transform 0.16s var(--hm-ease);
}

.metric-btn:hover:not(:disabled) {
  background: var(--hm-row-hover);
  border-color: var(--el-color-primary-light-5);
  transform: translateY(-1px);
}

.metric-btn:disabled {
  cursor: default;
  opacity: 0.65;
}

.metric-warn {
  border-color: var(--el-color-warning-light-7);
  background: var(--el-color-warning-light-9);
}

.metric-warn strong {
  color: var(--hm-warning);
}

.health-val {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.span-full {
  grid-column: 1 / -1;
}

.empty-inline {
  margin: 0;
  font-size: 13px;
}

.metric-label {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 12.5px;
}

.metric-arrow {
  opacity: 0.6;
  transition: transform 0.16s var(--hm-ease), opacity 0.16s var(--hm-ease);
}

.metric-btn:hover:not(:disabled) .metric-arrow {
  opacity: 1;
  transform: translateX(2px);
}

.small {
  font-size: 12px;
  font-weight: 400;
}

.hm-grid + .hm-card {
  margin-top: 16px;
}

.health-actions-bar {
  margin-top: 12px;
  padding-top: 12px;
  border-top: 1px solid var(--hm-border);
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.health-action-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px 10px;
  border-radius: 999px;
  border: 1px solid var(--hm-border);
  background: var(--hm-subtle);
  color: var(--hm-text);
  font-size: 12px;
  cursor: pointer;
}

.health-action-chip:hover {
  border-color: var(--el-color-primary);
  color: var(--el-color-primary);
}
</style>
