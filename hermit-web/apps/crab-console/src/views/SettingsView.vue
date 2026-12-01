<script setup lang="ts">
import { Connection, DataAnalysis, Setting, Unlock } from '@element-plus/icons-vue'
import type { Component } from 'vue'
import { useRoute } from 'vue-router'
import PageHeader from '@shared/components/PageHeader.vue'

interface SettingsTab {
  to: string
  name: string
  label: string
  icon: Component
}

const route = useRoute()

const tabs: SettingsTab[] = [
  { to: '/settings/general', name: 'settings-general', label: '运行与安全', icon: Setting },
  { to: '/settings/reef', name: 'settings-reef', label: '连接 Reef', icon: Connection },
  { to: '/settings/trust', name: 'settings-trust', label: 'HTTPS 信任', icon: Unlock },
  { to: '/settings/reports', name: 'settings-reports', label: '指标上报', icon: DataAnalysis },
]

function isActive(tab: SettingsTab): boolean {
  return route.path === tab.to || route.name === tab.name
}
</script>

<template>
  <div class="settings-shell">
    <PageHeader
      title="系统设置"
      description="集中管理运行参数、控制台口令、Reef 连接、HTTPS 证书信任与指标上报"
    />

    <nav class="settings-tabs" aria-label="系统设置分类" data-test="settings-tabs">
      <RouterLink
        v-for="tab in tabs"
        :key="tab.to"
        :to="tab.to"
        class="settings-tab"
        :class="{ active: isActive(tab) }"
        :data-test="`settings-tab-${tab.name}`"
      >
        <el-icon class="tab-icon"><component :is="tab.icon" /></el-icon>
        <span>{{ tab.label }}</span>
      </RouterLink>
    </nav>

    <div class="settings-panel">
      <RouterView />
    </div>
  </div>
</template>

<style scoped>
.settings-shell {
  display: flex;
  flex-direction: column;
}

.settings-tabs {
  display: flex;
  align-items: center;
  gap: 6px;
  border-bottom: 1px solid var(--hm-border);
  margin-bottom: 20px;
  overflow-x: auto;
  scrollbar-width: none;
}

.settings-tabs::-webkit-scrollbar {
  display: none;
}

.settings-tab {
  position: relative;
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 10px 14px 11px;
  color: var(--hm-muted);
  font-size: 14px;
  font-weight: 500;
  white-space: nowrap;
  border-radius: 8px 8px 0 0;
  transition: color 0.15s, background-color 0.15s;
}

.settings-tab:hover {
  color: var(--hm-text);
  background: var(--el-fill-color-light);
}

.settings-tab.active {
  color: var(--el-color-primary);
  font-weight: 600;
}

.settings-tab.active::after {
  content: '';
  position: absolute;
  left: 10px;
  right: 10px;
  bottom: 0;
  height: 2px;
  border-radius: 2px 2px 0 0;
  background: var(--el-color-primary);
}

.tab-icon {
  font-size: 15px;
}

.settings-panel {
  min-width: 0;
}

.settings-panel :deep(.embedded-bar) {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 14px;
  margin-bottom: 16px;
  flex-wrap: wrap;
}

.settings-panel :deep(.embedded-bar p) {
  margin: 0;
  font-size: 13px;
  line-height: 1.5;
  flex: 1 1 280px;
}

.settings-panel :deep(.embedded-actions) {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
</style>
