<script setup lang="ts">
import { Lock, Refresh, RefreshLeft, SwitchButton, Timer, Unlock } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import { computed, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import TimeText from '@shared/components/TimeText.vue'
import { errorText, notifyError } from '@shared/format'
import { ApiError } from '@shared/http'
import { api, type EngineSettings } from '../api'
import {
  consoleSession,
  markPasswordCleared,
  markPasswordEnabled,
  markSignedOut,
  refreshSession,
} from '../session'

const router = useRouter()

const PRESET_SECONDS = [30, 60, 120, 300, 600]

const engineLoading = ref(true)
const engineSaving = ref(false)
const engineSettings = ref<EngineSettings | null>(null)
const timeoutDraft = ref<number>(60)

const passwordBusy = ref(false)
const passwordError = ref('')
const setForm = reactive({ next: '', repeat: '' })
const changeForm = reactive({ current: '', next: '', repeat: '' })

const clearDialogOpen = ref(false)
const clearCurrent = ref('')
const clearError = ref('')
const clearBusy = ref(false)
const loggingOut = ref(false)

const minTimeout = computed(() => engineSettings.value?.minSeconds ?? 1)
const maxTimeout = computed(() => engineSettings.value?.maxSeconds ?? 3600)
const timeoutDirty = computed(
  () => engineSettings.value !== null && timeoutDraft.value !== engineSettings.value.capabilityTimeoutSeconds,
)
const timeoutShortWarning = computed(() => Number.isFinite(timeoutDraft.value) && timeoutDraft.value < 5)
const timeoutMcpReminder = computed(() => Number.isFinite(timeoutDraft.value) && timeoutDraft.value > 60)

function formatDurationLabel(seconds: number): string {
  if (seconds >= 60 && seconds % 60 === 0) {
    return `${seconds} 秒（${seconds / 60} 分钟）`
  }
  return `${seconds} 秒`
}

async function loadEngineSettings() {
  engineLoading.value = true
  try {
    const data = await api.engineSettings()
    engineSettings.value = data
    timeoutDraft.value = data.capabilityTimeoutSeconds
  } catch (error) {
    notifyError(error)
  } finally {
    engineLoading.value = false
  }
}

async function loadAll() {
  await Promise.all([
    loadEngineSettings(),
    refreshSession().catch(() => {
      // 会话刷新失败交由页面既有状态维持
    }),
  ])
}

async function saveEngineTimeout() {
  if (engineSaving.value || !engineSettings.value) return
  const next = Math.trunc(Number(timeoutDraft.value))
  if (!Number.isFinite(next) || next < minTimeout.value || next > maxTimeout.value) {
    ElMessage.warning(`超时上限需在 ${minTimeout.value} 到 ${maxTimeout.value} 秒之间`)
    return
  }
  engineSaving.value = true
  try {
    const saved = await api.updateEngineSettings(next)
    engineSettings.value = saved
    timeoutDraft.value = saved.capabilityTimeoutSeconds
    ElMessage.success(`单个能力超时上限已更新为 ${formatDurationLabel(saved.capabilityTimeoutSeconds)}，新调用立即生效`)
  } catch (error) {
    notifyError(error)
  } finally {
    engineSaving.value = false
  }
}

async function resetEngineTimeout() {
  if (engineSaving.value || !engineSettings.value?.overridden) return
  engineSaving.value = true
  try {
    const saved = await api.updateEngineSettings(null)
    engineSettings.value = saved
    timeoutDraft.value = saved.capabilityTimeoutSeconds
    ElMessage.success(`已恢复为 config.yml 默认值（${formatDurationLabel(saved.capabilityTimeoutSeconds)}）`)
  } catch (error) {
    notifyError(error)
  } finally {
    engineSaving.value = false
  }
}

async function submitSetPassword() {
  passwordError.value = ''
  if (setForm.next.length < 8 || setForm.next.length > 256) {
    passwordError.value = '口令至少 8 个字符，至多 256 个字符'
    return
  }
  if (setForm.next !== setForm.repeat) {
    passwordError.value = '两次输入的口令不一致'
    return
  }
  passwordBusy.value = true
  try {
    const result = await api.setPassword(setForm.next)
    setForm.next = ''
    setForm.repeat = ''
    markPasswordEnabled(result?.passwordUpdatedAt ?? null, result?.envPasswordConfigured)
    ElMessage.success('控制台口令已启用，当前浏览器保持登录；其他未登录访问将需要输入口令')
  } catch (error) {
    passwordError.value = errorText(error)
  } finally {
    passwordBusy.value = false
  }
}

async function submitChangePassword() {
  passwordError.value = ''
  if (!changeForm.current) {
    passwordError.value = '请输入当前口令'
    return
  }
  if (changeForm.next.length < 8 || changeForm.next.length > 256) {
    passwordError.value = '新口令至少 8 个字符，至多 256 个字符'
    return
  }
  if (changeForm.next !== changeForm.repeat) {
    passwordError.value = '两次输入的新口令不一致'
    return
  }
  passwordBusy.value = true
  try {
    await api.changePassword(changeForm.current, changeForm.next)
    changeForm.current = ''
    changeForm.next = ''
    changeForm.repeat = ''
    markSignedOut()
    ElMessage.success('口令已修改，请用新口令重新登录')
    await router.replace({ name: 'login' })
  } catch (error) {
    passwordError.value = error instanceof ApiError && error.status === 401 ? '当前口令不正确' : errorText(error)
  } finally {
    passwordBusy.value = false
  }
}

function openClearDialog() {
  clearCurrent.value = ''
  clearError.value = ''
  clearDialogOpen.value = true
}

async function submitClearPassword() {
  clearError.value = ''
  if (!clearCurrent.value) {
    clearError.value = '请输入当前口令以确认操作'
    return
  }
  clearBusy.value = true
  try {
    const result = await api.clearPassword(clearCurrent.value)
    clearDialogOpen.value = false
    clearCurrent.value = ''
    markPasswordCleared(result?.envPasswordConfigured)
    if (result?.envPasswordConfigured) {
      ElMessage.warning('已关闭当前运行的口令保护；注意环境变量 HERMIT_CONSOLE_PASSWORD 仍在，下次重启会再次生效')
    } else {
      ElMessage.success('已关闭控制台口令保护，本机回环地址恢复免密访问')
    }
  } catch (error) {
    clearError.value = error instanceof ApiError && error.status === 401 ? '当前口令不正确' : errorText(error)
  } finally {
    clearBusy.value = false
  }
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

onMounted(loadAll)
</script>

<template>
  <div class="general-settings">
    <div v-loading="engineLoading" class="hm-card" data-test="engine-settings-card">
      <div class="hm-card-title">
        <div class="card-heading">
          <el-icon class="card-icon"><Timer /></el-icon>
          <span>执行参数 · 单个能力超时上限</span>
          <el-tag v-if="engineSettings?.overridden" type="primary" effect="plain" size="small" data-test="timeout-overridden-tag">
            控制台已覆盖
          </el-tag>
          <el-tag v-else-if="engineSettings" type="info" effect="plain" size="small" data-test="timeout-default-tag">
            跟随 config.yml
          </el-tag>
        </div>
        <el-button size="small" :icon="Refresh" :loading="engineLoading" @click="loadEngineSettings">刷新</el-button>
      </div>

      <p class="hm-muted intro">
        控制单个能力单次执行的时长上限（含登录与重试），保存后对新调用立即生效；单步脚本仍固定上限 5 秒。
      </p>

      <div v-if="engineSettings" class="timeout-body">
        <div class="timeout-input-row">
          <el-input-number
            v-model="timeoutDraft"
            :min="minTimeout"
            :max="maxTimeout"
            :step="10"
            :precision="0"
            controls-position="right"
            class="timeout-number"
            data-test="capability-timeout-input"
          />
          <span class="unit">秒</span>
          <span class="hm-muted range-hint">范围 {{ minTimeout }}–{{ maxTimeout }} 秒</span>
        </div>

        <div class="preset-row" data-test="timeout-presets">
          <span class="hm-muted preset-label">常用档位：</span>
          <button
            v-for="sec in PRESET_SECONDS"
            :key="sec"
            type="button"
            class="preset-chip"
            :class="{ active: timeoutDraft === sec }"
            :data-test="`preset-${sec}`"
            @click="timeoutDraft = sec"
          >
            {{ sec >= 60 && sec % 60 === 0 ? `${sec / 60} 分钟（${sec}s）` : `${sec} 秒` }}
          </button>
        </div>

        <dl class="hm-kv meta-kv">
          <dt>当前生效</dt>
          <dd data-test="timeout-effective">{{ formatDurationLabel(engineSettings.capabilityTimeoutSeconds) }}</dd>
          <dt>config.yml 默认值</dt>
          <dd data-test="timeout-config-default">{{ formatDurationLabel(engineSettings.configDefaultSeconds) }}</dd>
          <template v-if="engineSettings.overridden && engineSettings.updatedAt">
            <dt>最近修改</dt>
            <dd><TimeText :value="engineSettings.updatedAt" /></dd>
          </template>
        </dl>

        <el-alert
          v-if="timeoutShortWarning"
          type="warning"
          show-icon
          :closable="false"
          title="超时上限低于 5 秒可能导致正常的网络请求或自动登录步骤频繁超时。"
          class="inline-alert"
          data-test="timeout-short-warning"
        />
        <el-alert
          v-if="timeoutMcpReminder"
          type="info"
          show-icon
          :closable="false"
          title="超过 60 秒时，请同时确认 MCP 客户端或 HTTP 调用方自身的工具超时设置不低于此值，避免客户端提前中断。"
          class="inline-alert"
          data-test="timeout-mcp-reminder"
        />

        <div class="card-actions">
          <el-button
            type="primary"
            :loading="engineSaving"
            :disabled="!timeoutDirty"
            data-test="save-engine-timeout"
            @click="saveEngineTimeout"
          >
            保存设置
          </el-button>
          <el-button
            v-if="engineSettings.overridden"
            :icon="RefreshLeft"
            :loading="engineSaving"
            data-test="reset-engine-timeout"
            @click="resetEngineTimeout"
          >
            恢复 config.yml 默认（{{ engineSettings.configDefaultSeconds }} 秒）
          </el-button>
        </div>
      </div>
    </div>

    <div class="hm-card" data-test="console-password-card">
      <div class="hm-card-title">
        <div class="card-heading">
          <el-icon class="card-icon">
            <Lock v-if="consoleSession.required" />
            <Unlock v-else />
          </el-icon>
          <span>控制台访问口令</span>
          <el-tag
            v-if="consoleSession.required"
            type="success"
            effect="plain"
            size="small"
            data-test="password-status-tag"
          >
            已启用保护
          </el-tag>
          <el-tag
            v-else
            type="info"
            effect="plain"
            size="small"
            data-test="password-status-tag"
          >
            未设置（本机免密）
          </el-tag>
        </div>
        <el-button
          v-if="consoleSession.required"
          size="small"
          :icon="SwitchButton"
          :loading="loggingOut"
          data-test="console-logout-btn"
          @click="logoutConsole"
        >
          退出登录
        </el-button>
      </div>

      <template v-if="!consoleSession.required">
        <p class="hm-muted intro">
          未设置口令时本机可直接访问控制台。启用后浏览器访问需登录（连续输错 5 次锁定 15 分钟），API Key 与 MCP 调用不受影响。
        </p>

        <el-form label-position="top" class="password-form" @submit.prevent="submitSetPassword">
          <el-form-item label="新口令（8–256 个字符）">
            <el-input
              v-model="setForm.next"
              type="password"
              show-password
              autocomplete="new-password"
              placeholder="输入至少 8 位口令"
              data-test="inline-set-next"
            />
          </el-form-item>
          <el-form-item label="再输一次口令">
            <el-input
              v-model="setForm.repeat"
              type="password"
              show-password
              autocomplete="new-password"
              placeholder="再次输入以确认"
              data-test="inline-set-repeat"
            />
          </el-form-item>
          <el-alert
            v-if="passwordError"
            :title="passwordError"
            type="error"
            :closable="false"
            show-icon
            class="inline-alert"
            data-test="inline-password-error"
          />
          <div class="card-actions">
            <el-button
              type="primary"
              :icon="Lock"
              :loading="passwordBusy"
              data-test="inline-set-password-submit"
              @click="submitSetPassword"
            >
              启用控制台口令
            </el-button>
          </div>
        </el-form>
      </template>

      <template v-else>
        <p class="hm-muted intro">
          已启用口令保护（会话 12 小时有效）；忘记口令可在宿主机执行 <code>crab console password</code> 重设。
        </p>

        <dl v-if="consoleSession.passwordUpdatedAt" class="hm-kv meta-kv password-meta">
          <dt>口令更新时间</dt>
          <dd data-test="password-updated-at"><TimeText :value="consoleSession.passwordUpdatedAt" /></dd>
        </dl>

        <el-alert
          v-if="consoleSession.envPasswordConfigured"
          type="warning"
          show-icon
          :closable="false"
          title="当前进程配置了环境变量 HERMIT_CONSOLE_PASSWORD：修改后的口令仍以数据库为准；若关闭口令保护，下次重启仍会按该环境变量重新启用。"
          class="inline-alert"
          data-test="env-password-notice"
        />

        <el-form label-position="top" class="password-form" @submit.prevent="submitChangePassword">
          <el-form-item label="当前口令">
            <el-input
              v-model="changeForm.current"
              type="password"
              show-password
              autocomplete="current-password"
              data-test="inline-change-current"
            />
          </el-form-item>
          <el-form-item label="新口令（8–256 个字符）">
            <el-input
              v-model="changeForm.next"
              type="password"
              show-password
              autocomplete="new-password"
              data-test="inline-change-next"
            />
          </el-form-item>
          <el-form-item label="再输一次新口令">
            <el-input
              v-model="changeForm.repeat"
              type="password"
              show-password
              autocomplete="new-password"
              data-test="inline-change-repeat"
            />
          </el-form-item>
          <el-alert
            v-if="passwordError"
            :title="passwordError"
            type="error"
            :closable="false"
            show-icon
            class="inline-alert"
            data-test="inline-password-error"
          />
          <div class="card-actions">
            <el-button
              type="primary"
              :loading="passwordBusy"
              data-test="inline-change-password-submit"
              @click="submitChangePassword"
            >
              修改口令
            </el-button>
          </div>
        </el-form>

        <div class="danger-strip" data-test="clear-password-zone">
          <div>
            <div class="danger-title">关闭口令保护</div>
            <div class="hm-muted danger-desc">
              核对当前口令后移除密码哈希，本机回环地址将恢复免密访问控制台。
            </div>
          </div>
          <el-button
            type="danger"
            plain
            size="small"
            data-test="open-clear-password"
            @click="openClearDialog"
          >
            关闭口令保护
          </el-button>
        </div>
      </template>
    </div>

    <el-dialog
      v-model="clearDialogOpen"
      title="关闭控制台口令保护"
      width="min(420px, 94vw)"
      append-to-body
      data-test="clear-password-dialog"
      @closed="clearCurrent = ''; clearError = ''"
    >
      <el-form label-position="top" @submit.prevent="submitClearPassword">
        <p class="dialog-lead">
          关闭后，任何能访问本机回环端口的浏览器都将无需登录即可操作控制台。请输入当前口令确认。
        </p>
        <el-alert
          v-if="consoleSession.envPasswordConfigured"
          type="warning"
          show-icon
          :closable="false"
          title="检测到环境变量 HERMIT_CONSOLE_PASSWORD：如需永久关闭，请在下次重启前移除该环境变量。"
          class="inline-alert"
        />
        <el-form-item label="当前口令">
          <el-input
            v-model="clearCurrent"
            type="password"
            show-password
            autocomplete="current-password"
            data-test="clear-password-current"
            @keyup.enter="submitClearPassword"
          />
        </el-form-item>
        <el-alert
          v-if="clearError"
          :title="clearError"
          type="error"
          :closable="false"
          show-icon
          data-test="clear-password-error"
        />
      </el-form>
      <template #footer>
        <el-button @click="clearDialogOpen = false">取消</el-button>
        <el-button
          type="danger"
          :loading="clearBusy"
          data-test="confirm-clear-password"
          @click="submitClearPassword"
        >
          确认关闭
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.general-settings {
  display: flex;
  flex-direction: column;
  gap: 18px;
}

.general-settings > .hm-card + .hm-card {
  margin-top: 0;
}

.card-heading {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.card-icon {
  color: var(--el-color-primary);
  font-size: 17px;
}

.intro {
  margin: 0 0 16px;
  font-size: 13px;
  line-height: 1.6;
}

.timeout-body {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.timeout-input-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.timeout-number {
  width: 170px;
}

.unit {
  font-size: 14px;
  font-weight: 500;
  color: var(--hm-text);
}

.range-hint {
  font-size: 12px;
}

.preset-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.preset-label {
  font-size: 12px;
}

.preset-chip {
  height: 28px;
  padding: 0 11px;
  border-radius: 999px;
  border: 1px solid var(--hm-border);
  background: var(--el-fill-color-light);
  color: var(--hm-text);
  font-size: 12px;
  font-family: inherit;
  cursor: pointer;
  transition: border-color 0.15s, background-color 0.15s, color 0.15s;
}

.preset-chip:hover {
  border-color: var(--el-color-primary-light-5);
}

.preset-chip.active {
  border-color: var(--el-color-primary);
  background: var(--el-color-primary-light-9);
  color: var(--el-color-primary);
  font-weight: 600;
}

:global(html.dark) .preset-chip.active {
  color: var(--hm-brand-soft);
}

.meta-kv {
  margin: 0;
}

.password-meta {
  margin-bottom: 16px;
}

.inline-alert {
  margin-bottom: 4px;
}

.card-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-top: 4px;
}

.password-form {
  max-width: 440px;
}

.danger-strip {
  margin-top: 22px;
  padding-top: 16px;
  border-top: 1px solid var(--hm-border);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}

.danger-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--hm-text);
}

.danger-desc {
  font-size: 12px;
  margin-top: 3px;
}

.dialog-lead {
  margin: 0 0 12px;
  font-size: 13px;
  line-height: 1.6;
  color: var(--hm-text);
}
</style>
