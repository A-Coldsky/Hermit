<script setup lang="ts">
import {
  ArrowDown,
  Bell,
  Box,
  Checked,
  DataLine,
  Document,
  Download,
  House,
  Key,
  Reading,
  Setting,
  Tickets,
  User,
} from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import { computed, defineAsyncComponent, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import AppLayout, { type NavItem } from '@shared/components/AppLayout.vue'
import { api } from './api'
import { isAdmin, session, setRole, signedIn, signOut } from './auth'
import { openAlerts, refreshOpenAlerts } from './alerts'
import { loadSiteMeta, siteMeta } from './meta'
import { pendingSubmissions, refreshPendingSubmissions } from './submissions'

const AboutDialog = defineAsyncComponent(() => import('./components/AboutDialog.vue'))
const PasswordDialog = defineAsyncComponent(() => import('./components/PasswordDialog.vue'))

const router = useRouter()
const timer = ref<number>()
let mounted = true
let lastBadgeRefreshAt = 0

const passwordOpen = ref(false)
const aboutOpen = ref(false)

const items = computed<NavItem[]>(() => [
  { to: '/', label: '概览', icon: House, section: '工作台' },
  { to: '/conches', label: '规则包目录', icon: Box, section: '工作台' },
  {
    to: '/submissions',
    label: isAdmin.value ? '规则审批' : '规则提交',
    icon: Checked,
    badge: pendingSubmissions.value,
    section: '工作台',
  },
  { to: '/tide', label: 'Tide 统计', icon: DataLine, section: '观测与接入' },
  { to: '/alerts', label: '告警', icon: Bell, badge: openAlerts.value, section: '观测与接入' },
  { to: '/tokens', label: '我的令牌', icon: Tickets, section: '观测与接入' },
  { to: '/crab', label: '下载 Crab', icon: Download, section: '客户端与文档' },
  { to: '/guide', label: '使用教程', icon: Reading, section: '客户端与文档' },
  ...(isAdmin.value
    ? [
        { to: '/users', label: '用户管理', icon: User, section: '平台管理' },
        { to: '/audit', label: '审计日志', icon: Document, section: '平台管理' },
      ]
    : []),
  {
    to: '/settings',
    label: isAdmin.value ? '系统设置' : '签名公钥',
    icon: isAdmin.value ? Setting : Key,
    section: '平台管理',
  },
])

const roleLabel = computed(() => (session.role === 'ADMIN' ? '管理员' : session.role === 'USER' ? '普通用户' : ''))

function onCommand(command: string) {
  if (command === 'password') passwordOpen.value = true
  else if (command === 'about') aboutOpen.value = true
  else if (command === 'logout') logout()
}

function refreshBadges(initial = false) {
  lastBadgeRefreshAt = Date.now()
  const opts = initial ? { maxAgeMs: 3000 } : undefined
  void refreshOpenAlerts(undefined, opts)
  void refreshPendingSubmissions(opts)
}

function onVisibilityChange() {
  if (mounted && !document.hidden && Date.now() - lastBadgeRefreshAt >= 60_000) {
    refreshBadges()
  }
}

onMounted(async () => {
  void loadSiteMeta()
  try {
    const me = await api.me()
    session.user = me.username
    setRole(me.role)
    if (router.currentRoute.value.meta.admin && me.role !== 'ADMIN') {
      ElMessage.warning({ message: '没有权限执行这个操作', grouping: true })
      void router.replace({ name: 'dashboard' })
    }
  } catch {
    // 401 已在客户端里处理
    if (!signedIn()) {
      return
    }
  }
  if (!mounted) {
    return
  }
  refreshBadges(true)
  document.addEventListener('visibilitychange', onVisibilityChange)
  timer.value = window.setInterval(() => {
    if (!document.hidden) refreshBadges()
  }, 60_000)
})

onBeforeUnmount(() => {
  mounted = false
  document.removeEventListener('visibilitychange', onVisibilityChange)
  window.clearInterval(timer.value)
})

function logout() {
  signOut()
  void router.replace({ name: 'login' })
}
</script>

<template>
  <AppLayout product="Reef" mark="reef" subtitle="Hermit 管理端" :items="items">
    <template #topbar>
      <el-dropdown trigger="click" @command="onCommand">
        <el-button text class="account-btn" data-test="account-menu">
          <span class="account-name" :title="session.user ?? undefined">{{ session.user }}</span>
          <el-tag v-if="roleLabel" size="small" effect="plain" :type="isAdmin ? 'primary' : 'info'" class="role">{{ roleLabel }}</el-tag>
          <el-icon class="el-icon--right"><ArrowDown /></el-icon>
        </el-button>
        <template #dropdown>
          <el-dropdown-menu>
            <el-dropdown-item command="password">修改密码</el-dropdown-item>
            <el-dropdown-item command="about" data-test="menu-about">关于 Hermit</el-dropdown-item>
            <el-dropdown-item command="logout" divided>退出登录</el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>
      <PasswordDialog v-if="passwordOpen" v-model="passwordOpen" />
      <AboutDialog v-if="aboutOpen" v-model="aboutOpen" />
    </template>
    <template #sidebar-foot>
      <div class="foot">
        <span>规则签名发布与运行观测</span>
        <span v-if="siteMeta.author" class="author" :title="siteMeta.author" data-test="sidebar-author">by {{ siteMeta.author }}</span>
      </div>
    </template>
  </AppLayout>
</template>

<style scoped>
.account-btn {
  max-width: 240px;
}

.account-name {
  max-width: 120px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.role {
  margin-left: 6px;
  flex-shrink: 0;
}

@media (max-width: 640px) {
  .account-name {
    max-width: 76px;
  }

  .role {
    display: none;
  }
}

.foot {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.author {
  font-size: 11px;
  opacity: 0.85;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
</style>
