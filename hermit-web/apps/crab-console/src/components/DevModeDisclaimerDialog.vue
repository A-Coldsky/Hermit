<script setup lang="ts">
import { WarningFilled } from '@element-plus/icons-vue'
import { ref, watch } from 'vue'

const props = withDefaults(
  defineProps<{
    mode?: 'confirm' | 'view'
    submitting?: boolean
  }>(),
  {
    mode: 'confirm',
    submitting: false,
  },
)

const open = defineModel<boolean>({ required: true })
const emit = defineEmits<{
  confirm: []
}>()

const accepted = ref(false)

watch(open, (visible) => {
  if (visible) {
    accepted.value = false
  }
})

function close() {
  if (props.submitting) return
  open.value = false
}

function submit() {
  if (props.mode !== 'confirm' || !accepted.value || props.submitting) return
  emit('confirm')
}
</script>

<template>
  <el-dialog
    v-model="open"
    width="min(700px, calc(100vw - 24px))"
    top="6vh"
    append-to-body
    :close-on-click-modal="mode === 'view'"
    :close-on-press-escape="!submitting"
    :show-close="!submitting"
    class="dev-disclaimer-dialog"
    data-test="dev-disclaimer-dialog"
  >
    <template #header>
      <div class="disc-head">
        <span class="disc-icon" aria-hidden="true">
          <el-icon :size="20"><WarningFilled /></el-icon>
        </span>
        <div class="disc-head-copy">
          <div class="disc-title">
            {{ mode === 'confirm' ? '开启开发者模式前的风险告知与免责声明' : '开发者模式风险告知与免责声明' }}
          </div>
          <p class="disc-sub">
            仅面向规则包开发者。<strong>普通日常使用者无需开启</strong>（不影响正式规则包）。
          </p>
        </div>
      </div>
    </template>

    <div class="disc-body" data-test="dev-disclaimer-body">
      <ol class="disc-list">
        <li class="disc-item">
          <span class="disc-num" aria-hidden="true">1</span>
          <div class="disc-copy">
            <div class="disc-item-title">合规与授权责任</div>
            <p>
              测试登录、试跑、刷新 MCP 与浏览器录制均会向目标系统发起真实请求，请确保已获得合法授权，禁止越权访问或绕过安全控制。
            </p>
          </div>
        </li>

        <li class="disc-item">
          <span class="disc-num" aria-hidden="true">2</span>
          <div class="disc-copy">
            <div class="disc-item-title">未签名本地规则与业务副作用</div>
            <p>
              本地规则包未经 Reef 签名与审核；试跑写操作可能造成<strong>不可逆数据变更</strong>或触发风控锁号，建议先在测试环境验证。
            </p>
          </div>
        </li>

        <li class="disc-item">
          <span class="disc-num" aria-hidden="true">3</span>
          <div class="disc-copy">
            <div class="disc-item-title">脱敏边界与 AI 外发风险</div>
            <p>
              本机本地规则包的脱敏追踪与抓包仅存内存（最长 24 小时，关闭即清）。自动脱敏<strong>无法保证覆盖全部业务敏感信息</strong>，发给外部 AI 前请自行核查；正式规则包不受影响。
            </p>
          </div>
        </li>

        <li class="disc-item">
          <span class="disc-num" aria-hidden="true">4</span>
          <div class="disc-copy">
            <div class="disc-item-title">外部内容不可信与人工复核</div>
            <p>
              目标网页、抓包与上游响应均可能含提示词注入；AI 生成或修改的规则包（尤其是新增域名或变更认证）请务必人工复核后再保存。
            </p>
          </div>
        </li>

        <li class="disc-item">
          <span class="disc-num" aria-hidden="true">5</span>
          <div class="disc-copy">
            <div class="disc-item-title">责任承担</div>
            <p>
              开启即视为理解上述风险，由此引发的数据泄露、业务损失、账号异常及合规责任均由操作者自行承担。
            </p>
          </div>
        </li>
      </ol>
    </div>

    <template #footer>
      <div v-if="mode === 'confirm'" class="disc-footer-confirm">
        <el-checkbox
          v-model="accepted"
          :disabled="submitting"
          class="disc-checkbox"
          data-test="dev-disclaimer-accept"
        >
          我已阅读并理解上述免责声明，确认自己具备相关系统授权并自行承担使用风险
        </el-checkbox>
        <div class="disc-actions">
          <el-button :disabled="submitting" data-test="dev-disclaimer-cancel" @click="close">取消</el-button>
          <el-button
            type="warning"
            :disabled="!accepted"
            :loading="submitting"
            data-test="dev-disclaimer-confirm"
            @click="submit"
          >
            确认开启开发者模式
          </el-button>
        </div>
      </div>
      <div v-else class="disc-actions">
        <el-button type="primary" data-test="dev-disclaimer-close" @click="close">我知道了</el-button>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.disc-head {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  padding-right: 16px;
}

.disc-icon {
  flex-shrink: 0;
  width: 34px;
  height: 34px;
  border-radius: 10px;
  background: var(--el-color-warning-light-9);
  border: 1px solid var(--el-color-warning-light-7);
  color: var(--el-color-warning-dark-2);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  margin-top: 2px;
}

.disc-head-copy {
  flex: 1;
  min-width: 0;
}

.disc-title {
  font-size: 16px;
  font-weight: 700;
  color: var(--el-text-color-primary);
  line-height: 1.35;
}

.disc-sub {
  margin: 4px 0 0;
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--el-text-color-secondary);
}

.disc-sub strong {
  color: var(--el-text-color-primary);
  font-weight: 600;
}

.disc-body {
  max-height: min(64vh, 580px);
  overflow-y: auto;
  padding-right: 4px;
}

.disc-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.disc-item {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 8px 12px;
  border-radius: 8px;
  border: 1px solid var(--el-border-color-lighter);
  background: var(--el-fill-color-lighter);
}

.disc-num {
  flex-shrink: 0;
  width: 20px;
  height: 20px;
  border-radius: 50%;
  background: var(--el-color-warning-light-8);
  color: var(--el-color-warning-dark-2);
  font-size: 11.5px;
  font-weight: 700;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  margin-top: 1px;
}

.disc-copy {
  flex: 1;
  min-width: 0;
}

.disc-item-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--el-text-color-primary);
  line-height: 1.35;
}

.disc-copy p {
  margin: 3px 0 0;
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--el-text-color-regular);
}

.disc-copy strong {
  color: var(--el-text-color-primary);
  font-weight: 600;
}

.disc-footer-confirm {
  display: flex;
  flex-direction: column;
  gap: 12px;
  text-align: left;
}

.disc-checkbox {
  height: auto;
  align-items: flex-start;
  white-space: normal;
  line-height: 1.5;
  margin-right: 0;
  color: var(--el-text-color-primary);
}

.disc-checkbox :deep(.el-checkbox__input) {
  margin-top: 3px;
}

.disc-checkbox :deep(.el-checkbox__label) {
  white-space: normal;
  line-height: 1.5;
  font-size: 13px;
}

.disc-actions {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
}
</style>
