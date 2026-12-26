<script setup lang="ts">
import { Search } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import { computed, reactive, ref, watch } from 'vue'
import { errorText, notifyError } from '@shared/format'
import { buildGroupTree, groupDisplayTitle, type GroupDef, type GroupTreeNode } from '@shared/groups'
import CapabilityManualDrawer, { type CapabilityManualItem } from '@shared/components/CapabilityManualDrawer.vue'
import HmEmptyState from '@shared/components/HmEmptyState.vue'
import { api, type ActionYamlSlice, type CapabilityState } from '../api'
import ActionYamlDrawer, { type ActionYamlTarget } from './ActionYamlDrawer.vue'
import CapabilityToggleTable from './CapabilityToggleTable.vue'

const props = defineProps<{
  conch: string
  capabilities: CapabilityState[]
  groups?: GroupDef[]
  emptyText?: string
  /** 这版已停用：能力调不了，开关也先不能拨，免得看起来还能用。 */
  ruleDisabled?: boolean
  /** 仅开发者模式开启时显示极低调的只读原文查看入口，常规用户零感知。 */
  devMode?: boolean
  source?: 'LOCAL' | 'REEF'
  version?: string | null
}>()

type CapFilter = 'all' | 'read' | 'write' | 'sensitive' | 'disabled'

const busyAction = ref<string | null>(null)
const busyGroup = ref<string | null>(null)
const keyword = ref('')
const filterKind = ref<CapFilter>('all')

function capKind(cap: CapabilityState): 'read' | 'write' | 'sensitive' {
  if (cap.kind === 'sensitive' || cap.destructive) return 'sensitive'
  return cap.readOnly ? 'read' : 'write'
}

const isFiltering = computed(() => Boolean(keyword.value.trim()) || filterKind.value !== 'all')
const showToolbar = computed(() => props.capabilities.length >= 4)

const filteredCapabilities = computed(() => {
  const q = keyword.value.trim().toLowerCase()
  return props.capabilities.filter((cap) => {
    if (filterKind.value === 'disabled' && !cap.disabled) return false
    if (filterKind.value === 'read' && capKind(cap) !== 'read') return false
    if (filterKind.value === 'write' && capKind(cap) !== 'write') return false
    if (filterKind.value === 'sensitive' && capKind(cap) !== 'sensitive') return false
    if (!q) return true
    return (
      cap.action.toLowerCase().includes(q) ||
      (cap.title ?? '').toLowerCase().includes(q) ||
      (cap.description ?? '').toLowerCase().includes(q)
    )
  })
})

/** 完整树用于分组开关状态与计数，筛选后树用于展示；搜索时隐藏空分组。 */
const fullGrouped = computed(() =>
  buildGroupTree(props.groups, props.capabilities, (cap) => cap.group),
)
const grouped = computed(() => {
  if (!isFiltering.value) return fullGrouped.value
  const tree = buildGroupTree(props.groups, filteredCapabilities.value, (cap) => cap.group)
  return {
    ...tree,
    groups: tree.groups
      .filter((g) => g.all.length > 0)
      .map((g) => ({ ...g, children: g.children.filter((c) => c.all.length > 0) })),
  }
})

const fullNodeByPath = computed(() => {
  const map = new Map<string, GroupTreeNode<CapabilityState>>()
  for (const g of fullGrouped.value.groups) {
    map.set(g.path, g)
    for (const c of g.children) {
      map.set(c.path, c)
    }
  }
  return map
})

const collapsed = ref<Record<string, boolean>>({})
const activeManual = ref<CapabilityManualItem | null>(null)
const manualOpen = computed({
  get: () => activeManual.value !== null,
  set: (v: boolean) => {
    if (!v) activeManual.value = null
  },
})

const yamlCache = new Map<string, ActionYamlSlice>()
const yamlState = reactive({
  open: false,
  target: null as ActionYamlTarget | null,
  slice: null as ActionYamlSlice | null,
  loading: false,
  error: null as string | null,
})
let yamlSeq = 0

watch(
  () => [props.conch, props.source, props.version] as const,
  ([nextConch], [prevConch]) => {
    yamlCache.clear()
    yamlSeq++
    yamlState.open = false
    yamlState.target = null
    yamlState.slice = null
    yamlState.loading = false
    yamlState.error = null
    if (nextConch !== prevConch) {
      collapsed.value = {}
      activeManual.value = null
      keyword.value = ''
      filterKind.value = 'all'
    }
  },
)

watch(
  () => props.devMode,
  (enabled) => {
    if (!enabled) {
      yamlSeq++
      yamlState.open = false
    }
  },
)

function inspect(cap: CapabilityState) {
  if (!cap.manual || !cap.manual.trim()) {
    return
  }
  activeManual.value = {
    name: cap.action,
    title: cap.title,
    groupTitle: cap.group ? groupDisplayTitle(props.groups, cap.group) : null,
    kind: capKind(cap),
    consoleConfirm: Boolean(cap.consoleConfirm),
    manual: cap.manual,
  }
}

async function openYaml(cap: CapabilityState, force = false) {
  if (!props.devMode) return
  const target: ActionYamlTarget = {
    action: cap.action,
    title: cap.title,
    kind: capKind(cap),
  }
  yamlState.target = target
  yamlState.open = true
  yamlState.error = null

  const cacheKey = `${props.conch}:${props.source ?? ''}:${props.version ?? ''}:${cap.action}`
  if (!force && yamlCache.has(cacheKey)) {
    yamlState.slice = yamlCache.get(cacheKey)!
    yamlState.loading = false
    return
  }

  const seq = ++yamlSeq
  yamlState.slice = null
  yamlState.loading = true
  try {
    const slice = await api.actionYaml(props.conch, cap.action, props.source)
    if (seq !== yamlSeq) return
    yamlCache.set(cacheKey, slice)
    yamlState.slice = slice
  } catch (err) {
    if (seq !== yamlSeq) return
    yamlState.error = errorText(err)
  } finally {
    if (seq === yamlSeq) {
      yamlState.loading = false
    }
  }
}

function openYamlFromManual() {
  if (!activeManual.value || !props.devMode) return
  const cap = props.capabilities.find((item) => item.action === activeManual.value?.name)
  if (!cap) return
  activeManual.value = null
  void openYaml(cap)
}

function retryYaml() {
  if (!yamlState.target) return
  const cap = props.capabilities.find((item) => item.action === yamlState.target?.action)
  if (!cap) return
  void openYaml(cap, true)
}

function isOpen(path: string): boolean {
  return !collapsed.value[path]
}

function toggleFold(path: string) {
  collapsed.value = { ...collapsed.value, [path]: !collapsed.value[path] }
}

function allGroupPaths(): string[] {
  const paths: string[] = []
  for (const g of grouped.value.groups) {
    paths.push(g.path)
    for (const c of g.children) {
      paths.push(c.path)
    }
  }
  return paths
}

const allCollapsed = computed(() => {
  const paths = allGroupPaths()
  return paths.length > 0 && paths.every((p) => collapsed.value[p])
})

function toggleAllFold() {
  const next: Record<string, boolean> = {}
  const collapse = !allCollapsed.value
  for (const path of allGroupPaths()) {
    next[path] = collapse
  }
  collapsed.value = next
}

function statusSource(node: GroupTreeNode<CapabilityState>): GroupTreeNode<CapabilityState> {
  return fullNodeByPath.value.get(node.path) ?? node
}

function enabledCount(node: GroupTreeNode<CapabilityState>): number {
  return statusSource(node).all.filter((c) => !c.disabled).length
}

function groupAllEnabled(node: GroupTreeNode<CapabilityState>): boolean {
  const src = statusSource(node)
  return src.all.length > 0 && enabledCount(src) === src.all.length
}

function groupStatusText(node: GroupTreeNode<CapabilityState>): string {
  const src = statusSource(node)
  if (!src.all.length) return '无能力'
  const on = enabledCount(src)
  if (on === src.all.length) return `已启用 ${on}/${src.all.length}`
  if (on === 0) return `已全部停用 (0/${src.all.length})`
  return `部分启用 (${on}/${src.all.length})`
}

function groupStatusType(node: GroupTreeNode<CapabilityState>): 'success' | 'info' | 'warning' {
  const src = statusSource(node)
  if (!src.all.length) return 'info'
  const on = enabledCount(src)
  if (on === src.all.length) return 'success'
  if (on === 0) return 'info'
  return 'warning'
}

const anyBusy = computed(() => busyAction.value !== null || busyGroup.value !== null)

async function toggle(cap: CapabilityState, enabled: boolean) {
  if (anyBusy.value) return
  busyAction.value = cap.action
  try {
    const result = await api.setCapability(props.conch, cap.action, enabled)
    cap.disabled = result.disabled
    ElMessage.success(result.disabled ? `已停用 ${cap.action}` : `已启用 ${cap.action}`)
  } catch (error) {
    notifyError(error)
  } finally {
    busyAction.value = null
  }
}

async function toggleGroup(node: GroupTreeNode<CapabilityState>, enabled: boolean) {
  const src = statusSource(node)
  if (!src.all.length || anyBusy.value) return
  busyGroup.value = src.path
  try {
    const result = await api.setGroup(props.conch, src.path, enabled)
    const updated = new Map(result.actions.map((item) => [item.action, item.disabled]))
    for (const cap of props.capabilities) {
      const state = updated.get(cap.action)
      if (state !== undefined) {
        cap.disabled = state
      }
    }
    ElMessage.success(
      enabled
        ? `已启用分组「${src.title}」（${result.actions.length} 个能力）`
        : `已停用分组「${src.title}」（${result.actions.length} 个能力）`,
    )
  } catch (error) {
    notifyError(error)
  } finally {
    busyGroup.value = null
  }
}
</script>

<template>
  <div class="hm-card">
    <div class="hm-card-title">
      <span>能力</span>
      <el-button
        v-if="grouped.hasGroups && grouped.groups.length"
        link
        type="primary"
        size="small"
        data-test="toggle-all-groups"
        @click="toggleAllFold"
      >
        {{ allCollapsed ? '展开全部分组' : '折叠全部分组' }}
      </el-button>
    </div>
    <p v-if="ruleDisabled" class="hm-muted hint" data-test="toggles-disabled">
      当前版本已停用，能力开关暂不可用。
    </p>
    <p v-else class="hm-muted hint">
      停用后的能力将从 OpenAPI / MCP 隐藏并拒绝调用。
    </p>

    <div v-if="showToolbar" class="cap-toolbar" data-test="cap-toolbar">
      <el-input
        v-model="keyword"
        size="small"
        clearable
        :prefix-icon="Search"
        placeholder="搜索能力名称或标识…"
        class="cap-search"
        data-test="cap-search"
      />
      <el-radio-group v-model="filterKind" size="small" data-test="cap-filter-kind">
        <el-radio-button value="all">全部</el-radio-button>
        <el-radio-button value="read">只读</el-radio-button>
        <el-radio-button value="write">会修改</el-radio-button>
        <el-radio-button value="sensitive">敏感</el-radio-button>
        <el-radio-button value="disabled">已停用</el-radio-button>
      </el-radio-group>
    </div>

    <HmEmptyState
      v-if="isFiltering && !filteredCapabilities.length"
      scene="search"
      compact
      title="没有匹配的能力"
      data-test="cap-filter-empty"
    />

    <CapabilityToggleTable
      v-else-if="!grouped.hasGroups"
      :conch="conch"
      :capabilities="filteredCapabilities"
      :empty-text="emptyText"
      :rule-disabled="ruleDisabled"
      :dev-mode="devMode"
      :busy-action="busyAction"
      :busy-group="busyGroup"
      @toggle="toggle"
      @inspect="inspect"
      @view-yaml="openYaml"
    />

    <div v-else class="grouped-root" data-test="grouped-capabilities">
      <div v-if="grouped.topLevel.length" class="top-level" data-test="top-level-capabilities">
        <CapabilityToggleTable
          :conch="conch"
          :capabilities="grouped.topLevel"
          :rule-disabled="ruleDisabled"
          :dev-mode="devMode"
          :busy-action="busyAction"
          :busy-group="busyGroup"
          @toggle="toggle"
          @inspect="inspect"
          @view-yaml="openYaml"
        />
      </div>

      <section
        v-for="(group, gIdx) in grouped.groups"
        :key="group.path"
        class="group-section"
        :data-test="`group-section-${group.path}`"
      >
        <header
          class="group-header"
          role="button"
          tabindex="0"
          :aria-expanded="isOpen(group.path)"
          @click="toggleFold(group.path)"
          @keydown.enter.prevent="toggleFold(group.path)"
          @keydown.space.prevent="toggleFold(group.path)"
        >
          <div class="group-meta">
            <span class="caret" :class="{ open: isOpen(group.path) }">▸</span>
            <strong class="group-title">{{ group.title }}</strong>
            <span class="mono hm-muted group-key">{{ group.name }}</span>
            <el-tag :type="groupStatusType(group)" size="small" effect="plain" :data-test="`group-status-${group.path}`">
              {{ groupStatusText(group) }}
            </el-tag>
            <span v-if="group.description" class="hm-muted group-desc">{{ group.description }}</span>
          </div>
          <div class="group-actions" @click.stop>
            <el-switch
              :model-value="!ruleDisabled && groupAllEnabled(group)"
              :disabled="ruleDisabled || !statusSource(group).all.length || anyBusy"
              :loading="busyGroup === group.path"
              :aria-label="`开关分组 ${group.title}`"
              :data-test="`group-switch-${group.path}`"
              @change="(v: string | number | boolean) => toggleGroup(group, Boolean(v))"
            />
          </div>
        </header>

        <div v-if="isOpen(group.path)" class="group-body">
          <p v-if="!group.all.length" class="hm-muted empty-group">该分组下没有能力</p>
          <template v-else>
            <CapabilityToggleTable
              v-if="group.direct.length"
              :conch="conch"
              :capabilities="group.direct"
              :show-header="gIdx === 0 && !grouped.topLevel.length"
              :rule-disabled="ruleDisabled"
              :dev-mode="devMode"
              :busy-action="busyAction"
              :busy-group="busyGroup"
              @toggle="toggle"
              @inspect="inspect"
              @view-yaml="openYaml"
            />
            <div
              v-for="(child, cIdx) in group.children"
              :key="child.path"
              class="subgroup-section"
              :data-test="`group-section-${child.path}`"
            >
              <header
                class="group-header subgroup-header"
                role="button"
                tabindex="0"
                :aria-expanded="isOpen(child.path)"
                @click="toggleFold(child.path)"
                @keydown.enter.prevent="toggleFold(child.path)"
                @keydown.space.prevent="toggleFold(child.path)"
              >
                <div class="group-meta">
                  <span class="caret" :class="{ open: isOpen(child.path) }">▸</span>
                  <strong class="group-title">{{ child.title }}</strong>
                  <span class="mono hm-muted group-key">{{ child.path }}</span>
                  <el-tag :type="groupStatusType(child)" size="small" effect="plain" :data-test="`group-status-${child.path}`">
                    {{ groupStatusText(child) }}
                  </el-tag>
                  <span v-if="child.description" class="hm-muted group-desc">{{ child.description }}</span>
                </div>
                <div class="group-actions" @click.stop>
                  <el-switch
                    :model-value="!ruleDisabled && groupAllEnabled(child)"
                    :disabled="ruleDisabled || !statusSource(child).all.length || anyBusy"
                    :loading="busyGroup === child.path"
                    :aria-label="`开关子分组 ${child.title}`"
                    :data-test="`group-switch-${child.path}`"
                    @change="(v: string | number | boolean) => toggleGroup(child, Boolean(v))"
                  />
                </div>
              </header>
              <div v-if="isOpen(child.path)" class="subgroup-body">
                <p v-if="!child.all.length" class="hm-muted empty-group">该子分组下没有能力</p>
                <CapabilityToggleTable
                  v-else
                  :conch="conch"
                  :capabilities="child.all"
                  :show-header="gIdx === 0 && cIdx === 0 && !grouped.topLevel.length && !group.direct.length"
                  :rule-disabled="ruleDisabled"
                  :dev-mode="devMode"
                  :busy-action="busyAction"
                  :busy-group="busyGroup"
                  @toggle="toggle"
                  @inspect="inspect"
                  @view-yaml="openYaml"
                />
              </div>
            </div>
          </template>
        </div>
      </section>
    </div>

    <CapabilityManualDrawer v-model="manualOpen" :item="activeManual">
      <template v-if="devMode" #meta-extra>
        <button
          type="button"
          class="manual-source-link mono"
          data-test="cap-manual-open-yaml"
          @click="openYamlFromManual"
        >
          &lt;/&gt; 规则原文
        </button>
      </template>
    </CapabilityManualDrawer>

    <ActionYamlDrawer
      v-model="yamlState.open"
      :target="yamlState.target"
      :slice="yamlState.slice"
      :loading="yamlState.loading"
      :error="yamlState.error"
      @retry="retryYaml"
    />
  </div>
</template>

<style scoped>
.manual-source-link {
  margin-left: auto;
  padding: 2px 6px;
  border: 1px solid transparent;
  border-radius: 5px;
  background: transparent;
  color: var(--hm-muted);
  font-size: 11.5px;
  cursor: pointer;
  transition: color 0.14s ease, border-color 0.14s ease, background-color 0.14s ease;
}

.manual-source-link:hover {
  color: var(--el-color-primary);
  border-color: var(--hm-border);
  background: var(--hm-subtle);
}
.hint {
  margin: -4px 0 12px;
  font-size: 13px;
}

.cap-toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 12px;
  margin-bottom: 12px;
}

.cap-search {
  width: 220px;
  max-width: 100%;
}

.filter-empty {
  padding: 28px 12px;
  text-align: center;
  font-size: 13px;
}

.grouped-root {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.top-level {
  margin-bottom: 4px;
}

.group-section {
  border-top: 1px solid var(--hm-border);
  padding-top: 8px;
}

.group-section:first-child {
  border-top: none;
  padding-top: 0;
}

.group-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 8px 12px;
  border-radius: 8px;
  background: var(--hm-surface-2);
  cursor: pointer;
  user-select: none;
  transition: background-color 0.14s ease;
}

.group-header:hover {
  background: var(--el-fill-color);
}

.subgroup-header {
  background: transparent;
  padding: 7px 10px 7px 14px;
  border-left: 2px solid var(--hm-hover-border);
  border-radius: 0 6px 6px 0;
}

.subgroup-header:hover {
  background: var(--hm-subtle);
}

.group-meta {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  min-width: 0;
}

.caret {
  display: inline-block;
  font-size: 12px;
  color: var(--hm-muted);
  transition: transform 0.15s ease;
}

.caret.open {
  transform: rotate(90deg);
}

.group-title {
  font-size: 13.5px;
  font-weight: 600;
}

.group-key {
  font-size: 12px;
}

.group-desc {
  font-size: 12.5px;
}

.group-actions {
  flex-shrink: 0;
}

.group-body {
  padding: 6px 0 4px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.subgroup-section {
  padding-left: 12px;
}

.subgroup-body {
  padding: 4px 0 4px 10px;
}

.empty-group {
  margin: 6px 12px;
  font-size: 13px;
}
</style>
