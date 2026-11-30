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
            开发者模式仅面向具备 HTTP / MCP 调试与安全评估能力的规则包开发者。<strong>普通日常使用者无需、也不建议开启</strong>（不影响已订阅正式规则包的正常使用）。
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
              开发者模式下的测试登录、能力试跑、MCP 工具刷新及浏览器录制，均会向目标网站或系统发起真实请求。请确保你已获得目标系统及所在组织的合法访问与自动化接入授权，严格遵守相关法律法规、内部数据安全制度与服务条款；不得将其用于越权访问、绕过安全控制或任何违规用途。
            </p>
          </div>
        </li>

        <li class="disc-item">
          <span class="disc-num" aria-hidden="true">2</span>
          <div class="disc-copy">
            <div class="disc-item-title">未签名本地规则与业务副作用</div>
            <p>
              本地规则包未经 Reef 签名与管理员审核，其逻辑正确性与安全性由编写者及使用者自行负责。试跑写操作或敏感操作可能对真实业务数据造成修改、提交或删除等<strong>不可逆影响</strong>，亦可能触发目标系统风控或导致账号锁定，建议优先在测试环境验证。
            </p>
          </div>
        </li>

        <li class="disc-item">
          <span class="disc-num" aria-hidden="true">3</span>
          <div class="disc-copy">
            <div class="disc-item-title">脱敏边界与 AI 外发风险</div>
            <p>
              开启后，本机本地规则包的请求与响应会被脱敏记录到本机开发追踪（最长保留 24 小时，关闭或到期后立即清除），并支持本机浏览器抓包快照。自动脱敏仅覆盖已知凭证、Cookie、常见鉴权头及部分衍生值，<strong>无法保证识别全部业务敏感信息、个人隐私或自定义密文</strong>。若你将开发追踪或抓包内容提供给外部 AI 模型或 Agent 协助编写规则，相应数据将离开本机；请务必在生成快照和调试前自行核查并脱敏。正式规则包不受影响，不记录请求与响应正文。
            </p>
          </div>
        </li>

        <li class="disc-item">
          <span class="disc-num" aria-hidden="true">4</span>
          <div class="disc-copy">
            <div class="disc-item-title">外部内容不可信与人工复核</div>
            <p>
              目标网页、抓包数据与上游响应均属于不可信外部输入，可能包含诱导 AI 产生异常行为的内容（提示词注入）。对于 AI 生成或修改的规则包（尤其是扩大访问域名或变更认证方式时），请务必亲自核对后再确认保存，切勿盲目放行。
            </p>
          </div>
        </li>

        <li class="disc-item">
          <span class="disc-num" aria-hidden="true">5</span>
          <div class="disc-copy">
            <div class="disc-item-title">责任承担</div>
            <p>
              点击确认开启即视为你已充分理解上述风险并具备相应权限。因开启开发者模式、导入或运行未经签名的本地规则包、对目标系统执行试跑操作，或向第三方 AI 提供调试/抓包数据所引发的一切数据泄露、业务损失、账号异常及合规责任，均由操作者本人自行承担，Hermit 项目及其维护者不承担由此产生的直接或间接责任。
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
