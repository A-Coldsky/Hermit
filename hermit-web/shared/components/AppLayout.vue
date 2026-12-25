<script setup lang="ts">
import type { Component } from 'vue'
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { colorMode, toggleColorMode } from '../color-mode'
import { IconMoon, IconSidebarToggle, IconSun } from '../icons'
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
  <div class="layout" :class="{ collapsed, 'drawer-open': drawerOpen }" :data-product="mark">
    <aside class="sidebar">
      <div class="brand">
        <HermitMark :variant="mark" :size="34" class="logo" />
        <div class="brand-text">
          <div class="product-row">
            <span class="product">{{ product }}</span>
            <span class="brand-tag">Hermit</span>
          </div>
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
      <!-- 极淡的纯 SVG 潮汐等高线底纹，不占布局与网络请求 -->
      <svg class="tidal-lines" viewBox="0 0 240 90" preserveAspectRatio="none" aria-hidden="true">
        <path d="M-10 68 Q 55 40, 125 60 T 255 50" />
        <path d="M-10 80 Q 65 56, 135 72 T 255 64" />
        <path d="M-10 54 Q 50 28, 120 46 T 255 36" />
      </svg>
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
          <el-icon :size="17"><IconSidebarToggle /></el-icon>
        </button>
        <span class="topbar-sep" aria-hidden="true" />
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
          <el-icon :size="16"><IconSun v-if="colorMode === 'dark'" /><IconMoon v-else /></el-icon>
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
  --sidebar-width: 236px;
  --product-accent: var(--hm-crab-accent);
  --product-glow-top: rgba(20, 184, 166, 0.08);
  --product-glow-bottom: rgba(255, 120, 84, 0.055);
  display: flex;
  min-height: 100%;
}

.layout[data-product='reef'] {
  --product-accent: var(--hm-reef-accent);
  --product-glow-top: rgba(14, 116, 144, 0.09);
  --product-glow-bottom: rgba(217, 138, 28, 0.05);
}

.layout.collapsed {
  --sidebar-width: 66px;
}

.sidebar {
  width: var(--sidebar-width);
  flex-shrink: 0;
  background:
    radial-gradient(125% 42% at 0% 0%, var(--product-glow-top), transparent 65%),
    radial-gradient(110% 38% at 100% 100%, var(--product-glow-bottom), transparent 68%),
    var(--hm-sidebar);
  color: var(--hm-sidebar-text);
  display: flex;
  flex-direction: column;
  position: fixed;
  inset: 0 auto 0 0;
  z-index: 30;
  border-right: 1px solid var(--hm-sidebar-line);
  transition: width 0.2s var(--hm-ease);
  overflow: hidden;
}

.tidal-lines {
  position: absolute;
  left: 0;
  right: 0;
  bottom: 28px;
  width: 100%;
  height: 84px;
  pointer-events: none;
  z-index: 0;
  opacity: var(--hm-tidal-opacity);
}

.tidal-lines path {
  fill: none;
  stroke: var(--hm-tidal-stroke);
  stroke-width: 1.25;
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
  position: relative;
  z-index: 1;
  display: flex;
  align-items: center;
  gap: 11px;
  padding: 15px 15px 14px;
  white-space: nowrap;
  border-bottom: 1px solid var(--hm-sidebar-line);
}

.logo {
  border-radius: 10px;
  box-shadow: var(--hm-logo-shadow);
}

.brand-text {
  min-width: 0;
}

.product-row {
  display: flex;
  align-items: center;
  gap: 6px;
}

.product {
  color: var(--hm-sidebar-text-strong);
  font-weight: 700;
  font-size: 15.5px;
  letter-spacing: -0.02em;
  line-height: 1.2;
}

.brand-tag {
  font-size: 10px;
  font-weight: 600;
  letter-spacing: 0.04em;
  text-transform: uppercase;
  padding: 1px 5px;
  border-radius: 5px;
  color: var(--hm-brand-tag-color);
  background: var(--hm-brand-tag-bg);
  line-height: 1.4;
}

.subtitle {
  font-size: 11.5px;
  color: var(--hm-sidebar-text);
  opacity: 0.85;
  margin-top: 2px;
  line-height: 1.25;
}

nav {
  position: relative;
  z-index: 1;
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 10px 10px 12px;
  flex: 1;
  overflow-y: auto;
  overflow-x: hidden;
}

.nav-section {
  display: flex;
  align-items: center;
  margin: 11px 6px 4px;
  padding-top: 9px;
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
  letter-spacing: 0.06em;
  color: var(--hm-sidebar-section);
  padding: 0 6px;
  white-space: nowrap;
}

.nav-item {
  position: relative;
  display: flex;
  align-items: center;
  gap: 10px;
  height: 36px;
  padding: 0 11px;
  border-radius: 9px;
  border: 1px solid transparent;
  color: var(--hm-sidebar-text);
  white-space: nowrap;
  font-size: 13.5px;
  font-weight: 450;
  transition: background-color 0.15s var(--hm-ease), color 0.15s var(--hm-ease), border-color 0.15s var(--hm-ease), box-shadow 0.15s var(--hm-ease);
}

.nav-item .icon {
  font-size: 16.5px;
  flex-shrink: 0;
  opacity: 0.82;
  transition: transform 0.15s var(--hm-ease), color 0.15s var(--hm-ease), opacity 0.15s var(--hm-ease);
}

.nav-item:hover {
  background: var(--hm-sidebar-hover);
  color: var(--hm-sidebar-text-strong);
}

.nav-item:hover .icon {
  opacity: 1;
}

.nav-item.active {
  background: var(--hm-sidebar-active);
  border-color: var(--hm-sidebar-active-border);
  box-shadow: var(--hm-sidebar-active-shadow);
  color: var(--hm-sidebar-text-strong);
  font-weight: 600;
}

.nav-item.active .icon {
  color: var(--hm-sidebar-active-icon);
  opacity: 1;
}

.nav-item.active::before {
  content: '';
  position: absolute;
  left: -11px;
  top: 8px;
  bottom: 8px;
  width: 3px;
  border-radius: 0 3px 3px 0;
  background: var(--hm-sidebar-active-bar);
  box-shadow: var(--hm-sidebar-active-bar-glow);
}

.label {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
}

.badge {
  background: var(--product-accent);
  color: #ffffff;
  font-size: 11px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
  border-radius: 999px;
  padding: 1px 6.5px;
  line-height: 1.4;
}

.collapsed .brand {
  justify-content: center;
  padding: 15px 10px 14px;
}

.collapsed .brand-text,
.collapsed .label,
.collapsed .sidebar-foot,
.collapsed .nav-section-label,
.collapsed .tidal-lines {
  display: none;
}

.collapsed .nav-section {
  margin: 8px 8px 6px;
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
  right: 7px;
  min-width: 8px;
  height: 8px;
  padding: 0;
  font-size: 0;
  box-shadow: 0 0 0 2px var(--hm-sidebar);
}

.sidebar-foot {
  position: relative;
  z-index: 1;
  padding: 12px 16px;
  font-size: 11.5px;
  line-height: 1.5;
  color: var(--hm-sidebar-text);
  opacity: 0.82;
  border-top: 1px solid var(--hm-sidebar-line);
}

.sidebar-foot:empty {
  display: none;
}

.scrim {
  display: none;
}

.topbar {
  height: 52px;
  background: var(--hm-topbar);
  border-bottom: 1px solid var(--hm-border);
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 0 22px 0 14px;
  position: sticky;
  top: 0;
  z-index: 20;
  min-width: 0;
}

.topbar-sep {
  width: 1px;
  height: 16px;
  background: var(--hm-border);
  flex-shrink: 0;
  margin: 0 2px;
}

.icon-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  width: 32px;
  height: 32px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--hm-muted);
  border-radius: 8px;
  cursor: pointer;
  transition: background-color 0.15s var(--hm-ease), color 0.15s var(--hm-ease), border-color 0.15s var(--hm-ease), transform 0.12s var(--hm-ease);
}

.icon-btn:hover {
  background: var(--hm-surface);
  border-color: var(--hm-border);
  color: var(--hm-text);
  box-shadow: 0 1px 2px rgba(15, 35, 38, 0.04);
}

.icon-btn:active {
  transform: scale(0.94);
}

.section {
  font-weight: 600;
  font-size: 13.5px;
  letter-spacing: -0.01em;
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
  padding: 22px 28px 44px;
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

  .collapsed .brand {
    justify-content: flex-start;
    padding: 15px 15px 14px;
  }

  .collapsed .brand-text,
  .collapsed .label,
  .collapsed .nav-section-label,
  .collapsed .tidal-lines {
    display: block;
  }

  .collapsed .nav-section {
    margin: 11px 6px 4px;
    padding-top: 9px;
  }

  .collapsed .nav-section.first {
    display: flex;
    margin-top: 2px;
    padding-top: 0;
  }

  .collapsed .nav-item {
    justify-content: flex-start;
    padding: 0 11px;
  }

  .collapsed .sidebar-foot:not(:empty) {
    display: block;
  }

  .collapsed .badge {
    position: static;
    min-width: 0;
    height: auto;
    padding: 1px 6.5px;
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
    background: rgba(6, 18, 22, 0.42);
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
