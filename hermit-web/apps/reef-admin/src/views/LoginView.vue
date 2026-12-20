<script setup lang="ts">
import { Connection, DataLine, Lock, Stamp, User } from '@element-plus/icons-vue'
import { onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { errorText } from '@shared/format'
import { ApiError } from '@shared/http'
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
    <!-- 纯静态多层径向渐变 + 经纬网格与信号环：零高斯模糊滤镜、零背景重绘，低配机同样流畅 -->
    <div class="stage-bg" aria-hidden="true">
      <div class="stage-grid" />
      <svg class="stage-rings" viewBox="0 0 1440 900" fill="none" preserveAspectRatio="xMidYMid slice">
        <defs>
          <radialGradient id="stage-ring-stroke" cx="26%" cy="32%" r="60%">
            <stop offset="0%" stop-color="#5eead4" stop-opacity="0.34" />
            <stop offset="50%" stop-color="#38bdf8" stop-opacity="0.14" />
            <stop offset="100%" stop-color="#040d12" stop-opacity="0" />
          </radialGradient>
        </defs>
        <g stroke="url(#stage-ring-stroke)" stroke-width="1">
          <circle cx="340" cy="300" r="190" />
          <circle cx="340" cy="300" r="330" stroke-dasharray="5 9" />
          <circle cx="340" cy="300" r="490" />
          <circle cx="340" cy="300" r="670" stroke-dasharray="2 12" />
        </g>
        <path
          d="M 1080 0 Q 940 450 1120 900"
          stroke="rgba(94, 234, 212, 0.1)"
          stroke-width="1"
        />
        <g fill="#5eead4">
          <circle cx="670" cy="300" r="2.6" opacity="0.55" />
          <circle cx="830" cy="300" r="2.2" opacity="0.38" />
          <circle cx="1014" cy="450" r="2.8" opacity="0.45" />
          <circle cx="530" cy="590" r="2.2" opacity="0.35" />
        </g>
      </svg>
    </div>

    <div class="stage-shell">
      <section class="brand">
        <div class="hub-badge">
          <span class="pulse" aria-hidden="true" />
          <span>中心管理平台</span>
          <span class="sep" aria-hidden="true">·</span>
          <span class="mono">CENTRAL HUB</span>
        </div>

        <div class="brand-hero">
          <div class="mark-halo">
            <HermitMark variant="reef" :size="58" :tile="false" intro />
          </div>
          <div class="brand-title-wrap">
            <h1>Hermit <span class="accent">Reef</span></h1>
            <div class="brand-sub">让存量业务系统零改造接入 AI 与 OpenAPI</div>
          </div>
        </div>

        <!-- 能力桥接图：静态矢量连线 + 仅走 GPU 合成线程的 transform/opacity 微光点，零主线程重绘 -->
        <div class="flow-card" aria-hidden="true">
          <div class="flow-col">
            <span class="node">内网旧系统</span>
            <span class="node">多站单点登录</span>
          </div>
          <div class="flow-track">
            <svg class="flow-wires" viewBox="0 0 180 68" fill="none">
              <defs>
                <linearGradient id="wire-grad-a" x1="0" y1="0" x2="180" y2="0" gradientUnits="userSpaceOnUse">
                  <stop offset="0%" stop-color="#94a3b8" stop-opacity="0.32" />
                  <stop offset="50%" stop-color="#5eead4" stop-opacity="0.72" />
                  <stop offset="100%" stop-color="#2dd4bf" stop-opacity="0.45" />
                </linearGradient>
                <linearGradient id="wire-grad-b" x1="0" y1="0" x2="180" y2="0" gradientUnits="userSpaceOnUse">
                  <stop offset="0%" stop-color="#94a3b8" stop-opacity="0.32" />
                  <stop offset="50%" stop-color="#38bdf8" stop-opacity="0.72" />
                  <stop offset="100%" stop-color="#38bdf8" stop-opacity="0.45" />
                </linearGradient>
              </defs>
              <path stroke="url(#wire-grad-a)" stroke-width="1.5" d="M 4 17 C 52 17, 54 34, 90 34 C 126 34, 128 17, 176 17" />
              <path stroke="url(#wire-grad-b)" stroke-width="1.5" d="M 4 51 C 52 51, 54 34, 90 34 C 126 34, 128 51, 176 51" />
              <circle cx="90" cy="34" r="14" fill="rgba(13, 148, 136, 0.24)" stroke="rgba(94, 234, 212, 0.7)" stroke-width="1.2" />
              <circle cx="90" cy="34" r="5" fill="#5eead4" />
            </svg>
            <span class="beam-dot beam-dot-a" />
            <span class="beam-dot beam-dot-b" />
          </div>
          <div class="flow-col flow-col-right">
            <span class="node node-out">AI 工具 · MCP</span>
            <span class="node node-out">标准 OpenAPI</span>
          </div>
        </div>

        <ul class="points">
          <li>
            <span class="point-icon"><el-icon><Connection /></el-icon></span>
            <span>
              <b>声明式封装 MCP 与 OpenAPI</b>
              无需改动原系统源码，快速对接老旧内网与多站单点登录
            </span>
          </li>
          <li>
            <span class="point-icon"><el-icon><Stamp /></el-icon></span>
            <span>
              <b>签名分发与本地凭证隔离</b>
              版本经数字签名发布、客户端验签并由使用者手动更新，账号密码只存本地
            </span>
          </li>
          <li>
            <span class="point-icon"><el-icon><DataLine /></el-icon></span>
            <span>
              <b>轻量可观测</b>
              仅回收调用量、耗时与异常告警，不采集业务正文与敏感数据
            </span>
          </li>
        </ul>

        <footer v-if="siteMeta.author" class="brand-foot" data-test="login-author">
          <span class="foot-dot" aria-hidden="true" />作者 · {{ siteMeta.author }}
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
            <div class="form-badge">
              <HermitMark variant="reef" :size="18" :tile="false" />
              <span>Reef 中心管理端</span>
            </div>
            <h2>登录管理端</h2>
            <p class="lead">请输入你的 Reef 账号和密码</p>
            <el-form-item label="用户名">
              <el-input v-model="form.username" :prefix-icon="User" autocomplete="username" autofocus />
            </el-form-item>
            <el-form-item label="密码">
              <el-input v-model="form.password" :prefix-icon="Lock" type="password" show-password autocomplete="current-password" />
            </el-form-item>
            <el-alert v-if="failure" :title="failure" type="error" :closable="false" show-icon class="failure" />
            <el-button type="primary" native-type="submit" :loading="loading" class="submit">登录管理中心</el-button>
            <div class="form-foot">团队治理与签名发布入口 · 非本机单人控制台</div>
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
  /* 用平滑多段径向渐变替代昂贵的 filter: blur()，渲染成本接近纯色背景 */
  background:
    radial-gradient(620px 520px at 8% 6%, rgba(20, 184, 166, 0.28) 0%, rgba(20, 184, 166, 0.1) 38%, transparent 72%),
    radial-gradient(560px 500px at 88% 22%, rgba(56, 189, 248, 0.2) 0%, rgba(56, 189, 248, 0.06) 40%, transparent 72%),
    radial-gradient(520px 440px at 78% 76%, rgba(45, 212, 191, 0.14) 0%, transparent 68%),
    radial-gradient(480px 380px at 32% 96%, rgba(251, 146, 60, 0.13) 0%, transparent 68%),
    linear-gradient(145deg, #030a0f 0%, #06181f 48%, #040d16 100%);
  color: #e6f2f5;
  display: flex;
  align-items: center;
  justify-content: center;
}

.stage-bg {
  position: absolute;
  inset: 0;
  pointer-events: none;
  overflow: hidden;
  contain: strict;
}

.stage-grid {
  position: absolute;
  inset: 0;
  background-image:
    linear-gradient(rgba(94, 234, 212, 0.045) 1px, transparent 1px),
    linear-gradient(90deg, rgba(94, 234, 212, 0.045) 1px, transparent 1px);
  background-size: 48px 48px;
  mask-image: radial-gradient(ellipse 80% 75% at 48% 45%, #000 18%, transparent 82%);
}

.stage-rings {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
}

.stage-shell {
  position: relative;
  z-index: 1;
  width: 100%;
  max-width: 1240px;
  padding: 44px 56px;
  display: grid;
  grid-template-columns: minmax(0, 1.18fr) minmax(360px, 430px);
  gap: 64px;
  align-items: center;
}

.brand {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.hub-badge {
  align-self: flex-start;
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 6px 14px;
  border-radius: 999px;
  background: rgba(20, 184, 166, 0.12);
  border: 1px solid rgba(94, 234, 212, 0.34);
  color: #ccfbf1;
  font-size: 12px;
  font-weight: 500;
  letter-spacing: 0.3px;
  box-shadow:
    0 0 24px rgba(20, 184, 166, 0.2),
    inset 0 1px 0 rgba(255, 255, 255, 0.12);
}

.hub-badge .sep {
  opacity: 0.45;
}

.hub-badge .mono {
  font-family: var(--hm-mono);
  font-size: 10.5px;
  letter-spacing: 0.9px;
  color: #5eead4;
}

/* 仅用 ::after 的 transform + opacity 做呼吸扩散，100% 走 Chrome 合成线程、零重绘 */
.pulse {
  position: relative;
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #2dd4bf;
  flex-shrink: 0;
}

.pulse::after {
  content: '';
  position: absolute;
  inset: 0;
  border-radius: 50%;
  background: #2dd4bf;
  will-change: transform, opacity;
  animation: hub-pulse-ring 2.4s ease-out infinite;
}

.brand-hero {
  display: flex;
  align-items: center;
  gap: 18px;
  margin-top: 2px;
}

.mark-halo {
  width: 76px;
  height: 76px;
  border-radius: 22px;
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  background: linear-gradient(145deg, rgba(20, 184, 166, 0.24), rgba(10, 28, 34, 0.88));
  border: 1px solid rgba(94, 234, 212, 0.36);
  box-shadow:
    0 0 0 6px rgba(20, 184, 166, 0.08),
    0 16px 36px -10px rgba(20, 184, 166, 0.48),
    inset 0 1px 0 rgba(255, 255, 255, 0.22);
}

.brand-title-wrap {
  min-width: 0;
}

.brand h1 {
  margin: 0;
  font-size: 42px;
  font-weight: 800;
  line-height: 1.1;
  letter-spacing: -0.9px;
  color: #f8fafc;
}

.brand h1 .accent {
  background: linear-gradient(115deg, #5eead4 0%, #38bdf8 60%, #a5f3fc 100%);
  -webkit-background-clip: text;
  background-clip: text;
  color: transparent;
}

.brand-sub {
  margin-top: 6px;
  font-size: 14px;
  color: #8bb8be;
  letter-spacing: 0.15px;
}

.summary {
  margin: 0;
  max-width: 540px;
  font-size: 14px;
  line-height: 1.75;
  color: #adc5cb;
}

.flow-card {
  max-width: 540px;
  display: grid;
  grid-template-columns: auto 180px auto;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  padding: 12px 16px;
  border-radius: 16px;
  background: linear-gradient(135deg, rgba(12, 34, 41, 0.86), rgba(7, 19, 27, 0.9));
  border: 1px solid rgba(94, 234, 212, 0.22);
  box-shadow:
    0 12px 28px -18px rgba(0, 0, 0, 0.72),
    inset 0 1px 0 rgba(255, 255, 255, 0.08);
}

.flow-col {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.flow-col-right {
  align-items: flex-end;
}

.node {
  display: inline-flex;
  align-items: center;
  padding: 5px 11px;
  border-radius: 9px;
  font-size: 12px;
  font-weight: 500;
  color: #cbd5e1;
  background: rgba(255, 255, 255, 0.055);
  border: 1px solid rgba(148, 163, 184, 0.2);
  white-space: nowrap;
}

.node-out {
  color: #ccfbf1;
  background: rgba(20, 184, 166, 0.15);
  border-color: rgba(94, 234, 212, 0.38);
  box-shadow: 0 0 16px -4px rgba(45, 212, 191, 0.35);
}

.flow-track {
  position: relative;
  width: 180px;
  height: 68px;
  contain: strict;
}

.flow-wires {
  width: 180px;
  height: 68px;
  display: block;
}

/* 6×6 微光点沿轨道关键点做纯 transform + opacity 合成动画，彻底避免 SVG 重绘 */
.beam-dot {
  position: absolute;
  left: -3px;
  top: -3px;
  width: 6px;
  height: 6px;
  border-radius: 50%;
  pointer-events: none;
  will-change: transform, opacity;
}

.beam-dot-a {
  background: #5eead4;
  box-shadow: 0 0 8px 2px rgba(94, 234, 212, 0.75);
  animation: dot-flow-a 3.4s linear infinite;
}

.beam-dot-b {
  background: #38bdf8;
  box-shadow: 0 0 8px 2px rgba(56, 189, 248, 0.75);
  animation: dot-flow-b 3.4s linear infinite -1.7s;
}

.points {
  list-style: none;
  margin: 2px 0 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 10px;
  max-width: 540px;
}

.points li {
  display: flex;
  gap: 14px;
  align-items: flex-start;
  padding: 12px 15px;
  border-radius: 14px;
  /* 不使用 backdrop-filter，用高质感深色半透渐变，避免低配机逐帧模糊采样 */
  background: linear-gradient(135deg, rgba(16, 40, 48, 0.72), rgba(9, 22, 30, 0.78));
  border: 1px solid rgba(148, 224, 214, 0.14);
  box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.06);
  font-size: 13px;
  line-height: 1.6;
  color: #9cb6bd;
  transition: transform 0.18s var(--hm-ease), border-color 0.18s var(--hm-ease);
}

.points li:hover {
  transform: translateY(-2px);
  border-color: rgba(94, 234, 212, 0.36);
}

.point-icon {
  width: 34px;
  height: 34px;
  border-radius: 10px;
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  background: linear-gradient(145deg, rgba(45, 212, 191, 0.2), rgba(56, 189, 248, 0.12));
  border: 1px solid rgba(94, 234, 212, 0.28);
  color: #5eead4;
  font-size: 17px;
  margin-top: 1px;
}

.points b {
  display: block;
  margin-bottom: 2px;
  color: #f0fdfa;
  font-weight: 600;
  font-size: 13.5px;
}

.brand-foot {
  margin-top: 4px;
  padding-top: 14px;
  max-width: 540px;
  border-top: 1px solid rgba(148, 224, 214, 0.14);
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 12.5px;
  color: rgba(204, 251, 241, 0.85);
  letter-spacing: 0.25px;
  word-break: break-word;
}

.foot-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  flex-shrink: 0;
  background: linear-gradient(135deg, #2dd4bf, #38bdf8);
  box-shadow: 0 0 8px rgba(45, 212, 191, 0.7);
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

/* 深色曜石页内告警条统一深色语义底，避免浅色系统下发白刺眼 */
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
  /* 高对比曜石渐变卡面，去掉 backdrop-filter 保证打字与交互零卡顿 */
  background: linear-gradient(160deg, rgba(13, 30, 38, 0.94), rgba(7, 17, 25, 0.97));
  border: 1px solid rgba(94, 234, 212, 0.26);
  border-radius: 22px;
  padding: 36px 32px 28px;
  box-shadow:
    0 24px 54px -20px rgba(0, 0, 0, 0.72),
    0 0 0 1px rgba(255, 255, 255, 0.05) inset,
    0 0 36px -16px rgba(45, 212, 191, 0.34);

  /* 深色卡内显式覆盖 Element Plus 表单与输入框变量，确保浅/暗系统主题下观感一致且高对比 */
  --el-text-color-regular: #d9eaee;
  --el-text-color-primary: #f8fafc;
  --el-text-color-placeholder: #6e8c95;
  --el-fill-color-blank: rgba(255, 255, 255, 0.045);
  --el-border-color: rgba(148, 224, 214, 0.22);
  --el-border-color-hover: rgba(94, 234, 212, 0.48);
  --el-color-primary: #2dd4bf;
}

.form::before {
  content: '';
  position: absolute;
  inset: 0 0 auto 0;
  height: 2px;
  background: linear-gradient(90deg, transparent 5%, #2dd4bf 38%, #38bdf8 66%, transparent 95%);
}

.form-badge {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 5px 11px 5px 8px;
  margin-bottom: 16px;
  border-radius: 999px;
  background: rgba(20, 184, 166, 0.14);
  border: 1px solid rgba(94, 234, 212, 0.3);
  color: #99f6e4;
  font-size: 12px;
  font-weight: 600;
}

.form h2 {
  margin: 0;
  font-size: 24px;
  font-weight: 700;
  letter-spacing: -0.3px;
  color: #f8fafc;
}

.lead {
  margin: 6px 0 24px;
  color: #8fb1b9;
  font-size: 13px;
}

.form :deep(.el-form-item__label) {
  color: #c5dce1;
  font-weight: 500;
}

.form :deep(.el-input__wrapper) {
  background-color: rgba(255, 255, 255, 0.045);
  box-shadow: 0 0 0 1px rgba(148, 224, 214, 0.2) inset;
  border-radius: 11px;
  transition: box-shadow 0.16s var(--hm-ease), background-color 0.16s var(--hm-ease);
}

.form :deep(.el-input__wrapper:hover) {
  box-shadow: 0 0 0 1px rgba(94, 234, 212, 0.45) inset;
}

.form :deep(.el-input__wrapper.is-focus) {
  background-color: rgba(20, 184, 166, 0.08);
  box-shadow:
    0 0 0 1px #2dd4bf inset,
    0 0 0 3px rgba(45, 212, 191, 0.22);
}

.form :deep(.el-input__inner) {
  color: #f8fafc;
}

.form :deep(.el-input__prefix-inner),
.form :deep(.el-input__suffix-inner) {
  color: #7da5ae;
}

.failure {
  margin-bottom: 16px;
}

.submit {
  width: 100%;
  height: 44px;
  margin-top: 8px;
  border: none;
  border-radius: 11px;
  font-size: 14.5px;
  font-weight: 600;
  letter-spacing: 0.8px;
  --el-button-text-color: #ffffff;
  --el-button-hover-text-color: #ffffff;
  --el-button-active-text-color: #ffffff;
  --el-button-disabled-text-color: rgba(255, 255, 255, 0.72);
  color: #ffffff;
  background: linear-gradient(125deg, #0f766e 0%, #0d9488 52%, #0284c7 100%);
  box-shadow:
    0 10px 24px -10px rgba(20, 184, 166, 0.6),
    inset 0 1px 0 rgba(255, 255, 255, 0.22);
  transition: transform 0.15s var(--hm-ease), opacity 0.15s var(--hm-ease);
}

.submit:hover {
  transform: translateY(-1px);
  opacity: 0.94;
}

.form-foot {
  margin-top: 18px;
  padding-top: 14px;
  border-top: 1px solid rgba(148, 224, 214, 0.12);
  text-align: center;
  font-size: 12px;
  color: #7799a2;
}

@keyframes hub-pulse-ring {
  0% {
    transform: scale(1);
    opacity: 0.7;
  }
  75% {
    transform: scale(2.8);
    opacity: 0;
  }
  100% {
    transform: scale(2.8);
    opacity: 0;
  }
}

@keyframes dot-flow-a {
  0% {
    transform: translate3d(4px, 17px, 0);
    opacity: 0;
  }
  10% {
    transform: translate3d(22px, 17.5px, 0);
    opacity: 1;
  }
  30% {
    transform: translate3d(54px, 24px, 0);
    opacity: 1;
  }
  50% {
    transform: translate3d(90px, 34px, 0);
    opacity: 1;
  }
  70% {
    transform: translate3d(126px, 24px, 0);
    opacity: 1;
  }
  90% {
    transform: translate3d(158px, 17.5px, 0);
    opacity: 1;
  }
  100% {
    transform: translate3d(176px, 17px, 0);
    opacity: 0;
  }
}

@keyframes dot-flow-b {
  0% {
    transform: translate3d(4px, 51px, 0);
    opacity: 0;
  }
  10% {
    transform: translate3d(22px, 50.5px, 0);
    opacity: 1;
  }
  30% {
    transform: translate3d(54px, 44px, 0);
    opacity: 1;
  }
  50% {
    transform: translate3d(90px, 34px, 0);
    opacity: 1;
  }
  70% {
    transform: translate3d(126px, 44px, 0);
    opacity: 1;
  }
  90% {
    transform: translate3d(158px, 50.5px, 0);
    opacity: 1;
  }
  100% {
    transform: translate3d(176px, 51px, 0);
    opacity: 0;
  }
}

@media (prefers-reduced-motion: reduce) {
  .pulse::after,
  .beam-dot {
    animation: none;
    opacity: 0;
  }

  .points li,
  .submit {
    transition: none;
  }
}

@media (max-width: 1120px) {
  .stage-shell {
    gap: 36px;
    padding: 36px 32px;
  }

  .flow-card {
    grid-template-columns: auto minmax(90px, 1fr) auto;
  }

  .flow-track,
  .flow-wires {
    width: 100%;
    max-width: 160px;
  }
}

@media (max-width: 960px) {
  .stage-shell {
    grid-template-columns: 1fr;
    gap: 28px;
    padding: 32px 20px 44px;
  }

  .brand h1 {
    font-size: 32px;
  }

  .mark-halo {
    width: 62px;
    height: 62px;
    border-radius: 17px;
  }

  .flow-card,
  .points {
    display: none;
  }

  .form {
    padding: 28px 22px 24px;
  }
}
</style>
