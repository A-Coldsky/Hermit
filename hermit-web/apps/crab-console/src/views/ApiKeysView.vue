<script setup lang="ts">
import TimeText from '@shared/components/TimeText.vue'
import { CopyDocument, Plus, Refresh } from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { computed, onMounted, reactive, ref, watch } from 'vue'
import PageHeader from '@shared/components/PageHeader.vue'
import { copyText, notifyError, relativeTime } from '@shared/format'
import { buildGroupTree, flattenGroups, groupMatches } from '@shared/groups'
import { useNarrow } from '@shared/narrow'
import { api, type ApiKey, type CreatedApiKey, type ConchDetail } from '../api'
import { connectPrompt } from '../connect'

const narrow = useNarrow()
const loading = ref(true)
/** 读取失败和「一把都没有」要分开：失败时不能让人以为 Key 没了。 */
const loadFailed = ref(false)
const promptOpen = ref(false)
const conchesLoaded = ref(false)
const keys = ref<ApiKey[]>([])
const showRevoked = ref(false)
const conchDetails = ref<ConchDetail[]>([])
const detailCache = new Map<string, { fingerprint: string; detail: ConchDetail }>()
let conchesSeq = 0

const form = reactive({
  open: false,
  saving: false,
  name: '',
  readOnly: true,
  all: false,
  devTools: false,
  conches: [] as string[],
  groups: [] as string[],
  actions: [] as string[],
})
const editingKey = ref<ApiKey | null>(null)
const isEditing = computed(() => editingKey.value !== null)
const created = ref<CreatedApiKey | null>(null)

const localNames = computed(() => conchDetails.value.filter((s) => s.source === 'LOCAL').map((s) => s.conch))
const endpoint = computed(() => `${window.location.origin}/mcp`)
/** HTTP 调用示例。能力清单和参数在 /openapi.json。 */
const openapiExample = computed(() => {
  const origin = window.location.origin
  return [
    `curl -H "Authorization: Bearer <API Key>" \\`,
    `  "${origin}/api/<规则包>/<能力>?参数=值"`,
    '',
    `# 全部能力和参数：${origin}/openapi.json`,
  ].join('\n')
})
const clientExample = computed(() => `{
  "mcpServers": {
    "hermit": {
      "type": "http",
      "url": "${endpoint.value}",
      "headers": { "Authorization": "Bearer <API Key>" }
    }
  }
}`)

const connectText = computed(() => connectPrompt(endpoint.value))

function conchLabel(s: ConchDetail): string {
  return s.title ? `${s.title}（${s.conch}）` : s.conch
}

const visible = computed(() => keys.value.filter((k) => showRevoked.value || !k.revokedAt))

const selectedConches = computed(() =>
  conchDetails.value.filter((s) => !form.conches.length || form.conches.includes(s.conch)),
)

function parentCovered(value: string): boolean {
  const colon = value.indexOf(':')
  if (colon <= 0) return false
  const conch = value.slice(0, colon)
  const path = value.slice(colon + 1)
  const slash = path.indexOf('/')
  if (slash <= 0) return false
  const parent = `${conch}:${path.slice(0, slash)}`
  return form.groups.includes(parent)
}

function actionCoveredByGroup(conch: string, group: string | null | undefined): boolean {
  if (!group) return false
  const prefix = `${conch}:`
  return form.groups.some((entry) => entry.startsWith(prefix) && groupMatches(group, entry.slice(prefix.length)))
}

const groupOptions = computed(() =>
  selectedConches.value
    .filter((s) => s.groups && s.groups.length)
    .map((s) => ({
      key: s.conch,
      label: s.title || s.conch,
      options: flattenGroups(s.groups)
        .map((g) => {
          const count = s.capabilities.filter(
            (c) => (!form.readOnly || c.readOnly) && groupMatches(c.group, g.path),
          ).length
          const value = `${s.conch}:${g.path}`
          return {
            value,
            label: `${s.conch}:${g.path}`,
            title: g.title,
            fullTitle: g.fullTitle,
            depth: g.depth,
            count,
            covered: parentCovered(value),
          }
        })
        .filter((opt) => opt.count > 0),
    }))
    .filter((section) => section.options.length),
)

const hasAnyGroups = computed(() => groupOptions.value.length > 0 || (isEditing.value && form.groups.length > 0))

const actionOptions = computed(() => {
  const sections: {
    key: string
    label: string
    options: { value: string; label: string; title: string; covered: boolean }[]
  }[] = []
  for (const s of selectedConches.value) {
    const eligible = s.capabilities.filter((c) => !form.readOnly || c.readOnly)
    if (!eligible.length) continue
    const conchTitle = s.title || s.conch
    const tree = buildGroupTree(s.groups, eligible, (c) => c.group)
    const mapCap = (c: (typeof eligible)[number]) => ({
      value: `${s.conch}.${c.action}`,
      label: `${s.conch}.${c.action}`,
      title: c.title,
      covered: actionCoveredByGroup(s.conch, c.group),
    })
    if (!tree.hasGroups) {
      sections.push({ key: s.conch, label: conchTitle, options: eligible.map(mapCap) })
      continue
    }
    if (tree.topLevel.length) {
      sections.push({ key: `${s.conch}::__top__`, label: `${conchTitle} · 顶层能力`, options: tree.topLevel.map(mapCap) })
    }
    for (const g of tree.groups) {
      if (g.direct.length) {
        sections.push({ key: `${s.conch}::${g.path}`, label: `${conchTitle} / ${g.title}`, options: g.direct.map(mapCap) })
      }
      for (const c of g.children) {
        if (c.all.length) {
          sections.push({ key: `${s.conch}::${c.path}`, label: `${conchTitle} / ${g.title} / ${c.title}`, options: c.all.map(mapCap) })
        }
      }
    }
  }
  return sections
})

const validConchNames = computed(() => new Set(conchDetails.value.map((s) => s.conch)))
const validGroupValues = computed(() => new Set(groupOptions.value.flatMap((g) => g.options.map((o) => o.value))))
const validActionValues = computed(() => new Set(actionOptions.value.flatMap((g) => g.options.map((o) => o.value))))

/** 编辑已有 Key 时，把不在当前已安装规则包或当前只读选项中的历史条目显式标出，绝不静默清空以免悄悄扩大范围。 */
const staleConches = computed(() =>
  isEditing.value && conchesLoaded.value && !form.all
    ? form.conches.filter((c) => !validConchNames.value.has(c))
    : [],
)
const staleGroups = computed(() =>
  isEditing.value && conchesLoaded.value && !form.all
    ? form.groups.filter((g) => !validGroupValues.value.has(g))
    : [],
)
const staleActions = computed(() =>
  isEditing.value && conchesLoaded.value && !form.all
    ? form.actions.filter((a) => !validActionValues.value.has(a))
    : [],
)
const staleItems = computed(() => [...staleConches.value, ...staleGroups.value, ...staleActions.value])

// 创建模式下切换只读、收窄规则包或重新加载规则包后，及时清掉已经不在可选项里的分组和能力，避免残留项误触发本地包补齐。
// 编辑模式下保留历史条目并由上方 stale-scope-warning 显式提示，防止静默删空 actions 把单能力 Key 误扩大成整包 Key。
watch(
  () => [form.readOnly, form.conches.join('\0'), conchesLoaded.value, conchDetails.value] as const,
  () => {
    if (!conchesLoaded.value || isEditing.value) return
    const validGroups = validGroupValues.value
    const nextGroups = form.groups.filter((g) => validGroups.has(g))
    if (nextGroups.length !== form.groups.length) {
      form.groups = nextGroups
    }
    const validActions = validActionValues.value
    const nextActions = form.actions.filter((a) => validActions.has(a))
    if (nextActions.length !== form.actions.length) {
      form.actions = nextActions
    }
  },
)

const referencedConches = computed(() => {
  const referenced = new Set<string>()
  const validGroups = validGroupValues.value
  const validActions = validActionValues.value
  for (const g of form.groups) {
    if (conchesLoaded.value && !validGroups.has(g)) continue
    const colon = g.indexOf(':')
    if (colon > 0) referenced.add(g.slice(0, colon))
  }
  for (const a of form.actions) {
    if (conchesLoaded.value && !validActions.has(a)) continue
    const dot = a.indexOf('.')
    if (dot > 0) referenced.add(a.slice(0, dot))
  }
  return [...referenced]
})

/** 选了本地包的分组或能力、但没有在「允许的规则包」点名该本地包时，提示并支持一键补齐。 */
const missingLocalConches = computed(() => {
  if (form.all || !localNames.value.length) return []
  const localSet = new Set(localNames.value)
  return referencedConches.value.filter((name) => localSet.has(name) && !form.conches.includes(name))
})

function includeMissingLocals() {
  // 若「允许的规则包」原本留空，补齐本地包的同时也补上已选分组/能力涉及的正式包，避免非空 conches 意外把它们排除。
  const toAdd = form.conches.length ? missingLocalConches.value : referencedConches.value
  form.conches = [...new Set([...form.conches, ...toAdd])]
}

async function load() {
  loading.value = true
  try {
    keys.value = (await api.apiKeys()).apiKeys
    loadFailed.value = false
  } catch (error) {
    loadFailed.value = true
    notifyError(error)
  } finally {
    loading.value = false
  }
}

async function loadConches() {
  const seq = ++conchesSeq
  try {
    const list = (await api.conches()).conches.filter((s) => s.ruleDisabled !== true)
    const toFetch = list.filter((s) => {
      const fp = `${s.source}:${s.version}:${s.updatedAt ?? ''}:${s.capabilityCount}`
      const cached = detailCache.get(s.conch)
      return !cached || cached.fingerprint !== fp
    })
    const fetched = new Map<string, ConchDetail>()
    let firstError: unknown = null
    if (toFetch.length) {
      const concurrency = Math.min(5, toFetch.length)
      let cursor = 0
      const workers = Array.from({ length: concurrency }, async () => {
        while (cursor < toFetch.length) {
          const summary = toFetch[cursor++]
          try {
            const detail = await api.conch(summary.conch)
            if (seq !== conchesSeq) return
            const fp = `${summary.source}:${summary.version}:${summary.updatedAt ?? ''}:${summary.capabilityCount}`
            detailCache.set(summary.conch, { fingerprint: fp, detail })
            fetched.set(summary.conch, detail)
          } catch (reason) {
            if (seq !== conchesSeq) return
            if (firstError === null) firstError = reason
          }
        }
      })
      await Promise.all(workers)
      if (seq !== conchesSeq) return
    }
    if (seq !== conchesSeq) return
    const loaded: ConchDetail[] = []
    for (const s of list) {
      const detail = fetched.get(s.conch) ?? detailCache.get(s.conch)?.detail
      if (detail && detail.ruleDisabled !== true) {
        loaded.push(detail)
      }
    }
    conchDetails.value = loaded
    conchesLoaded.value = true
    if (firstError !== null) {
      notifyError(firstError)
    }
  } catch (error) {
    if (seq !== conchesSeq) return
    notifyError(error)
  }
}

function openCreate() {
  editingKey.value = null
  Object.assign(form, { open: true, name: '', readOnly: true, all: false, devTools: false, conches: [], groups: [], actions: [] })
  void loadConches()
}

function openEdit(key: ApiKey) {
  editingKey.value = key
  Object.assign(form, {
    open: true,
    name: key.name,
    readOnly: Boolean(key.scope.readOnly),
    all: Boolean(key.scope.all),
    devTools: Boolean(key.scope.devTools),
    conches: [...(key.scope.conches ?? [])],
    groups: [...(key.scope.groups ?? [])],
    actions: [...(key.scope.actions ?? [])],
  })
  void loadConches()
}

function describeEscalations(prev: ApiKey['scope'], next: { all: boolean; readOnly: boolean; devTools: boolean }): string[] {
  const items: string[] = []
  if (!prev.all && next.all) {
    items.push('扩大为「全部权限」（包含本机所有现有及未来规则包，包括本地规则包）')
  }
  if (prev.readOnly && !next.readOnly) {
    items.push('取消「仅只读能力」限制（允许调用写操作与敏感能力）')
  }
  if (!prev.devTools && next.devTools) {
    items.push('开启「开发者工具」（允许通过 MCP 校验、保存本地规则包及查看开发追踪）')
  }
  return items
}

async function submitForm() {
  if (!form.name.trim()) {
    ElMessage.warning('请填写名称')
    return
  }
  const editing = editingKey.value
  const validGroups = validGroupValues.value
  const rawGroups = form.all ? [] : (editing ? form.groups : form.groups.filter((g) => validGroups.has(g)))
  // 一级分组已经覆盖其二级子组，去掉冗余子组保持范围简洁。
  const groups = rawGroups.filter((g) => {
    const colon = g.indexOf(':')
    const path = g.slice(colon + 1)
    const slash = path.indexOf('/')
    return slash < 0 || !rawGroups.includes(`${g.slice(0, colon)}:${path.slice(0, slash)}`)
  })
  const validActions = validActionValues.value
  const actions = form.all ? [] : (editing ? form.actions : form.actions.filter((a) => validActions.has(a)))
  const conches = form.all ? [] : form.conches
  if (!form.all && !conches.length && !groups.length && !actions.length) {
    ElMessage.warning(
      hasAnyGroups.value
        ? '请选择允许的规则包、分组或能力，或改选「全部权限」'
        : '请选择允许的规则包或能力，或改选「全部权限」',
    )
    return
  }
  const base = groups.length
    ? { name: form.name.trim(), readOnly: form.readOnly, all: form.all, conches, groups, actions }
    : { name: form.name.trim(), readOnly: form.readOnly, all: form.all, conches, actions }

  if (editing) {
    const escalations = describeEscalations(editing.scope, {
      all: form.all,
      readOnly: form.readOnly,
      devTools: form.devTools,
    })
    if (escalations.length) {
      try {
        await ElMessageBox.confirm(
          `本次修改将扩大 API Key「${editing.name}」（${editing.prefix}…）的权限，并立即对所有使用该 Key 的调用方生效：\n• ${escalations.join('\n• ')}`,
          '确认扩大 API Key 权限',
          {
            confirmButtonText: '确认修改',
            cancelButtonText: '取消',
            type: 'warning',
          },
        )
      } catch {
        return
      }
    }
  }

  form.saving = true
  try {
    if (editing) {
      await api.updateApiKey(editing.id, { ...base, devTools: form.devTools })
      const readOnlyChanged = Boolean(editing.scope.readOnly) !== form.readOnly
      form.open = false
      editingKey.value = null
      ElMessage.success(
        readOnlyChanged
          ? '权限已保存并立即生效（切换只读限制后，部分 MCP 客户端需重新连接以刷新工具列表）'
          : '权限已保存并立即生效',
      )
      await load()
    } else {
      created.value = await api.createApiKey(form.devTools ? { ...base, devTools: true } : base)
      form.open = false
      await load()
    }
  } catch (error) {
    notifyError(error)
  } finally {
    form.saving = false
  }
}

async function revoke(key: ApiKey) {
  try {
    await ElMessageBox.confirm(`吊销后使用 ${key.prefix}… 的调用方会立即失败，且无法恢复。`, `吊销 ${key.name}`, {
      confirmButtonText: '吊销',
      cancelButtonText: '保留',
      type: 'warning',
      confirmButtonType: 'danger',
    })
  } catch {
    return
  }
  try {
    await api.revokeApiKey(key.id)
    ElMessage.success('已吊销')
    await load()
  } catch (error) {
    notifyError(error)
  }
}

/** 明文只显示一次：除了「我已保存」，其它关闭方式都先问一句。 */
async function confirmCloseCreated(done: () => void) {
  try {
    await ElMessageBox.confirm('关闭后无法再查看完整的 Key。没保存的话只能吊销这把、重新创建。', '已经保存 API Key 了吗？', {
      confirmButtonText: '已保存，关闭',
      cancelButtonText: '返回复制',
      type: 'warning',
    })
  } catch {
    return
  }
  done()
}

function scopeText(list: string[] | null | undefined, all: string): string {
  return list && list.length ? list.join('、') : all
}

onMounted(load)
</script>

<template>
  <div>
    <PageHeader title="API Key" description="调用本机 OpenAPI / MCP 的访问凭证">
      <el-checkbox v-model="showRevoked">显示已吊销</el-checkbox>
      <el-button :icon="Refresh" @click="load">刷新</el-button>
      <el-button type="primary" :icon="Plus" @click="openCreate">创建 API Key</el-button>
    </PageHeader>

    <div class="hm-card connect" data-test="connect-prompt">
      <div class="hm-card-title">Agent 接入提示词</div>
      <div class="connect-bar">
        <el-button :icon="CopyDocument" data-test="copy-connect" @click="copyText(connectText, '已复制接入提示词')">复制</el-button>
        <el-button link type="primary" data-test="toggle-connect" @click="promptOpen = !promptOpen">{{ promptOpen ? '收起全文' : '查看全文' }}</el-button>
        <p class="hm-muted">复制发给 AI 即可自动配置 MCP（不含 Key）。</p>
      </div>
      <pre v-show="promptOpen" class="prompt">{{ connectText }}</pre>
    </div>

    <div class="hm-card">
      <el-alert
        v-if="loadFailed"
        type="error"
        show-icon
        :closable="false"
        class="load-failed"
        :title="keys.length ? 'API Key 列表刷新失败，下面是上一次读到的内容' : 'API Key 列表读取失败'"
        data-test="keys-load-failed"
      >
        <el-button size="small" :loading="loading" @click="load">重试</el-button>
      </el-alert>
      <el-table v-loading="loading" :data="visible" row-key="id">
        <template #empty>{{ loading ? '' : loadFailed ? '没有读到 API Key 列表' : '还没有 API Key' }}</template>
        <el-table-column label="名称" min-width="160">
          <template #default="{ row }">
            <strong>{{ row.name }}</strong>
            <el-tag v-if="row.revokedAt" type="info" size="small" class="tag">已吊销</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="前缀" width="140">
          <template #default="{ row }"><code>{{ row.prefix }}…</code></template>
        </el-table-column>
        <el-table-column label="范围" min-width="260">
          <template #default="{ row }">
            <div class="scope">
              <el-tag v-if="row.scope.readOnly" size="small" type="success" effect="plain">仅只读能力</el-tag>
              <el-tag v-if="row.scope.devTools" size="small" type="warning" effect="plain" data-test="scope-dev">开发者工具</el-tag>
              <template v-if="row.scope.all">
                <el-tag size="small" type="danger" effect="plain" data-test="scope-all">全部权限</el-tag>
                <span class="hm-muted">全部规则包的全部能力，包括本地规则包</span>
              </template>
              <template v-else>
                <span><span class="hm-muted">规则包：</span><span class="mono">{{ scopeText(row.scope.conches, '不限') }}</span></span>
                <span v-if="row.scope.groups?.length" data-test="scope-groups">
                  <span class="hm-muted">分组：</span><span class="mono">{{ row.scope.groups.join('、') }}</span>
                </span>
                <span>
                  <span class="hm-muted">能力：</span>
                  <span class="mono">{{ scopeText(row.scope.actions, row.scope.groups?.length ? '按上述分组' : '所选规则包的全部能力') }}</span>
                </span>
              </template>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="创建" width="220">
          <template #default="{ row }"><TimeText :value="row.createdAt" /></template>
        </el-table-column>
        <el-table-column label="最近使用" width="120">
          <template #default="{ row }">{{ row.lastUsedAt ? relativeTime(row.lastUsedAt) : '从未' }}</template>
        </el-table-column>
        <el-table-column label="操作" width="136" align="right" :fixed="narrow ? false : 'right'">
          <template #default="{ row }">
            <template v-if="row?.id && !row.revokedAt">
              <el-button link type="primary" data-test="edit-key" @click="openEdit(row)">编辑</el-button>
              <el-button link type="danger" data-test="revoke-key" @click="revoke(row)">吊销</el-button>
            </template>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <el-dialog
      v-model="form.open"
      :title="isEditing ? '编辑 API Key 权限' : '创建 API Key'"
      width="min(600px, 94vw)"
      top="6vh"
      @closed="editingKey = null"
    >
      <el-alert
        v-if="!isEditing"
        type="info"
        :closable="false"
        show-icon
        title="创建后完整的 Key 只显示一次，请立即复制保存。"
        class="once"
      />
      <el-alert
        v-else
        type="info"
        :closable="false"
        show-icon
        :title="`保存后立即生效，不改变原 API Key（前缀 ${editingKey?.prefix}…）。`"
        class="once"
        data-test="edit-key-hint"
      />
      <el-alert
        v-if="staleItems.length"
        type="warning"
        :closable="false"
        show-icon
        class="once"
        data-test="stale-scope-warning"
        :title="`以下 ${staleItems.length} 项原范围已失效或与只读冲突，请移除后保存：${staleItems.join('、')}`"
      />
      <el-form label-position="top" @submit.prevent="submitForm">
        <el-form-item label="名称" required>
          <el-input v-model="form.name" placeholder="用途说明，如 claude-desktop / ops-script" />
        </el-form-item>
        <el-form-item>
          <el-checkbox v-model="form.readOnly">只允许调用只读能力</el-checkbox>
        </el-form-item>
        <el-form-item label="范围" required>
          <el-radio-group v-model="form.all" data-test="scope-mode">
            <el-radio :value="false">指定规则包、分组或能力</el-radio>
            <el-radio :value="true">全部权限</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-alert v-if="form.all" type="error" :closable="false" show-icon title="全部权限风险较高" class="risk" data-test="scope-all-risk">
          <div>可调用本机全部规则包（包括本地规则包及后续新增）；泄露影响面最大，能指定范围时尽量指定。</div>
          <div v-if="form.readOnly"><strong>这把 Key 不能保存本地规则包。</strong></div>
          <div v-else><strong>未勾选「只允许调用只读能力」，会修改数据的能力也能调用。</strong></div>
        </el-alert>
        <el-form-item v-if="!form.all" label="允许的规则包">
          <el-alert
            v-if="conchesLoaded && !conchDetails.length"
            type="warning"
            show-icon
            :closable="false"
            class="no-conches"
            title="本机还没有规则包"
            data-test="no-conches"
          >
            先<router-link to="/catalog">订阅</router-link>或<router-link to="/conches">导入</router-link>规则包再创建 Key，不建议直接选「全部权限」。
          </el-alert>
          <el-select v-model="form.conches" multiple clearable placeholder="不选表示按下方分组或能力限定" class="full" data-test="select-conches">
            <el-option v-for="s in conchDetails" :key="s.conch" :label="conchLabel(s)" :value="s.conch">
              <span>{{ conchLabel(s) }}</span>
              <el-tag v-if="s.groups?.length" size="small" effect="plain" class="tag">{{ s.groups.length }} 个分组</el-tag>
              <el-tag v-if="s.source === 'LOCAL'" type="info" effect="plain" size="small" class="tag">本地</el-tag>
            </el-option>
            <el-option v-for="name in staleConches" :key="`stale-c:${name}`" :label="`${name}（已失效）`" :value="name">
              <span class="mono">{{ name }}</span>
              <el-tag size="small" type="warning" effect="plain" class="tag">未安装或已停用</el-tag>
            </el-option>
          </el-select>
          <p v-if="localNames.length && !form.conches.length" class="hint" data-test="local-hint">
            本地规则包（{{ localNames.join('、') }}）需在此明确选中才能调用。
          </p>
          <el-alert
            v-if="missingLocalConches.length"
            type="warning"
            show-icon
            :closable="false"
            class="missing-local"
            data-test="missing-local-alert"
            :title="`已选分组或能力涉及本地规则包（${missingLocalConches.join('、')}），需同时在「允许的规则包」中选中`"
          >
            <el-button size="small" type="warning" plain data-test="add-missing-locals" @click="includeMissingLocals">
              加入允许的规则包
            </el-button>
          </el-alert>
        </el-form-item>
        <el-form-item v-if="!form.all && hasAnyGroups" label="允许的分组" data-test="groups-field">
          <el-select
            v-model="form.groups"
            multiple
            clearable
            filterable
            placeholder="可选，选中一级分组自动包含子组"
            class="full"
            data-test="select-groups"
          >
            <el-option-group v-for="section in groupOptions" :key="section.key" :label="section.label">
              <el-option
                v-for="option in section.options"
                :key="option.value"
                :label="`${option.label} · ${option.fullTitle}`"
                :value="option.value"
                :disabled="option.covered"
              >
                <span :class="{ 'sub-group': option.depth === 2 }">
                  <span v-if="option.depth === 2" class="hm-muted">↳ </span>
                  <span class="mono">{{ option.label }}</span>
                  <span class="hm-muted option-title">{{ option.title }}（{{ option.count }} 个能力）</span>
                </span>
                <el-tag v-if="option.covered" size="small" type="info" effect="plain" class="tag">已由上级分组包含</el-tag>
              </el-option>
            </el-option-group>
            <el-option-group v-if="staleGroups.length" label="历史保留项（不可用）">
              <el-option v-for="g in staleGroups" :key="`stale-g:${g}`" :label="`${g}（已失效）`" :value="g">
                <span class="mono">{{ g }}</span>
                <el-tag size="small" type="warning" effect="plain" class="tag">已失效或与当前范围不匹配</el-tag>
              </el-option>
            </el-option-group>
          </el-select>
          <p class="field-tip">按分组授权会自动包含该分组后续新增能力。</p>
        </el-form-item>
        <el-form-item v-if="!form.all" label="允许的能力">
          <el-select
            v-model="form.actions"
            multiple
            clearable
            filterable
            :placeholder="form.groups.length ? '可选，额外点选单个能力' : '不选表示所选规则包的全部能力'"
            class="full"
            data-test="select-actions"
          >
            <el-option-group v-for="group in actionOptions" :key="group.key" :label="group.label">
              <el-option v-for="option in group.options" :key="option.value" :label="option.label" :value="option.value">
                <span class="mono">{{ option.label }}</span>
                <span class="hm-muted option-title">{{ option.title }}</span>
                <el-tag v-if="option.covered" size="small" type="info" effect="plain" class="tag">已由分组包含</el-tag>
              </el-option>
            </el-option-group>
            <el-option-group v-if="staleActions.length" label="历史保留项（不可用）">
              <el-option v-for="a in staleActions" :key="`stale-a:${a}`" :label="`${a}（已失效）`" :value="a">
                <span class="mono">{{ a }}</span>
                <el-tag size="small" type="warning" effect="plain" class="tag">已失效或非只读能力</el-tag>
              </el-option>
            </el-option-group>
          </el-select>
        </el-form-item>
        <el-form-item class="dev-tools-item" data-test="dev-tools-section">
          <div class="dev-tools-box" :class="{ active: form.devTools }">
            <div class="dev-tools-head">
              <el-checkbox v-model="form.devTools" data-test="scope-dev-tools">开发者工具（写规则包用）</el-checkbox>
              <el-tag v-if="form.devTools" type="warning" effect="plain" size="small">开发者工具</el-tag>
              <el-tag v-else type="info" effect="plain" size="small" data-test="dev-tools-audience-tag">高级 · 仅限规则包开发者</el-tag>
            </div>
            <div class="hm-muted dev-hint">
              普通日常使用者无需勾选。勾选后在工具目录固定可见内置 <span class="mono">hermit_dev</span>（校验、保存本地包、试跑、追踪），开启开发者模式即可调用；「全部权限」不含此项。
            </div>
            <div v-if="form.devTools && form.readOnly" class="hm-muted dev-hint dev-readonly-hint" data-test="scope-dev-readonly-hint">
              同时勾选只读时仅开放只读开发工具与只读试跑，<strong>不能保存本地规则包、测试登录、刷新/配置 MCP 或生成测试文件</strong>。
            </div>
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="form.open = false">取消</el-button>
        <el-button type="primary" :loading="form.saving" data-test="apikey-submit" @click="submitForm">
          {{ isEditing ? '保存修改' : '创建' }}
        </el-button>
      </template>
    </el-dialog>

    <el-dialog :model-value="!!created" title="API Key 已创建" width="min(560px, 94vw)" :close-on-click-modal="false" :before-close="confirmCloseCreated" data-test="created-dialog" @close="created = null">
      <el-alert type="warning" :closable="false" show-icon title="完整的 Key 只显示这一次，关闭后无法再查看。请立即复制保存。" />
      <div v-if="created" class="plaintext">
        <code>{{ created.plaintext }}</code>
        <el-button :icon="CopyDocument" @click="copyText(created.plaintext, 'API Key 已复制')">复制</el-button>
      </div>
      <p class="example-heading">MCP 客户端配置（接入地址 <span class="mono">{{ endpoint }}</span>）</p>
      <pre class="example" data-test="key-example">{{ clientExample }}</pre>
      <details class="hm-details client-diff" data-test="key-example-hint">
        <summary>各客户端配置差异（Claude Code / Cursor / OpenCode / Codex）</summary>
        <p class="hint">
          <strong>Claude Code</strong> 请保留 <code>"type": "http"</code>；<strong>Cursor</strong> 在 <code>mcp.json</code> 保留 <code>url</code> 与 <code>headers</code>；<strong>OpenCode</strong>（<code>opencode.json</code> / <code>opencode.jsonc</code>）外层不是 <code>mcpServers</code>，请写在 <code>mcp.servers.hermit</code>（v1 为 <code>mcp.hermit</code>）、改写为 <code>"type": "remote"</code> 并加上 <code>"oauth": false</code>；<strong>Codex</strong> 请在 <code>~/.codex/config.toml</code> 配 <code>[mcp_servers.hermit]</code>。
        </p>
      </details>
      <p class="example-heading">OpenAPI 调用</p>
      <pre class="example" data-test="key-openapi-example">{{ openapiExample }}</pre>
      <template #footer>
        <el-button type="primary" @click="created = null">我已保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.dev-tools-item {
  margin-top: 20px;
  margin-bottom: 0;
}

.dev-tools-box {
  width: 100%;
  padding: 12px 14px;
  border-radius: 8px;
  border: 1px dashed var(--hm-border);
  background: var(--hm-subtle);
  transition: border-color 0.2s, background-color 0.2s;
}

.dev-tools-box.active {
  border-style: solid;
  border-color: var(--el-color-warning-light-5);
  background: var(--hm-surface);
}

.dev-tools-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.dev-hint {
  margin-top: 6px;
  line-height: 1.55;
  font-size: 12px;
}

.dev-readonly-hint {
  margin-top: 8px;
  padding-top: 8px;
  border-top: 1px dashed var(--hm-border);
}
.connect {
  margin-bottom: 16px;
}

.connect-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 12px;
}

.connect-bar p {
  margin: 0;
}

.prompt {
  margin: 8px 0 0;
  padding: 12px 14px;
  max-height: 280px;
  overflow-y: auto;
  font-size: 12.5px;
  white-space: pre-wrap;
  line-height: 1.6;
  background: var(--hm-code-bg);
  color: var(--hm-code-text);
  border: 1px solid var(--hm-border);
  border-radius: 10px;
}

.example-heading {
  margin: 14px 0 6px;
  font-size: 13px;
  font-weight: 600;
  color: var(--hm-text);
}

/* 示例完整显示：换行而不是截断，带底色和等宽字。 */
.example {
  margin: 0 0 12px;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--hm-code-bg);
  color: var(--hm-code-text);
  font-family: var(--hm-mono);
  font-size: 12.5px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-all;
  overflow-x: auto;
}

.load-failed,
.no-conches {
  margin-bottom: 12px;
}
.once {
  margin-bottom: 16px;
}

.tag {
  margin-left: 6px;
}

.risk {
  margin-bottom: 18px;
  line-height: 1.6;
}

.scope {
  display: flex;
  flex-direction: column;
  gap: 4px;
  align-items: flex-start;
}

.full {
  width: 100%;
}

.hint {
  margin: 6px 0 0;
  font-size: 12px;
  line-height: 1.5;
  color: var(--el-color-warning-dark-2);
}

.field-tip {
  margin: 6px 0 0;
  font-size: 12px;
  line-height: 1.5;
  color: var(--hm-muted);
}

.missing-local {
  margin-top: 8px;
}

.sub-group {
  padding-left: 12px;
}

.option-title {
  margin-left: 8px;
  font-size: 12px;
}

.plaintext {
  margin-top: 16px;
  display: flex;
  gap: 12px;
  align-items: center;
}

.plaintext code {
  flex: 1;
  padding: 10px 12px;
  border-radius: 6px;
  background: var(--hm-code-bg);
  color: #a7f3d0;
  border: 1px solid var(--hm-border);
  word-break: break-all;
}

.client-diff {
  margin: 0 0 12px;
  color: var(--hm-muted);
}

.client-diff .hint {
  margin: 6px 0 0;
  color: var(--hm-muted);
  line-height: 1.6;
}
</style>
