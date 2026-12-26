<script setup lang="ts">
import { User } from '@element-plus/icons-vue'
import { onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { errorText } from '@shared/format'
import { ApiError } from '@shared/http'
import { IconConches, IconIdentities, IconLock, IconTide } from '@shared/icons'
import SeaContours from '@shared/components/SeaContours.vue'
import HermitMark from '@shared/components/HermitMark.vue'
import { api, type LoginFailureData } from '../api'
import { consumeExpiredRedirect, setRole, signIn } from '../auth'
import { loadSiteMeta, siteMeta } from '../meta'

const route = useRoute()
const router = useRouter()
const form = reactive({ username: '', password: '' })
const loading = ref(false)
const failure = ref('')
const expired = consumeExpiredRedirect()

onMounted(() => {
  void loadSiteMeta()
})

function loginFailureText(error: unknown): string {
  if (error instanceof ApiError && error.status === 401) {
    const data = error.data && typeof error.data === 'object' ? (error.data as LoginFailureData) : null
    if (data?.locked || data?.remainingAttempts === 0) {
      return '登录失败次数过多，账号已锁定 15 分钟，请稍后再试或联系管理员重置密码'
    }
    if (typeof data?.remainingAttempts === 'number' && data.remainingAttempts > 0) {
      return `用户名或密码错误，还可以尝试 ${data.remainingAttempts} 次`
    }
    return '用户名或密码错误'
  }
  return errorText(error)
}

async function submit() {
  const username = form.username.trim()
  if (!username || !form.password) {
    failure.value = '请输入用户名和密码'
    return
  }
  loading.value = true
  failure.value = ''
  try {
    const result = await api.login(username, form.password)
    signIn(result.token, result.expiresAt, username)
    try {
      setRole((await api.me()).role)
    } catch {
      // 角色稍后由外壳页面再取
    }
    const redirect = typeof route.query.redirect === 'string' && route.query.redirect.startsWith('/') ? route.query.redirect : '/'
    await router.replace(redirect)
  } catch (error) {
    failure.value = loginFailureText(error)
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="login">
    <SeaContours />

    <div class="stage-shell">
      <section class="brand">
        <div class="brand-hero">
          <div class="mark-tile">
            <HermitMark variant="reef" :size="52" :tile="false" intro />
          </div>
          <div class="brand-title-wrap">
            <h1>Hermit <span class="accent">Reef</span></h1>
            <div class="brand-sub">管理团队的规则包、版本发布与运行情况</div>
          </div>
        </div>

        <ul class="points">
          <li>
            <span class="point-icon"><el-icon><IconConches /></el-icon></span>
            <span>
              <b>接入 MCP 与 OpenAPI</b>
              通过规则包连接现有业务系统，无需改动系统源码。
            </span>
          </li>
          <li>
            <span class="point-icon"><el-icon><IconIdentities /></el-icon></span>
            <span>
              <b>签名分发与本地凭证隔离</b>
              客户端验签后由使用者手动更新，账号密码保存在本机。
            </span>
          </li>
          <li>
            <span class="point-icon"><el-icon><IconTide /></el-icon></span>
            <span>
              <b>查看运行状态</b>
              查看调用量、耗时及告警，统计中不包含业务正文。
            </span>
          </li>
        </ul>

        <footer v-if="siteMeta.author" class="brand-foot" data-test="login-author">
          作者 · {{ siteMeta.author }}
        </footer>
      </section>

      <section class="panel">
        <div class="panel-stack">
          <el-alert
            v-if="expired"
            class="expired"
            type="warning"
            title="会话已过期"
            :closable="false"
            show-icon
          />
          <el-form class="form" label-position="top" size="large" @submit.prevent="submit">
            <h2>登录 Reef</h2>
            <p class="lead">请输入你的 Reef 账号和密码</p>
            <el-form-item label="用户名">
              <el-input v-model="form.username" :prefix-icon="User" placeholder="输入用户名" autocomplete="username" autofocus />
            </el-form-item>
            <el-form-item label="密码">
              <el-input
                v-model="form.password"
                :prefix-icon="IconLock"
                type="password"
                show-password
                placeholder="输入密码"
                autocomplete="current-password"
              />
            </el-form-item>
            <el-alert v-if="failure" :title="failure" type="error" :closable="false" show-icon class="failure" />
            <el-button type="primary" native-type="submit" :loading="loading" class="submit">登录</el-button>
          </el-form>
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped>
.login {
  position: relative;
  min-height: 100vh;
  overflow: hidden;
  color: #e6f0f2;
  display: flex;
  align-items: center;
  justify-content: center;
}

.stage-shell {
  position: relative;
  z-index: 1;
  width: 100%;
  max-width: 1080px;
  padding: 48px 44px;
  display: grid;
  grid-template-columns: minmax(0, 1.1fr) minmax(360px, 410px);
  gap: 72px;
  align-items: center;
}

.brand {
  display: flex;
  flex-direction: column;
  gap: 32px;
}

.brand-hero {
  display: flex;
  align-items: center;
  gap: 18px;
}

.mark-tile {
  width: 68px;
  height: 68px;
  border-radius: 18px;
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  background: rgba(20, 184, 166, 0.14);
  border: 1px solid rgba(94, 234, 212, 0.28);
  box-shadow: 0 12px 30px -12px rgba(20, 184, 166, 0.45);
}

.brand-title-wrap {
  min-width: 0;
}

.brand h1 {
  margin: 0;
  font-size: 40px;
  font-weight: 700;
  line-height: 1.15;
  letter-spacing: -0.025em;
  color: #f8fafc;
}

.brand h1 .accent {
  color: #85d8ff;
}

.brand-sub {
  margin-top: 6px;
  font-size: 14.5px;
  color: #bed3df;
}

.points {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 20px;
  max-width: 480px;
}

.points li {
  display: flex;
  gap: 14px;
  align-items: flex-start;
  font-size: 14px;
  line-height: 1.65;
  color: #aac4d5;
}

.point-icon {
  width: 36px;
  height: 36px;
  border-radius: 10px;
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  background: rgba(45, 212, 191, 0.08);
  border: 1px solid rgba(94, 234, 212, 0.16);
  color: #85d8ff;
  font-size: 16px;
  margin-top: 2px;
}

.points b {
  display: block;
  margin-bottom: 4px;
  color: #edf5f7;
  font-weight: 600;
  font-size: 14px;
}

.brand-foot {
  padding-top: 18px;
  max-width: 480px;
  border-top: 1px solid rgba(255, 255, 255, 0.08);
  font-size: 12.5px;
  color: rgba(204, 232, 236, 0.72);
  word-break: break-word;
}

.panel {
  display: flex;
  align-items: center;
  justify-content: center;
}

.panel-stack {
  width: 100%;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.form {
  width: 100%;
  background: var(--hm-surface);
  border: 1px solid var(--hm-border);
  border-radius: 20px;
  padding: 36px;
  box-shadow: 0 24px 80px -20px rgb(0 8 32 / 52%);
  color: var(--hm-text);
}

.form h2 {
  margin: 0;
  font-size: 25px;
  font-weight: 680;
  letter-spacing: -.02em;
}

.lead {
  margin: 6px 0 26px;
  color: var(--hm-muted);
  font-size: 14px;
}

.form :deep(.el-form-item__label) {
  color: var(--hm-text);
  font-weight: 500;
}

.failure {
  margin-bottom: 16px;
}

.submit {
  width: 100%;
  height: 44px;
  margin-top: 8px;
  border: none;
  border-radius: 10px;
  font-size: 14.5px;
  font-weight: 600;
}

@media (max-width: 960px) {
  .stage-shell {
    grid-template-columns: 1fr;
    gap: 28px;
    padding: 32px 20px 44px;
  }

  .brand {
    gap: 16px;
  }

  .brand h1 {
    font-size: 30px;
  }

  .mark-tile {
    width: 56px;
    height: 56px;
    border-radius: 15px;
  }

  .points {
    display: none;
  }

  .form {
    padding: 28px 22px 24px;
  }
}
</style>
