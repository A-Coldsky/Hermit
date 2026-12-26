<script setup lang="ts">
import { CopyDocument } from '@element-plus/icons-vue'
import { ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { colorMode, toggleColorMode } from '@shared/color-mode'
import { copyText, errorText } from '@shared/format'
import { ApiError } from '@shared/http'
import { IconLock, IconMoon, IconSun } from '@shared/icons'
import HermitMark from '@shared/components/HermitMark.vue'
import HmStatusDot from '@shared/components/HmStatusDot.vue'
import { api } from '../api'
import { markSignedIn, refreshSession, safeRedirect } from '../session'

const route = useRoute()
const router = useRouter()
const password = ref('')
const loading = ref(false)
const failure = ref('')
const forgotOpen = ref(false)

async function submit() {
  if (!password.value) {
    failure.value = '请输入控制台口令'
    return
  }
  loading.value = true
  failure.value = ''
  try {
    await api.login(password.value)
    markSignedIn()
    await router.replace(safeRedirect(route.query.redirect))
  } catch (error) {
    if (error instanceof ApiError && error.code === 'NOT_CONFIGURED') {
      await refreshSession().catch(() => undefined)
      await router.replace(safeRedirect(route.query.redirect))
      return
    }
    failure.value =
      error instanceof ApiError && error.status === 401
        ? '口令错误。连续输错 5 次会锁定 15 分钟，锁定期间即使输入正确口令也无法登录。'
        : errorText(error)
  } finally {
    loading.value = false
    password.value = ''
  }
}
</script>

<template>
  <div class="login">
    <svg class="tidal-backdrop" viewBox="0 0 1200 720" preserveAspectRatio="xMidYMid slice" aria-hidden="true">
      <path d="M-40 520 Q 260 440, 560 510 T 1240 470" />
      <path d="M-40 580 Q 320 510, 640 575 T 1240 535" />
      <path d="M-40 640 Q 280 585, 600 635 T 1240 600" />
      <path d="M760 -20 Q 920 140, 1240 120" />
      <path d="M840 -20 Q 990 110, 1240 70" />
    </svg>

    <button
      type="button"
      class="theme-btn"
      :aria-label="colorMode === 'dark' ? '切换到浅色' : '切换到深色'"
      :title="colorMode === 'dark' ? '切换到浅色' : '切换到深色'"
      @click="toggleColorMode"
    >
      <el-icon :size="15">
        <IconSun v-if="colorMode === 'dark'" />
        <IconMoon v-else />
      </el-icon>
    </button>

    <el-form class="form" label-position="top" size="large" @submit.prevent="submit">
      <div class="form-head">
        <HermitMark variant="crab" :size="52" intro class="mark" />
        <span class="loopback-pill">
          <HmStatusDot tone="ok" pulse />
          仅限本机访问
        </span>
      </div>
      <h2>Crab 本地控制台</h2>
      <p class="lead">输入控制台口令以继续</p>
      <el-form-item label="控制台口令">
        <el-input
          v-model="password"
          :prefix-icon="IconLock"
          type="password"
          show-password
          placeholder="请输入控制台口令"
          autocomplete="current-password"
          autofocus
          data-test="password"
        />
      </el-form-item>
      <el-alert v-if="failure" :title="failure" type="error" :closable="false" show-icon class="failure" data-test="failure" />
      <el-button type="primary" native-type="submit" :loading="loading" class="submit" data-test="submit">进入控制台</el-button>
      <div class="foot-row">
        <span class="local-hint">凭证仅保存于本机加密库</span>
        <button type="button" class="forgot-link" data-test="forgot-password" @click="forgotOpen = true">
          忘了口令？
        </button>
      </div>
    </el-form>

    <el-dialog v-model="forgotOpen" title="重新配置控制台口令" width="min(460px, 94vw)" append-to-body>
      <div class="forgot-body" data-test="forgot-dialog">
        <p class="forgot-lead">
          控制台口令仅以不可逆哈希保存在本机数据目录中，无法直接找回；可按以下步骤在本机重设新口令（无需旧口令）：
        </p>
        <ol class="forgot-steps">
          <li>先停止当前正在运行的 Crab 进程。</li>
          <li>
            在本机终端执行重设命令，按提示输入 8–256 位新口令覆盖原口令：
            <div class="cmd-wrap">
              <pre class="cmd">crab console password</pre>
              <el-button
                text
                size="small"
                class="cmd-copy"
                :icon="CopyDocument"
                @click="copyText('crab console password', '命令已复制')"
              >
                复制
              </el-button>
            </div>
            <div class="cmd-alt">
              独立 JAR 运行时可执行：<code>java -jar hermit-crab-*-all.jar console password</code>；无交互终端或容器环境可加 <code>--from-env VAR</code> 从环境变量读入。
            </div>
          </li>
          <li>重新启动 Crab，即可使用新口令进入控制台。</li>
        </ol>
        <p class="forgot-note">
          提示：口令不会写入 <code>config.yml</code>；若库内已有口令，仅修改环境变量 <code>HERMIT_CONSOLE_PASSWORD</code> 不会覆盖，需使用上述命令重设。
        </p>
      </div>
      <template #footer>
        <el-button type="primary" @click="forgotOpen = false">知道了</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.login {
  position: relative;
  min-height: 100vh;
  overflow: hidden;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 48px 16px;
  background:
    radial-gradient(680px 420px at 86% 10%, color-mix(in srgb, var(--hm-brand) 16%, transparent), transparent 64%),
    radial-gradient(540px 360px at 14% 90%, color-mix(in srgb, var(--hm-accent) 10%, transparent), transparent 62%),
    var(--hm-bg);
}

.tidal-backdrop {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  pointer-events: none;
  fill: none;
  stroke: var(--hm-brand);
  stroke-width: 1.4;
  opacity: 0.14;
}

.theme-btn {
  position: fixed;
  top: 18px;
  right: 18px;
  z-index: 2;
  width: 34px;
  height: 34px;
  border-radius: 10px;
  border: 1px solid var(--hm-border);
  background: var(--hm-surface);
  color: var(--hm-muted);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  box-shadow: var(--hm-shadow);
  transition: color 0.15s, border-color 0.15s, background 0.15s;
}

.theme-btn:hover {
  color: var(--hm-text);
  border-color: var(--hm-hover-border);
  background: var(--hm-surface-2);
}

.form {
  position: relative;
  z-index: 1;
  overflow: hidden;
  width: 100%;
  max-width: 408px;
  background: var(--hm-surface);
  border: 1px solid var(--hm-border);
  border-radius: 18px;
  padding: 34px 32px 26px;
  box-shadow: var(--hm-shadow-lg), var(--hm-card-highlight);
}

.form::before {
  content: '';
  position: absolute;
  inset: 0 0 auto;
  height: 3px;
  background: linear-gradient(90deg, var(--el-color-primary), var(--hm-brand));
}

.form-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 16px;
}

.mark {
  margin-bottom: 0;
}

.loopback-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 4px 10px;
  border-radius: 999px;
  font-size: 11.5px;
  font-weight: 500;
  color: var(--hm-muted);
  background: var(--hm-subtle);
  border: 1px solid var(--hm-border);
}

.form h2 {
  margin: 0;
  font-size: 22px;
  font-weight: 600;
  letter-spacing: -0.02em;
  color: var(--hm-text);
}

.lead {
  margin: 6px 0 22px;
  color: var(--hm-muted);
  font-size: 13px;
  line-height: 1.55;
}

.failure {
  margin-bottom: 16px;
}

.submit {
  width: 100%;
  height: 42px;
  margin-top: 4px;
  font-weight: 600;
}

.foot-row {
  margin-top: 16px;
  padding-top: 12px;
  border-top: 1px solid var(--hm-border);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.local-hint {
  font-size: 12px;
  color: var(--hm-muted);
}

.forgot-link {
  padding: 2px 0;
  border: none;
  background: transparent;
  color: var(--el-color-primary);
  font-size: 12.5px;
  font-weight: 500;
  cursor: pointer;
  transition: color 0.15s;
}

.forgot-link:hover {
  color: var(--el-color-primary-dark-2);
  text-decoration: underline;
}

.forgot-body {
  font-size: 13px;
  line-height: 1.7;
  color: var(--hm-text);
}

.forgot-lead {
  margin: 0 0 12px;
  color: var(--hm-muted);
}

.forgot-steps {
  margin: 0;
  padding-left: 18px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.cmd-wrap {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin: 8px 0 6px;
  padding: 8px 10px 8px 12px;
  border-radius: 8px;
  background: var(--hm-code-bg);
  border: 1px solid var(--hm-border);
}

.cmd {
  margin: 0;
  padding: 0;
  background: transparent;
  color: var(--hm-code-text);
  font-family: var(--hm-mono);
  font-size: 12.5px;
  overflow-x: auto;
  min-width: 0;
}

.cmd-copy {
  color: var(--hm-code-text);
  flex-shrink: 0;
}

.cmd-copy:hover {
  color: #fff;
  background: rgba(255, 255, 255, 0.12);
}

.cmd-alt {
  font-size: 12px;
  color: var(--hm-muted);
  line-height: 1.6;
}

.forgot-note {
  margin: 14px 0 0;
  padding: 10px 12px;
  border-radius: 8px;
  background: var(--hm-surface-2);
  border: 1px solid var(--hm-border);
  font-size: 12px;
  color: var(--hm-muted);
}
</style>
