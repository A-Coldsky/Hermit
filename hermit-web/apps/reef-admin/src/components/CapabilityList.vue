<script setup lang="ts">
import { Search } from '@element-plus/icons-vue'
import { computed, ref } from 'vue'
import { buildGroupTree, groupDisplayTitle, type GroupDef } from '@shared/groups'
import CapabilityManualDrawer, { type CapabilityManualItem } from '@shared/components/CapabilityManualDrawer.vue'
import HmEmptyState from '@shared/components/HmEmptyState.vue'
import type { Capability } from '../api'
import CapabilityItems from './CapabilityItems.vue'

const props = defineProps<{
  actions: Record<string, Capability>
  groups?: GroupDef[]
}>()

const open = ref<string[]>([])
const collapsed = ref<Record<string, boolean>>({})
const keyword = ref('')
const activeManual = ref<CapabilityManualItem | null>(null)
const manualOpen = computed({
  get: () => activeManual.value !== null,
  set: (v: boolean) => {
    if (!v) activeManual.value = null
  },
})
const list = computed(() => Object.values(props.actions))
const showSearch = computed(() => list.value.length >= 4)
const filteredList = computed(() => {
  const q = keyword.value.trim().toLowerCase()
  if (!q) return list.value
  return list.value.filter(
    (cap) =>
      cap.name.toLowerCase().includes(q) ||
      (cap.title ?? '').toLowerCase().includes(q) ||
      (cap.description ?? '').toLowerCase().includes(q),
  )
})
const grouped = computed(() => {
  const tree = buildGroupTree(props.groups, filteredList.value, (cap) => cap.group)
  if (!keyword.value.trim()) return tree
  return {
    ...tree,
    groups: tree.groups
      .filter((g) => g.all.length > 0)
      .map((g) => ({ ...g, children: g.children.filter((c) => c.all.length > 0) })),
  }
})

function openManual(cap: Capability) {
  if (!cap.manual || !cap.manual.trim()) {
    return
  }
  const kind = cap.mcp.destructive ? 'sensitive' : cap.mcp.readOnly ? 'read' : 'write'
  activeManual.value = {
    name: cap.name,
    title: cap.title,
    groupTitle: cap.group ? groupDisplayTitle(props.groups, cap.group) : null,
    kind,
    consoleConfirm: Boolean(cap.mcp.consoleConfirm),
    manual: cap.manual,
  }
}

function isOpen(path: string): boolean {
  return !collapsed.value[path]
}

function toggleFold(path: string) {
  collapsed.value = { ...collapsed.value, [path]: !collapsed.value[path] }
}

function openRelated(name: string) {
  keyword.value = ''
  if (!open.value.includes(name)) {
    open.value = [...open.value, name]
  }
  const target = props.actions[name]
  if (target?.group) {
    const next = { ...collapsed.value }
    next[target.group] = false
    const slash = target.group.indexOf('/')
    if (slash > 0) {
      next[target.group.slice(0, slash)] = false
    }
    collapsed.value = next
  }
}
</script>

<template>
  <HmEmptyState v-if="!list.length" scene="shell" compact title="这个版本没有声明能力" />
  <div v-else class="cap-list-root">
    <div v-if="showSearch" class="cap-search-bar">
      <el-input
        v-model="keyword"
        size="small"
        clearable
        :prefix-icon="Search"
        placeholder="搜索能力名称或说明…"
        class="cap-search"
        data-test="reef-cap-search"
      />
      <span v-if="keyword.trim()" class="hm-muted count">匹配 {{ filteredList.length }} / {{ list.length }}</span>
    </div>

    <HmEmptyState
      v-if="keyword.trim() && !filteredList.length"
      scene="search"
      compact
      :title="`没有匹配「${keyword.trim()}」的能力`"
    />

    <CapabilityItems
      v-else-if="!grouped.hasGroups"
      v-model:open="open"
      :items="filteredList"
      @open-related="openRelated"
      @open-manual="openManual"
    />
    <div v-else class="grouped-caps" data-test="reef-grouped-capabilities">
      <CapabilityItems
        v-if="grouped.topLevel.length"
        v-model:open="open"
        :items="grouped.topLevel"
        data-test="reef-top-level"
        @open-related="openRelated"
        @open-manual="openManual"
      />

      <section
        v-for="group in grouped.groups"
        :key="group.path"
        class="group-box"
        :data-test="`reef-group-${group.path}`"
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
          <span class="caret" :class="{ open: isOpen(group.path) }">▸</span>
          <strong class="group-title">{{ group.title }}</strong>
          <span class="mono hm-muted group-key">{{ group.name }}</span>
          <el-tag size="small" effect="plain">{{ group.all.length }} 个能力</el-tag>
          <span v-if="group.description" class="hm-muted group-desc">{{ group.description }}</span>
        </header>
        <div v-show="isOpen(group.path)" class="group-body">
          <p v-if="!group.all.length" class="hm-muted empty-group">该分组下没有能力</p>
          <template v-else>
            <CapabilityItems
              v-if="group.direct.length"
              v-model:open="open"
              :items="group.direct"
              nested
              @open-related="openRelated"
              @open-manual="openManual"
            />
            <div
              v-for="child in group.children"
              :key="child.path"
              class="subgroup-section"
              :data-test="`reef-group-${child.path}`"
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
                <span class="caret" :class="{ open: isOpen(child.path) }">▸</span>
                <strong class="group-title">{{ child.title }}</strong>
                <span class="mono hm-muted group-key">{{ child.path }}</span>
                <el-tag size="small" effect="plain">{{ child.all.length }} 个能力</el-tag>
                <span v-if="child.description" class="hm-muted group-desc">{{ child.description }}</span>
              </header>
              <div v-show="isOpen(child.path)" class="subgroup-body">
                <p v-if="!child.all.length" class="hm-muted empty-group">该子分组下没有能力</p>
                <CapabilityItems
                  v-else
                  v-model:open="open"
                  :items="child.all"
                  nested
                  @open-related="openRelated"
                  @open-manual="openManual"
                />
              </div>
            </div>
          </template>
        </div>
      </section>
    </div>
  </div>
  <CapabilityManualDrawer v-model="manualOpen" :item="activeManual" />
</template>

<style scoped>
.cap-list-root {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.cap-search-bar {
  display: flex;
  align-items: center;
  gap: 10px;
}

.cap-search {
  width: 260px;
  max-width: 100%;
}

.count {
  font-size: 12.5px;
}

.filter-empty {
  text-align: center;
  padding: 28px 16px;
  font-size: 13px;
}

.grouped-caps {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.group-box {
  border: 1px solid var(--hm-border);
  border-radius: 12px;
  overflow: hidden;
  background: var(--hm-surface);
  box-shadow: var(--hm-shadow);
}

.group-header {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding: 10px 14px;
  background: var(--hm-surface-2);
  cursor: pointer;
  user-select: none;
  transition: background-color 0.14s var(--hm-ease);
}

.group-header:hover {
  background: var(--hm-row-hover);
}

.subgroup-header {
  background: transparent;
  padding: 8px 12px;
  border-left: 2px solid var(--hm-hover-border);
  border-top: 1px solid var(--hm-border);
}

.subgroup-header:hover {
  background: var(--hm-subtle);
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

.group-body {
  padding: 4px 0 6px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.subgroup-section {
  padding-left: 12px;
}

.subgroup-body {
  padding: 2px 0 4px 8px;
}

.empty-group {
  margin: 8px 14px;
  font-size: 13px;
}
</style>
