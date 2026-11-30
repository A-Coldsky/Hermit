<script setup lang="ts">
import { Box, Connection, DataAnalysis, Document, FolderOpened, House, Key, List, Lock, Shop, Unlock, User, VideoCamera } from '@element-plus/icons-vue'
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { useRoute } from 'vue-router'
import AppLayout, { type NavItem } from '@shared/components/AppLayout.vue'
import { api } from './api'
import PasswordDialog from './components/PasswordDialog.vue'
import ReefGuideDialog from './components/ReefGuideDialog.vue'
import { isReefGuideDismissed, isReefGuideSnoozed } from './reef-guide'
import { consoleSession } from './session'
import { pendingConches, refreshPending } from './status'

const route = useRoute()

const items = computed<NavItem[]>(() => [
  { to: '/', label: '概览', icon: House },
  { to: '/catalog', label: '可订阅规则包', icon: Shop },
  { to: '/conches', label: '规则包与账号', icon: Box, badge: pendingConches.value },
  { to: '/identities', label: '授权与身份', icon: User },
  { to: '/apikeys', label: 'API Key', icon: Key },
  { to: '/calls', label: '调用记录', icon: List },
  { to: '/audit', label: '配置审计', icon: Document },
  { to: '/files', label: '文件暂存区', icon: FolderOpened },
  { to: '/recorder', label: '浏览器录制', icon: VideoCamera },
  { to: '/reports', label: '上报', icon: DataAnalysis },
  { to: '/reef', label: '连接 Reef', icon: Connection },
  { to: '/trust', label: 'HTTPS 信任', icon: Unlock },
])
const passwordOpen = ref(false)
const reefGuideOpen = ref(false)
let mounted = true

function onReefPage(): boolean {
  return route.name === 'reef' || route.path === '/reef'
}

async function checkReefGuide() {
  if (onReefPage() || isReefGuideDismissed() || isReefGuideSnoozed()) return
  if (typeof api.reef !== 'function') return
  try {
    const reef = await api.reef()
    if (!mounted || reef?.configured) return
    if (onReefPage() || isReefGuideDismissed() || isReefGuideSnoozed()) return
    reefGuideOpen.value = true
  } catch {
    // 探测连接状态失败不打扰正常使用
  }
}

onMounted(() => {
  void refreshPending()
  void checkReefGuide()
})

onUnmounted(() => {
  mounted = false
})
</script>

<template>
  <AppLayout product="Crab" mark="crab" subtitle="Hermit 本地控制台" :items="items">
    <template #topbar>
      <el-tag type="info" effect="plain" size="small">仅限本机访问</el-tag>
      <el-button
        v-if="consoleSession.required"
        text
        size="small"
        :icon="Lock"
        data-test="change-password"
        @click="passwordOpen = true"
      >
        修改口令
      </el-button>
    </template>
    <template #sidebar-foot>
      <span>凭证只保存在本机，加密存储</span>
    </template>
  </AppLayout>
  <PasswordDialog v-model="passwordOpen" />
  <ReefGuideDialog v-model="reefGuideOpen" />
</template>
