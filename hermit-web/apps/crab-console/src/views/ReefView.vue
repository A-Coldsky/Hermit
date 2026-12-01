<script setup lang="ts">
import {
  CircleCheckFilled,
  CircleCloseFilled,
  Delete,
  Edit,
  FolderOpened,
  Refresh,
  SwitchButton,
  Upload,
  WarningFilled,
} from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { computed, onMounted, ref, watch } from 'vue'
import HermitDuet from '@shared/components/HermitDuet.vue'
import PageHeader from '@shared/components/PageHeader.vue'
import TimeText from '@shared/components/TimeText.vue'
import { ApiError } from '@shared/http'
import { notifyError } from '@shared/format'
import { api, type ReefConnection, type ReefProfile } from '../api'
import { reefImportErrorText } from '../labels'
import {
  BOOTSTRAP_MAX_BYTES,
  notifyReefChanged,
  notifyReefConnected,
  parseReefBootstrap,
  reefConnectedSeq,
  reefConnectionCount,
  updateReefStatus,
} from '../reef-guide'
import { refreshPending } from '../status'

const props = defineProps<{ embedded?: boolean }>()

const loading = ref(true)
const importing = ref(false)
const acting = ref<string | null>(null)
let lastSelfSeq = 0
const connection = ref<ReefConnection | null>(null)
/** 最近一次同步被 Reef 拒绝令牌时的 message。引导文件还在，但这条连接已经不能用。 */
const tokenRejected = ref<string | null>(null)
const text = ref('')
const keepExisting = ref(false)
const customName = ref('')
const fileInput = ref<HTMLInputElement>()

const duetStatus = computed<'connected' | 'disconnected' | 'error'>(() => {
  if (tokenRejected.value) return 'error'
  return connection.value?.configured ? 'connected' : 'disconnected'
})

const parsed = computed(() => parseReefBootstrap(text.value))
const preview = computed(() => parsed.value.preview)
const profiles = computed<ReefProfile[]>(() => connection.value?.profiles ?? [])
const totalConnections = computed(() => reefConnectionCount(connection.value))
/** 单 Reef 且当前已连接时完全不展示「已保存的连接」列表，保持页面清爽无心智负担。 */
const showSavedConnections = computed(() => {
  if (!connection.value) return false
  if (totalConnections.value >= 2) return true
  return !connection.value.configured && totalConnections.value >= 1
})
const hasExistingConnection = computed(() => totalConnections.value >= 1)

function applyConnection(next: ReefConnection) {
  connection.value = next
  updateReefStatus(next)
}

function broadcastConnected() {
  notifyReefConnected()
  lastSelfSeq = reefConnectedSeq.value
}

function broadcastChanged() {
  notifyReefChanged()
  lastSelfSeq = reefConnectedSeq.value
}

function showReefError(error: unknown) {
  const friendly = error instanceof ApiError ? reefImportErrorText(error.message) : null
  if (friendly) ElMessage.error({ message: friendly, duration: 8000 })
  else notifyError(error)
}

async function load() {
  loading.value = true
  try {
    const [reef, status] = await Promise.all([api.reef(), api.syncStatus().catch(() => null)])
    applyConnection(reef)
    const error = status?.report?.error
    tokenRejected.value = reef.configured && error?.code === 'AUTH_FAILED' ? error.message : null
  } catch (error) {
    notifyError(error)
  } finally {
    loading.value = false
  }
}

function pickFile() {
  fileInput.value?.click()
}

async function onFile(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file) return
  if (file.size > BOOTSTRAP_MAX_BYTES) {
    ElMessage.error('文件太大，初始化 JSON 不会超过 64 KB')
    return
  }
  text.value = await file.text()
}

async function submit() {
  if (!parsed.value.value) return
  const current = connection.value
  const adding = keepExisting.value && hasExistingConnection.value
  if (current?.configured && !adding) {
    const from = current.source === 'CONFIG' ? 'config.yml 里的连接' : `当前连接（${current.url ?? '—'}）`
    try {
      await ElMessageBox.confirm(`导入后将替换${from}，立即生效，不用重启 Crab。`, '替换 Reef 连接', {
        confirmButtonText: '导入',
        cancelButtonText: '取消',
        type: 'warning',
      })
    } catch {
      return
    }
  }
  importing.value = true
  try {
    const trimmedName = adding ? customName.value.trim() : ''
    const next = adding || trimmedName
      ? await api.importReefBootstrap(parsed.value.value, {
          mode: adding ? 'add' : 'replace',
          ...(trimmedName ? { name: trimmedName } : {}),
        })
      : await api.importReefBootstrap(parsed.value.value)
    applyConnection(next)
    tokenRejected.value = null
    text.value = ''
    keepExisting.value = false
    customName.value = ''
    broadcastConnected()
    ElMessage.success(adding ? '已新增并切换到新的 Reef 连接，正在同步规则包目录' : '已连接 Reef，正在同步规则包目录')
    void refreshPending()
  } catch (error) {
    showReefError(error)
  } finally {
    importing.value = false
  }
}

async function disconnect() {
  try {
    await ElMessageBox.confirm(
      '断开后，本机已安装的正式规则包仍可离线调用；同步更新与 Tide 上报将暂停，未发送的上报缓存会清空，后续随时可重新连接。',
      '断开当前 Reef 连接',
      {
        confirmButtonText: '断开连接',
        cancelButtonText: '取消',
        type: 'warning',
      },
    )
  } catch {
    return
  }
  acting.value = 'disconnect'
  try {
    const next = await api.disconnectReef()
    applyConnection(next)
    tokenRejected.value = null
    broadcastChanged()
    ElMessage.success('已断开 Reef 连接，已安装的正式规则包仍可离线调用')
    void refreshPending()
  } catch (error) {
    notifyError(error)
  } finally {
    acting.value = null
  }
}

async function activateProfile(profile: ReefProfile) {
  if (profile.active || profile.unreadable) return
  acting.value = `activate:${profile.id}`
  try {
    const next = await api.activateReefProfile(profile.id)
    applyConnection(next)
    tokenRejected.value = null
    broadcastConnected()
    ElMessage.success(`已切换到 ${next.activeProfileName || profile.name}，正在同步规则包目录`)
    void refreshPending()
  } catch (error) {
    showReefError(error)
  } finally {
    acting.value = null
  }
}

async function activateConfig() {
  if (connection.value?.configConnection?.active) return
  acting.value = 'activate:config'
  try {
    const next = await api.activateConfigReef()
    applyConnection(next)
    tokenRejected.value = null
    broadcastConnected()
    ElMessage.success('已切换到配置文件（config.yml），正在同步规则包目录')
    void refreshPending()
  } catch (error) {
    showReefError(error)
  } finally {
    acting.value = null
  }
}

async function renameProfile(profile: ReefProfile) {
  let nextName = ''
  try {
    const result = await ElMessageBox.prompt('为这个 Reef 连接设置便于识别的名称（1–64 字）。', '重命名连接', {
      confirmButtonText: '保存',
      cancelButtonText: '取消',
      inputValue: profile.name,
      inputValidator: (value) => {
        const trimmed = (value ?? '').trim()
        if (!trimmed) return '名称不能为空'
        if (trimmed.length > 64) return '名称最多 64 个字符'
        return true
      },
    })
    nextName = (result.value ?? '').trim()
  } catch {
    return
  }
  if (!nextName || nextName === profile.name) return
  acting.value = `rename:${profile.id}`
  try {
    const next = await api.renameReefProfile(profile.id, nextName)
    applyConnection(next)
    ElMessage.success('已更新连接名称')
  } catch (error) {
    notifyError(error)
  } finally {
    acting.value = null
  }
}

async function deleteProfile(profile: ReefProfile) {
  const body = profile.active
    ? `删除当前正在使用的连接「${profile.name}」后，Crab 将断开 Reef；已安装的正式规则包仍可离线调用，不同步也不上报。`
    : `删除已保存的连接「${profile.name}」后，令牌密文会从本机移除；通过它安装过的正式规则包仍可离线调用。`
  try {
    await ElMessageBox.confirm(body, `删除连接「${profile.name}」`, {
      confirmButtonText: '删除',
      cancelButtonText: '保留',
      type: 'warning',
      confirmButtonType: 'danger',
    })
  } catch {
    return
  }
  acting.value = `delete:${profile.id}`
  try {
    const next = await api.deleteReefProfile(profile.id)
    applyConnection(next)
    if (profile.active) {
      tokenRejected.value = null
      broadcastChanged()
      void refreshPending()
    }
    ElMessage.success(`已删除连接「${profile.name}」`)
  } catch (error) {
    notifyError(error)
  } finally {
    acting.value = null
  }
}

onMounted(load)
watch(reefConnectedSeq, (seq) => {
  // 仅当由页外（例如顶栏多 Reef 切换器）触发变化时重新加载
  if (seq !== lastSelfSeq) {
    void load()
  }
})
</script>

<template>
  <div v-loading="loading">
    <div v-if="props.embedded" class="embedded-bar">
      <p class="hm-muted">在 Reef 管理页「我的令牌」点击「生成令牌」，复制或下载初始化 JSON，然后在这里整份导入</p>
      <div class="embedded-actions">
        <el-button :icon="Refresh" @click="load">刷新</el-button>
      </div>
    </div>
    <PageHeader v-else title="连接 Reef" description="在 Reef 管理页「我的令牌」点击「生成令牌」，复制或下载初始化 JSON，然后在这里整份导入">
      <el-button :icon="Refresh" @click="load">刷新</el-button>
    </PageHeader>

    <div class="hm-card">
      <div class="hm-card-title">
        <span>当前连接</span>
        <el-button
          v-if="connection?.configured"
          plain
          type="danger"
          size="small"
          :icon="SwitchButton"
          :loading="acting === 'disconnect'"
          :disabled="Boolean(acting)"
          data-test="reef-disconnect-btn"
          @click="disconnect"
        >
          断开连接
        </el-button>
      </div>
      <div v-if="connection" class="conn-layout">
        <div class="conn-body">
          <template v-if="connection.configured">
            <div v-if="tokenRejected" class="state bad" data-test="token-rejected">
              <el-icon :size="22"><CircleCloseFilled /></el-icon>
              <div>
                <strong>{{ tokenRejected }}</strong>
                <div class="hm-muted">
                  最近一次同步被 Reef 拒绝，令牌可能已被吊销、作废或所属用户已被禁用。请在 Reef「我的令牌」重新生成令牌，在下面重新导入初始化 JSON。
                </div>
              </div>
            </div>
            <div v-else class="state ok">
              <el-icon :size="22"><CircleCheckFilled /></el-icon>
              <strong>已连接 Reef</strong>
              <el-tag v-if="totalConnections >= 2 && connection.activeProfileName" size="small" effect="light" type="success">
                {{ connection.activeProfileName }}
              </el-tag>
              <el-tag size="small" effect="plain" type="info">{{ connection.source === 'BOOTSTRAP' ? '初始化 JSON 导入' : 'config.yml 配置' }}</el-tag>
            </div>
            <dl class="hm-kv" data-test="connection">
              <dt>Reef 地址</dt>
              <dd class="mono">{{ connection.url ?? '—' }}</dd>
              <template v-if="connection.source === 'BOOTSTRAP'">
                <dt>令牌所属用户</dt>
                <dd>{{ connection.owner ?? '—' }}</dd>
                <dt>令牌名称</dt>
                <dd>{{ connection.tokenName ?? '—' }}</dd>
              </template>
              <dt>令牌前缀</dt>
              <dd class="mono">{{ connection.tokenPrefix ? `${connection.tokenPrefix}…` : '—' }}</dd>
              <dt>签名公钥指纹</dt>
              <dd class="mono fp">{{ connection.publicKeyFingerprint ?? '—' }}</dd>
              <dt>本机实例号</dt>
              <dd class="mono">{{ connection.instanceId }}</dd>
              <template v-if="connection.importedAt">
                <dt>导入时间</dt>
                <dd><TimeText :value="connection.importedAt" /></dd>
              </template>
            </dl>
            <p class="hm-muted hint">Reef 用「令牌所属用户 + 本机实例号」识别这台 Crab。</p>
          </template>
          <div v-else-if="connection.explicitlyDisconnected" class="state warn" data-test="reef-disconnected-state">
            <el-icon :size="22"><WarningFilled /></el-icon>
            <div>
              <strong>已断开 Reef 连接</strong>
              <div class="hm-muted">
                本机已安装的正式规则包仍可离线调用（暂不同步更新，也不上报 Tide）。可在下方重新连接已保存的配置，或导入新的初始化 JSON。本机实例号
                <span class="mono">{{ connection.instanceId }}</span>
              </div>
            </div>
          </div>
          <div v-else class="state warn">
            <el-icon :size="22"><WarningFilled /></el-icon>
            <div>
              <strong>还没有连接 Reef</strong>
              <div class="hm-muted">本地规则包照常可用；导入初始化 JSON 后才能订阅 Reef 上的规则包和上报。本机实例号 <span class="mono">{{ connection.instanceId }}</span></div>
            </div>
          </div>
        </div>
        <div class="conn-art">
          <HermitDuet variant="scene" :size="92" :status="duetStatus" intro />
        </div>
      </div>
    </div>

    <div v-if="showSavedConnections" class="hm-card" data-test="reef-profiles-card">
      <div class="hm-card-title">
        <span>已保存的连接</span>
        <span class="hm-muted count-note">切换时会先验证目标 Reef 连通性，失败则保持当前连接不变</span>
      </div>
      <div class="profile-list">
        <div
          v-for="profile in profiles"
          :key="profile.id"
          class="profile-row"
          :class="{ active: profile.active }"
          data-test="reef-profile-row"
        >
          <div class="profile-info">
            <div class="profile-head">
              <strong class="profile-name">{{ profile.name }}</strong>
              <el-tag v-if="profile.active" type="success" effect="plain" size="small">当前使用</el-tag>
              <el-tag v-if="profile.unreadable" type="danger" effect="plain" size="small">密钥变化，需重新导入</el-tag>
            </div>
            <div class="profile-meta hm-muted">
              <span class="mono">{{ profile.url }}</span>
              <span v-if="profile.owner">用户 {{ profile.owner }}</span>
              <span v-if="profile.tokenPrefix" class="mono">前缀 {{ profile.tokenPrefix }}…</span>
            </div>
          </div>
          <div class="profile-actions">
            <el-button
              v-if="!profile.active"
              type="primary"
              plain
              size="small"
              :disabled="profile.unreadable || Boolean(acting)"
              :loading="acting === `activate:${profile.id}`"
              data-test="profile-activate"
              @click="activateProfile(profile)"
            >
              {{ connection?.configured ? '切换' : '重新连接' }}
            </el-button>
            <el-button
              text
              size="small"
              :icon="Edit"
              :disabled="Boolean(acting)"
              :loading="acting === `rename:${profile.id}`"
              data-test="profile-rename"
              @click="renameProfile(profile)"
            >
              重命名
            </el-button>
            <el-button
              text
              type="danger"
              size="small"
              :icon="Delete"
              :disabled="Boolean(acting)"
              :loading="acting === `delete:${profile.id}`"
              data-test="profile-delete"
              @click="deleteProfile(profile)"
            >
              删除
            </el-button>
          </div>
        </div>

        <div
          v-if="connection?.hasConfigConnection && connection.configConnection"
          class="profile-row"
          :class="{ active: connection.configConnection.active }"
          data-test="reef-config-row"
        >
          <div class="profile-info">
            <div class="profile-head">
              <strong class="profile-name">配置文件（config.yml）</strong>
              <el-tag v-if="connection.configConnection.active" type="success" effect="plain" size="small">当前使用</el-tag>
              <el-tag type="info" effect="plain" size="small">启动配置</el-tag>
            </div>
            <div class="profile-meta hm-muted">
              <span class="mono">{{ connection.configConnection.url }}</span>
              <span v-if="connection.configConnection.tokenPrefix" class="mono">前缀 {{ connection.configConnection.tokenPrefix }}…</span>
            </div>
          </div>
          <div class="profile-actions">
            <el-button
              v-if="!connection.configConnection.active"
              type="primary"
              plain
              size="small"
              :disabled="Boolean(acting)"
              :loading="acting === 'activate:config'"
              data-test="config-activate"
              @click="activateConfig"
            >
              {{ connection.configured ? '切换' : '重新连接' }}
            </el-button>
          </div>
        </div>
      </div>
    </div>

    <div class="hm-card">
      <div class="hm-card-title">
        <span>导入初始化 JSON</span>
        <el-button :icon="FolderOpened" @click="pickFile">选择文件</el-button>
      </div>
      <input ref="fileInput" type="file" accept=".json,application/json" class="file" data-test="bootstrap-file" @change="onFile" />
      <el-input
        v-model="text"
        type="textarea"
        :rows="8"
        placeholder="选择下载的 JSON 文件，或把内容整份粘贴到这里"
        class="mono"
        data-test="bootstrap-text"
      />
      <p v-if="parsed.error" class="bad" data-test="bootstrap-error">{{ parsed.error }}</p>
      <dl v-else-if="preview" class="hm-kv preview" data-test="bootstrap-preview">
        <dt>Reef 地址</dt>
        <dd class="mono">{{ preview.url }}</dd>
        <dt>令牌所属用户</dt>
        <dd>{{ preview.owner }}</dd>
        <dt>令牌名称</dt>
        <dd>{{ preview.tokenName }}</dd>
      </dl>
      <div v-if="hasExistingConnection" class="keep-row">
        <el-checkbox v-model="keepExisting" data-test="reef-keep-existing">
          {{ connection?.configured ? '保留当前连接，以便日后在多个连接间切换' : '保留已保存的连接，以便日后在多个连接间切换' }}
        </el-checkbox>
        <el-input
          v-if="keepExisting"
          v-model="customName"
          size="small"
          maxlength="64"
          clearable
          placeholder="可选：为新连接起个名字（留空则自动生成）"
          class="profile-name-input"
          data-test="reef-profile-name"
        />
      </div>
      <div class="actions">
        <span class="hm-muted">导入时 Crab 会先用这把令牌连一次 Reef，验证通过才保存。</span>
        <el-button type="primary" :icon="Upload" :disabled="!parsed.value" :loading="importing" data-test="bootstrap-submit" @click="submit">
          {{ keepExisting && hasExistingConnection ? '保存并切换' : '导入并连接' }}
        </el-button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.hm-card + .hm-card {
  margin-top: 16px;
}

.conn-layout {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 24px;
  flex-wrap: wrap;
}

.conn-body {
  flex: 1 1 360px;
  min-width: 0;
}

.conn-art {
  flex-shrink: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 4px 8px;
}

.state {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 12px;
  flex-wrap: wrap;
}

.state.warn,
.state.bad {
  align-items: flex-start;
  flex-wrap: nowrap;
}

.state.warn .el-icon,
.state.bad .el-icon {
  flex-shrink: 0;
  margin-top: 2px;
}

.state.warn > div,
.state.bad > div {
  flex: 1;
  min-width: 0;
}

.state.ok .el-icon {
  color: var(--el-color-success);
}

.state.warn .el-icon {
  color: var(--el-color-warning);
}

.state.bad .el-icon {
  color: var(--el-color-danger);
}

.fp {
  word-break: break-all;
}

.hint {
  margin: 8px 0 0;
  font-size: 12.5px;
}

.count-note {
  font-size: 12px;
  font-weight: 400;
}

.profile-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.profile-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 12px 14px;
  border-radius: 10px;
  border: 1px solid var(--hm-border);
  background: var(--el-fill-color-blank);
}

.profile-row.active {
  border-color: var(--el-color-success-light-5);
  background: var(--el-color-success-light-9);
}

.profile-info {
  flex: 1 1 280px;
  min-width: 0;
}

.profile-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.profile-name {
  font-size: 14px;
}

.profile-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  margin-top: 4px;
  font-size: 12px;
}

.profile-actions {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-shrink: 0;
}

.keep-row {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  margin-top: 12px;
}

.profile-name-input {
  max-width: 280px;
}

.file {
  display: none;
}

.bad {
  margin: 8px 0 0;
  color: var(--el-color-danger);
  font-size: 13px;
}

.preview {
  margin-top: 12px;
}

.actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-top: 12px;
  flex-wrap: wrap;
}
</style>
