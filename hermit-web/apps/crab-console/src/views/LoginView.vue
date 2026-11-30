<script setup lang="ts">
import { Lock } from '@element-plus/icons-vue'
import { ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { errorText } from '@shared/format'
import { ApiError } from '@shared/http'
import HermitMark from '@shared/components/HermitMark.vue'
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
        ? '口令错误。连续输错 5 次会锁定 15 分钟，锁定期间正确的口令也进不去。'
        : errorText(error)
  } finally {
    loading.value = false
    password.value = ''
  }
}
</script>

<template>
  <div class="login">
    <el-form class="form" label-position="top" size="large" @submit.prevent="submit">
      <HermitMark variant="crab" :size="52" intro class="mark" />
      <h2>Crab 本地控制台</h2>
      <p class="lead">这台 Crab 设置了控制台口令，输入后才能继续</p>
      <el-form-item label="控制台口令">
        <el-input
          v-model="password"
          :prefix-icon="Lock"
          type="password"
          show-password
          autocomplete="current-password"
          autofocus
          data-test="password"
        />
      </el-form-item>
      <el-alert v-if="failure" :title="failure" type="error" :closable="false" show-icon class="failure" data-test="failure" />
      <el-button type="primary" native-type="submit" :loading="loading" class="submit" data-test="submit">进入控制台</el-button>
      <div class="foot-row">
        <button type="button" class="forgot-link" data-test="forgot-password" @click="forgotOpen = true">
          忘了口令？
        </button>
      </div>
    </el-form>

    <el-dialog v-model="forgotOpen" title="重新配置控制台口令" width="460px" append-to-body>
      <div class="forgot-body" data-test="forgot-dialog">
        <p class="forgot-lead">
          控制台口令仅以不可逆哈希保存在本机数据目录中，无法直接找回；可按以下步骤在本机重设新口令（无需旧口令）：
        </p>
        <ol class="forgot-steps">
          <li>先停止当前正在运行的 Crab 进程。</li>
          <li>
            在本机终端执行重设命令，按提示输入 8–256 位新口令覆盖原口令：
            <pre class="cmd">crab console password</pre>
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
  min-height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 48px 16px;
  background:
    radial-gradient(circle at 100% 0%, rgba(15, 118, 110, 0.06), transparent 40%),
    var(--hm-bg);
}

.form {
  width: 100%;
  max-width: 380px;
  background: var(--hm-surface);
  border: 1px solid var(--hm-border);
  border-radius: 18px;
  padding: 36px 32px 26px;
  box-shadow: var(--hm-shadow-lg);
}

.mark {
  margin-bottom: 16px;
}

.form h2 {
  margin: 0;
  font-size: 22px;
}

.lead {
  margin: 6px 0 24px;
  color: var(--hm-muted);
  font-size: 13px;
}

.failure {
  margin-bottom: 16px;
}

.submit {
  width: 100%;
  height: 40px;
  margin-top: 4px;
}

.foot-row {
  margin-top: 14px;
  display: flex;
  justify-content: flex-end;
}

.forgot-link {
  padding: 2px 0;
  border: none;
  background: transparent;
  color: #2563eb;
  font-size: 12.5px;
  cursor: pointer;
  transition: color 0.15s;
}

.forgot-link:hover {
  color: #1d4ed8;
  text-decoration: underline;
}

:global(html.dark) .forgot-link {
  color: #60a5fa;
}

:global(html.dark) .forgot-link:hover {
  color: #93c5fd;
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

.cmd {
  margin: 8px 0 6px;
  padding: 9px 12px;
  border-radius: 8px;
  background: var(--hm-code-bg);
  color: var(--hm-code-text);
  font-family: var(--hm-mono);
  font-size: 12.5px;
  overflow-x: auto;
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
