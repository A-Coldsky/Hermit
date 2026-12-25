<script setup lang="ts">
import { ElMessage, ElMessageBox } from 'element-plus'
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import AppLayout, { type NavItem } from '@shared/components/AppLayout.vue'
import {
  IconAudit,
  IconCalls,
  IconCatalog,
  IconCheck,
  IconChevronDown,
  IconConches,
  IconDownload,
  IconFiles,
  IconIdentities,
  IconKey,
  IconLock,
  IconLogout,
  IconOverview,
  IconRecorder,
  IconRefresh,
  IconSettings,
  IconTasks,
  IconUnlock,
} from '@shared/icons'
import { notifyError } from '@shared/format'
import { ApiError } from '@shared/http'
import { api } from './api'
import PasswordDialog from './components/PasswordDialog.vue'
import ReefGuideDialog from './components/ReefGuideDialog.vue'
import { reefImportErrorText } from './labels'
import { clientLeaseState, isSafeHttpLink, leaseChecking, recheckLease, refreshLease } from './lease'
import {
  isReefGuideDismissed,
  isReefGuideSnoozed,
  notifyReefChanged,
  notifyReefConnected,
  reefActiveLabel,
  reefConnectedSeq,
  reefConnectionCount,
  reefStatusState,
  updateReefStatus,
} from './reef-guide'
import { consoleSession, markSignedOut } from './session'
import { pendingConches, refreshPending } from './status'

const route = useRoute()
const router = useRouter()

const items = computed<NavItem[]>(() => [
  { to: '/', label: '概览', icon: IconOverview, section: '工作台' },
  { to: '/tasks', label: '待办事项', icon: IconTasks, badge: pendingConches.value, section: '工作台' },
  { to: '/catalog', label: '可订阅规则包', icon: IconCatalog, section: '规则与身份' },
  { to: '/conches', label: '规则包与账号', icon: IconConches, section: '规则与身份' },
  { to: '/identities', label: '授权与身份', icon: IconIdentities, section: '规则与身份' },
  { to: '/apikeys', label: 'API Key', icon: IconKey, section: '调用与开发' },
  { to: '/calls', label: '调用记录', icon: IconCalls, section: '调用与开发' },
  { to: '/files', label: '文件暂存区', icon: IconFiles, section: '调用与开发' },
  { to: '/recorder', label: '浏览器录制', icon: IconRecorder, section: '调用与开发' },
  { to: '/audit', label: '配置审计', icon: IconAudit, section: '系统' },
  { to: '/settings', label: '系统设置', icon: IconSettings, section: '系统' },
])
const passwordOpen = ref(false)
const passwordMounted = ref(false)
const reefGuideOpen = ref(false)
const reefGuideMounted = ref(false)
const switchingReef = ref(false)
const loggingOut = ref(false)
let mounted = true
let leaseTimer: ReturnType<typeof setInterval> | null = null
let lastLeaseRefreshAt = 0

watch(passwordOpen, (open) => {
  if (open) passwordMounted.value = true
})
watch(reefGuideOpen, (open) => {
  if (open) reefGuideMounted.value = true
})

const leaseLockedTitle = computed(() => {
  const s = clientLeaseState.value
  if (!s?.locked) return ''
  switch (s.reason) {
    case 'VERSION_TOO_LOW':
      return `当前 Crab 版本过低（本机 v${s.currentVersion}，最低要求 v${s.minRequiredVersion ?? ''}），业务功能已停用`
    case 'TOKEN_REVOKED':
      return 'Reef 客户端令牌已失效，业务与开发功能已停用'
    case 'LEASE_EXPIRED':
      return `已超过 ${s.offlineGraceHours} 小时未连上 Reef 续期租约，业务与开发功能已停用`
    case 'CLOCK_TAMPERED':
      return '检测到本机系统时间异常回退，客户端已锁定'
    default:
      return '受控模式尚未连接 Reef 激活，业务与开发功能已停用'
  }
})

const leaseDownloadUrl = computed(() => {
  const url = clientLeaseState.value?.downloadUrl
  return isSafeHttpLink(url) ? url : null
})

async function handleRecheckLease() {
  if (leaseChecking.value) return
  try {
    const next = await recheckLease()
    if (!next) return
    if (!next.locked) {
      ElMessage.success('客户端租约验证通过，功能已恢复')
    } else if (next.lastCheckError) {
      ElMessage.warning(next.lastCheckError)
    } else if (next.message) {
      ElMessage.warning(next.message)
    }
  } catch (error) {
    notifyError(error)
  }
}

const totalReefConnections = computed(() => reefConnectionCount(reefStatusState.value))
/** 仅当配置了多个 Reef 连接时顶栏才开放点击切换；单 Reef 或未连接时只做静态展示。 */
const showTopbarSwitcher = computed(() => totalReefConnections.value >= 2)
const activeReefLabel = computed(() => reefActiveLabel(reefStatusState.value))
const topbarReefTooltip = computed(() => {
  const conn = reefStatusState.value
  if (!conn) return ''
  if (!conn.configured) {
    return conn.explicitlyDisconnected ? '已断开 Reef 连接' : '尚未连接 Reef'
  }
  const bits = [activeReefLabel.value]
  if (conn.url) bits.push(conn.url)
  return bits.join(' · ')
})

function onReefPage(): boolean {
  return (
    route.name === 'reef'
    || route.name === 'settings-reef'
    || route.path === '/reef'
    || route.path === '/settings/reef'
  )
}

async function logoutConsole() {
  if (loggingOut.value) return
  loggingOut.value = true
  try {
    await api.logout()
    markSignedOut()
    ElMessage.success('已退出控制台登录')
    await router.replace({ name: 'login' })
  } catch (error) {
    notifyError(error)
  } finally {
    loggingOut.value = false
  }
}

async function checkReefStatus() {
  if (onReefPage()) return
  if (typeof api.reef !== 'function') return
  try {
    const reef = await api.reef()
    if (!mounted) return
    updateReefStatus(reef)
    const hasSaved = (reef?.profiles?.length ?? 0) > 0 || Boolean(reef?.hasConfigConnection)
    if (
      reef?.configured
      || reef?.explicitlyDisconnected
      || hasSaved
      || onReefPage()
      || isReefGuideDismissed()
      || isReefGuideSnoozed()
    ) {
      return
    }
    reefGuideMounted.value = true
    reefGuideOpen.value = true
  } catch {
    // 探测连接状态失败不打扰正常使用
  }
}

async function handleTopbarReefCommand(command: string) {
  if (switchingReef.value) return
  if (command === '__manage__') {
    void router.push('/settings/reef')
    return
  }
  if (command === '__disconnect__') {
    try {
      await ElMessageBox.confirm(
        '断开后，本机已安装的正式规则包仍可离线调用；同步更新与 Tide 上报将暂停，未发送的上报缓存会清空，后续随时可重新连接。',
        '断开当前 Reef 连接',
        { confirmButtonText: '断开连接', cancelButtonText: '取消', type: 'warning' },
      )
    } catch {
      return
    }
    switchingReef.value = true
    try {
      const next = await api.disconnectReef()
      updateReefStatus(next)
      notifyReefChanged()
      ElMessage.success('已断开 Reef 连接，已安装的正式规则包仍可离线调用')
    } catch (error) {
      notifyError(error)
    } finally {
      switchingReef.value = false
    }
    return
  }
  if (command === '__config__') {
    if (reefStatusState.value?.configConnection?.active) return
    switchingReef.value = true
    try {
      const next = await api.activateConfigReef()
      updateReefStatus(next)
      notifyReefConnected()
      ElMessage.success('已切换到配置文件（config.yml）')
    } catch (error) {
      const friendly = error instanceof ApiError ? reefImportErrorText(error.message) : null
      if (friendly) ElMessage.error({ message: friendly, duration: 8000 })
      else notifyError(error)
    } finally {
      switchingReef.value = false
    }
    return
  }
  if (command.startsWith('profile:')) {
    const id = command.slice('profile:'.length)
    const target = reefStatusState.value?.profiles?.find((p) => p.id === id)
    if (!target || target.active || target.unreadable) return
    switchingReef.value = true
    try {
      const next = await api.activateReefProfile(id)
      updateReefStatus(next)
      notifyReefConnected()
      ElMessage.success(`已切换到 ${next.activeProfileName || target.name}`)
    } catch (error) {
      const friendly = error instanceof ApiError ? reefImportErrorText(error.message) : null
      if (friendly) ElMessage.error({ message: friendly, duration: 8000 })
      else notifyError(error)
    } finally {
      switchingReef.value = false
    }
  }
}

function pollLease() {
  lastLeaseRefreshAt = Date.now()
  void refreshLease()
}

watch(reefConnectedSeq, () => {
  pollLease()
  void refreshPending()
})

watch(
  () => route.path,
  (next, prev) => {
    if (!mounted || !prev || next === prev) return
    if (next.startsWith('/settings') && prev.startsWith('/settings')) return
    void refreshPending()
  },
)

function handleVisibilityChange() {
  if (mounted && document.visibilityState === 'visible') {
    void refreshPending()
    if (Date.now() - lastLeaseRefreshAt >= 60_000) {
      pollLease()
    }
  }
}

onMounted(() => {
  void refreshPending()
  void checkReefStatus()
  pollLease()
  document.addEventListener('visibilitychange', handleVisibilityChange)
  leaseTimer = setInterval(() => {
    if (mounted && !document.hidden) pollLease()
  }, 60_000)
})

onUnmounted(() => {
  mounted = false
  document.removeEventListener('visibilitychange', handleVisibilityChange)
  if (leaseTimer !== null) {
    clearInterval(leaseTimer)
    leaseTimer = null
  }
})
</script>

<template>
  <AppLayout product="Crab" mark="crab" subtitle="Hermit 本地控制台" :items="items">
    <template #banner>
      <el-alert
        v-if="clientLeaseState?.locked"
        type="error"
        show-icon
        :closable="false"
        :title="leaseLockedTitle"
        class="lease-banner"
        data-test="lease-locked-banner"
      >
        <div class="lease-banner-body">
          <div class="lease-banner-msg">{{ clientLeaseState.message }}</div>
          <div class="lease-banner-actions">
            <a
              v-if="leaseDownloadUrl && clientLeaseState.reason === 'VERSION_TOO_LOW'"
              :href="leaseDownloadUrl"
              target="_blank"
              rel="noopener"
              class="lease-download-link"
              data-test="lease-download-link"
            >
              <el-button type="danger" size="small" :icon="IconDownload">前往 Reef 下载新版</el-button>
            </a>
            <el-button
              size="small"
              :icon="IconRefresh"
              :loading="leaseChecking"
              data-test="lease-recheck-btn"
              @click="handleRecheckLease"
            >
              重新检查
            </el-button>
            <el-button
              v-if="clientLeaseState.reason !== 'VERSION_TOO_LOW'"
              type="primary"
              plain
              size="small"
              data-test="lease-connect-reef-btn"
              @click="router.push('/settings/reef')"
            >
              前往连接 Reef
            </el-button>
          </div>
        </div>
      </el-alert>
      <el-alert
        v-else-if="clientLeaseState?.offlineWarning"
        type="warning"
        show-icon
        :closable="false"
        title="受控模式离线宽限期提醒"
        class="lease-banner"
        data-test="lease-warning-banner"
      >
        <div class="lease-banner-body">
          <div class="lease-banner-msg">{{ clientLeaseState.message }}</div>
          <div class="lease-banner-actions">
            <el-button
              size="small"
              :icon="IconRefresh"
              :loading="leaseChecking"
              data-test="lease-recheck-btn"
              @click="handleRecheckLease"
            >
              重新检查
            </el-button>
            <el-button
              size="small"
              plain
              data-test="lease-connect-reef-btn"
              @click="router.push('/settings/reef')"
            >
              管理 Reef 连接
            </el-button>
          </div>
        </div>
      </el-alert>
    </template>
    <template #topbar>
      <el-dropdown
        v-if="reefStatusState && showTopbarSwitcher"
        trigger="click"
        placement="bottom-end"
        :disabled="switchingReef"
        data-test="topbar-reef-switcher"
        @command="handleTopbarReefCommand"
      >
        <button
          type="button"
          class="topbar-reef topbar-reef-btn"
          :class="{ online: reefStatusState.configured }"
          :title="topbarReefTooltip"
          :disabled="switchingReef"
          data-test="topbar-reef-trigger"
        >
          <span class="reef-dot" :class="{ online: reefStatusState.configured }" aria-hidden="true" />
          <span class="reef-name">{{ activeReefLabel }}</span>
          <el-icon class="reef-caret"><IconChevronDown /></el-icon>
        </button>
        <template #dropdown>
          <el-dropdown-menu class="reef-switcher-menu">
            <el-dropdown-item
              v-for="profile in reefStatusState.profiles ?? []"
              :key="profile.id"
              :command="`profile:${profile.id}`"
              :disabled="profile.unreadable"
              data-test="topbar-reef-option"
            >
              <div class="switcher-item">
                <div class="switcher-item-main">
                  <span class="switcher-item-name">{{ profile.name }}</span>
                  <span class="switcher-item-sub mono">
                    {{ profile.unreadable ? '密钥变化，需重新导入' : profile.url }}
                  </span>
                </div>
                <el-icon v-if="profile.active" class="switcher-check"><IconCheck /></el-icon>
              </div>
            </el-dropdown-item>
            <el-dropdown-item
              v-if="reefStatusState.hasConfigConnection && reefStatusState.configConnection"
              command="__config__"
              data-test="topbar-reef-config"
            >
              <div class="switcher-item">
                <div class="switcher-item-main">
                  <span class="switcher-item-name">配置文件（config.yml）</span>
                  <span class="switcher-item-sub mono">{{ reefStatusState.configConnection.url }}</span>
                </div>
                <el-icon v-if="reefStatusState.configConnection.active" class="switcher-check"><IconCheck /></el-icon>
              </div>
            </el-dropdown-item>
            <el-dropdown-item
              v-if="reefStatusState.configured"
              divided
              command="__disconnect__"
              data-test="topbar-reef-disconnect"
            >
              <el-icon><IconLogout /></el-icon>
              <span>断开连接</span>
            </el-dropdown-item>
            <el-dropdown-item :divided="!reefStatusState.configured" command="__manage__" data-test="topbar-reef-manage">
              <el-icon><IconSettings /></el-icon>
              <span>管理 Reef 连接</span>
            </el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>
      <button
        v-else-if="reefStatusState"
        type="button"
        class="topbar-reef topbar-reef-btn topbar-reef-static"
        :class="{ online: reefStatusState.configured }"
        :title="topbarReefTooltip ? `${topbarReefTooltip} · 点击管理 Reef 连接` : '点击管理 Reef 连接'"
        data-test="topbar-reef-static"
        @click="router.push('/settings/reef')"
      >
        <span class="reef-dot" :class="{ online: reefStatusState.configured }" aria-hidden="true" />
        <span class="reef-name">{{ activeReefLabel }}</span>
      </button>
      <template v-if="consoleSession.required">
        <el-button
          text
          size="small"
          :icon="IconLock"
          title="修改口令"
          class="topbar-action-btn"
          data-test="change-password"
          @click="passwordOpen = true"
        >
          <span class="topbar-btn-label">修改口令</span>
        </el-button>
        <el-button
          text
          size="small"
          :icon="IconLogout"
          :loading="loggingOut"
          title="退出登录"
          class="topbar-action-btn"
          data-test="topbar-logout"
          @click="logoutConsole"
        >
          <span class="topbar-btn-label">退出</span>
        </el-button>
      </template>
      <el-button
        v-else
        text
        size="small"
        :icon="IconUnlock"
        title="设置口令"
        class="topbar-action-btn"
        data-test="setup-password"
        @click="passwordOpen = true"
      >
        <span class="topbar-btn-label">设置口令</span>
      </el-button>
    </template>
    <template #sidebar-foot>
      <span>仅限本机访问 · 凭证加密存储</span>
    </template>
  </AppLayout>
  <PasswordDialog v-if="passwordMounted" v-model="passwordOpen" :mode="consoleSession.required ? 'change' : 'setup'" />
  <ReefGuideDialog v-if="reefGuideMounted" v-model="reefGuideOpen" />
</template>

<style scoped>
.lease-banner {
  border-radius: 10px;
}

.lease-banner-body {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-top: 4px;
}

.lease-banner-msg {
  font-size: 13px;
  line-height: 1.5;
  flex: 1 1 320px;
}

.lease-banner-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.lease-download-link {
  text-decoration: none;
}

.topbar-reef {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  height: 31px;
  max-width: 224px;
  padding: 0 12px;
  border-radius: 999px;
  font-size: 12.5px;
  font-weight: 500;
  line-height: 1;
  color: var(--hm-muted);
  background: var(--hm-surface);
  border: 1px solid var(--hm-border);
  box-shadow: 0 1px 2px rgba(15, 35, 38, 0.03);
  white-space: nowrap;
}

.topbar-reef.online {
  color: var(--hm-text);
}

.topbar-reef-btn {
  cursor: pointer;
  font-family: inherit;
  transition: border-color 0.15s var(--hm-ease), background-color 0.15s var(--hm-ease), box-shadow 0.15s var(--hm-ease);
}

.topbar-reef-btn:hover:not(:disabled) {
  border-color: var(--hm-hover-border);
  box-shadow: 0 1px 4px rgba(15, 35, 38, 0.06);
}

.topbar-reef-btn:disabled {
  opacity: 0.6;
  cursor: wait;
}

.reef-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  flex-shrink: 0;
  background: var(--el-text-color-placeholder);
}

.reef-dot.online {
  background: var(--el-color-success);
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--el-color-success) 18%, transparent);
}

.reef-name {
  overflow: hidden;
  text-overflow: ellipsis;
}

.reef-caret {
  font-size: 12px;
  color: var(--hm-muted);
  flex-shrink: 0;
}

.topbar-action-btn {
  height: 31px;
  padding: 0 9px;
  border-radius: 8px;
  color: var(--hm-muted);
  font-weight: 500;
}

.topbar-action-btn:hover {
  color: var(--hm-text);
  background: var(--hm-surface) !important;
}

.switcher-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  min-width: 220px;
  max-width: 300px;
}

.switcher-item-main {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.switcher-item-name {
  font-size: 13px;
  font-weight: 500;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.switcher-item-sub {
  font-size: 11px;
  color: var(--el-text-color-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.switcher-check {
  color: var(--el-color-primary);
  flex-shrink: 0;
}

@media (max-width: 640px) {
  .topbar-btn-label {
    display: none;
  }

  .topbar-action-btn {
    padding: 4px 6px;
    margin-left: 0;
  }

  .topbar-reef {
    max-width: 112px;
    padding: 0 8px;
  }
}
</style>
