<script setup lang="ts">
import { Expand, Fold, Moon, Sunny } from '@element-plus/icons-vue'
import type { Component } from 'vue'
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { colorMode, toggleColorMode } from '../color-mode'
import { useNarrow } from '../narrow'
import HermitMark from './HermitMark.vue'

export interface NavItem {
  to: string
  label: string
  icon: Component
  badge?: number
  /** 可选分组标题：与前一项不同时在上方插入精致分组分隔。 */
  section?: string
}

const props = defineProps<{
  product: string
  subtitle: string
  mark: 'crab' | 'reef'
  items: NavItem[]
}>()

const COLLAPSE_KEY = 'hermit.sidebar.collapsed'
const DRAWER_QUERY = '(max-width: 900px)'

function initialCollapsed(): boolean {
  try {
    const stored = localStorage.getItem(COLLAPSE_KEY)
    if (stored !== null) {
      return stored === '1'
    }
  } catch {
    // 读不到就按屏幕宽度决定
  }
  return window.innerWidth < 1180
}

const route = useRoute()
const drawerMode = useNarrow(DRAWER_QUERY)
const collapsed = ref(initialCollapsed())
/** 窄屏下侧栏是抽屉，和桌面端的折叠状态分开记。 */
const drawerOpen = ref(false)
const sidebarOpen = computed(() => (drawerMode.value ? drawerOpen.value : !collapsed.value))

watch(collapsed, (value) => {
  try {
    localStorage.setItem(COLLAPSE_KEY, value ? '1' : '0')
  } catch {
    // 写不进去只影响下次打开
  }
})
watch(() => route.fullPath, () => (drawerOpen.value = false))
watch(drawerMode, (narrow) => {
  if (!narrow) {
    drawerOpen.value = false
  }
})

const activeItem = computed(() =>
  [...props.items]
    .sort((a, b) => b.to.length - a.to.length)
    .find((item) => route.path === item.to || route.path.startsWith(item.to === '/' ? '/__none__' : `${item.to}/`)),
)
const active = computed(() => activeItem.value?.to ?? '')

function toggleSidebar() {
  if (drawerMode.value) {
    drawerOpen.value = !drawerOpen.value
    return
  }
  collapsed.value = !collapsed.value
}

function onKeydown(event: KeyboardEvent) {
  if (event.key === 'Escape' && drawerOpen.value) {
    drawerOpen.value = false
  }
}

onMounted(() => window.addEventListener('keydown', onKeydown))
onBeforeUnmount(() => window.removeEventListener('keydown', onKeydown))
</script>

<template>
  <div class="layout" :class="{ collapsed, 'drawer-open': drawerOpen }">
    <aside class="sidebar">
      <div class="brand">
        <HermitMark :variant="mark" :size="34" class="logo" />
        <div class="brand-text">
          <div class="product">{{ product }}</div>
          <div class="subtitle">{{ subtitle }}</div>
        </div>
      </div>
      <nav>
        <template v-for="(item, idx) in items" :key="item.to">
          <div
            v-if="item.section && (idx === 0 || items[idx - 1]?.section !== item.section)"
            class="nav-section"
            :class="{ first: idx === 0 }"
            aria-hidden="true"
          >
            <span class="nav-section-label">{{ item.section }}</span>
          </div>
          <el-tooltip
            :content="item.label"
            placement="right"
            :disabled="!collapsed || drawerOpen || drawerMode"
            :show-after="200"
          >
            <RouterLink :to="item.to" class="nav-item" :class="{ active: active === item.to }">
              <el-icon class="icon"><component :is="item.icon" /></el-icon>
              <span class="label">{{ item.label }}</span>
              <span v-if="item.badge" class="badge">{{ item.badge > 99 ? '99+' : item.badge }}</span>
            </RouterLink>
          </el-tooltip>
        </template>
      </nav>
      <div class="sidebar-foot"><slot name="sidebar-foot" /></div>
    </aside>
    <div class="scrim" @click="drawerOpen = false" />
    <div class="main">
      <header class="topbar">
        <button
          type="button"
          class="icon-btn"
          :aria-label="sidebarOpen ? '收起侧栏' : '展开侧栏'"
          :title="sidebarOpen ? '收起侧栏' : '展开侧栏'"
          :aria-expanded="sidebarOpen"
          @click="toggleSidebar"
        >
          <el-icon :size="18"><Fold v-if="sidebarOpen" /><Expand v-else /></el-icon>
        </button>
        <span class="section">{{ activeItem?.label }}</span>
        <span class="spacer" />
        <slot name="topbar" />
        <button
          type="button"
          class="icon-btn"
          :aria-label="colorMode === 'dark' ? '切换到浅色' : '切换到深色'"
          :title="colorMode === 'dark' ? '切换到浅色' : '切换到深色'"
          @click="toggleColorMode"
        >
          <el-icon :size="17"><Sunny v-if="colorMode === 'dark'" /><Moon v-else /></el-icon>
        </button>
      </header>
      <div class="banner-slot"><slot name="banner" /></div>
      <main class="content">
        <RouterView v-slot="{ Component: view, route: current }">
          <Transition name="hm-page" mode="out-in">
            <component :is="view" :key="(current.meta.layoutKey as string) || current.path" />
          </Transition>
        </RouterView>
      </main>
    </div>
  </div>
</template>

<style scoped>
.layout {
  --sidebar-width: 232px;
  display: flex;
  min-height: 100%;
}

.layout.collapsed {
  --sidebar-width: 68px;
}

.sidebar {
  width: var(--sidebar-width);
  flex-shrink: 0;
  background:
    radial-gradient(125% 55% at 0% 0%, rgba(20, 184, 166, 0.16), transparent 62%),
    radial-gradient(90% 40% at 100% 100%, rgba(56, 189, 248, 0.07), transparent 65%),
    var(--hm-sidebar);
  color: var(--hm-sidebar-text);
  display: flex;
  flex-direction: column;
  position: fixed;
  inset: 0 auto 0 0;
  z-index: 30;
  border-right: 1px solid rgba(255, 255, 255, 0.06);
  transition: width 0.2s var(--hm-ease);
  overflow: hidden;
}

.main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  margin-left: var(--sidebar-width);
  transition: margin-left 0.2s var(--hm-ease);
}

.brand {
  display: flex;
  align-items: center;
  gap: 11px;
  padding: 18px 17px 16px;
  white-space: nowrap;
  border-bottom: 1px solid var(--hm-sidebar-line);
  margin-bottom: 4px;
}

.logo {
  border-radius: 10px;
  box-shadow: 0 0 0 1px rgba(255, 255, 255, 0.12), 0 6px 18px -6px rgba(20, 184, 166, 0.65);
}

.product {
  color: #fff;
  font-weight: 700;
  font-size: 16px;
  letter-spacing: 0.2px;
  line-height: 1.25;
}

.subtitle {
  font-size: 11.5px;
  opacity: 0.72;
  margin-top: 1px;
}

nav {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 8px 10px 12px;
  flex: 1;
  overflow-y: auto;
  overflow-x: hidden;
}

.nav-section {
  display: flex;
  align-items: center;
  margin: 12px 6px 4px;
  padding-top: 10px;
  border-top: 1px solid var(--hm-sidebar-line);
}

.nav-section.first {
  margin-top: 2px;
  padding-top: 0;
  border-top: none;
}

.nav-section-label {
  font-size: 10.5px;
  font-weight: 600;
  letter-spacing: 0.08em;
  color: rgba(169, 190, 193, 0.56);
  padding: 0 7px;
  white-space: nowrap;
}

.nav-item {
  position: relative;
  display: flex;
  align-items: center;
  gap: 11px;
  height: 38px;
  padding: 0 13px;
  border-radius: 10px;
  color: var(--hm-sidebar-text);
  white-space: nowrap;
  font-size: 13.5px;
  transition: background 0.15s var(--hm-ease), color 0.15s var(--hm-ease);
}

.nav-item .icon {
  font-size: 17px;
  flex-shrink: 0;
  transition: transform 0.15s var(--hm-ease), color 0.15s var(--hm-ease);
}

.nav-item:hover {
  background: var(--hm-sidebar-hover);
  color: #fff;
}

.nav-item.active {
  background: linear-gradient(90deg, rgba(20, 184, 166, 0.24), rgba(20, 184, 166, 0.07));
  color: #fff;
  font-weight: 500;
  box-shadow: inset 0 0 0 1px rgba(45, 212, 191, 0.16);
}

.nav-item.active .icon {
  color: var(--hm-brand-soft);
}

.nav-item.active::before {
  content: '';
  position: absolute;
  left: -10px;
  top: 9px;
  bottom: 9px;
  width: 3px;
  border-radius: 0 3px 3px 0;
  background: #2dd4bf;
  box-shadow: 0 0 8px rgba(45, 212, 191, 0.7);
}

.label {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
}

.badge {
  background: var(--hm-accent);
  color: #1f1300;
  font-size: 11px;
  font-weight: 700;
  border-radius: 999px;
  padding: 1px 7px;
  line-height: 1.4;
}

.collapsed .brand-text,
.collapsed .label,
.collapsed .sidebar-foot,
.collapsed .nav-section-label {
  display: none;
}

.collapsed .nav-section {
  margin: 8px 10px 6px;
  padding-top: 0;
}

.collapsed .nav-section.first {
  display: none;
}

.collapsed .nav-item {
  justify-content: center;
  padding: 0;
}

.collapsed .badge {
  position: absolute;
  top: 5px;
  right: 8px;
  min-width: 8px;
  height: 8px;
  padding: 0;
  font-size: 0;
  box-shadow: 0 0 0 2px var(--hm-sidebar);
}

.sidebar-foot {
  padding: 14px 18px;
  font-size: 12px;
  line-height: 1.5;
  opacity: 0.8;
  border-top: 1px solid var(--hm-sidebar-line);
}

.sidebar-foot:empty {
  display: none;
}

.scrim {
  display: none;
}

.topbar {
  height: 56px;
  background: var(--hm-topbar);
  backdrop-filter: saturate(1.6) blur(12px);
  border-bottom: 1px solid var(--hm-border);
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 0 20px 0 14px;
  position: sticky;
  top: 0;
  z-index: 20;
  min-width: 0;
}

.icon-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  width: 34px;
  height: 34px;
  border: none;
  background: transparent;
  color: var(--hm-muted);
  border-radius: 9px;
  cursor: pointer;
  transition: background 0.15s var(--hm-ease), color 0.15s var(--hm-ease), transform 0.15s var(--hm-ease);
}

.icon-btn:hover {
  background: var(--el-fill-color-light);
  color: var(--hm-text);
}

.icon-btn:active {
  transform: scale(0.94);
}

.section {
  font-weight: 600;
  font-size: 14.5px;
  color: var(--hm-text);
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.spacer {
  flex: 1;
  min-width: 8px;
}

.banner-slot {
  padding: 12px 28px 0;
  max-width: 1480px;
  width: 100%;
  margin: 0 auto;
}

.banner-slot:empty {
  display: none;
}

.content {
  padding: 24px 28px 44px;
  max-width: 1480px;
  width: 100%;
  margin: 0 auto;
}

@media (max-width: 900px) {
  .layout,
  .layout.collapsed {
    --sidebar-width: 248px;
  }

  .sidebar {
    transform: translateX(-100%);
    transition: transform 0.22s var(--hm-ease);
    box-shadow: var(--hm-shadow-raised);
  }

  .main {
    margin-left: 0;
  }

  .topbar {
    padding: 0 12px 0 10px;
    gap: 8px;
  }

  .collapsed .brand-text,
  .collapsed .label,
  .collapsed .nav-section-label {
    display: block;
  }

  .collapsed .nav-section {
    margin: 12px 6px 4px;
    padding-top: 10px;
  }

  .collapsed .nav-section.first {
    display: flex;
    margin-top: 2px;
    padding-top: 0;
  }

  .collapsed .nav-item {
    justify-content: flex-start;
    padding: 0 13px;
  }

  .collapsed .sidebar-foot:not(:empty) {
    display: block;
  }

  .collapsed .badge {
    position: static;
    min-width: 0;
    height: auto;
    padding: 1px 7px;
    font-size: 11px;
    box-shadow: none;
  }

  .drawer-open .sidebar {
    transform: none;
  }

  .drawer-open .scrim {
    display: block;
    position: fixed;
    inset: 0;
    background: rgba(6, 18, 22, 0.45);
    backdrop-filter: blur(2px);
    z-index: 25;
  }

  .banner-slot {
    padding: 12px 16px 0;
  }

  .content {
    padding: 16px 16px 32px;
  }
}
</style>
