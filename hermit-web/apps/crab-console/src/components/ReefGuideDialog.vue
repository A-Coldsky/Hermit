<script setup lang="ts">
import { ArrowRight, FolderOpened, InfoFilled, Upload } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import { computed, ref } from 'vue'
import { useRouter } from 'vue-router'
import HermitDuet from '@shared/components/HermitDuet.vue'
import { notifyError } from '@shared/format'
import { ApiError } from '@shared/http'
import { api, type ReefConnection } from '../api'
import { reefImportErrorText } from '../labels'
import {
  BOOTSTRAP_MAX_BYTES,
  dismissReefGuideForSession,
  notifyReefConnected,
  parseReefBootstrap,
  REEF_GUIDE_SNOOZE_DAYS,
  snoozeReefGuide,
  updateReefStatus,
} from '../reef-guide'
import { refreshPending } from '../status'

const open = defineModel<boolean>({ required: true })
const emit = defineEmits<{
  connected: [connection: ReefConnection]
}>()

const router = useRouter()
const text = ref('')
const importing = ref(false)
const snoozeThreeDays = ref(false)
const fileInput = ref<HTMLInputElement>()
const parsed = computed(() => parseReefBootstrap(text.value))
let closedByConnect = false
let handledClose = false

function pickFile() {
  fileInput.value?.click()
}

async function onFile(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file) return
  if (file.size > BOOTSTRAP_MAX_BYTES) {
    ElMessage.error('文件太大，初始化 JSON 不会超过 64 KiB')
    return
  }
  text.value = await file.text()
}

async function submit() {
  if (!parsed.value.value || importing.value) return
  importing.value = true
  try {
    const connection = await api.importReefBootstrap(parsed.value.value)
    text.value = ''
    snoozeThreeDays.value = false
    closedByConnect = true
    updateReefStatus(connection)
    notifyReefConnected()
    void refreshPending()
    ElMessage.success('已连接 Reef，正在同步规则包目录')
    open.value = false
    emit('connected', connection)
  } catch (error) {
    const friendly = error instanceof ApiError ? reefImportErrorText(error.message) : null
    if (friendly) ElMessage.error({ message: friendly, duration: 8000 })
    else notifyError(error)
  } finally {
    importing.value = false
  }
}

function finalizeDismiss() {
  if (handledClose || closedByConnect) return
  handledClose = true
  if (snoozeThreeDays.value) {
    snoozeReefGuide()
    ElMessage.info(`${REEF_GUIDE_SNOOZE_DAYS} 天内不再自动提示，随时可在左侧「系统设置 → 连接 Reef」手动连接`)
  } else {
    dismissReefGuideForSession()
  }
}

function dismissLater() {
  finalizeDismiss()
  open.value = false
}

function goToReefPage() {
  finalizeDismiss()
  open.value = false
  void router.push('/settings/reef')
}

function onDialogOpen() {
  closedByConnect = false
  handledClose = false
  snoozeThreeDays.value = false
}

function onDialogClose() {
  finalizeDismiss()
}
</script>

<template>
  <el-dialog
    v-model="open"
    width="min(620px, calc(100vw - 24px))"
    append-to-body
    :close-on-click-modal="false"
    class="reef-guide-dialog"
    data-test="reef-guide-dialog"
    @open="onDialogOpen"
    @close="onDialogClose"
  >
    <template #header>
      <div class="guide-head">
        <div class="guide-head-copy">
          <div class="guide-title">连接 Reef，同步团队规则包</div>
          <p class="guide-sub">当前 Crab 尚未连接 Reef，按以下两步复制参数并导入即可完成连接，无需重启。</p>
        </div>
        <HermitDuet variant="scene" :size="62" status="disconnected" class="guide-art" />
      </div>
    </template>

    <div class="guide-body">
      <ol class="guide-steps">
        <li class="guide-step">
          <span class="step-num" aria-hidden="true">1</span>
          <div class="step-content">
            <div class="step-title">在 Reef 管理页生成并复制接入参数</div>
            <p class="step-desc">
              打开 Reef 管理端，进入左侧菜单<strong>「我的令牌」</strong>→ 点击<strong>「生成令牌」</strong>→
              确认弹窗中的访问地址后，点击<strong>「复制 JSON」</strong>（或<strong>「下载初始化 JSON」</strong>）。
            </p>
            <p class="step-tip">
              若 Crab 通过不同域名或内网端口访问 Reef，请在 Reef 弹窗里先修改「Crab 访问 Reef 用的地址」再复制。
            </p>
          </div>
        </li>

        <li class="guide-step">
          <span class="step-num" aria-hidden="true">2</span>
          <div class="step-content">
            <div class="step-title-row">
              <span class="step-title">将初始化 JSON 粘贴到下方完成连接</span>
              <el-button size="small" :icon="FolderOpened" data-test="reef-guide-pick-file" @click="pickFile">
                选择 JSON 文件
              </el-button>
            </div>
            <input
              ref="fileInput"
              type="file"
              accept=".json,application/json"
              class="file-input"
              data-test="reef-guide-file"
              @change="onFile"
            />
            <el-input
              v-model="text"
              type="textarea"
              :rows="5"
              placeholder="把 Reef「我的令牌」里复制的初始化 JSON 整份粘贴到这里，或点右上角「选择 JSON 文件」"
              class="mono guide-textarea"
              data-test="reef-guide-text"
            />
            <p v-if="parsed.error" class="parse-error" data-test="reef-guide-error">{{ parsed.error }}</p>
            <dl v-else-if="parsed.preview" class="hm-kv parse-preview" data-test="reef-guide-preview">
              <dt>Reef 地址</dt>
              <dd class="mono">{{ parsed.preview.url }}</dd>
              <dt>令牌所属用户</dt>
              <dd>{{ parsed.preview.owner }}</dd>
              <dt>令牌名称</dt>
              <dd>{{ parsed.preview.tokenName }}</dd>
            </dl>
            <p class="step-tip">导入时 Crab 会先用令牌验证连通一次 Reef，通过才保存并立即生效。</p>
          </div>
        </li>
      </ol>

      <div class="reentry-note" data-test="reef-guide-reentry-hint">
        <el-icon class="reentry-icon" :size="16"><InfoFilled /></el-icon>
        <div class="reentry-copy">
          <span>
            现在不连接也没关系，本机规则包仍可正常使用。之后想随时手动连接或更换 Reef，请点击左侧导航栏的<strong>「系统设置 → 连接 Reef」</strong>操作。
          </span>
          <el-button
            link
            type="primary"
            size="small"
            class="reentry-link"
            data-test="reef-guide-goto"
            @click="goToReefPage"
          >
            前往「系统设置 → 连接 Reef」
            <el-icon class="reentry-arrow"><ArrowRight /></el-icon>
          </el-button>
        </div>
      </div>
    </div>

    <template #footer>
      <div class="guide-footer">
        <el-checkbox
          v-model="snoozeThreeDays"
          class="snooze-checkbox"
          data-test="reef-guide-snooze"
        >
          {{ REEF_GUIDE_SNOOZE_DAYS }} 天内不再提示
        </el-checkbox>
        <div class="guide-footer-actions">
          <el-button data-test="reef-guide-later" @click="dismissLater">稍后再说</el-button>
          <el-button
            type="primary"
            :icon="Upload"
            :disabled="!parsed.value"
            :loading="importing"
            data-test="reef-guide-submit"
            @click="submit"
          >
            导入并连接
          </el-button>
        </div>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.guide-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding-right: 12px;
}

.guide-head-copy {
  min-width: 0;
}

.guide-title {
  font-size: 17px;
  font-weight: 700;
  color: var(--el-text-color-primary);
  line-height: 1.35;
}

.guide-sub {
  margin: 4px 0 0;
  font-size: 13px;
  line-height: 1.55;
  color: var(--el-text-color-secondary);
}

.guide-art {
  flex-shrink: 0;
}

.guide-body {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.guide-steps {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.guide-step {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  padding: 12px 14px;
  border-radius: 10px;
  border: 1px solid var(--el-border-color-lighter);
  background: var(--el-fill-color-lighter);
}

.step-num {
  flex-shrink: 0;
  width: 22px;
  height: 22px;
  border-radius: 50%;
  background: var(--el-color-primary);
  color: #fff;
  font-size: 12px;
  font-weight: 700;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  margin-top: 1px;
}

.step-content {
  flex: 1;
  min-width: 0;
}

.step-title-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}

.step-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--el-text-color-primary);
}

.step-desc {
  margin: 6px 0 0;
  font-size: 13px;
  line-height: 1.65;
  color: var(--el-text-color-regular);
}

.step-desc strong {
  color: var(--el-text-color-primary);
  font-weight: 600;
}

.step-tip {
  margin: 6px 0 0;
  font-size: 12px;
  line-height: 1.55;
  color: var(--el-text-color-secondary);
}

.file-input {
  display: none;
}

.guide-textarea {
  margin-top: 8px;
}

.parse-error {
  margin: 8px 0 0;
  color: var(--el-color-danger);
  font-size: 12.5px;
}

.parse-preview {
  margin-top: 10px;
  padding: 8px 10px;
  border-radius: 8px;
  background: var(--el-bg-color);
  border: 1px solid var(--el-border-color-lighter);
}

.reentry-note {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--el-color-primary-light-9);
  border: 1px solid var(--el-color-primary-light-7);
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--el-text-color-regular);
}

.reentry-icon {
  flex-shrink: 0;
  color: var(--el-color-primary);
  margin-top: 2px;
}

.reentry-copy {
  flex: 1;
  min-width: 0;
}

.reentry-copy strong {
  color: var(--el-text-color-primary);
  font-weight: 600;
}

.reentry-link {
  margin-left: 6px;
  padding: 0;
  height: auto;
  vertical-align: baseline;
  font-size: 12.5px;
}

.reentry-arrow {
  margin-left: 2px;
}

.guide-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}

.snooze-checkbox {
  margin-right: 0;
  color: var(--el-text-color-regular);
}

.guide-footer-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-left: auto;
}

@media (max-width: 560px) {
  .guide-art {
    display: none;
  }

  .guide-step {
    padding: 10px 12px;
  }
}
</style>
