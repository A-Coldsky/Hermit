<script setup lang="ts">
import { ElMessage } from 'element-plus'
import { computed, defineAsyncComponent, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import AppLayout, { type NavItem } from '@shared/components/AppLayout.vue'
import {
  IconAlerts,
  IconAudit,
  IconChevronDown,
  IconConches,
  IconDownload,
  IconGuide,
  IconKey,
  IconOverview,
  IconSettings,
  IconSubmissions,
  IconTide,
  IconTokens,
  IconUsers,
} from '@shared/icons'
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
  { to: '/', label: '概览', icon: IconOverview, section: '工作台' },
  { to: '/conches', label: '规则包目录', icon: IconConches, section: '工作台' },
  {
    to: '/submissions',
    label: isAdmin.value ? '规则审批' : '规则提交',
    icon: IconSubmissions,
    badge: pendingSubmissions.value,
    section: '工作台',
  },
  { to: '/tide', label: 'Tide 统计', icon: IconTide, section: '观测与接入' },
  { to: '/alerts', label: '告警', icon: IconAlerts, badge: openAlerts.value, section: '观测与接入' },
  { to: '/tokens', label: '我的令牌', icon: IconTokens, section: '观测与接入' },
  { to: '/crab', label: '下载 Crab', icon: IconDownload, section: '客户端与文档' },
  { to: '/guide', label: '使用教程', icon: IconGuide, section: '客户端与文档' },
  ...(isAdmin.value
    ? [
        { to: '/users', label: '用户管理', icon: IconUsers, section: '平台管理' },
        { to: '/audit', label: '审计日志', icon: IconAudit, section: '平台管理' },
      ]
    : []),
  {
    to: '/settings',
    label: isAdmin.value ? '系统设置' : '签名公钥',
    icon: isAdmin.value ? IconSettings : IconKey,
    section: '平台管理',
  },
])

const roleLabel = computed(() => (session.role === 'ADMIN' ? '管理员' : session.role === 'USER' ? '普通用户' : ''))
const userInitial = computed(() => (session.user?.trim().slice(0, 1).toUpperCase() || '?'))

function onCommand(command: string) {
  if (command === 'password') passwordOpen.value = true
  else if (command === 'about') aboutOpen.value = true
  else if (command === 'logout') logout()
}

function refreshBadges(initial = false) {
  lastBadgeRefreshAt = Date.now()
  const opts = initial ? { maxAgeMs: 3000 } : undefined
  // 概览首屏会读取完整告警列表并同步角标，不再额外请求一次。
  if (!initial || router.currentRoute.value.name !== 'dashboard') void refreshOpenAlerts(undefined, opts)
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
          <span class="account-avatar" aria-hidden="true">{{ userInitial }}</span>
          <span class="account-name" :title="session.user ?? undefined">{{ session.user }}</span>
          <el-tag v-if="roleLabel" size="small" effect="plain" :type="isAdmin ? 'primary' : 'info'" class="role">{{ roleLabel }}</el-tag>
          <el-icon class="el-icon--right account-caret"><IconChevronDown /></el-icon>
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
  max-width: 260px;
  height: 32px;
  padding: 0 10px 0 6px;
  border-radius: 999px;
  border: 1px solid var(--hm-border);
  background: var(--hm-surface);
  box-shadow: 0 1px 2px rgba(15, 35, 38, 0.03);
  transition: border-color 0.15s var(--hm-ease), background-color 0.15s var(--hm-ease), box-shadow 0.15s var(--hm-ease);
}

.account-btn:hover {
  border-color: var(--hm-hover-border);
  background: var(--hm-surface) !important;
  box-shadow: 0 1px 4px rgba(15, 35, 38, 0.06);
}

.account-avatar {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 21px;
  height: 21px;
  border-radius: 50%;
  margin-right: 7px;
  font-size: 11px;
  font-weight: 600;
  color: var(--el-color-primary);
  background: var(--el-color-primary-light-9);
  flex-shrink: 0;
}

.account-name {
  max-width: 120px;
  font-size: 12.5px;
  font-weight: 500;
  color: var(--hm-text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.role {
  margin-left: 6px;
  flex-shrink: 0;
}

.account-caret {
  font-size: 12px;
  color: var(--hm-muted);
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
