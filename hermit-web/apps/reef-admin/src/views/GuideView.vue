<script setup lang="ts">
import {
  ArrowRight,
  Box,
  Checked,
  CircleCheck,
  CopyDocument,
  Download,
  Key,
  Lock,
  MagicStick,
  Setting,
  Tickets,
  Warning,
  ZoomIn,
} from '@element-plus/icons-vue'
import { computed, onMounted, ref } from 'vue'
import MascotCrab from '@shared/components/MascotCrab.vue'
import MascotReef from '@shared/components/MascotReef.vue'
import MascotShell from '@shared/components/MascotShell.vue'
import PageHeader from '@shared/components/PageHeader.vue'
import { copyText } from '@shared/format'
import { api } from '../api'
import { isAdmin } from '../auth'

import shotDashboard from '../assets/guide/reef_dashboard_notice.webp'
import shotDownload from '../assets/guide/reef_crab_download.webp'
import shotTokenBootstrap from '../assets/guide/reef_token_bootstrap.webp'
import shotApproval from '../assets/guide/reef_rule_approval.webp'
import shotCrabReef from '../assets/guide/crab_reef_connect.webp'
import shotCrabConches from '../assets/guide/crab_conch_account.webp'
import shotCrabApiKeyCreate from '../assets/guide/crab_apikey_create.webp'
import shotCrabApiKeys from '../assets/guide/crab_apikey_mcp.webp'
import shotCrabRecorder from '../assets/guide/crab_browser_recorder.webp'

type TabKey = 'quickstart' | 'subscribe' | 'authoring' | 'intranet'
type AgentClientKey = 'claude' | 'opencode' | 'cursor' | 'codex' | 'curl'

const activeTab = ref<TabKey>('quickstart')
const activeClient = ref<AgentClientKey>('claude')

const allScreenshots = [
  shotDownload,
  shotTokenBootstrap,
  shotCrabReef,
  shotCrabConches,
  shotCrabApiKeyCreate,
  shotCrabApiKeys,
  shotDashboard,
  shotApproval,
  shotCrabRecorder,
]

const tabs: { key: TabKey; badge: string; title: string; subtitle: string }[] = [
  {
    key: 'quickstart',
    badge: '必读 · 6 步通关',
    title: '新手手把手操作手册',
    subtitle: '下载 Crab → Reef 建令牌 → 启动连 Reef → 订阅配账号 → 建 API Key → 接入 Agent',
  },
  {
    key: 'subscribe',
    badge: '速查',
    title: 'Key 权限搭配与多客户端速查',
    subtitle: '日常/写操作/开发三种 Key 方案、在线改权限与缓存友好实践',
  },
  {
    key: 'authoring',
    badge: '进阶',
    title: '编写本地规则与审批发布',
    subtitle: '浏览器录制（支持按字段放行脱敏）→ 本地调试 → 提交 Reef 审批签发',
  },
  {
    key: 'intranet',
    badge: '内网',
    title: '企业内网进阶场景速查',
    subtitle: 'SSO 跳转、自签证书、多包共享身份/授权器与会话失效识别',
  },
]

const handbookSteps = [
  { id: 'handbook-step-1', num: '1', short: 'Reef 下载 Crab' },
  { id: 'handbook-step-2', num: '2', short: 'Reef 生成令牌' },
  { id: 'handbook-step-3', num: '3', short: '启动并连接 Reef' },
  { id: 'handbook-step-4', num: '4', short: '订阅并配业务账号' },
  { id: 'handbook-step-5', num: '5', short: 'Crab 创建 API Key' },
  { id: 'handbook-step-6', num: '6', short: '接入 Agent 并验收' },
]

function jumpToStep(id: string) {
  document.getElementById(id)?.scrollIntoView({ behavior: 'smooth', block: 'start' })
}

/** 和「下载 Crab」页给出的文件名保持一致；取不到时用通配写法，并提示换成实际文件名。 */
const jarFileName = ref<string | null>(null)
const jarName = computed(() => jarFileName.value || 'hermit-crab-*-all.jar')
const startCmdUnix = computed(() => `java -jar ${jarName.value} serve`)
const startCmdWin = computed(() => `java -jar .\\${jarName.value} serve`)
const crabConsoleUrl = 'http://127.0.0.1:7777/console/'

onMounted(async () => {
  try {
    jarFileName.value = (await api.crabDownloadInfo())?.fileName || null
  } catch {
    jarFileName.value = null
  }
})

const claudeCliSnippet = `claude mcp add --transport http hermit http://127.0.0.1:7777/mcp \\
  --header "Authorization: Bearer hk_替换为第5步创建的API_Key"`

const claudeJsonSnippet = `{
  "mcpServers": {
    "hermit": {
      "type": "http",
      "url": "http://127.0.0.1:7777/mcp",
      "headers": {
        "Authorization": "Bearer hk_替换为第5步创建的API_Key"
      }
    }
  }
}`

const opencodeSnippet = `{
  "mcp": {
    "servers": {
      "hermit": {
        "type": "remote",
        "url": "http://127.0.0.1:7777/mcp",
        "headers": {
          "Authorization": "Bearer hk_替换为第5步创建的API_Key"
        },
        "oauth": false
      }
    }
  }
}`

const cursorSnippet = `{
  "mcpServers": {
    "hermit": {
      "url": "http://127.0.0.1:7777/mcp",
      "headers": {
        "Authorization": "Bearer hk_替换为第5步创建的API_Key"
      }
    }
  }
}`

const codexSnippet = `[mcp_servers.hermit]
url = "http://127.0.0.1:7777/mcp"

[mcp_servers.hermit.http_headers]
Authorization = "Bearer hk_替换为第5步创建的API_Key"`

const curlSnippet = `curl "http://127.0.0.1:7777/api/demo_oa/list_todo?page=1" \\
  -H "Authorization: Bearer hk_替换为第5步创建的API_Key"`

const agentClients: {
  key: AgentClientKey
  label: string
  pathHint: string
  codeTitle: string
  code: string
  altTitle?: string
  altCode?: string
  tip: string
}[] = [
  {
    key: 'claude',
    label: 'Claude Code',
    pathHint: '推荐直接运行命令行，或手动写入 ~/.claude.json / 项目 .mcp.json',
    codeTitle: '方式一：命令行一键添加（推荐）',
    code: claudeCliSnippet,
    altTitle: '方式二：手写 JSON（务必保留 "type": "http"）',
    altCode: claudeJsonSnippet,
    tip: '写完后在 Claude Code 中执行 /mcp 确认 hermit 显示为 connected。',
  },
  {
    key: 'opencode',
    label: 'OpenCode',
    pathHint: '配置文件：opencode.json 或 opencode.jsonc',
    codeTitle: 'OpenCode 配置（注意外层不是 mcpServers，且必须写 "oauth": false）',
    code: opencodeSnippet,
    tip: 'OpenCode v2 写在 mcp.servers.hermit，OpenCode v1 写在 mcp.hermit；必须写 "type": "remote" 和 "oauth": false 关闭 OAuth 探测。若之前触发过 OAuth 报错，先运行 opencode mcp logout hermit 清缓存。',
  },
  {
    key: 'cursor',
    label: 'Cursor',
    pathHint: '配置文件：~/.cursor/mcp.json 或项目 .cursor/mcp.json',
    codeTitle: 'Cursor mcp.json 配置',
    code: cursorSnippet,
    tip: '只需填写 url 与 headers（不要手动填 "type": "streamable-http"），保存后在 Cursor MCP 设置页点刷新。',
  },
  {
    key: 'codex',
    label: 'Codex CLI',
    pathHint: '配置文件：~/.codex/config.toml',
    codeTitle: 'Codex CLI TOML 配置（[mcp_servers.hermit]）',
    code: codexSnippet,
    tip: '也可使用 bearer_token_env_var 从环境变量读取 Key，避免明文落盘。',
  },
  {
    key: 'curl',
    label: 'HTTP / 脚本',
    pathHint: '所有能力和参数定义可访问 http://127.0.0.1:7777/openapi.json 查看',
    codeTitle: 'curl 直接调用示例（bash）',
    code: curlSnippet,
    tip: '适合定时脚本、CI 或非 MCP 程序调用；多账号规则包可通过请求头 -H "X-Hermit-Account: 账号名" 指定账号。',
  },
]

const verifyPrompt = '帮我看看 Hermit 里有哪些已接入的系统？'

const sampleRuleYaml = `conch: demo_oa
version: 1.0.0
driver: http
min_crab_version: 1.18.0
base_url: "http://oa.example.internal"
title: 协同办公 OA（示例）
description: 查询当前账号的待办审批列表。
owner: 平台团队
tags: [OA, 审批]

credentials:
  username: { type: text, label: OA 账号, required: true, description: 内网登录用户名 }
  password: { type: secret, label: 登录密码, required: true, description: 仅保存在本机 Crab 加密库 }

auth:
  steps:
    - request:
        method: POST
        path: /api/login
        json:
          username: "{{credential.username}}"
          password: "{{credential.password}}"
    - assert: { cookie_exists: OA_SESSION }
  alive_check:
    request: { method: GET, path: /home }
    expect_not_redirect: /login

actions:
  list_todo:
    title: 查询待办审批
    description: 获取当前账号待处理的审批单。
    input:
      page: { type: integer, default: 1, minimum: 1, description: 页码 }
    steps:
      - request:
          method: GET
          path: /api/todos
          query: { page: "{{input.page}}" }
      - extract:
          items: { jsonpath: "$.items" }
    output:
      items: { type: array, description: 待办列表, value: "{{items}}" }
    examples:
      - input: { page: 1 }
        output: { items: [{ id: "OA-1024", title: "示例报销单审批" }] }
    notes: 只读接口，不会修改业务数据。
    related: []
    idempotent: true
    mcp: { read_only: true }`

const submissionLabel = computed(() => (isAdmin.value ? '前往规则审批' : '前往规则提交'))
</script>

<template>
  <div>
    <PageHeader
      title="使用教程 · 新手操作手册"
      description="按顺序照着做完 6 步：在 Reef 下载 Crab 并生成接入令牌 → 本机启动 Crab 连接 Reef → 订阅配账号 → 在 Crab 创建 API Key → 接入 AI / Agent"
    >
      <el-button :icon="Download" @click="$router.push('/crab')">1. 下载 Crab</el-button>
      <el-button :icon="Tickets" @click="$router.push('/tokens')">2. 我的令牌</el-button>
      <el-button type="primary" :icon="Checked" @click="$router.push('/submissions')">{{ submissionLabel }}</el-button>
    </PageHeader>

    <!-- 场景切换卡片 -->
    <div class="scenario-nav" role="tablist" data-test="guide-tabs">
      <button
        v-for="tab in tabs"
        :key="tab.key"
        type="button"
        role="tab"
        :aria-selected="activeTab === tab.key"
        class="scenario-btn"
        :class="{ active: activeTab === tab.key }"
        :data-test="`guide-tab-${tab.key}`"
        @click="activeTab = tab.key"
      >
        <span class="scenario-badge">{{ tab.badge }}</span>
        <strong>{{ tab.title }}</strong>
        <span class="scenario-sub">{{ tab.subtitle }}</span>
      </button>
    </div>

    <!-- 场景 1：完整 6 步新手手把手操作手册 -->
    <section v-show="activeTab === 'quickstart'" class="guide-section" data-test="guide-panel-quickstart">
      <!-- 开始前先看懂：架构 + 两把 Key 区别 + 6 步快速跳转 -->
      <div class="hm-card">
        <div class="hm-card-title">
          <span>开始前 30 秒：分清整个流程里的「两把钥匙」</span>
          <el-tag type="success" effect="plain">账号密码永不出本机</el-tag>
        </div>
        <p class="lead">
          Hermit 由团队共用的中心站 <strong>Reef</strong> 与运行在你自己电脑上的轻量客户端 <strong>Crab</strong> 组成（无需 Docker，有 JDK 17 就能跑）。
          新手第一次配置只需记住<strong>全流程共有两把不同的钥匙</strong>，按下面顺序配就不会混：
        </p>

        <div class="two-keys-grid" data-test="guide-two-keys">
          <div class="key-card key-reef">
            <div class="key-card-head">
              <span class="key-pill reef">钥匙 ① · 第 2–3 步使用</span>
              <strong>Reef 接入令牌（初始化 JSON）</strong>
            </div>
            <ul class="key-meta">
              <li><span>在哪里生成：</span>Reef 左侧 <strong>「我的令牌」</strong>（前缀 <code class="mono">hat_</code>）</li>
              <li><span>填到哪里去：</span>本机 Crab <strong>「连接 Reef」</strong>（整份 JSON 导入）</li>
              <li><span>起什么作用：</span>让本机 Crab 连上 Reef、信任签名公钥、拉取规则包目录</li>
            </ul>
          </div>
          <div class="key-card key-crab">
            <div class="key-card-head">
              <span class="key-pill crab">钥匙 ② · 第 5–6 步使用</span>
              <strong>Crab API Key</strong>
            </div>
            <ul class="key-meta">
              <li><span>在哪里创建：</span>本机 Crab 左侧 <strong>「API Key」</strong>（前缀 <code class="mono">hk_</code>）</li>
              <li><span>填到哪里去：</span>AI 客户端 / Agent（Claude Code、Cursor、OpenCode 等）</li>
              <li><span>起什么作用：</span>授权 AI 通过 MCP / HTTP 调用本机能力，且接触不到真实密码</li>
            </ul>
          </div>
        </div>

        <nav class="step-roadmap" aria-label="新手 6 步操作导航" data-test="guide-roadmap">
          <button
            v-for="s in handbookSteps"
            :key="s.id"
            type="button"
            class="roadmap-pill"
            @click="jumpToStep(s.id)"
          >
            <span class="roadmap-num">{{ s.num }}</span>
            <span>{{ s.short }}</span>
          </button>
        </nav>

        <div class="diagram-wrap" aria-label="Reef 与 Crab 分工架构图">
          <svg viewBox="0 0 920 210" class="diagram-svg" role="img">
            <defs>
              <marker id="arrow-teal" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
                <path d="M 0 1 L 10 5 L 0 9 z" fill="var(--el-color-primary)" />
              </marker>
              <marker id="arrow-muted" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
                <path d="M 0 1 L 10 5 L 0 9 z" fill="var(--hm-muted)" />
              </marker>
            </defs>
            <!-- Reef -->
            <rect x="16" y="34" width="236" height="142" rx="14" class="svg-box svg-box-primary" />
            <g transform="translate(212 40) scale(0.46)"><MascotReef :bubbles="false" /></g>
            <text x="34" y="66" class="svg-title">Reef 管理端（团队共用）</text>
            <text x="34" y="92" class="svg-desc">· 提供 Crab JAR 下载</text>
            <text x="34" y="114" class="svg-desc">· 签发 Reef 接入令牌（JSON）</text>
            <text x="34" y="136" class="svg-desc">· 分发 Ed25519 签名规则包</text>
            <text x="34" y="158" class="svg-desc">· 汇总脱敏调用统计（Tide）</text>

            <!-- Arrow Reef -> Crab -->
            <line x1="252" y1="88" x2="342" y2="88" stroke="var(--el-color-primary)" stroke-width="2" marker-end="url(#arrow-teal)" />
            <text x="297" y="78" text-anchor="middle" class="svg-edge">初始化 JSON</text>
            <line x1="342" y1="126" x2="252" y2="126" stroke="var(--hm-muted)" stroke-width="1.6" stroke-dasharray="5 4" marker-end="url(#arrow-muted)" />
            <text x="297" y="144" text-anchor="middle" class="svg-edge-muted">同步 / 上报</text>

            <!-- Crab -->
            <rect x="346" y="24" width="260" height="162" rx="14" class="svg-box svg-box-accent" />
            <g transform="translate(566 30) scale(0.46)">
              <MascotShell />
              <MascotCrab />
            </g>
            <text x="364" y="56" class="svg-title">本机 Crab（JDK 17 单 JAR）</text>
            <text x="364" y="82" class="svg-desc">· 监听 127.0.0.1:7777（仅本机）</text>
            <text x="364" y="104" class="svg-desc">· 本地加密存业务账号与 Cookie</text>
            <text x="364" y="126" class="svg-desc">· 签发受限 API Key（hk_...）</text>
            <text x="364" y="148" class="svg-desc">· 暴露 /mcp 与 /api 给 Agent</text>
            <rect x="364" y="158" width="166" height="20" rx="10" class="svg-pill" />
            <text x="447" y="172" text-anchor="middle" class="svg-pill-text">业务密码永不上传 Reef</text>

            <!-- Arrow Crab -> Agent / Legacy OA -->
            <line x1="606" y1="105" x2="690" y2="105" stroke="var(--el-color-primary)" stroke-width="2" marker-end="url(#arrow-teal)" />
            <text x="648" y="95" text-anchor="middle" class="svg-edge">Bearer hk_</text>
            <text x="648" y="123" text-anchor="middle" class="svg-edge-muted">MCP / HTTP</text>

            <!-- Agent & OA -->
            <rect x="694" y="42" width="210" height="126" rx="14" class="svg-box" />
            <text x="712" y="74" class="svg-title">AI Agent &amp; 内网系统</text>
            <text x="712" y="100" class="svg-desc">· Claude / OpenCode / Cursor</text>
            <text x="712" y="122" class="svg-desc">· 只拿 hk_ Key 调用能力</text>
            <text x="712" y="144" class="svg-desc">· Crab 自动登录内网 OA/ERP</text>
          </svg>
        </div>
      </div>

      <div class="steps-stack">
        <!-- 步骤 1 -->
        <article id="handbook-step-1" class="hm-card step-block" data-test="handbook-step-1">
          <div class="step-header">
            <span class="step-index">步骤 1 / 6</span>
            <h3>在 Reef 下载对应的 Crab 客户端（并确认 JDK 17）</h3>
            <el-button class="step-jump" size="small" type="primary" plain :icon="Download" @click="$router.push('/crab')">
              前往「下载 Crab」
            </el-button>
          </div>
          <ol class="action-list">
            <li>
              点击 Reef 左侧菜单 <strong>「下载 Crab」</strong>，点击卡片右侧绿色按钮
              <strong>「下载可执行 JAR 包」</strong>，将 <code class="mono">{{ jarName }}</code> 保存到一个固定目录（例如
              <code class="mono">~/hermit/</code> 或 <code class="mono">D:\hermit\</code>）。
              <span class="hm-muted">（Windows 浏览器如弹出安全提示，选「保留」即可；可顺手核对页面上的 SHA-256 校验和。）</span>
            </li>
            <li>
              打开本机终端（macOS 打开「终端」，Windows 打开「PowerShell」），运行下面命令检查 Java 版本：
            </li>
          </ol>
          <div class="cmd-box compact-cmd">
            <code class="mono">java -version</code>
            <el-button text size="small" :icon="CopyDocument" @click="copyText('java -version', '命令已复制')">复制</el-button>
          </div>
          <div class="callout ok">
            <el-icon><CircleCheck /></el-icon>
            <span>
              <strong>验收标准：</strong>输出包含 <code class="mono">17</code> 或更高版本（如 <code class="mono">openjdk version "17.x"</code>）即可继续；
              若提示找不到命令或低于 17，请先安装 JDK 17 LTS（如 Eclipse Temurin 17）。顺手也可在 Reef「概览」顶部看一眼「公共公告」了解团队通知。
            </span>
          </div>
          <figure class="shot-card single">
            <el-image
              :src="shotDownload"
              :preview-src-list="allScreenshots"
              :initial-index="0"
              fit="cover"
              class="shot-img"
              alt="Reef 下载 Crab 客户端页面截图"
            />
            <figcaption>
              <span>Reef「下载 Crab」页：点右上角「下载可执行 JAR 包」获取独立客户端（点击可放大）</span>
              <el-icon><ZoomIn /></el-icon>
            </figcaption>
          </figure>
        </article>

        <!-- 步骤 2 -->
        <article id="handbook-step-2" class="hm-card step-block" data-test="handbook-step-2">
          <div class="step-header">
            <span class="step-index">步骤 2 / 6</span>
            <h3>在 Reef 创建接入令牌并保存「初始化 JSON」（钥匙 ①）</h3>
            <el-button class="step-jump" size="small" type="primary" plain :icon="Tickets" @click="$router.push('/tokens')">
              前往「我的令牌」
            </el-button>
          </div>
          <p class="step-text">
            先把 <strong>Reef 侧的连接凭证</strong>准备好，下一步打开 Crab 后直接粘贴导入即可连通。
          </p>
          <ol class="action-list">
            <li>点击 Reef 左侧菜单 <strong>「我的令牌」</strong>，再点右上角 <strong>「生成令牌」</strong>。</li>
            <li>填写一个能认出设备的<strong>名称</strong>（例如 <code class="mono">办公电脑-Mac</code> 或 <code class="mono">财务部PC</code>），点击 <strong>「生成」</strong>。</li>
            <li>
              在弹出的 <strong>「令牌已生成」</strong> 窗口中，核对 <strong>「Crab 访问 Reef 用的地址」</strong>：
              默认就是你当前打开 Reef 的网址；如果这台电脑要走内网 IP 或不同域名访问 Reef，先在这里改好。
            </li>
            <li>
              点击底部的 <strong>「复制 JSON」</strong>（或 <strong>「下载初始化 JSON」</strong> 存成 <code class="mono">.json</code> 文件），
              这份 JSON 已自动打包好 Reef 地址、你的个人连接令牌和 Ed25519 签名公钥。
            </li>
          </ol>
          <div class="callout warn">
            <el-icon><Warning /></el-icon>
            <span>
              <strong>重要提示：</strong>这把 Reef 令牌只在弹窗里显示<strong>这一次</strong>，关闭弹窗后无法再次查看；
              如果不小心关掉了没保存，直接在该行点「吊销」再重新生成一把即可。
            </span>
          </div>
          <figure class="shot-card single">
            <el-image
              :src="shotTokenBootstrap"
              :preview-src-list="allScreenshots"
              :initial-index="1"
              fit="cover"
              class="shot-img"
              alt="Reef 我的令牌生成初始化 JSON 弹窗截图"
            />
            <figcaption>
              <span>Reef「我的令牌 → 令牌已生成」：核对访问地址后，点「复制 JSON」或「下载初始化 JSON」</span>
              <el-icon><ZoomIn /></el-icon>
            </figcaption>
          </figure>
        </article>

        <!-- 步骤 3 -->
        <article id="handbook-step-3" class="hm-card step-block" data-test="handbook-step-3">
          <div class="step-header">
            <span class="step-index">步骤 3 / 6</span>
            <h3>本机启动 Crab，并导入初始化 JSON 连接 Reef</h3>
          </div>
          <ol class="action-list">
            <li>在终端进入第 1 步保存 JAR 的目录，执行对应系统的启动命令：</li>
          </ol>
          <div class="cmd-grid">
            <div>
              <div class="cmd-title">macOS / Linux</div>
              <div class="cmd-box">
                <code class="mono">{{ startCmdUnix }}</code>
                <el-button text size="small" :icon="CopyDocument" @click="copyText(startCmdUnix, '命令已复制')">复制</el-button>
              </div>
            </div>
            <div>
              <div class="cmd-title">Windows PowerShell</div>
              <div class="cmd-box">
                <code class="mono">{{ startCmdWin }}</code>
                <el-button text size="small" :icon="CopyDocument" @click="copyText(startCmdWin, '命令已复制')">复制</el-button>
              </div>
            </div>
          </div>
          <p v-if="!jarFileName" class="step-tip" data-test="guide-jar-placeholder">
            请把命令里的 <code class="mono">hermit-crab-*-all.jar</code> 换成实际下载到的文件名。
          </p>
          <ol class="action-list" start="2">
            <li>
              等待终端打印 <code class="mono">listening on 127.0.0.1:7777</code> 即启动成功。
              <strong>请保持这个终端窗口开着</strong>（关掉窗口 Crab 会停止运行；数据默认保存在 <code class="mono">~/.hermit</code>，可用 <code class="mono">HERMIT_HOME</code> 指定其他目录，端口可在 <code class="mono">config.yml</code> 改 <code class="mono">server.port</code>）。
            </li>
            <li>
              用浏览器打开本机 Crab 控制台地址：
              <span class="inline-copy">
                <code class="mono">{{ crabConsoleUrl }}</code>
                <el-button text size="small" :icon="CopyDocument" @click="copyText(crabConsoleUrl, '控制台地址已复制')">复制</el-button>
              </span>
            </li>
            <li>
              <strong>导入第 2 步的初始化 JSON</strong>（两个入口效果完全相同）：
              <ul class="sub-list">
                <li><strong>首次打开控制台</strong>：会自动弹出「连接 Reef，同步团队规则包」引导框，直接把 JSON 整份粘贴进去（或点「选择 JSON 文件」），核对预览里的 Reef 地址与用户名后点 <strong>「导入并连接」</strong>；</li>
                <li><strong>后续重连或更换</strong>：随时点左侧 <strong>「系统设置 → 连接 Reef」</strong>，在下方「导入初始化 JSON」区粘贴或选择文件导入。</li>
              </ul>
            </li>
          </ol>
          <div class="callout ok">
            <el-icon><CircleCheck /></el-icon>
            <span>
              <strong>验收标准：</strong>页面顶部出现绿色 <strong>「已连接 Reef」</strong>，显示 Reef 地址、令牌前缀与<strong>签名公钥指纹</strong>，且开始自动同步团队规则包目录（受控模式下也会同时完成客户端激活）。
            </span>
          </div>
          <figure class="shot-card single">
            <el-image
              :src="shotCrabReef"
              :preview-src-list="allScreenshots"
              :initial-index="2"
              fit="cover"
              class="shot-img"
              alt="Crab 本机控制台系统设置连接 Reef 界面截图"
            />
            <figcaption>
              <span>Crab「系统设置 → 连接 Reef」：导入初始化 JSON 后显示绿色「已连接 Reef」与签名公钥指纹</span>
              <el-icon><ZoomIn /></el-icon>
            </figcaption>
          </figure>
        </article>

        <!-- 步骤 4 -->
        <article id="handbook-step-4" class="hm-card step-block" data-test="handbook-step-4">
          <div class="step-header">
            <span class="step-index">步骤 4 / 6</span>
            <h3>在 Crab 订阅规则包，并配置你的业务账号凭证</h3>
          </div>
          <p class="step-text">
            <strong>为什么要先做这一步？</strong>第 5 步创建最小权限 API Key 时需要勾选「允许的规则包」；如果还没订阅规则包，下拉框会是空的。
          </p>
          <ol class="action-list">
            <li>在 Crab 左侧点 <strong>「可订阅规则包」</strong>，找到你要用的内部系统（如 OA、报销、CRM），点击 <strong>「订阅」</strong>（Crab 会自动校验 Reef 签名并安装）。</li>
            <li>切换到左侧 <strong>「规则包与账号」</strong>，点击刚订阅规则包卡片右下角的 <strong>「管理」</strong>。</li>
            <li>点击 <strong>「新建账号」</strong>（给账号起个名字，比如 <code class="mono">work</code>），按表单提示填入你在该业务系统的登录用户名、密码或令牌并保存。</li>
            <li>建议点击页面上的 <strong>「测试登录」</strong> 验证能否顺利登录老系统（遇到内网自签证书时，看「内网进阶场景速查」信任证书）。</li>
          </ol>
          <div class="callout ok">
            <el-icon><CircleCheck /></el-icon>
            <span>
              <strong>验收标准：</strong>返回「规则包与账号」列表，看到卡片状态条变为绿色
              <strong>「可用：可以通过 OpenAPI 和 MCP 调用」</strong>即配置完成（所有业务密码仅加密存在你本机，永不上传 Reef，也不会发给 AI）。
            </span>
          </div>
          <figure class="shot-card single">
            <el-image
              :src="shotCrabConches"
              :preview-src-list="allScreenshots"
              :initial-index="3"
              fit="cover"
              class="shot-img"
              alt="Crab 规则包与账号管理界面截图"
            />
            <figcaption>
              <span>Crab「规则包与账号」：填好凭证后状态变为绿色「可用」，即可授权给 API Key 调用</span>
              <el-icon><ZoomIn /></el-icon>
            </figcaption>
          </figure>
        </article>

        <!-- 步骤 5 -->
        <article id="handbook-step-5" class="hm-card step-block" data-test="handbook-step-5">
          <div class="step-header">
            <span class="step-index">步骤 5 / 6</span>
            <h3>在 Crab 创建 API Key（钥匙 ②，供 Agent 使用）</h3>
          </div>
          <ol class="action-list">
            <li>在 Crab 左侧菜单点 <strong>「API Key」</strong>，点击右上角绿色按钮 <strong>「创建 API Key」</strong>。</li>
            <li>
              按以下新手推荐项逐个填写：
              <ul class="sub-list">
                <li><strong>名称</strong>：写明用途和客户端，例如 <code class="mono">claude-code-日常</code> 或 <code class="mono">cursor-只读</code>；</li>
                <li><strong>只允许调用只读能力</strong>：日常查数据强烈建议<strong>保持默认勾选</strong>（防止 AI 误点审批或删除）；确实需要让 AI 发起提交、审批等写操作时再取消勾选；</li>
                <li><strong>范围</strong>：保持选中 <strong>「指定规则包、分组或能力」</strong>，在 <strong>「允许的规则包」</strong> 下拉框勾选第 4 步订阅的规则包（按最小权限开放；以后需要加包或改权限，直接在列表点 <strong>「编辑」</strong> 即可在线生效，不用换 Key）；</li>
                <li><strong>开发者工具（写规则包用）</strong>：日常调用<strong>不要勾选</strong>；只有准备让 AI 帮你写/调本地规则包时，才另建一把专用 Key 勾选。</li>
              </ul>
            </li>
            <li>
              点击 <strong>「创建」</strong> 后，弹窗会<strong>唯一一次</strong>展示完整的 API Key（以 <code class="mono">hk_</code> 开头）。
              <strong>立刻点击复制保存好</strong>，下一步填入 AI 客户端后即可关闭弹窗。
            </li>
          </ol>
          <div class="shot-grid cols-2">
            <figure class="shot-card">
              <el-image
                :src="shotCrabApiKeyCreate"
                :preview-src-list="allScreenshots"
                :initial-index="4"
                fit="cover"
                class="shot-img"
                alt="Crab 创建 API Key 弹窗截图"
              />
              <figcaption>
                <span>① 创建弹窗：填名称、保留「只允许调用只读能力」并选定规则包</span>
                <el-icon><ZoomIn /></el-icon>
              </figcaption>
            </figure>
            <figure class="shot-card">
              <el-image
                :src="shotCrabApiKeys"
                :preview-src-list="allScreenshots"
                :initial-index="5"
                fit="cover"
                class="shot-img"
                alt="Crab API Key 列表与 Agent 接入提示词截图"
              />
              <figcaption>
                <span>② API Key 页：顶部可一键复制「Agent 接入提示词」，列表支持随时「编辑」权限</span>
                <el-icon><ZoomIn /></el-icon>
              </figcaption>
            </figure>
          </div>
        </article>

        <!-- 步骤 6 -->
        <article id="handbook-step-6" class="hm-card step-block" data-test="handbook-step-6">
          <div class="step-header">
            <span class="step-index">步骤 6 / 6</span>
            <h3>接入 AI 客户端 / Agent 并对话验收</h3>
          </div>

          <div class="method-box recommended">
            <div class="method-head">
              <el-tag type="success" effect="dark" size="small">方式 A · 最省心（推荐）</el-tag>
              <strong>复制「Agent 接入提示词」，让 AI 自己改配置文件</strong>
            </div>
            <ol class="action-list">
              <li>在 Crab <strong>「API Key」</strong> 页顶部的「Agent 接入提示词」卡片里点击 <strong>「复制」</strong>。</li>
              <li>把这段提示词直接发给你正在用的 AI 客户端（Claude Code、Cursor、OpenCode、Codex 等）。</li>
              <li>AI 会按它自己的原生格式把 <code class="mono">http://127.0.0.1:7777/mcp</code> 写进配置文件，并把 Key 留成 <code class="mono">&lt;API Key&gt;</code> 占位符，同时明确告诉你<strong>文件路径</strong>和<strong>要替换哪一行</strong>。</li>
              <li>你自己打开那个配置文件，把 <code class="mono">&lt;API Key&gt;</code> 替换成第 5 步复制的 <code class="mono">hk_...</code> 并保存（<strong>切勿把 Key 明文直接发到聊天框里</strong>），按提示重启或刷新 MCP 即可。</li>
            </ol>
          </div>

          <div class="method-box">
            <div class="method-head">
              <el-tag type="info" effect="plain" size="small">方式 B · 手动配置</el-tag>
              <strong>按你使用的客户端切换查看完整配置（直接复制，替换 <code class="mono">hk_...</code>）</strong>
            </div>
            <div class="client-tabs" role="tablist" data-test="guide-client-tabs">
              <button
                v-for="client in agentClients"
                :key="client.key"
                type="button"
                role="tab"
                class="client-tab"
                :class="{ active: activeClient === client.key }"
                :aria-selected="activeClient === client.key"
                :data-test="`guide-client-${client.key}`"
                @click="activeClient = client.key"
              >
                {{ client.label }}
              </button>
            </div>
            <div
              v-for="client in agentClients"
              v-show="activeClient === client.key"
              :key="client.key"
              class="client-panel"
              :data-test="`guide-client-panel-${client.key}`"
            >
              <p class="client-path hm-muted">{{ client.pathHint }}</p>
              <div class="code-card">
                <div class="code-head">
                  <span>{{ client.codeTitle }}</span>
                  <el-button text size="small" :icon="CopyDocument" @click="copyText(client.code, `${client.label} 配置已复制`)">
                    复制
                  </el-button>
                </div>
                <pre class="code-pre mono">{{ client.code }}</pre>
              </div>
              <div v-if="client.altCode" class="code-card">
                <div class="code-head">
                  <span>{{ client.altTitle }}</span>
                  <el-button text size="small" :icon="CopyDocument" @click="copyText(client.altCode, `${client.label} JSON 已复制`)">
                    复制
                  </el-button>
                </div>
                <pre class="code-pre mono">{{ client.altCode }}</pre>
              </div>
              <p class="step-tip">{{ client.tip }}</p>
            </div>
          </div>

          <div class="callout ok">
            <el-icon><CircleCheck /></el-icon>
            <div class="verify-block">
              <div>
                <strong>最后一步 · 30 秒对话验收：</strong>在 AI 客户端里新开对话发送下面这句话：
              </div>
              <div class="cmd-box compact-cmd">
                <code class="mono">{{ verifyPrompt }}</code>
                <el-button text size="small" :icon="CopyDocument" @click="copyText(verifyPrompt, '验收话术已复制')">复制</el-button>
              </div>
              <div class="hm-muted">
                如果 AI 列出了你在第 4 步订阅的系统，且在 Crab 左侧 <strong>「调用记录」</strong> 中看到绿色成功记录，恭喜你，从 Reef 到 Agent 已全链路打通！
              </div>
            </div>
          </div>

          <div class="trouble-box">
            <div class="trouble-title">常见卡点 3 秒自查</div>
            <ul class="bullet-list">
              <li><strong>AI 报 401 / 认证失败：</strong>检查配置文件里的 <code class="mono">&lt;API Key&gt;</code> 是否忘了替换为真实的 <code class="mono">hk_...</code>，或 <code class="mono">Bearer</code> 与 Key 之间少了空格。</li>
              <li><strong>连接失败 / Connection refused：</strong>检查第 3 步运行 <code class="mono">java -jar ... serve</code> 的终端窗口是否不小心关掉了。</li>
              <li><strong>OpenCode 提示需要 OAuth 登录：</strong>确认配置写在 <code class="mono">mcp.servers.hermit</code>（v1 为 <code class="mono">mcp.hermit</code>）且包含 <code class="mono">"oauth": false</code>；若曾报错，先执行 <code class="mono">opencode mcp logout hermit</code> 清理旧缓存再重连。</li>
            </ul>
          </div>
        </article>
      </div>
    </section>

    <!-- 场景 2：Key 权限搭配与客户端速查 -->
    <section v-show="activeTab === 'subscribe'" class="guide-section" data-test="guide-panel-subscribe">
      <div class="hm-card">
        <div class="hm-card-title">
          <span>AI / 自动化脚本如何通过 Crab 安全调用老系统</span>
          <el-tag type="primary" effect="plain">最小权限 API Key</el-tag>
        </div>
        <div class="diagram-wrap" aria-label="AI 通过 Crab 调用老系统流程图">
          <svg viewBox="0 0 880 165" class="diagram-svg" role="img">
            <defs>
              <marker id="arrow-s2" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
                <path d="M 0 1 L 10 5 L 0 9 z" fill="var(--el-color-primary)" />
              </marker>
            </defs>
            <rect x="20" y="30" width="210" height="105" rx="14" class="svg-box" />
            <text x="40" y="60" class="svg-title">AI 客户端 / 内部脚本</text>
            <text x="40" y="85" class="svg-desc">· Claude / OpenCode / Cursor</text>
            <text x="40" y="106" class="svg-desc">· 仅持有受限 API Key</text>
            <text x="40" y="124" class="svg-desc">· 看不到 OA 密码与 Cookie</text>

            <line x1="230" y1="82" x2="318" y2="82" stroke="var(--el-color-primary)" stroke-width="2" marker-end="url(#arrow-s2)" />
            <text x="274" y="72" text-anchor="middle" class="svg-edge">MCP / HTTP</text>
            <text x="274" y="100" text-anchor="middle" class="svg-edge-muted">Bearer hk_...</text>

            <rect x="320" y="20" width="260" height="125" rx="14" class="svg-box svg-box-primary" />
            <text x="340" y="50" class="svg-title">Crab 权限网关 &amp; 规则引擎</text>
            <text x="340" y="76" class="svg-desc">1. 校验 Key 范围与只读限制</text>
            <text x="340" y="98" class="svg-desc">2. 会话失效时自动重登续期</text>
            <text x="340" y="120" class="svg-desc">3. 自动脱敏密码/Cookie 后返回</text>

            <line x1="580" y1="82" x2="668" y2="82" stroke="var(--el-color-primary)" stroke-width="2" marker-end="url(#arrow-s2)" />
            <text x="624" y="72" text-anchor="middle" class="svg-edge">执行步骤</text>
            <text x="624" y="100" text-anchor="middle" class="svg-edge-muted">提取结构化 JSON</text>

            <rect x="670" y="34" width="190" height="96" rx="14" class="svg-box" />
            <text x="690" y="64" class="svg-title">目标业务系统</text>
            <text x="690" y="89" class="svg-desc">· 返回 HTML / JSON / XML</text>
            <text x="690" y="110" class="svg-desc">· 或附件文件流下载</text>
          </svg>
        </div>
      </div>

      <div class="hm-card step-block">
        <div class="step-header">
          <span class="step-index">推荐方案</span>
          <h3>3 种典型 API Key 权限搭配（按需拆分，随时可在线「编辑」调整）</h3>
        </div>
        <div class="preset-grid">
          <div class="preset-card">
            <div class="preset-head">
              <el-icon><Key /></el-icon>
              <strong>日常查询 Key（推荐默认）</strong>
            </div>
            <ul class="bullet-list">
              <li>勾选 <strong>只允许调用只读能力</strong></li>
              <li>范围选择具体的业务规则包（如 <code class="mono">demo_oa</code>）</li>
              <li>不勾选「开发者工具」</li>
              <li>适用：日常查待办、查报表、查工单，零误操作风险</li>
            </ul>
          </div>
          <div class="preset-card">
            <div class="preset-head">
              <el-icon><Key /></el-icon>
              <strong>业务办理 Key（含写操作）</strong>
            </div>
            <ul class="bullet-list">
              <li>取消勾选「只允许调用只读能力」</li>
              <li>尽量精确限定到具体规则包、分组或单个能力</li>
              <li>敏感能力会由 MCP 客户端在调用前向你弹确认</li>
              <li>适用：需要 AI 帮忙提交表单、审批、发消息</li>
            </ul>
          </div>
          <div class="preset-card">
            <div class="preset-head">
              <el-icon><MagicStick /></el-icon>
              <strong>规则开发 Key（写规则专用）</strong>
            </div>
            <ul class="bullet-list">
              <li>取消只读 + 勾选 <strong>全部权限</strong> + 勾选 <strong>开发者工具（写规则包用）</strong></li>
              <li>日常只需在 Crab 概览开关「开发者模式」，无需来回换 Key</li>
              <li>适用：让 AI 读取浏览器录制快照、编写与试跑本地规则包</li>
            </ul>
          </div>
        </div>
        <p class="step-tip">
          在线调整无需换 Key：后续新订阅了规则包，直接在 Crab「API Key」列表点对应 Key 的 <strong>「编辑」</strong> 即可增减规则包、分组或能力范围并立即生效（不改变原有 <code class="mono">hk_...</code> 密文）。
        </p>
      </div>

      <div class="hm-card step-block">
        <div class="step-header">
          <span class="step-index">缓存友好</span>
          <h3>为什么接入后不用反复重启 AI 客户端？</h3>
        </div>
        <p class="step-text">
          Crab 默认采用<strong>恒定目录模式</strong>（<code class="mono">mcp.direct_limit: 0</code>，仅暴露 4–6 个固定工具），
          之后你在控制台随时订阅、更新或停用规则包都不必重启 AI 客户端，也不会刷新工具列表导致大模型 Prompt Cache 失效（不建议调大 <code class="mono">direct_limit</code>）。
        </p>
        <div class="code-grid">
          <div class="code-card">
            <div class="code-head">
              <span>通用 MCP JSON（Streamable HTTP）</span>
              <el-button text size="small" :icon="CopyDocument" @click="copyText(claudeJsonSnippet, 'MCP 配置已复制')">
                复制
              </el-button>
            </div>
            <pre class="code-pre mono">{{ claudeJsonSnippet }}</pre>
          </div>
          <div class="code-card">
            <div class="code-head">
              <span>普通脚本调用（HTTP / OpenAPI，bash）</span>
              <el-button text size="small" :icon="CopyDocument" @click="copyText(curlSnippet, 'curl 示例已复制')">
                复制
              </el-button>
            </div>
            <pre class="code-pre mono">{{ curlSnippet }}</pre>
          </div>
        </div>
        <div class="inline-jump">
          <el-button type="primary" plain size="small" @click="activeTab = 'quickstart'; jumpToStep('handbook-step-6')">
            查看 Claude Code / OpenCode / Cursor / Codex 分客户端配置
            <el-icon class="el-icon--right"><ArrowRight /></el-icon>
          </el-button>
        </div>
      </div>
    </section>

    <!-- 场景 3：编写规则与审批发布 -->
    <section v-show="activeTab === 'authoring'" class="guide-section" data-test="guide-panel-authoring">
      <div class="hm-card">
        <div class="hm-card-title">
          <span>团队协作：本地开发 → 提交审批 → 签名发布</span>
          <el-tag type="warning" effect="plain">独立审批单 · 不占正式版本</el-tag>
        </div>
        <p class="lead">
          普通成员（<code class="mono">USER</code>）无需管理员权限，即可在本机调试好新规则包并提交到 Reef 审批队列。
          待审批记录独立存储、不会抢占正式版本号；管理员审核 Diff 差异与安全警告后一键完成 Ed25519 签名发布。
        </p>

        <div class="diagram-wrap" aria-label="规则包编写与审批发布流程图">
          <svg viewBox="0 0 880 155" class="diagram-svg" role="img">
            <defs>
              <marker id="arrow-s3" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
                <path d="M 0 1 L 10 5 L 0 9 z" fill="var(--el-color-primary)" />
              </marker>
            </defs>
            <rect x="16" y="34" width="180" height="86" rx="12" class="svg-box" />
            <text x="34" y="64" class="svg-title">1. 本机录制与调试</text>
            <text x="34" y="88" class="svg-desc">浏览器录制 / 导入 HAR</text>
            <text x="34" y="106" class="svg-desc">AI 写规则、试跑并导出</text>

            <line x1="196" y1="77" x2="236" y2="77" stroke="var(--el-color-primary)" stroke-width="2" marker-end="url(#arrow-s3)" />

            <rect x="238" y="34" width="186" height="86" rx="12" class="svg-box svg-box-primary" />
            <text x="256" y="64" class="svg-title">2. 提交审批单</text>
            <text x="256" y="88" class="svg-desc">Crab 直提 / Reef 上传</text>
            <text x="256" y="106" class="svg-desc">自动校验，可随时撤回</text>

            <line x1="424" y1="77" x2="464" y2="77" stroke="var(--el-color-primary)" stroke-width="2" marker-end="url(#arrow-s3)" />

            <rect x="466" y="34" width="186" height="86" rx="12" class="svg-box svg-box-accent" />
            <text x="484" y="64" class="svg-title">3. 管理员审核</text>
            <text x="484" y="88" class="svg-desc">核对 Diff &amp; 安全警告</text>
            <text x="484" y="106" class="svg-desc">查看完整 YAML 原文</text>

            <line x1="652" y1="62" x2="692" y2="48" stroke="var(--hm-success)" stroke-width="2" marker-end="url(#arrow-s3)" />
            <line x1="652" y1="92" x2="692" y2="106" stroke="var(--hm-danger)" stroke-width="1.6" stroke-dasharray="4 3" />

            <rect x="694" y="16" width="170" height="54" rx="10" class="svg-box svg-box-ok" />
            <text x="710" y="40" class="svg-title">批准并签名发布</text>
            <text x="710" y="58" class="svg-desc">进入正式目录供同步</text>

            <rect x="694" y="86" width="170" height="54" rx="10" class="svg-box svg-box-danger" />
            <text x="710" y="110" class="svg-title">写明原因驳回</text>
            <text x="710" y="128" class="svg-desc">修改后重新提交</text>
          </svg>
        </div>
      </div>

      <div class="steps-stack">
        <article class="hm-card step-block">
          <div class="step-header">
            <span class="step-index">步骤 1</span>
            <h3>录制抓包并一键交给 AI 生成规则（推荐，免手写 YAML）</h3>
          </div>
          <p class="step-text">
            在 Crab 概览打开「开发者模式」后，进入左侧「浏览器录制」：点「开始录制」会自动拉起独立空白 Chrome/Edge（不影响日常浏览器），
            完成登录与业务点击后点「停止录制」并「生成脱敏快照」（Cookie 值与密码自动抹除，仅存内存；若业务字段如 <code class="mono">ticket</code>/<code class="mono">code</code> 被误伤，可点「核对脱敏字段后生成」选择性放行，强凭据红线仍强制锁死），最后点「复制给 AI」即可让已接入 MCP 的 AI 自动分析接口、编写并校验本地规则包。
            无 Chrome 环境也可直接「导入本地 .har 文件」，或跳过录制参考步骤 2 手动编写 YAML。
          </p>
          <p class="step-tip">
            注意：让 AI 读取抓包快照并保存本地规则包时，需使用开启了<strong>「开发者工具（写规则包用）」</strong>、权限为<strong>「全部权限」</strong>且<strong>未勾选「只允许调用只读能力」</strong>的本机 API Key（请与日常调用用的最小权限只读 Key 区分开）。
          </p>
          <figure class="shot-card single">
            <el-image
              :src="shotCrabRecorder"
              :preview-src-list="allScreenshots"
              :initial-index="8"
              fit="contain"
              class="shot-img shot-img-auto"
              alt="Crab 浏览器录制与脱敏快照截图"
            />
            <figcaption>
              <span>Crab「浏览器录制」：自动过滤静态噪声与脱敏，生成快照后一键「复制给 AI」或下载脱敏 HAR</span>
              <el-icon><ZoomIn /></el-icon>
            </figcaption>
          </figure>
        </article>

        <article class="hm-card step-block">
          <div class="step-header">
            <span class="step-index">步骤 2</span>
            <h3>本机试跑与提交 / 导出 YAML（误删支持 3 天回收站恢复）</h3>
          </div>
          <p class="step-text">
            无论是 AI 通过 MCP 保存还是在 Crab「规则包与账号」手动导入本地 YAML，都可以先配置本机测试账号并在开发者模式下试跑、查看每步请求与提取结果（若误删本地规则包，3 天内可在「规则包与账号 → 回收站」一键恢复，同名冲突时可直接选择保留哪一份）；
            验证无误后可在规则包详情页直接点击「提交到 Reef 审批」（已连接 Reef 时），或点击「导出 YAML」手动上传。下面是一份可直接通过校验的最小示例模板：
          </p>
          <p class="step-tip">
            提示：「提交到 Reef 审批」要求 Crab 当前使用的是在 Reef「我的令牌」中生成的个人连接令牌；静态共享令牌没有归属用户，无法直接提交审批。
          </p>
          <div class="code-card">
            <div class="code-head">
              <span>示例规则包模板（demo_oa.yaml）</span>
              <el-button text size="small" :icon="CopyDocument" @click="copyText(sampleRuleYaml, '规则包模板已复制')">
                复制模板
              </el-button>
            </div>
            <pre class="code-pre mono">{{ sampleRuleYaml }}</pre>
          </div>
        </article>

        <article class="hm-card step-block">
          <div class="step-header">
            <span class="step-index">步骤 3</span>
            <h3>在 Reef 提交审批并由管理员一键签发</h3>
          </div>
          <p class="step-text">
            进入 Reef 左侧「规则提交 / 规则审批」，点击右上角「提交规则包」上传 YAML 或 ZIP 并填写变更说明。
            若规则存在语法或安全错误（如明文密码、未声明凭证），Reef 会直接标出行号提示修改；
            校验通过后管理员会在右侧抽屉中看到实时版本差异、安全警告与 YAML 原文，一键「批准并发布」即可用 Reef 私钥签名上线。
          </p>
          <div class="shot-grid cols-2">
            <figure class="shot-card">
              <el-image
                :src="shotApproval"
                :preview-src-list="allScreenshots"
                :initial-index="7"
                fit="cover"
                class="shot-img"
                alt="Reef 规则审批详情抽屉截图"
              />
              <figcaption>
                <span>Reef「规则审批」抽屉：查看 Diff、警告与 YAML 原文并一键「批准并发布」</span>
                <el-icon><ZoomIn /></el-icon>
              </figcaption>
            </figure>
            <figure class="shot-card">
              <el-image
                :src="shotDashboard"
                :preview-src-list="allScreenshots"
                :initial-index="6"
                fit="cover"
                class="shot-img"
                alt="Reef 概览页公共公告与概览截图"
              />
              <figcaption>
                <span>Reef「概览」页：发布后可在公共公告通知团队成员订阅或更新</span>
                <el-icon><ZoomIn /></el-icon>
              </figcaption>
            </figure>
          </div>
        </article>
      </div>
    </section>

    <!-- 场景 4：企业内网进阶场景速查 -->
    <section v-show="activeTab === 'intranet'" class="guide-section" data-test="guide-panel-intranet">
      <div class="tips-grid">
        <article class="hm-card tip-card">
          <div class="tip-icon"><el-icon :size="20"><Lock /></el-icon></div>
          <h3>1. 门户 / SSO 跳转登录（auth.origins）</h3>
          <p class="step-text">
            当业务系统需要跳转到独立门户或单点登录中心（如 <code class="mono">https://sso.example.internal</code>）完成认证时，
            在规则包中声明 <code class="mono">auth.origins</code>（并将 <code class="mono">min_crab_version</code> 设为
            <code class="mono">1.11.0</code> 或以上）。
          </p>
          <ul class="bullet-list">
            <li>只有 <code class="mono">auth.steps</code> 允许访问声明的认证地址并跨站跟随 301/302/303 重定向。</li>
            <li>业务能力步骤与 <code class="mono">alive_check</code> 仍严格锁定在 <code class="mono">base_url</code>。</li>
            <li>规则新增认证地址时，Reef 审批抽屉会自动发出 <code class="mono">AUTH_ORIGIN_ADDED</code> 安全警告供管理员复核。</li>
          </ul>
        </article>

        <article class="hm-card tip-card">
          <div class="tip-icon"><el-icon :size="20"><Setting /></el-icon></div>
          <h3>2. 内网自签 HTTPS 证书信任</h3>
          <p class="step-text">
            老系统使用企业内部 CA 或自签证书时，不要关闭全局 TLS 校验，推荐以下两种安全做法：
          </p>
          <ul class="bullet-list">
            <li><strong>组织根证书</strong>：在 Crab 控制台「系统设置 → HTTPS 信任」导入 PEM 证书后立即生效；也可手动把 PEM 证书放入 <code class="mono">$HERMIT_HOME/trust/ca/</code>，再重启 Crab 或在「系统设置 → HTTPS 信任」点「重新加载」。</li>
            <li><strong>单站点证书固定</strong>：先尝试连接或测试登录触发一次 TLS 校验，再到 Crab 控制台「系统设置 → HTTPS 信任」的「最近的连接问题」里核对指纹并点「信任这个站点」即可。</li>
          </ul>
        </article>

        <article class="hm-card tip-card">
          <div class="tip-icon"><el-icon :size="20"><Box /></el-icon></div>
          <h3>3. 多系统共用 SSO 会话（「授权与身份」绑定）</h3>
          <p class="step-text">
            如果 OA、报销、考勤拆成了多个规则包，但它们共用同一套单点登录且后端限制单会话登录，互相顶号怎么办？
          </p>
          <ul class="bullet-list">
            <li>在 Crab 控制台「授权与身份」页新建一个身份，把地址有交集的几个规则包账号绑定进去（若多个系统复用同一套登录步骤，也可编写 <code class="mono">driver: auth</code> 授权器由业务包通过 <code class="mono">auth.use</code> 引用）。</li>
            <li>绑定后这些账号共享同一个 Cookie 罐、HTTP 客户端和账号锁，一处登录、多处免登。</li>
            <li>各包的凭证、探活与失败计数依然独立管理，不同身份之间严格隔离。</li>
          </ul>
        </article>

        <article class="hm-card tip-card">
          <div class="tip-icon"><el-icon :size="20"><MagicStick /></el-icon></div>
          <h3>4. HTTP 200 登录页失效识别 &amp; 原生 MCP</h3>
          <p class="step-text">
            许多老系统会话过期时不返回 401/403，而是返回 HTTP 200 并在 JSON 里写 <code class="mono">code: 40100</code>
            或返回一段跳转登录页的 JS/HTML：
          </p>
          <ul class="bullet-list">
            <li>将 <code class="mono">min_crab_version</code> 设为 <code class="mono">1.12.0</code> 或以上，使用 <code class="mono">auth.expired_when</code> 或断言 <code class="mono">on_fail: session_expired</code>：标注了 <code class="mono">idempotent: true</code> 的能力会自动重新登录并重放一次；非幂等能力会清会话并返回 <code class="mono">SESSION_EXPIRED</code>（不会盲目重放写操作），下一次调用时重新登录。</li>
            <li>若目标服务本身已提供 Streamable HTTP MCP 端点，可直接编写 <code class="mono">driver: mcp</code> 规则包，由 Crab 统一处理请求头鉴权或 OAuth PKCE 登录并转发。</li>
          </ul>
        </article>
      </div>
    </section>
  </div>
</template>

<style scoped>
.scenario-nav {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
  gap: 12px;
  margin-bottom: 18px;
}

.scenario-btn {
  text-align: left;
  padding: 14px 16px;
  border-radius: 12px;
  border: 1.5px solid var(--hm-border);
  background: var(--hm-surface);
  color: var(--hm-text);
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 4px;
  transition: border-color 0.15s, background 0.15s, box-shadow 0.15s;
}

.scenario-btn:hover {
  border-color: var(--el-color-primary-light-3);
  background: var(--hm-subtle);
}

.scenario-btn.active {
  border-color: var(--el-color-primary);
  background: var(--hm-teal-soft);
  box-shadow: var(--hm-ring);
}

.scenario-badge {
  font-size: 11px;
  font-weight: 700;
  color: var(--el-color-primary);
  letter-spacing: 0.04em;
}

.scenario-btn strong {
  font-size: 14.5px;
}

.scenario-sub {
  font-size: 12px;
  color: var(--hm-muted);
  line-height: 1.45;
}

.guide-section {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.lead {
  margin: 0 0 14px;
  font-size: 13.5px;
  line-height: 1.7;
  color: var(--hm-text);
}

.two-keys-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(300px, 1fr));
  gap: 12px;
  margin-bottom: 14px;
}

.key-card {
  padding: 14px 16px;
  border-radius: 12px;
  border: 1px solid var(--hm-border);
  background: var(--hm-subtle);
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.key-card.key-reef {
  border-left: 4px solid var(--el-color-primary);
}

.key-card.key-crab {
  border-left: 4px solid var(--hm-brand);
}

.key-card-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.key-card-head strong {
  font-size: 14.5px;
}

.key-pill {
  display: inline-flex;
  align-items: center;
  padding: 2px 8px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 700;
}

.key-pill.reef {
  background: var(--hm-teal-soft);
  color: var(--el-color-primary);
}

.key-pill.crab {
  background: var(--el-color-warning-light-9);
  color: var(--el-color-warning-dark-2);
}

.key-meta {
  margin: 0;
  padding-left: 16px;
  font-size: 12.5px;
  line-height: 1.65;
  color: var(--hm-text);
}

.key-meta li span {
  color: var(--hm-muted);
}

.step-roadmap {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 14px;
}

.roadmap-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 6px 11px;
  border-radius: 999px;
  border: 1px solid var(--hm-border);
  background: var(--hm-surface);
  color: var(--hm-text);
  font-size: 12.5px;
  cursor: pointer;
  transition: border-color 0.15s, background 0.15s;
}

.roadmap-pill:hover {
  border-color: var(--el-color-primary);
  background: var(--hm-teal-soft);
}

.roadmap-num {
  width: 18px;
  height: 18px;
  border-radius: 999px;
  background: var(--el-color-primary);
  color: #fff;
  font-size: 11px;
  font-weight: 700;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.diagram-wrap {
  width: 100%;
  overflow-x: auto;
  padding: 8px 4px;
  border-radius: 12px;
  background: var(--hm-subtle);
  border: 1px solid var(--hm-border);
}

.diagram-svg {
  display: block;
  width: 100%;
  min-width: 680px;
  height: auto;
}

.svg-box {
  fill: var(--hm-surface);
  stroke: var(--hm-border);
  stroke-width: 1.5;
}

.svg-box-primary {
  stroke: var(--el-color-primary);
  stroke-width: 1.8;
}

.svg-box-accent {
  stroke: var(--hm-brand);
  stroke-width: 1.8;
}

.svg-box-ok {
  stroke: var(--hm-success);
  stroke-width: 1.6;
}

.svg-box-danger {
  stroke: var(--hm-danger);
  stroke-width: 1.5;
}

.svg-title {
  font-size: 14px;
  font-weight: 700;
  fill: var(--hm-text);
}

.svg-desc {
  font-size: 12px;
  fill: var(--hm-muted);
}

.svg-edge {
  font-size: 11.5px;
  font-weight: 600;
  fill: var(--el-color-primary);
}

.svg-edge-muted {
  font-size: 11px;
  fill: var(--hm-muted);
}

.svg-pill {
  fill: var(--hm-teal-soft);
}

.svg-pill-text {
  font-size: 11px;
  font-weight: 600;
  fill: var(--el-color-primary);
}

.steps-stack {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.step-block {
  display: flex;
  flex-direction: column;
  gap: 12px;
  scroll-margin-top: 18px;
}

.step-header {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
}

.step-header h3 {
  margin: 0;
  font-size: 16px;
  flex: 1 1 260px;
}

.step-jump {
  margin-left: auto;
}

.step-index {
  display: inline-flex;
  align-items: center;
  padding: 2px 10px;
  border-radius: 999px;
  background: var(--hm-teal-soft);
  color: var(--el-color-primary);
  font-size: 12px;
  font-weight: 700;
  white-space: nowrap;
}

.step-text {
  margin: 0;
  font-size: 13.5px;
  line-height: 1.7;
  color: var(--hm-text);
}

.step-tip {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.65;
  color: var(--hm-muted);
}

.action-list {
  margin: 0;
  padding-left: 20px;
  font-size: 13.5px;
  line-height: 1.75;
  color: var(--hm-text);
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.sub-list {
  margin: 4px 0 0;
  padding-left: 18px;
  font-size: 13px;
  line-height: 1.7;
}

.inline-copy {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 1px 6px;
  border-radius: 6px;
  background: var(--hm-subtle);
  border: 1px solid var(--hm-border);
}

.callout {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 10px 12px;
  border-radius: 10px;
  font-size: 13px;
  line-height: 1.65;
}

.callout .el-icon {
  margin-top: 3px;
  flex-shrink: 0;
}

.callout.ok {
  background: var(--el-color-success-light-9);
  color: var(--hm-text);
  border-left: 3px solid var(--el-color-success);
}

.callout.ok .el-icon {
  color: var(--el-color-success);
}

.callout.warn {
  background: var(--el-color-warning-light-9);
  color: var(--el-color-warning-dark-2);
  border-left: 3px solid var(--el-color-warning);
}

.verify-block {
  display: flex;
  flex-direction: column;
  gap: 8px;
  width: 100%;
}

.method-box {
  padding: 14px 16px;
  border-radius: 12px;
  border: 1px solid var(--hm-border);
  background: var(--hm-subtle);
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.method-box.recommended {
  border-color: var(--el-color-success-light-5);
  background: var(--hm-surface);
}

.method-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  font-size: 14px;
}

.client-tabs {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.client-tab {
  padding: 6px 12px;
  border-radius: 8px;
  border: 1px solid var(--hm-border);
  background: var(--hm-surface);
  color: var(--hm-text);
  font-size: 12.5px;
  font-weight: 600;
  cursor: pointer;
  transition: border-color 0.15s, background 0.15s;
}

.client-tab:hover {
  border-color: var(--el-color-primary-light-3);
}

.client-tab.active {
  border-color: var(--el-color-primary);
  background: var(--hm-teal-soft);
  color: var(--el-color-primary);
}

.client-panel {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.client-path {
  margin: 0;
  font-size: 12.5px;
}

.trouble-box {
  padding: 12px 14px;
  border-radius: 10px;
  border: 1px dashed var(--hm-border);
  background: var(--hm-subtle);
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.trouble-title {
  font-size: 13px;
  font-weight: 700;
  color: var(--hm-text);
}

.preset-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(250px, 1fr));
  gap: 12px;
}

.preset-card {
  padding: 14px;
  border-radius: 10px;
  border: 1px solid var(--hm-border);
  background: var(--hm-subtle);
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.preset-head {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 14px;
  color: var(--el-color-primary);
}

.inline-jump {
  display: flex;
  justify-content: flex-start;
}

.shot-grid.cols-2 {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(320px, 1fr));
  gap: 14px;
}

.shot-card {
  margin: 0;
  border-radius: 12px;
  overflow: hidden;
  border: 1px solid var(--hm-border);
  background: var(--hm-subtle);
}

.shot-card.single {
  max-width: 920px;
}

.shot-img {
  display: block;
  width: 100%;
  aspect-ratio: 1200 / 806;
  cursor: zoom-in;
}

.shot-img-auto {
  aspect-ratio: auto;
}

.shot-card figcaption {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 9px 12px;
  font-size: 12.5px;
  color: var(--hm-muted);
  border-top: 1px solid var(--hm-border);
  background: var(--hm-surface);
}

.cmd-grid,
.code-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(300px, 1fr));
  gap: 12px;
}

.cmd-title {
  font-size: 12.5px;
  color: var(--hm-muted);
  margin-bottom: 6px;
}

.cmd-box {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 9px 12px;
  border-radius: 8px;
  background: var(--hm-code-bg);
  color: var(--hm-code-text);
  font-size: 12.5px;
}

.cmd-box :deep(.el-button) {
  color: var(--hm-code-text);
  opacity: 0.9;
}

.cmd-box :deep(.el-button:hover) {
  color: #fff;
  background: rgba(255, 255, 255, 0.12);
  opacity: 1;
}

.compact-cmd {
  max-width: 560px;
}

.code-card {
  border-radius: 10px;
  overflow: hidden;
  border: 1px solid var(--hm-border);
}

.code-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 8px 12px;
  background: var(--hm-subtle);
  border-bottom: 1px solid var(--hm-border);
  font-size: 12.5px;
  font-weight: 600;
}

.code-pre {
  margin: 0;
  padding: 12px 14px;
  background: var(--hm-code-bg);
  color: var(--hm-code-text);
  font-size: 12px;
  line-height: 1.55;
  overflow-x: auto;
  max-height: 360px;
}

.tips-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(340px, 1fr));
  gap: 16px;
}

.tip-card {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.tip-card h3 {
  margin: 0;
  font-size: 15.5px;
}

.tip-icon {
  width: 36px;
  height: 36px;
  border-radius: 10px;
  background: var(--hm-teal-soft);
  color: var(--el-color-primary);
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.bullet-list {
  margin: 0;
  padding-left: 18px;
  font-size: 13px;
  line-height: 1.7;
  color: var(--hm-text);
}

.bullet-list li + li {
  margin-top: 4px;
}
</style>
