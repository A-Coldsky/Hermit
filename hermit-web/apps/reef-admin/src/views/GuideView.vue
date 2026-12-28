<script setup lang="ts">
import {
  ArrowRight,
  Box,
  Checked,
  CircleCheck,
  CopyDocument,
  Document,
  Download,
  FolderOpened,
  Key,
  Lock,
  MagicStick,
  Monitor,
  Setting,
  Tickets,
  Warning,
  ZoomIn,
} from '@element-plus/icons-vue'
import { computed, nextTick, onMounted, reactive, ref } from 'vue'
import MascotCrab from '@shared/components/MascotCrab.vue'
import MascotReef from '@shared/components/MascotReef.vue'
import MascotShell from '@shared/components/MascotShell.vue'
import PageHeader from '@shared/components/PageHeader.vue'
import { copyText } from '@shared/format'
import { api } from '../api'
import { isAdmin } from '../auth'

import shotDownload from '../assets/guide/reef_crab_download.webp'
import shotTokenBootstrap from '../assets/guide/reef_token_bootstrap.webp'
import shotCrabReef from '../assets/guide/crab_reef_connect.webp'
import shotCrabConches from '../assets/guide/crab_conch_account.webp'
import shotCrabApiKeyCreate from '../assets/guide/crab_apikey_create.webp'
import shotCrabApiKeys from '../assets/guide/crab_apikey_mcp.webp'
import shotCrabTasksConfirm from '../assets/guide/crab_tasks_confirm.webp'
import shotDashboard from '../assets/guide/reef_dashboard_notice.webp'
import shotApproval from '../assets/guide/reef_rule_approval.webp'
import shotCrabRecorder from '../assets/guide/crab_browser_recorder.webp'
import shotCrabManualDrawer from '../assets/guide/crab_manual_drawer.webp'

type TabKey = 'quickstart' | 'subscribe' | 'authoring' | 'intranet'
type AgentClientKey = 'claude' | 'opencode' | 'cursor' | 'codex' | 'curl'

const activeTab = ref<TabKey>('quickstart')
const activeClient = ref<AgentClientKey>('claude')
const visitedTabs = reactive<Record<TabKey, boolean>>({
  quickstart: true,
  subscribe: false,
  authoring: false,
  intranet: false,
})

function selectTab(tab: TabKey) {
  visitedTabs[tab] = true
  activeTab.value = tab
}

const allScreenshots = [
  shotDownload,
  shotTokenBootstrap,
  shotCrabReef,
  shotCrabConches,
  shotCrabApiKeyCreate,
  shotCrabApiKeys,
  shotCrabTasksConfirm,
  shotDashboard,
  shotApproval,
  shotCrabRecorder,
  shotCrabManualDrawer,
]

const tabs: { key: TabKey; badge: string; title: string; subtitle: string }[] = [
  {
    key: 'quickstart',
    badge: '必读 · 6 步通关',
    title: '新手手把手操作手册',
    subtitle: '从下载 Crab、配令牌到接入 Agent 一次走通',
  },
  {
    key: 'subscribe',
    badge: '安全与权限',
    title: 'Key 权限搭配与高风险审批',
    subtitle: '三种 Key 方案、控制台强确认审批与 Prompt Cache',
  },
  {
    key: 'authoring',
    badge: '规则开发',
    title: '编写本地规则与审批发布',
    subtitle: '浏览器录制、健康检查、人工说明与 Reef 审批签发',
  },
  {
    key: 'intranet',
    badge: '内网进阶',
    title: '企业内网进阶场景速查',
    subtitle: 'SSO 跳转、自签证书、共享身份、文件分片与原生 MCP',
  },
]

const handbookSteps = [
  { id: 'handbook-step-1', num: '1', product: 'reef', short: 'Reef 下载 Crab' },
  { id: 'handbook-step-2', num: '2', product: 'reef', short: 'Reef 生成令牌' },
  { id: 'handbook-step-3', num: '3', product: 'crab', short: '启动并连接 Reef' },
  { id: 'handbook-step-4', num: '4', product: 'crab', short: '订阅并配业务账号' },
  { id: 'handbook-step-5', num: '5', product: 'crab', short: 'Crab 创建 API Key' },
  { id: 'handbook-step-6', num: '6', product: 'crab', short: '接入 Agent 并验收' },
] as const

async function jumpToStep(id: string) {
  if (activeTab.value !== 'quickstart') {
    selectTab('quickstart')
    await nextTick()
  }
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
    tip: '适合定时脚本、CI 或非 MCP 程序调用；多账号规则包可加请求头 -H "X-Hermit-Account: 账号名" 指定账号，高风险强确认能力可附带 -H "X-Hermit-Reason: 审批说明"。',
  },
]

const verifyPrompt = '帮我看看 Hermit 里有哪些已接入的系统？'

const sampleRuleYaml = `conch: demo_oa
version: 1.1.0
driver: http
min_crab_version: 1.21.0
base_url: "https://oa.example.internal"
title: 协同办公 OA（示例）
description: 查询待办审批列表，并支持高风险大额审批的控制台强确认。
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

health_check:
  - action: list_todo
    input: { page: 1 }

actions:
  list_todo:
    title: 查询待办审批
    description: 获取当前账号待处理的审批单。
    manual: |
      帮你按页码查看当前账号下的待办审批单据列表。

      - **适用场景**：每日巡检待办、查找需要处理的报销单编号。
      - **操作影响**：只读查询，不会审批或修改任何数据。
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
    notes: 返回空数组表示当前暂无待办；需要审批单号时先调用本能力再调用 approve_expense。
    related: [approve_expense]
    idempotent: true
    mcp: { read_only: true }

  approve_expense:
    title: 批准大额报销单
    description: 通过指定编号的大额报销审批单。
    manual: |
      核对发票编号、收款方与预算归属无误后，正式批准指定编号的大额报销单。

      - **操作影响**：不可逆写操作，提交后直接进入财务打款流程。
      - **强确认保护**：已开启控制台强确认，调用时需在 Crab「待办事项」核对参数并人工放行。
    input:
      bill_id: { type: string, required: true, description: 报销单编号 }
    steps:
      - request:
          method: POST
          path: /api/expense/approve
          json: { billId: "{{input.bill_id}}" }
      - extract:
          status: { jsonpath: "$.status" }
    output:
      status: { type: string, description: 审批结果, value: "{{status}}" }
    examples:
      - input: { bill_id: "OA-1024" }
        output: { status: "APPROVED" }
    notes: 不可逆操作，调用前先用 list_todo 核实 bill_id，并附带 reason 说明金额与单号供控制台人工放行。
    related: [list_todo]
    idempotent: false
    mcp:
      destructive: true
      console_confirm: true`

const submissionLabel = computed(() => (isAdmin.value ? '前往规则审批' : '前往规则提交'))
</script>

<template>
  <div class="guide-page">
    <PageHeader
      title="使用教程 · 新手操作手册"
      description="对齐最新 Reef / Crab 桌面界面与 v1.21.0 能力，从下载客户端到高风险审批一次掌握"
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
        @click="selectTab(tab.key)"
      >
        <span class="scenario-badge">{{ tab.badge }}</span>
        <strong>{{ tab.title }}</strong>
        <span class="scenario-sub">{{ tab.subtitle }}</span>
      </button>
    </div>

    <!-- 场景 1：完整 6 步新手手把手操作手册 -->
    <section v-show="activeTab === 'quickstart'" class="guide-section" data-test="guide-panel-quickstart">
      <!-- 开始前先看懂：两把 Key 区别 + 6 步快速跳转 + 架构图 + 桌面效率提示 -->
      <div class="hm-card overview-card">
        <div class="hm-card-title">
          <span>开始前先看清：两把钥匙与两端分工</span>
          <el-tag type="success" effect="plain">账号密码永不出本机</el-tag>
        </div>
        <p class="lead">
          新界面用 <strong>深蓝侧边栏（Reef 管理端）</strong> 和 <strong>深海青侧边栏（本机 Crab 控制台）</strong> 区分两端操作；全流程只需配置两把钥匙，按步骤顺序走完即可：
        </p>

        <div class="two-keys-grid" data-test="guide-two-keys">
          <div class="key-card key-reef">
            <div class="key-card-head">
              <span class="key-pill reef">钥匙 ① · 第 2–3 步</span>
              <strong>Reef 接入令牌（初始化 JSON）</strong>
            </div>
            <ul class="key-meta">
              <li><span>生成位置：</span>Reef <strong>「观测与接入 → 我的令牌」</strong>（前缀 <code class="mono">hat_</code>）</li>
              <li><span>填写位置：</span>本机 Crab <strong>「系统设置 → 连接 Reef」</strong>（整份导入）</li>
              <li><span>用途：</span>连接 Reef、信任签名公钥、拉取规则包目录</li>
            </ul>
          </div>
          <div class="key-card key-crab">
            <div class="key-card-head">
              <span class="key-pill crab">钥匙 ② · 第 5–6 步</span>
              <strong>Crab API Key</strong>
            </div>
            <ul class="key-meta">
              <li><span>生成位置：</span>本机 Crab <strong>「调用与开发 → API Key」</strong>（前缀 <code class="mono">hk_</code>）</li>
              <li><span>填写位置：</span>AI 客户端 / Agent（Claude Code、OpenCode、Cursor 等）</li>
              <li><span>用途：</span>按最小权限授权 AI 通过 MCP / HTTP 调用本机能力</li>
            </ul>
          </div>
        </div>

        <nav class="step-roadmap" aria-label="新手 6 步操作导航" data-test="guide-roadmap">
          <button
            v-for="s in handbookSteps"
            :key="s.id"
            type="button"
            class="roadmap-pill"
            :class="`is-${s.product}`"
            @click="jumpToStep(s.id)"
          >
            <span class="roadmap-num">{{ s.num }}</span>
            <span>{{ s.short }}</span>
          </button>
        </nav>

        <div class="diagram-wrap" aria-label="Reef 与 Crab 分工架构图">
          <svg viewBox="0 0 920 214" class="diagram-svg" role="img">
            <defs>
              <marker id="arrow-reef" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
                <path d="M 0 1 L 10 5 L 0 9 z" fill="var(--el-color-primary)" />
              </marker>
              <marker id="arrow-crab" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
                <path d="M 0 1 L 10 5 L 0 9 z" fill="var(--hm-info)" />
              </marker>
              <marker id="arrow-muted" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
                <path d="M 0 1 L 10 5 L 0 9 z" fill="var(--hm-muted)" />
              </marker>
            </defs>
            <!-- Reef -->
            <rect x="16" y="32" width="238" height="148" rx="16" class="svg-box svg-box-reef" />
            <g transform="translate(212 38) scale(0.46)"><MascotReef :bubbles="false" /></g>
            <text x="34" y="64" class="svg-title">Reef 管理端（团队共用）</text>
            <text x="34" y="90" class="svg-desc">· 提供 Crab JAR 下载</text>
            <text x="34" y="112" class="svg-desc">· 签发 Reef 接入令牌（JSON）</text>
            <text x="34" y="134" class="svg-desc">· 分发 Ed25519 签名规则包</text>
            <text x="34" y="156" class="svg-desc">· 汇总脱敏调用趋势（Tide）</text>

            <!-- Arrow Reef -> Crab -->
            <line x1="254" y1="88" x2="342" y2="88" stroke="var(--el-color-primary)" stroke-width="2" marker-end="url(#arrow-reef)" />
            <text x="298" y="78" text-anchor="middle" class="svg-edge svg-edge-reef">初始化 JSON</text>
            <line x1="342" y1="128" x2="254" y2="128" stroke="var(--hm-muted)" stroke-width="1.6" stroke-dasharray="5 4" marker-end="url(#arrow-muted)" />
            <text x="298" y="146" text-anchor="middle" class="svg-edge-muted">同步 / 上报</text>

            <!-- Crab -->
            <rect x="346" y="20" width="262" height="172" rx="16" class="svg-box svg-box-crab" />
            <g transform="translate(566 26) scale(0.46)">
              <MascotShell />
              <MascotCrab />
            </g>
            <text x="364" y="52" class="svg-title">本机 Crab（JDK 17 单 JAR）</text>
            <text x="364" y="78" class="svg-desc">· 监听 127.0.0.1:7777（仅本机）</text>
            <text x="364" y="100" class="svg-desc">· 本地加密存业务账号与 Cookie</text>
            <text x="364" y="122" class="svg-desc">· 签发受限 API Key（hk_...）</text>
            <text x="364" y="144" class="svg-desc">· 「待办事项」处理验证码与强确认</text>
            <rect x="364" y="158" width="174" height="22" rx="11" class="svg-pill-crab" />
            <text x="451" y="173" text-anchor="middle" class="svg-pill-crab-text">业务密码永不上传 Reef</text>

            <!-- Arrow Crab -> Agent / Legacy OA -->
            <line x1="608" y1="106" x2="690" y2="106" stroke="var(--hm-info)" stroke-width="2" marker-end="url(#arrow-crab)" />
            <text x="649" y="96" text-anchor="middle" class="svg-edge svg-edge-crab">Bearer hk_</text>
            <text x="649" y="124" text-anchor="middle" class="svg-edge-muted">MCP / HTTP</text>

            <!-- Agent & OA -->
            <rect x="694" y="40" width="210" height="132" rx="16" class="svg-box" />
            <text x="712" y="72" class="svg-title">AI Agent &amp; 内网系统</text>
            <text x="712" y="98" class="svg-desc">· Claude / OpenCode / Cursor</text>
            <text x="712" y="120" class="svg-desc">· 只拿 hk_ Key 调用能力</text>
            <text x="712" y="142" class="svg-desc">· Crab 自动登录内网 OA/ERP</text>
          </svg>
        </div>

        <div class="desktop-tips">
          <div class="desktop-tip-item">
            <el-icon><Monitor /></el-icon>
            <span><strong>快速跳转：</strong>两端顶栏支持 <kbd>Ctrl K</kbd> / <kbd>⌘K</kbd> 模糊搜索并一键跳转任意功能页。</span>
          </div>
          <div class="desktop-tip-item">
            <el-icon><Checked /></el-icon>
            <span><strong>待办收口：</strong>高风险调用审批、登录验证码、账号异常与规则更新均集中在 Crab「待办事项」。</span>
          </div>
        </div>
      </div>

      <div class="steps-stack">
        <!-- 步骤 1 -->
        <article id="handbook-step-1" class="hm-card step-block" data-test="handbook-step-1">
          <div class="step-header">
            <span class="step-index is-reef">步骤 1 / 6 · Reef</span>
            <h3>在 Reef 下载 Crab 客户端（确认 JDK 17）</h3>
            <el-button class="step-jump" size="small" type="primary" plain :icon="Download" @click="$router.push('/crab')">
              前往「下载 Crab」
            </el-button>
          </div>
          <ol class="action-list">
            <li>
              在 Reef 左侧 <strong>「客户端与文档 → 下载 Crab」</strong> 点击 <strong>「下载可执行 JAR 包」</strong>，将
              <code class="mono">{{ jarName }}</code> 保存到固定目录（如 <code class="mono">~/hermit/</code> 或 <code class="mono">D:\hermit\</code>）。
              <span class="hm-muted">（Windows 如提示拦截，选「保留」并核对页面展示的 SHA-256 校验和。）</span>
            </li>
            <li>在终端 / PowerShell 运行以下命令确认 Java 版本：</li>
          </ol>
          <div class="cmd-box compact-cmd">
            <code class="mono">java -version</code>
            <el-button text size="small" :icon="CopyDocument" @click="copyText('java -version', '命令已复制')">复制</el-button>
          </div>
          <div class="callout ok">
            <el-icon><CircleCheck /></el-icon>
            <span>
              <strong>验收：</strong>输出为 Java <code class="mono">17</code> 或更高版本即可；不足请先安装 JDK 17 LTS。
            </span>
          </div>
          <figure class="shot-card single">
            <el-image
              :src="shotDownload"
              :preview-src-list="allScreenshots"
              :initial-index="0"
              fit="cover"
              lazy
              class="shot-img shot-img-std"
              alt="Reef 下载 Crab 客户端新版界面截图"
            />
            <figcaption>
              <span class="shot-caption-text">
                <span class="shot-env is-reef">Reef 管理端</span>
                <span>「下载 Crab」页：点「下载可执行 JAR 包」获取独立客户端，下方提供三步快速启动指引</span>
              </span>
              <el-icon class="shot-zoom"><ZoomIn /></el-icon>
            </figcaption>
          </figure>
        </article>

        <!-- 步骤 2 -->
        <article id="handbook-step-2" class="hm-card step-block" data-test="handbook-step-2">
          <div class="step-header">
            <span class="step-index is-reef">步骤 2 / 6 · Reef</span>
            <h3>在 Reef 生成接入令牌与「初始化 JSON」（钥匙 ①）</h3>
            <el-button class="step-jump" size="small" type="primary" plain :icon="Tickets" @click="$router.push('/tokens')">
              前往「我的令牌」
            </el-button>
          </div>
          <ol class="action-list">
            <li>在 Reef 左侧进入 <strong>「观测与接入 → 我的令牌」</strong>，点右上角 <strong>「生成令牌」</strong>。</li>
            <li>填写设备名称（如 <code class="mono">办公电脑-Mac</code>），点击 <strong>「生成」</strong>。</li>
            <li>在「令牌已生成」弹窗中核对 <strong>「Reef 访问地址」</strong>（若本机 Crab 需通过内网域名或不同端口访问 Reef，先在此修改）。</li>
            <li>
              点击 <strong>「复制 JSON」</strong>（或 <strong>「下载初始化 JSON」</strong>），JSON 已包含 Reef 地址、个人连接令牌与签名公钥。
            </li>
          </ol>
          <div class="callout warn">
            <el-icon><Warning /></el-icon>
            <span>
              <strong>提示：</strong>令牌明文只在弹窗显示<strong>一次</strong>，关闭后无法找回；遗漏可吊销后重建。
            </span>
          </div>
          <figure class="shot-card single">
            <el-image
              :src="shotTokenBootstrap"
              :preview-src-list="allScreenshots"
              :initial-index="1"
              fit="cover"
              lazy
              class="shot-img shot-img-std"
              alt="Reef 我的令牌生成初始化 JSON 弹窗截图"
            />
            <figcaption>
              <span class="shot-caption-text">
                <span class="shot-env is-reef">Reef 管理端</span>
                <span>「我的令牌 → 令牌已生成」：核对访问地址后点「复制 JSON」或「下载初始化 JSON」</span>
              </span>
              <el-icon class="shot-zoom"><ZoomIn /></el-icon>
            </figcaption>
          </figure>
        </article>

        <!-- 步骤 3 -->
        <article id="handbook-step-3" class="hm-card step-block" data-test="handbook-step-3">
          <div class="step-header">
            <span class="step-index is-crab">步骤 3 / 6 · Crab</span>
            <h3>本机启动 Crab，并导入初始化 JSON 连接 Reef</h3>
          </div>
          <ol class="action-list">
            <li>在终端进入 JAR 所在目录，执行启动命令：</li>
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
              终端打印 <code class="mono">listening on 127.0.0.1:7777</code> 即启动成功，<strong>保持窗口运行</strong>（数据默认存于 <code class="mono">~/.hermit</code>，Windows 为 <code class="mono">%USERPROFILE%\.hermit</code>）。
            </li>
            <li>
              浏览器打开本机控制台：
              <span class="inline-copy">
                <code class="mono">{{ crabConsoleUrl }}</code>
                <el-button text size="small" :icon="CopyDocument" @click="copyText(crabConsoleUrl, '控制台地址已复制')">复制</el-button>
              </span>
            </li>
            <li>
              <strong>导入第 2 步的初始化 JSON</strong>：首次打开会在引导弹窗直接粘贴导入，后续可在左侧 <strong>「系统 → 系统设置 → 连接 Reef」</strong> 导入、切换或管理多个 Reef 连接。
            </li>
          </ol>
          <div class="callout ok">
            <el-icon><CircleCheck /></el-icon>
            <span>
              <strong>验收：</strong>页面显示 <strong>「已连接 Reef」</strong>、令牌前缀与<strong>签名公钥指纹</strong>，顶栏亮起绿色 Reef 连接徽标并开始同步规则包目录。
            </span>
          </div>
          <figure class="shot-card single">
            <el-image
              :src="shotCrabReef"
              :preview-src-list="allScreenshots"
              :initial-index="2"
              fit="cover"
              lazy
              class="shot-img shot-img-std"
              alt="Crab 本机控制台系统设置连接 Reef 界面截图"
            />
            <figcaption>
              <span class="shot-caption-text">
                <span class="shot-env is-crab">Crab 控制台</span>
                <span>「系统设置 → 连接 Reef」：导入后显示「已连接 Reef」、令牌归属与签名公钥指纹</span>
              </span>
              <el-icon class="shot-zoom"><ZoomIn /></el-icon>
            </figcaption>
          </figure>
        </article>

        <!-- 步骤 4 -->
        <article id="handbook-step-4" class="hm-card step-block" data-test="handbook-step-4">
          <div class="step-header">
            <span class="step-index is-crab">步骤 4 / 6 · Crab</span>
            <h3>在 Crab 订阅规则包并配置业务账号</h3>
          </div>
          <ol class="action-list">
            <li>在 Crab 左侧进入 <strong>「规则与身份 → 可订阅规则包」</strong>，找到所需系统并点 <strong>「订阅」</strong>（自动验签安装；带包级说明的可先点 <strong>「使用说明」</strong> 打开抽屉阅读接入注意事项）。</li>
            <li>进入 <strong>「规则包与账号」</strong>（支持卡片 / 紧凑视图切换与 <kbd>/</kbd> 快捷键检索），点击对应规则包的 <strong>「管理」</strong>；在「能力」页签点击能力旁的 <strong>「使用说明」</strong> 胶囊（或直接点击整行）即可打开纯人工阅读抽屉。</li>
            <li>点 <strong>「新建账号」</strong>（如 <code class="mono">work</code>），填写业务系统用户名、密码或令牌并保存（敏感字段仅加密存于本机）。</li>
            <li>点击 <strong>「测试登录」</strong> 验证连通（声明了 <code class="mono">health_check</code> 的包还可点 <strong>「健康检查」</strong> 一键校验只读能力；遇内网自签证书见「企业内网进阶场景速查」）。</li>
          </ol>
          <div class="callout ok">
            <el-icon><CircleCheck /></el-icon>
            <span>
              <strong>验收：</strong>卡片状态变为 <strong>「可用：可以通过 OpenAPI 和 MCP 调用」</strong>，下一步创建 API Key 时即可勾选该规则包。
            </span>
          </div>
          <figure class="shot-card single">
            <el-image
              :src="shotCrabConches"
              :preview-src-list="allScreenshots"
              :initial-index="3"
              fit="cover"
              lazy
              class="shot-img shot-img-std"
              alt="Crab 规则包与账号管理新版界面截图"
            />
            <figcaption>
              <span class="shot-caption-text">
                <span class="shot-env is-crab">Crab 控制台</span>
                <span>「规则包与账号」：支持订阅/本地切换、类型筛选、紧凑列表与一键更新</span>
              </span>
              <el-icon class="shot-zoom"><ZoomIn /></el-icon>
            </figcaption>
          </figure>
        </article>

        <!-- 步骤 5 -->
        <article id="handbook-step-5" class="hm-card step-block" data-test="handbook-step-5">
          <div class="step-header">
            <span class="step-index is-crab">步骤 5 / 6 · Crab</span>
            <h3>在 Crab 创建 API Key（钥匙 ②，供 Agent 使用）</h3>
          </div>
          <ol class="action-list">
            <li>在 Crab 左侧进入 <strong>「调用与开发 → API Key」</strong>，点击右上角 <strong>「创建 API Key」</strong>。</li>
            <li>
              按推荐最小权限填写：
              <ul class="sub-list">
                <li><strong>名称</strong>：如 <code class="mono">claude-code-日常</code>；</li>
                <li><strong>只允许调用只读能力</strong>：日常查数据建议保持勾选；需要提交/审批等写操作时再取消；</li>
                <li><strong>范围</strong>：选 <strong>「指定规则包、分组或能力」</strong> 并勾选第 4 步订阅的包（后续随时可点 <strong>「编辑」</strong> 在线增减，不换 Key）；</li>
                <li><strong>开发者工具（写规则包用）</strong>：位于弹窗最底部的高级区域，日常使用者无需勾选，写本地规则包时另建专用 Key。</li>
              </ul>
            </li>
            <li>
              点 <strong>「创建」</strong> 后，立即复制保存完整的 <code class="mono">hk_...</code> 明文（仅显示一次）。
            </li>
          </ol>
          <div class="shot-grid cols-2">
            <figure class="shot-card">
              <el-image
                :src="shotCrabApiKeyCreate"
                :preview-src-list="allScreenshots"
                :initial-index="4"
                fit="cover"
                lazy
                class="shot-img shot-img-std"
                alt="Crab 创建 API Key 弹窗截图"
              />
              <figcaption>
                <span class="shot-caption-text">
                  <span class="shot-env is-crab">Crab</span>
                  <span>① 创建弹窗：默认勾选只读并指定规则包，开发者工具安全收在底部</span>
                </span>
                <el-icon class="shot-zoom"><ZoomIn /></el-icon>
              </figcaption>
            </figure>
            <figure class="shot-card">
              <el-image
                :src="shotCrabApiKeys"
                :preview-src-list="allScreenshots"
                :initial-index="5"
                fit="cover"
                lazy
                class="shot-img shot-img-std"
                alt="Crab API Key 列表与 Agent 接入提示词截图"
              />
              <figcaption>
                <span class="shot-caption-text">
                  <span class="shot-env is-crab">Crab</span>
                  <span>② API Key 页：一键复制「Agent 接入提示词」，列表随时「编辑」权限</span>
                </span>
                <el-icon class="shot-zoom"><ZoomIn /></el-icon>
              </figcaption>
            </figure>
          </div>
        </article>

        <!-- 步骤 6 -->
        <article id="handbook-step-6" class="hm-card step-block" data-test="handbook-step-6">
          <div class="step-header">
            <span class="step-index is-crab">步骤 6 / 6 · Agent</span>
            <h3>接入 AI 客户端 / Agent 并对话验收</h3>
          </div>

          <div class="method-box recommended">
            <div class="method-head">
              <el-tag type="success" effect="dark" size="small">方式 A · 推荐</el-tag>
              <strong>复制「Agent 接入提示词」，让 AI 自动写入配置</strong>
            </div>
            <ol class="action-list">
              <li>在 Crab <strong>「API Key」</strong> 页顶部复制「Agent 接入提示词」发给 AI 客户端。</li>
              <li>AI 会按客户端格式写入 <code class="mono">http://127.0.0.1:7777/mcp</code> 并预留 <code class="mono">&lt;API Key&gt;</code> 占位符。</li>
              <li>手动打开该配置文件，将占位符替换为第 5 步的 <code class="mono">hk_...</code> 并保存（<strong>切勿把 Key 明文发进聊天框</strong>），重启或刷新 MCP。</li>
            </ol>
          </div>

          <div class="method-box">
            <div class="method-head">
              <el-tag type="info" effect="plain" size="small">方式 B · 手动配置</el-tag>
              <strong>按客户端复制配置并替换 <code class="mono">hk_...</code></strong>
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
                <strong>最后一步 · 对话验收：</strong>在 AI 客户端里新开对话发送下面这句话：
              </div>
              <div class="cmd-box compact-cmd">
                <code class="mono">{{ verifyPrompt }}</code>
                <el-button text size="small" :icon="CopyDocument" @click="copyText(verifyPrompt, '验收话术已复制')">复制</el-button>
              </div>
              <div class="hm-muted">
                如果 AI 列出了你在第 4 步订阅的系统，且在 Crab 左侧 <strong>「调用与开发 → 调用记录」</strong> 中看到成功记录，说明已全链路打通。
              </div>
            </div>
          </div>

          <div class="trouble-box">
            <div class="trouble-title">常见卡点排查</div>
            <ul class="bullet-list">
              <li><strong>AI 报 401 / 认证失败：</strong>检查配置文件里的 <code class="mono">&lt;API Key&gt;</code> 是否忘了替换为真实的 <code class="mono">hk_...</code>，或 <code class="mono">Bearer</code> 与 Key 之间少了空格。</li>
              <li><strong>连接失败 / Connection refused：</strong>检查第 3 步运行 <code class="mono">java -jar ... serve</code> 的终端窗口是否不小心关掉了。</li>
              <li><strong>OpenCode 提示需要 OAuth 登录：</strong>确认配置写在 <code class="mono">mcp.servers.hermit</code>（v1 为 <code class="mono">mcp.hermit</code>）且包含 <code class="mono">"oauth": false</code>；若曾报错，先执行 <code class="mono">opencode mcp logout hermit</code> 清理旧缓存再重连。</li>
              <li><strong>调用高风险能力返回 409 等待确认：</strong>属于正常安全拦截，按提示打开 Crab <strong>「待办事项」</strong> 核对参数并点击「批准本次调用」后让 AI 重试即可。</li>
            </ul>
          </div>
        </article>
      </div>
    </section>

    <!-- 场景 2：Key 权限搭配与高风险审批 -->
    <section v-if="visitedTabs.subscribe" v-show="activeTab === 'subscribe'" class="guide-section" data-test="guide-panel-subscribe">
      <div class="hm-card">
        <div class="hm-card-title">
          <span>AI / 自动化脚本如何通过 Crab 安全调用内网系统</span>
          <el-tag type="primary" effect="plain">最小权限 + 控制台强确认</el-tag>
        </div>
        <div class="diagram-wrap" aria-label="AI 通过 Crab 调用老系统流程图">
          <svg viewBox="0 0 900 172" class="diagram-svg" role="img">
            <defs>
              <marker id="arrow-s2" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
                <path d="M 0 1 L 10 5 L 0 9 z" fill="var(--hm-info)" />
              </marker>
            </defs>
            <rect x="18" y="30" width="212" height="112" rx="16" class="svg-box" />
            <text x="38" y="60" class="svg-title">AI 客户端 / 内部脚本</text>
            <text x="38" y="86" class="svg-desc">· Claude / OpenCode / Cursor</text>
            <text x="38" y="108" class="svg-desc">· 仅持有受限 API Key</text>
            <text x="38" y="128" class="svg-desc">· 看不到 OA 密码与 Cookie</text>

            <line x1="230" y1="86" x2="314" y2="86" stroke="var(--hm-info)" stroke-width="2" marker-end="url(#arrow-s2)" />
            <text x="272" y="75" text-anchor="middle" class="svg-edge svg-edge-crab">MCP / HTTP</text>
            <text x="272" y="104" text-anchor="middle" class="svg-edge-muted">Bearer hk_...</text>

            <rect x="318" y="16" width="286" height="140" rx="16" class="svg-box svg-box-crab" />
            <text x="338" y="46" class="svg-title">Crab 权限网关 &amp; 规则引擎</text>
            <text x="338" y="72" class="svg-desc">1. 校验 Key 范围与只读限制</text>
            <text x="338" y="94" class="svg-desc">2. 高风险能力转「待办事项」人工放行</text>
            <text x="338" y="116" class="svg-desc">3. 会话失效时自动重登续期</text>
            <text x="338" y="138" class="svg-desc">4. 自动脱敏密码 / Cookie 后返回</text>

            <line x1="604" y1="86" x2="684" y2="86" stroke="var(--hm-info)" stroke-width="2" marker-end="url(#arrow-s2)" />
            <text x="644" y="75" text-anchor="middle" class="svg-edge svg-edge-crab">执行步骤</text>
            <text x="644" y="104" text-anchor="middle" class="svg-edge-muted">结构化 JSON</text>

            <rect x="688" y="34" width="194" height="104" rx="16" class="svg-box" />
            <text x="708" y="66" class="svg-title">目标业务系统</text>
            <text x="708" y="92" class="svg-desc">· 返回 HTML / JSON / XML</text>
            <text x="708" y="114" class="svg-desc">· 或附件文件流下载</text>
          </svg>
        </div>
      </div>

      <div class="hm-card step-block">
        <div class="step-header">
          <span class="step-index is-crab">推荐方案</span>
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
              <li>敏感能力由 MCP 客户端确认；标记 <code class="mono">console_confirm</code> 的高风险能力必须到 Crab 控制台审批</li>
              <li>适用：需要 AI 帮忙提交表单、审批、发起付款</li>
            </ul>
          </div>
          <div class="preset-card">
            <div class="preset-head">
              <el-icon><MagicStick /></el-icon>
              <strong>规则开发 Key（写规则专用）</strong>
            </div>
            <ul class="bullet-list">
              <li>取消只读 + 勾选 <strong>全部权限</strong> + 勾选底部的 <strong>开发者工具（写规则包用）</strong></li>
              <li>日常只需在 Crab 概览开关「开发者模式」，无需来回换 Key</li>
              <li>适用：让 AI 读取浏览器录制快照、编写与试跑本地规则包</li>
            </ul>
          </div>
        </div>
        <p class="step-tip">
          在线调整无需换 Key：后续新订阅了规则包，直接在 Crab「API Key」列表点对应 Key 的 <strong>「编辑」</strong> 即可增减规则包、分组或能力范围并立即生效（不改变原有 <code class="mono">hk_...</code> Key）。
        </p>
      </div>

      <!-- 新增：高风险能力控制台强确认（1.21.0） -->
      <div class="hm-card step-block" data-test="guide-console-confirm">
        <div class="step-header">
          <span class="step-index is-danger">高风险防护 · v1.21.0</span>
          <h3>高风险能力控制台强确认（<code class="mono">mcp.console_confirm: true</code>）与待办审批</h3>
        </div>
        <p class="step-text">
          对大额付款、删库、权限变更等极端高风险能力，规则作者可在能力定义中加上 <code class="mono">mcp.console_confirm: true</code>。
          无论调用方是否开启了自动批准、传了 <code class="mono">X-Hermit-Confirm: true</code>，都<strong>无法绕过本机真人的带外审批</strong>：
        </p>
        <ul class="bullet-list">
          <li><strong>拦截挂单：</strong>AI 或 HTTP 脚本调用时返回 <code class="mono">409 CONSOLE_CONFIRM_REQUIRED</code>，并在 Crab 左侧 <strong>「工作台 → 待办事项（实时等待）」</strong> 生成一条 5 分钟有效的审批单（支持按分类分段与关键词筛选）。</li>
          <li><strong>审批说明（仅强确认能力可用）：</strong>AI 仅在调用需要强确认的能力时，才可附带调用原因（MCP 目录模式 <code class="mono">reason</code>、直接模式 <code class="mono">reason</code> / 同名冲突时 <code class="mono">hermit_reason</code>、HTTP 请求头 <code class="mono">X-Hermit-Reason</code>，最多 300 字）；页面明确标注「AI 提供 · 仅供参考，请以实际参数为准」，日常调用禁止携带该字段。</li>
          <li><strong>严格绑定原样参数：</strong>你在控制台核对脱敏参数后点「批准本次调用」，Crab 会签发 5 分钟一次性放行票据，严格绑定「规则包版本 + 账号 + Key + 规范化入参哈希」，AI 原样重试即可完成，改任何参数都会重新拦截。</li>
        </ul>
        <figure class="shot-card single">
          <el-image
            :src="shotCrabTasksConfirm"
            :preview-src-list="allScreenshots"
            :initial-index="6"
            fit="cover"
            lazy
            class="shot-img shot-img-tasks"
            alt="Crab 待办事项高风险控制台强确认审批界面截图"
          />
          <figcaption>
            <span class="shot-caption-text">
              <span class="shot-env is-crab">Crab 控制台</span>
              <span>「待办事项」：分段筛选实时等待 / 异常 / 更新，核对 AI 调用说明与参数后一键批准或拒绝</span>
            </span>
            <el-icon class="shot-zoom"><ZoomIn /></el-icon>
          </figcaption>
        </figure>
      </div>

      <div class="hm-card step-block">
        <div class="step-header">
          <span class="step-index is-reef">缓存友好</span>
          <h3>为什么接入后不用反复重启 AI 客户端？</h3>
        </div>
        <p class="step-text">
          Crab 默认采用<strong>恒定目录模式</strong>（<code class="mono">mcp.direct_limit: 0</code>，仅暴露 4–6 个固定工具），
          订阅、更新或停用规则包均无需重启 AI 客户端，也不会刷新工具列表导致 Prompt Cache 失效。
          当某个只读能力返回超大 JSON（默认超过 <code class="mono">128 KiB</code>）时，Crab 还会自动溢写到本机文件暂存区并返回紧凑预览与下载链接，保护上下文窗口。
        </p>
        <div class="inline-jump">
          <el-button type="primary" plain size="small" @click="jumpToStep('handbook-step-6')">
            查看 Claude Code / OpenCode / Cursor / Codex 分客户端配置
            <el-icon class="el-icon--right"><ArrowRight /></el-icon>
          </el-button>
        </div>
      </div>
    </section>

    <!-- 场景 3：编写规则与审批发布 -->
    <section v-if="visitedTabs.authoring" v-show="activeTab === 'authoring'" class="guide-section" data-test="guide-panel-authoring">
      <div class="hm-card">
        <div class="hm-card-title">
          <span>团队协作：本地开发 → 提交审批 → 签名发布</span>
          <el-tag type="warning" effect="plain">独立审批单 · 负责人防覆盖保护</el-tag>
        </div>
        <p class="lead">
          普通成员（<code class="mono">USER</code>）无需管理员权限，即可在本机调试好新规则包并附带自定义图标与 Markdown 人工使用说明提交到 Reef 审批队列。
          待审批记录独立存储、不会抢占正式版本号，且首次发布后自动绑定权威负责人防止他人误覆盖；管理员核对 Diff 差异与安全警告后一键完成 Ed25519 签名发布。
        </p>

        <div class="diagram-wrap" aria-label="规则包编写与审批发布流程图">
          <svg viewBox="0 0 880 156" class="diagram-svg" role="img">
            <defs>
              <marker id="arrow-s3" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
                <path d="M 0 1 L 10 5 L 0 9 z" fill="var(--el-color-primary)" />
              </marker>
            </defs>
            <rect x="16" y="34" width="180" height="88" rx="14" class="svg-box svg-box-crab" />
            <text x="34" y="64" class="svg-title">1. 本机录制与调试</text>
            <text x="34" y="88" class="svg-desc">浏览器录制 / 导入 HAR</text>
            <text x="34" y="108" class="svg-desc">AI 写规则、试跑与健康检查</text>

            <line x1="196" y1="78" x2="236" y2="78" stroke="var(--el-color-primary)" stroke-width="2" marker-end="url(#arrow-s3)" />

            <rect x="238" y="34" width="186" height="88" rx="14" class="svg-box svg-box-reef" />
            <text x="256" y="64" class="svg-title">2. 提交审批单</text>
            <text x="256" y="88" class="svg-desc">Crab 直提 / Reef 上传</text>
            <text x="256" y="108" class="svg-desc">附图标、人工说明，可撤回</text>

            <line x1="424" y1="78" x2="464" y2="78" stroke="var(--el-color-primary)" stroke-width="2" marker-end="url(#arrow-s3)" />

            <rect x="466" y="34" width="186" height="88" rx="14" class="svg-box svg-box-reef" />
            <text x="484" y="64" class="svg-title">3. 管理员审核</text>
            <text x="484" y="88" class="svg-desc">核对 Diff &amp; 强确认变化</text>
            <text x="484" y="108" class="svg-desc">查看安全警告与 YAML</text>

            <line x1="652" y1="62" x2="692" y2="48" stroke="var(--hm-success)" stroke-width="2" marker-end="url(#arrow-s3)" />
            <line x1="652" y1="94" x2="692" y2="108" stroke="var(--hm-danger)" stroke-width="1.6" stroke-dasharray="4 3" />

            <rect x="694" y="16" width="170" height="56" rx="12" class="svg-box svg-box-ok" />
            <text x="710" y="40" class="svg-title">批准并签名发布</text>
            <text x="710" y="58" class="svg-desc">进入正式目录供同步</text>

            <rect x="694" y="86" width="170" height="56" rx="12" class="svg-box svg-box-danger" />
            <text x="710" y="110" class="svg-title">写明原因驳回</text>
            <text x="710" y="128" class="svg-desc">修改后重新提交</text>
          </svg>
        </div>
      </div>

      <div class="steps-stack">
        <article class="hm-card step-block">
          <div class="step-header">
            <span class="step-index is-crab">步骤 1 · 录制抓包</span>
            <h3>录制抓包并一键交给 AI 生成规则（推荐，免手写 YAML）</h3>
          </div>
          <ul class="bullet-list">
            <li>在 Crab 概览开启「开发者模式」后进入左侧 <strong>「调用与开发 → 浏览器录制」</strong>，点「开始录制」自动拉起独立空白 Chrome/Edge。</li>
            <li>完成登录与业务操作后点「停止录制」，勾选业务请求并点「生成脱敏快照」（Cookie 与密码自动抹除；若业务字段如 <code class="mono">ticket</code>/<code class="mono">code</code> 被误伤，可点「核对脱敏字段后生成」选择性放行）。</li>
            <li>点「复制给 AI」即可让已接入 MCP 的 AI 分析接口、编写并校验本地规则包；无 Chrome 也可直接「导入本地 .har 文件」。</li>
          </ul>
          <p class="step-tip">
            注意：AI 写本地规则包需使用开启了<strong>「开发者工具（写规则包用）」</strong>、<strong>「全部权限」</strong>且未勾选<strong>「只允许调用只读能力」</strong>的本机 API Key。
          </p>
          <figure class="shot-card single shot-card-narrow">
            <el-image
              :src="shotCrabRecorder"
              :preview-src-list="allScreenshots"
              :initial-index="9"
              fit="contain"
              lazy
              class="shot-img shot-img-recorder"
              alt="Crab 浏览器录制与脱敏快照新版界面截图"
            />
            <figcaption>
              <span class="shot-caption-text">
                <span class="shot-env is-crab">Crab 控制台</span>
                <span>「浏览器录制」：自动过滤静态噪声、支持勾选请求生成快照后一键「复制给 AI」</span>
              </span>
              <el-icon class="shot-zoom"><ZoomIn /></el-icon>
            </figcaption>
          </figure>
        </article>

        <article class="hm-card step-block">
          <div class="step-header">
            <span class="step-index is-crab">步骤 2 · 调试与完善</span>
            <h3>本机试跑、区分给 AI 与给人看的说明（误删支持 3 天回收站恢复）</h3>
          </div>
          <p class="step-text">
            在 Crab「规则包与账号」进入本地包详情可上传自定义图标、配置测试账号并试跑查看追踪，若声明了 <code class="mono">health_check</code> 还可一键执行健康检查（误删本地包 3 天内可在「回收站」恢复）。
            编写能力说明时注意区分面向 <strong>AI</strong> 与面向 <strong>人类</strong> 的两套字段：
          </p>
          <ul class="bullet-list">
            <li><strong>给 AI 看（进 MCP 与检索）：</strong><code class="mono">description</code> 写业务语义与同义词；<code class="mono">notes</code> 用一两句话写调用前约束、前置能力顺序或空结果含义（勿把给规则作者看的 YAML 备注写进 <code class="mono">notes</code>）。</li>
            <li><strong>给人类看 · 能力抽屉（绝不进 MCP）：</strong>写在 YAML 里的 <code class="mono">actions.&lt;name&gt;.manual</code>（支持轻量 Markdown，单条上限 4,000 字符 / 8 KiB；<code class="mono">min_crab_version &gt;= 1.19.0</code> 省略会给 <code class="mono">MISSING_MANUAL</code> 警告），在 Reef 与 Crab 规则包详情的「能力」页签点击 <strong>「使用说明」</strong> 打开抽屉阅读（未填的存量能力不展示入口）。</li>
            <li><strong>给人类看 · 整包说明（绝不进 MCP）：</strong>不写在 YAML 里，而是在 Reef 规则包详情页在线编辑，或在 Crab / Reef 提交审批弹窗的「使用说明」栏附带（上限 32,000 字符 / 64 KiB），适合写 VPN、账号格式与权限申请指引。</li>
          </ul>
          <figure class="shot-card single">
            <el-image
              :src="shotCrabManualDrawer"
              :preview-src-list="allScreenshots"
              :initial-index="10"
              fit="cover"
              lazy
              class="shot-img shot-img-std"
              alt="Crab 规则包详情点击使用说明打开能力 manual 抽屉截图"
            />
            <figcaption>
              <span class="shot-caption-text">
                <span class="shot-env is-crab">Crab 控制台</span>
                <span>规则包详情「能力」页签：点能力旁的「使用说明」（或点击整行）打开纯人工阅读抽屉，顶部可展开整包说明</span>
              </span>
              <el-icon class="shot-zoom"><ZoomIn /></el-icon>
            </figcaption>
          </figure>
          <p class="step-tip">
            提示：高风险写入能力建议加上 <code class="mono">mcp.console_confirm: true</code>；验证无误后可点「提交到 Reef 审批」（需使用 Reef「我的令牌」生成的个人连接令牌，静态共享令牌无归属用户，无法直接提交）或「导出 YAML」手动上传。
          </p>
          <div class="code-card">
            <div class="code-head">
              <span>示例规则包模板（demo_oa.yaml · v1.21.0）</span>
              <el-button text size="small" :icon="CopyDocument" @click="copyText(sampleRuleYaml, '规则包模板已复制')">
                复制模板
              </el-button>
            </div>
            <pre class="code-pre mono">{{ sampleRuleYaml }}</pre>
          </div>
        </article>

        <article class="hm-card step-block">
          <div class="step-header">
            <span class="step-index is-reef">步骤 3 · 审批签发</span>
            <h3>在 Reef 提交审批并由管理员一键签发</h3>
          </div>
          <p class="step-text">
            进入 Reef 左侧 <strong>「工作台 → 规则提交 / 规则审批」</strong>，点击右上角「提交规则包」上传 YAML 或 ZIP，可一并上传自定义图标与包级 Markdown 使用说明并填写变更说明。
            若规则存在语法或安全错误（如明文密码、未声明凭证），Reef 会直接标出行号提示修改；
            校验通过后管理员会在右侧抽屉中看到版本差异（含「新增/移除控制台确认」高亮提示与健康检查变更）、附带说明、安全警告与 YAML 原文，一键「批准并发布」即可用 Reef 私钥签名上线。
          </p>
          <div class="shot-grid cols-2">
            <figure class="shot-card">
              <el-image
                :src="shotApproval"
                :preview-src-list="allScreenshots"
                :initial-index="8"
                fit="contain"
                lazy
                class="shot-img shot-img-approval"
                alt="Reef 规则审批详情抽屉新版截图"
              />
              <figcaption>
                <span class="shot-caption-text">
                  <span class="shot-env is-reef">Reef</span>
                  <span>「规则审批」抽屉：查看附带说明、强确认 Diff、警告并一键「批准并发布」</span>
                </span>
                <el-icon class="shot-zoom"><ZoomIn /></el-icon>
              </figcaption>
            </figure>
            <figure class="shot-card">
              <el-image
                :src="shotDashboard"
                :preview-src-list="allScreenshots"
                :initial-index="7"
                fit="contain"
                lazy
                class="shot-img shot-img-dashboard"
                alt="Reef 运行概览公共公告与趋势排行截图"
              />
              <figcaption>
                <span class="shot-caption-text">
                  <span class="shot-env is-reef">Reef</span>
                  <span>「运行概览」：发布公告通知团队，实时查看 7 天调用趋势与调用量排行</span>
                </span>
                <el-icon class="shot-zoom"><ZoomIn /></el-icon>
              </figcaption>
            </figure>
          </div>
        </article>
      </div>
    </section>

    <!-- 场景 4：企业内网进阶场景速查 -->
    <section v-if="visitedTabs.intranet" v-show="activeTab === 'intranet'" class="guide-section" data-test="guide-panel-intranet">
      <div class="tips-grid">
        <article class="hm-card tip-card">
          <div class="tip-icon is-reef"><el-icon :size="20"><Lock /></el-icon></div>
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
          <div class="tip-icon is-crab"><el-icon :size="20"><Setting /></el-icon></div>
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
          <div class="tip-icon is-reef"><el-icon :size="20"><Box /></el-icon></div>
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
          <div class="tip-icon is-crab"><el-icon :size="20"><MagicStick /></el-icon></div>
          <h3>4. HTTP 200 登录页失效识别 &amp; 原生 MCP</h3>
          <p class="step-text">
            许多老系统会话过期时不返回 401/403，而是返回 HTTP 200 并在 JSON 里写 <code class="mono">code: 40100</code>
            或返回一段跳转登录页的 JS/HTML：
          </p>
          <ul class="bullet-list">
            <li>将 <code class="mono">min_crab_version</code> 设为 <code class="mono">1.12.0</code> 或以上，使用 <code class="mono">auth.expired_when</code> 或断言 <code class="mono">on_fail: session_expired</code>：标注 <code class="mono">idempotent: true</code> 的能力会自动重登重放一次；非幂等写能力会清会话并返回 <code class="mono">SESSION_EXPIRED</code> 避免重复写入。</li>
            <li>若目标服务本身已提供 Streamable HTTP MCP 端点，可直接编写 <code class="mono">driver: mcp</code> 规则包，由 Crab 统一处理请求头鉴权或 OAuth PKCE 登录并转发。</li>
          </ul>
        </article>

        <article class="hm-card tip-card">
          <div class="tip-icon is-reef"><el-icon :size="20"><Document /></el-icon></div>
          <h3>5. 按需健康检查 &amp; 纯人工「使用说明」抽屉</h3>
          <p class="step-text">
            需要给业务使用方写清「何时调用、找谁申请权限」又不想增加 AI 的 Token 开销，或希望在页面一键巡检账号可用性？
          </p>
          <ul class="bullet-list">
            <li><strong>纯人工使用说明</strong>（v1.19.0+）：能力级 <code class="mono">actions.&lt;name&gt;.manual</code>（≤ 4,000 字符 / 8 KiB，写在 YAML）与整包级 <code class="mono">readme</code>（≤ 32,000 字符 / 64 KiB，在 Reef / Crab 页面填写）均支持轻量 Markdown，在页面点击 <strong>「使用说明」</strong> 打开抽屉查看，与给 AI 看的 <code class="mono">description</code> / <code class="mono">notes</code> 及 MCP / OpenAPI 物理隔离。</li>
            <li><strong>按需健康检查</strong>（v1.20.0+）：在规则包顶层声明 <code class="mono">health_check</code>（仅限只读能力），可在 Crab 规则包详情页按指定账号一键逐项验收，结果不污染 Tide 指标。</li>
          </ul>
        </article>

        <article class="hm-card tip-card">
          <div class="tip-icon is-crab"><el-icon :size="20"><FolderOpened /></el-icon></div>
          <h3>6. 大文件分片上传、JSON 内嵌附件 &amp; 大输出暂存</h3>
          <p class="step-text">
            面向内网文档库、云盘或大报表接口，Hermit 提供全链路无 OOM 保护：
          </p>
          <ul class="bullet-list">
            <li><strong>文件上传与分片</strong>（v1.16.0 / v1.20.0）：支持 <code class="mono">body_file</code> 原始流上传与 <code class="mono">offset</code>/<code class="mono">length</code> 零拷贝切片，配合脚本 <code class="mono">hermit.fileSliceHash</code> 满足分片校验。</li>
            <li><strong>流式提取与大输出保护</strong>（v1.17.0 / v1.20.0）：支持 <code class="mono">download.from_json</code> 单遍流式解码 JSON 内嵌 Base64 落盘；MCP 超过 <code class="mono">mcp.max_output_bytes</code>（默认 128 KiB）自动溢写暂存区并返回预览摘要。</li>
          </ul>
        </article>
      </div>
    </section>
  </div>
</template>

<style scoped>
.guide-page {
  display: flex;
  flex-direction: column;
  gap: 18px;
}

/* 顶部场景切换卡片：与重构后的桌面卡片体系保持一致 */
.scenario-nav {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
  gap: 12px;
}

.scenario-btn {
  position: relative;
  text-align: left;
  padding: 15px 16px 14px;
  border-radius: var(--hm-radius);
  border: 1px solid var(--hm-border);
  background: var(--hm-surface);
  color: var(--hm-text);
  box-shadow: var(--hm-card-highlight), var(--hm-shadow);
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 5px;
  overflow: hidden;
  transition:
    border-color 0.18s var(--hm-ease),
    background-color 0.18s var(--hm-ease),
    box-shadow 0.18s var(--hm-ease),
    transform 0.18s var(--hm-ease);
}

.scenario-btn::before {
  content: '';
  position: absolute;
  inset: 0 0 auto 0;
  height: 3px;
  background: transparent;
  transition: background-color 0.18s var(--hm-ease);
}

.scenario-btn:hover {
  border-color: var(--hm-hover-border);
  transform: translateY(-1.5px);
  box-shadow: var(--hm-card-highlight), var(--hm-shadow-raised);
}

.scenario-btn.active {
  border-color: var(--el-color-primary);
  background: var(--hm-data-soft);
  box-shadow: var(--hm-ring);
}

.scenario-btn.active::before {
  background: var(--el-color-primary);
}

.scenario-badge {
  align-self: flex-start;
  padding: 2px 8px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 700;
  color: var(--el-color-primary);
  background: var(--hm-data-soft);
  letter-spacing: 0.03em;
}

.scenario-btn.active .scenario-badge {
  background: var(--hm-surface);
}

.scenario-btn strong {
  font-size: 14.5px;
  font-weight: 650;
  letter-spacing: -0.01em;
}

.scenario-sub {
  font-size: 12px;
  color: var(--hm-muted);
  line-height: 1.48;
}

.guide-section {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.overview-card {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.overview-card .hm-card-title {
  margin-bottom: 0;
}

.lead {
  margin: 0;
  font-size: 13.5px;
  line-height: 1.7;
  color: var(--hm-text);
}

.two-keys-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(300px, 100%), 1fr));
  gap: 12px;
}

.key-card {
  padding: 14px 16px;
  border-radius: var(--hm-radius-sm);
  border: 1px solid var(--hm-border);
  background: var(--hm-surface-2);
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.key-card.key-reef {
  border-left: 3.5px solid var(--el-color-primary);
}

.key-card.key-crab {
  border-left: 3.5px solid var(--hm-info);
}

.key-card-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.key-card-head strong {
  font-size: 14.5px;
  font-weight: 650;
}

.key-pill {
  display: inline-flex;
  align-items: center;
  padding: 2px 9px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 700;
}

.key-pill.reef {
  background: var(--hm-data-soft);
  color: var(--el-color-primary);
}

.key-pill.crab {
  background: var(--hm-info-soft);
  color: var(--hm-info);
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
}

.roadmap-pill {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 6px 12px 6px 8px;
  border-radius: 999px;
  border: 1px solid var(--hm-border);
  background: var(--hm-surface);
  color: var(--hm-text);
  font-size: 12.5px;
  font-weight: 500;
  cursor: pointer;
  transition: border-color 0.15s var(--hm-ease), background-color 0.15s var(--hm-ease), transform 0.15s var(--hm-ease);
}

.roadmap-pill:hover {
  transform: translateY(-1px);
}

.roadmap-pill.is-reef:hover {
  border-color: var(--el-color-primary);
  background: var(--hm-data-soft);
}

.roadmap-pill.is-crab:hover {
  border-color: var(--hm-info);
  background: var(--hm-info-soft);
}

.roadmap-num {
  width: 20px;
  height: 20px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 700;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.roadmap-pill.is-reef .roadmap-num {
  background: var(--hm-data-soft);
  color: var(--el-color-primary);
  border: 1px solid var(--el-color-primary-light-5);
}

.roadmap-pill.is-crab .roadmap-num {
  background: var(--hm-info-soft);
  color: var(--hm-info);
  border: 1px solid var(--hm-info);
}

.diagram-wrap {
  width: 100%;
  overflow-x: auto;
  padding: 12px 8px;
  border-radius: var(--hm-radius-sm);
  background: var(--hm-surface-2);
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

.svg-box-reef {
  stroke: var(--el-color-primary);
  stroke-width: 1.8;
}

.svg-box-crab {
  stroke: var(--hm-info);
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
}

.svg-edge-reef {
  fill: var(--el-color-primary);
}

.svg-edge-crab {
  fill: var(--hm-info);
}

.svg-edge-muted {
  font-size: 11px;
  fill: var(--hm-muted);
}

.svg-pill-crab {
  fill: var(--hm-info-soft);
}

.svg-pill-crab-text {
  font-size: 11px;
  font-weight: 650;
  fill: var(--hm-info);
}

.desktop-tips {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(280px, 100%), 1fr));
  gap: 10px;
}

.desktop-tip-item {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 9px 12px;
  border-radius: var(--hm-radius-sm);
  background: var(--hm-surface-2);
  border: 1px solid var(--hm-border);
  font-size: 12.5px;
  color: var(--hm-muted);
  line-height: 1.5;
}

.desktop-tip-item .el-icon {
  color: var(--el-color-primary);
  flex-shrink: 0;
}

.desktop-tip-item strong {
  color: var(--hm-text);
}

kbd {
  display: inline-block;
  padding: 1px 6px;
  border-radius: 5px;
  border: 1px solid var(--hm-border);
  background: var(--hm-surface);
  color: var(--hm-text);
  font-family: var(--hm-mono);
  font-size: 11px;
  line-height: 1.4;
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
  scroll-margin-top: 76px;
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
  font-weight: 650;
  letter-spacing: -0.012em;
  flex: 1 1 260px;
}

.step-jump {
  margin-left: auto;
}

.step-index {
  display: inline-flex;
  align-items: center;
  padding: 3px 10px;
  border-radius: 999px;
  background: var(--hm-data-soft);
  color: var(--el-color-primary);
  font-size: 12px;
  font-weight: 700;
  white-space: nowrap;
}

.step-index.is-crab {
  background: var(--hm-info-soft);
  color: var(--hm-info);
}

.step-index.is-danger {
  background: var(--el-color-danger-light-9);
  color: var(--el-color-danger-dark-2);
}

.step-text {
  margin: 0;
  font-size: 13.5px;
  line-height: 1.72;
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
  background: var(--hm-surface-2);
  border: 1px solid var(--hm-border);
}

.callout {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 10px 13px;
  border-radius: var(--hm-radius-sm);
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
  min-width: 0;
}

.method-box {
  padding: 14px 16px;
  border-radius: var(--hm-radius-sm);
  border: 1px solid var(--hm-border);
  background: var(--hm-surface-2);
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
  padding: 6px 13px;
  border-radius: 9px;
  border: 1px solid var(--hm-border);
  background: var(--hm-surface);
  color: var(--hm-text);
  font-size: 12.5px;
  font-weight: 600;
  cursor: pointer;
  transition: border-color 0.15s var(--hm-ease), background-color 0.15s var(--hm-ease), color 0.15s var(--hm-ease);
}

.client-tab:hover {
  border-color: var(--el-color-primary-light-3);
}

.client-tab.active {
  border-color: var(--el-color-primary);
  background: var(--hm-data-soft);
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
  padding: 13px 15px;
  border-radius: var(--hm-radius-sm);
  border: 1px dashed var(--hm-border);
  background: var(--hm-surface-2);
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
  padding: 15px;
  border-radius: var(--hm-radius-sm);
  border: 1px solid var(--hm-border);
  background: var(--hm-surface-2);
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.preset-head {
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: 14px;
  color: var(--el-color-primary);
}

.inline-jump {
  display: flex;
  justify-content: flex-start;
}

/* 截图展示框：匹配最新桌面圆角、清晰标注产品端、精准纵横比 */
.shot-grid.cols-2 {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(320px, 100%), 1fr));
  align-items: start;
  gap: 14px;
}

.shot-card {
  margin: 0;
  display: flex;
  flex-direction: column;
  border-radius: 14px;
  overflow: hidden;
  border: 1px solid var(--hm-border);
  background: var(--hm-surface-2);
  box-shadow: var(--hm-shadow);
  transition: border-color 0.18s var(--hm-ease), box-shadow 0.18s var(--hm-ease);
}

.shot-card:hover {
  border-color: var(--hm-hover-border);
  box-shadow: var(--hm-shadow-raised);
}

.shot-card.single {
  max-width: 960px;
}

.shot-card.single.shot-card-narrow {
  max-width: 700px;
}

.shot-img {
  display: block;
  width: 100%;
  cursor: zoom-in;
  background: var(--hm-surface-2);
}

.shot-img-std {
  aspect-ratio: 1280 / 840;
}

.shot-img-tasks {
  aspect-ratio: 1280 / 860;
}

.shot-img-dashboard {
  aspect-ratio: 1280 / 930;
}

.shot-img-approval {
  aspect-ratio: 1280 / 1110;
}

.shot-img-recorder {
  aspect-ratio: 1280 / 1422;
  max-height: 780px;
}

.shot-card figcaption {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 10px 13px;
  font-size: 12.5px;
  color: var(--hm-muted);
  border-top: 1px solid var(--hm-border);
  background: var(--hm-surface);
}

.shot-caption-text {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 7px;
  min-width: 0;
}

.shot-env {
  display: inline-flex;
  align-items: center;
  padding: 1px 7px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 700;
  white-space: nowrap;
}

.shot-env.is-reef {
  background: var(--hm-data-soft);
  color: var(--el-color-primary);
}

.shot-env.is-crab {
  background: var(--hm-info-soft);
  color: var(--hm-info);
}

.shot-zoom {
  flex-shrink: 0;
  color: var(--hm-muted);
}

.cmd-grid,
.code-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(300px, 100%), 1fr));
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
  min-width: 0;
  overflow-x: auto;
  padding: 9px 12px;
  border-radius: 9px;
  background: var(--hm-code-bg);
  color: var(--hm-code-text);
  font-size: 12.5px;
}

.cmd-box code {
  min-width: 0;
  overflow-wrap: anywhere;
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
  border-radius: var(--hm-radius-sm);
  overflow: hidden;
  border: 1px solid var(--hm-border);
}

.code-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 8px 12px;
  background: var(--hm-surface-2);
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
  max-height: 400px;
}

.tips-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(340px, 100%), 1fr));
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
  font-weight: 650;
}

.tip-icon {
  width: 36px;
  height: 36px;
  border-radius: 10px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.tip-icon.is-reef {
  background: var(--hm-data-soft);
  color: var(--el-color-primary);
}

.tip-icon.is-crab {
  background: var(--hm-info-soft);
  color: var(--hm-info);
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
