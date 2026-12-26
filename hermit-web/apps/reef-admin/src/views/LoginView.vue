<script setup lang="ts">
import { User } from '@element-plus/icons-vue'
import { onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { errorText } from '@shared/format'
import { ApiError } from '@shared/http'
import { IconConches, IconIdentities, IconLock, IconTide } from '@shared/icons'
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
    <svg class="tidal-backdrop" viewBox="0 0 1280 760" preserveAspectRatio="xMidYMid slice" aria-hidden="true">
      <path d="M-40 560 Q 280 470, 620 550 T 1320 500" />
      <path d="M-40 620 Q 340 540, 680 615 T 1320 570" />
      <path d="M-40 680 Q 300 615, 640 675 T 1320 635" />
      <path d="M-40 160 Q 220 70, 500 130" />
      <path d="M840 -20 Q 1020 150, 1320 120" />
    </svg>

    <div class="stage-shell">
      <section class="brand">
        <div class="brand-hero">
          <div class="mark-tile">
            <HermitMark variant="reef" :size="52" :tile="false" intro />
          </div>
          <div class="brand-title-wrap">
            <h1>Hermit <span class="accent">Reef</span></h1>
            <div class="brand-sub">存量业务系统零改造接入 AI 与 OpenAPI</div>
          </div>
        </div>

        <ul class="points">
          <li>
            <span class="point-icon"><el-icon><IconConches /></el-icon></span>
            <span>
              <b>声明式封装 MCP 与 OpenAPI</b>
              无需改动原系统源码，快速对接存量内网系统与单点登录
            </span>
          </li>
          <li>
            <span class="point-icon"><el-icon><IconIdentities /></el-icon></span>
            <span>
              <b>签名分发与本地凭证隔离</b>
              版本经数字签名发布、客户端验签并由使用者手动更新，账号密码只存本地
            </span>
          </li>
          <li>
            <span class="point-icon"><el-icon><IconTide /></el-icon></span>
            <span>
              <b>轻量可观测</b>
              仅回收调用量、耗时与异常告警，不采集业务正文与敏感数据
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
            <h2>登录</h2>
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
  background:
    radial-gradient(760px 480px at 14% 12%, rgba(45, 212, 191, 0.16), transparent 68%),
    radial-gradient(620px 440px at 88% 86%, rgba(14, 116, 144, 0.16), transparent 70%),
    linear-gradient(155deg, #061014 0%, #0a181e 52%, #071116 100%);
  color: #e6f0f2;
  display: flex;
  align-items: center;
  justify-content: center;
}

.tidal-backdrop {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  pointer-events: none;
  fill: none;
  stroke: #2dd4bf;
  stroke-width: 1.4;
  opacity: 0.12;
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
  font-size: 36px;
  font-weight: 700;
  line-height: 1.15;
  letter-spacing: -0.025em;
  color: #f8fafc;
}

.brand h1 .accent {
  color: #5eead4;
}

.brand-sub {
  margin-top: 6px;
  font-size: 14.5px;
  color: #93b3ba;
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
  font-size: 13.5px;
  line-height: 1.65;
  color: #8faab2;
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
  color: #5eead4;
  font-size: 16px;
  margin-top: 2px;
}

.points b {
  display: block;
  margin-bottom: 2px;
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

.panel-stack :deep(.el-alert--warning.is-light) {
  background: rgba(245, 158, 11, 0.14);
  border-color: rgba(245, 158, 11, 0.35);
  color: #fde68a;
}

.panel-stack :deep(.el-alert--error.is-light) {
  background: rgba(239, 68, 68, 0.15);
  border-color: rgba(248, 113, 113, 0.38);
  color: #fecaca;
}

.form {
  position: relative;
  overflow: hidden;
  width: 100%;
  background: #101b20;
  border: 1px solid rgba(255, 255, 255, 0.1);
  border-radius: 18px;
  padding: 34px 32px 30px;
  box-shadow: 0 24px 56px -20px rgba(0, 0, 0, 0.7), inset 0 1px 0 rgba(255, 255, 255, 0.06);

  --el-text-color-regular: #d9eaee;
  --el-text-color-primary: #f8fafc;
  --el-text-color-placeholder: #6b8790;
  --el-fill-color-blank: rgba(255, 255, 255, 0.04);
  --el-border-color: rgba(255, 255, 255, 0.14);
  --el-border-color-hover: rgba(94, 234, 212, 0.42);
  --el-color-primary: #14b8a6;
}

.form::before {
  content: '';
  position: absolute;
  inset: 0 0 auto;
  height: 3px;
  background: linear-gradient(90deg, #0d9488, #2dd4bf);
}

.form h2 {
  margin: 0;
  font-size: 22px;
  font-weight: 600;
  letter-spacing: -0.02em;
  color: #f8fafc;
}

.lead {
  margin: 6px 0 24px;
  color: #8ba8b0;
  font-size: 13.5px;
}

.form :deep(.el-form-item__label) {
  color: #c2d8de;
  font-weight: 500;
}

.form :deep(.el-input__wrapper) {
  background-color: rgba(255, 255, 255, 0.04);
  box-shadow: 0 0 0 1px rgba(255, 255, 255, 0.14) inset;
  border-radius: 10px;
  transition: box-shadow 0.15s var(--hm-ease), background-color 0.15s var(--hm-ease);
}

.form :deep(.el-input__wrapper:hover) {
  box-shadow: 0 0 0 1px rgba(94, 234, 212, 0.36) inset;
}

.form :deep(.el-input__wrapper.is-focus) {
  background-color: rgba(20, 184, 166, 0.07);
  box-shadow:
    0 0 0 1px #2dd4bf inset,
    0 0 0 3px rgba(45, 212, 191, 0.2);
}

.form :deep(.el-input__inner) {
  color: #f8fafc;
}

.form :deep(.el-input__prefix-inner),
.form :deep(.el-input__suffix-inner) {
  color: #7999a2;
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
  --el-button-text-color: #ffffff;
  --el-button-bg-color: #0f766e;
  --el-button-hover-text-color: #ffffff;
  --el-button-hover-bg-color: #118a80;
  --el-button-active-text-color: #ffffff;
  --el-button-active-bg-color: #0d665f;
  --el-button-disabled-text-color: rgba(255, 255, 255, 0.72);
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
