import { flushPromises, mount } from '@vue/test-utils'
import { ElMessage } from 'element-plus'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountPage } from './helpers'

const reefApi = vi.hoisted(() => ({
  conch: vi.fn(),
  versions: vi.fn(),
  conchReadme: vi.fn(),
  saveConchReadme: vi.fn(),
  transferConchOwner: vi.fn(),
  users: vi.fn(),
  submissions: vi.fn(),
  submission: vi.fn(),
  submissionReadme: vi.fn(),
  submitConch: vi.fn(),
  approveSubmission: vi.fn(),
  rejectSubmission: vi.fn(),
  withdrawSubmission: vi.fn(),
  submissionYaml: vi.fn(),
  pendingSubmissionsCount: vi.fn(async () => ({ count: 0 })),
}))

const crabApi = vi.hoisted(() => ({
  catalog: vi.fn(),
  catalogReadme: vi.fn(),
  syncStatus: vi.fn(),
  authenticators: vi.fn(),
  subscribe: vi.fn(),
  conch: vi.fn(),
  conchReadme: vi.fn(),
  accounts: vi.fn(),
  config: vi.fn(),
  debug: vi.fn(),
  localConchHistory: vi.fn(),
  submitLocalConch: vi.fn(),
  identities: vi.fn(),
}))

vi.mock('../apps/reef-admin/src/api', () => ({ api: reefApi }))
vi.mock('../apps/reef-admin/src/submissions', () => ({ refreshPendingSubmissions: vi.fn() }))
vi.mock('../apps/crab-console/src/api', () => ({ api: crabApi }))
vi.mock('../apps/crab-console/src/status', () => ({ refreshPending: vi.fn() }))

import { renderMarkdown } from '../shared/markdown'
import MarkdownView from '../shared/components/MarkdownView.vue'
import ReefConchDetailView from '../apps/reef-admin/src/views/ConchDetailView.vue'
import SubmissionsView from '../apps/reef-admin/src/views/SubmissionsView.vue'
import { session, setRole } from '../apps/reef-admin/src/auth'
import CatalogView from '../apps/crab-console/src/views/CatalogView.vue'
import CrabConchDetailView from '../apps/crab-console/src/views/ConchDetailView.vue'

const SHA_1 = 'a'.repeat(64)

beforeEach(() => {
  vi.clearAllMocks()
  document.body.innerHTML = ''
  session.token = 'jwt'
  session.user = 'admin'
  setRole('ADMIN')
})

afterEach(() => {
  document.body.innerHTML = ''
})

describe('零依赖 Markdown 渲染与 XSS 防护', () => {
  it('正确渲染常用 Markdown 语法并彻底中和 XSS 与外部图片', () => {
    const md = [
      '# 使用指南',
      '',
      '需要先连接 **内网 VPN** 并使用 `工号` 登录，详见 [帮助文档](https://oa.example.com/help)。',
      '',
      '- 条目一',
      '- 条目二',
      '',
      '> 注意：仅限内部使用',
      '',
      '| 字段 | 说明 |',
      '| --- | --- |',
      '| 工号 | 6 位数字 |',
      '',
      '```bash',
      'echo "<script>nope</script>"',
      '```',
      '',
      '<script>alert(1)</script>',
      '<img src=x onerror=alert(2)>',
      '[恶意链接](javascript:alert(3))',
      '[数据链接](data:text/html,<script>alert(4)</script>)',
      '![外链图](https://evil.example/beacon.png)',
    ].join('\n')

    const html = renderMarkdown(md)
    expect(html).toContain('<h1>使用指南</h1>')
    expect(html).toContain('<strong>内网 VPN</strong>')
    expect(html).toContain('<code>工号</code>')
    expect(html).toContain('<a href="https://oa.example.com/help" target="_blank" rel="noopener noreferrer nofollow">帮助文档</a>')
    expect(html).toContain('<ul><li>条目一</li><li>条目二</li></ul>')
    expect(html).toContain('<blockquote>注意：仅限内部使用</blockquote>')
    expect(html).toContain('<table><thead><tr><th>字段</th><th>说明</th></tr></thead><tbody><tr><td>工号</td><td>6 位数字</td></tr></tbody></table>')
    expect(html).toContain('<pre><code class="language-bash">echo &quot;&lt;script&gt;nope&lt;/script&gt;&quot;</code></pre>')
    // XSS payload 全部被转义或降级为纯文本
    expect(html).not.toContain('<script>')
    expect(html).not.toContain('<img')
    expect(html).not.toContain('javascript:')
    expect(html).not.toContain('data:text/html')
    expect(html).toContain('&lt;script&gt;alert(1)&lt;/script&gt;')
    expect(html).toContain('恶意链接')
    expect(html).toContain('[图片: 外链图]')

    const wrapper = mount(MarkdownView, { props: { markdown: '## 标题\n\n正文' } })
    expect(wrapper.find('h2').text()).toBe('标题')
    expect(wrapper.find('p').text()).toBe('正文')
  })
})

describe('Reef 负责人转让与在线 Markdown 说明编辑', () => {
  const sampleReefDetail = (over: Record<string, unknown> = {}) => ({
    conch: 'corp_oa',
    version: '1.0.0',
    published: true,
    driver: 'http',
    minCrabVersion: '1.0.0',
    baseUrl: 'https://oa.example.internal',
    authOrigins: [],
    title: '协同办公',
    description: '内部 OA',
    owner: 'alice',
    ownerClaimed: true,
    tags: [],
    changelog: null,
    credentials: {},
    config: {},
    actions: {},
    disabled: false,
    disabledAt: null,
    disabledBy: null,
    disabledReason: null,
    pullCount: 3,
    upstream: null,
    snapshot: null,
    tools: null,
    iconSha256: null,
    canEditIcon: true,
    readmeSha256: SHA_1,
    canEditReadme: true,
    ...over,
  })

  it('管理员可转让负责人，且负责人/管理员可在线编辑并保存 Markdown 说明', async () => {
    const okSpy = vi.spyOn(ElMessage, 'success').mockImplementation(() => ({ close: () => {} }) as never)
    reefApi.versions.mockResolvedValue([
      {
        version: '1.0.0',
        status: 'PUBLISHED',
        uploadedBy: 'alice',
        uploadedAt: '2026-12-01T00:00:00Z',
        publishedBy: 'admin',
        publishedAt: '2026-12-01T00:00:00Z',
        current: true,
        warningCount: 0,
        warnings: [],
        pullCount: 1,
      },
    ])
    reefApi.conch.mockResolvedValue(sampleReefDetail())
    reefApi.conchReadme.mockResolvedValue({
      conch: 'corp_oa',
      sha256: SHA_1,
      markdown: '## 初始说明\n\n先开 VPN',
      updatedBy: 'alice',
      updatedAt: '2026-12-01T00:00:00Z',
    })
    reefApi.saveConchReadme.mockResolvedValue({
      conch: 'corp_oa',
      sha256: 'b'.repeat(64),
      markdown: '## 新说明\n\n已更新',
      updatedBy: 'admin',
      updatedAt: '2026-12-02T00:00:00Z',
    })
    reefApi.users.mockResolvedValue([
      { username: 'alice', role: 'USER', disabled: false, createdAt: '2026-12-01T00:00:00Z', tokenCount: 1 },
      { username: 'bob', role: 'USER', disabled: false, createdAt: '2026-12-01T00:00:00Z', tokenCount: 0 },
      { username: 'charlie', role: 'USER', disabled: true, createdAt: '2026-12-01T00:00:00Z', tokenCount: 0 },
    ])
    reefApi.transferConchOwner.mockResolvedValue({
      conch: 'corp_oa',
      owner: 'bob',
      previousOwner: 'alice',
      assignedBy: 'admin',
      assignedAt: '2026-12-02T00:00:00Z',
    })

    const wrapper = await mountPage(ReefConchDetailView, { props: { conch: 'corp_oa' }, attach: true })
    await flushPromises()

    expect(wrapper.find('[data-test="conch-owner"]').text()).toContain('alice')
    expect(wrapper.find('[data-test="conch-readme-card"]').text()).toContain('先开 VPN')
    expect(wrapper.find('[data-test="transfer-owner-btn"]').exists()).toBe(true)

    // 编辑并保存 Markdown 说明
    await wrapper.find('[data-test="edit-readme-btn"]').trigger('click')
    await wrapper.find('[data-test="readme-editor-input"]').setValue('## 新说明\n\n已更新')
    await wrapper.find('[data-test="save-readme-btn"]').trigger('click')
    await flushPromises()
    expect(reefApi.saveConchReadme).toHaveBeenCalledWith('corp_oa', '## 新说明\n\n已更新')
    expect(wrapper.find('[data-test="conch-readme-card"]').text()).toContain('已更新')

    // 管理员打开转让负责人弹窗并确认变更
    await wrapper.find('[data-test="transfer-owner-btn"]').trigger('click')
    await flushPromises()
    expect(reefApi.users).toHaveBeenCalledTimes(1)
    const select = wrapper.findComponent({ name: 'ElSelect' })
    select.vm.$emit('update:modelValue', 'bob')
    await flushPromises()
    const confirmBtn = document.querySelector('[data-test="transfer-owner-confirm"]') as HTMLButtonElement | null
    expect(confirmBtn).not.toBeNull()
    confirmBtn!.click()
    await flushPromises()
    expect(reefApi.transferConchOwner).toHaveBeenCalledWith('corp_oa', 'bob')
    expect(okSpy).toHaveBeenCalled()
    wrapper.unmount()
  })

  it('非负责人普通成员看不到转让按钮与编辑说明按钮', async () => {
    setRole('USER')
    session.user = 'bob'
    reefApi.versions.mockResolvedValue([
      {
        version: '1.0.0',
        status: 'PUBLISHED',
        uploadedBy: 'alice',
        uploadedAt: '2026-12-01T00:00:00Z',
        publishedBy: 'admin',
        publishedAt: '2026-12-01T00:00:00Z',
        current: true,
        warningCount: 0,
        warnings: [],
        pullCount: 1,
      },
    ])
    reefApi.conch.mockResolvedValue(sampleReefDetail({ canEditReadme: false, canEditIcon: false }))
    reefApi.conchReadme.mockResolvedValue({
      conch: 'corp_oa',
      sha256: SHA_1,
      markdown: '只读说明',
      updatedBy: 'alice',
      updatedAt: '2026-12-01T00:00:00Z',
    })

    const wrapper = await mountPage(ReefConchDetailView, { props: { conch: 'corp_oa' } })
    await flushPromises()
    expect(wrapper.find('[data-test="transfer-owner-btn"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="edit-readme-btn"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="conch-readme-card"]').text()).toContain('只读说明')
  })
})

describe('Reef 审批流作者冲突提示与附带说明预览', () => {
  it('列表展示含说明标签，抽屉展示作者冲突警告并禁用批准，同时预览附带 Markdown 说明', async () => {
    reefApi.submissions.mockResolvedValue([
      {
        id: 7,
        conch: 'corp_oa',
        version: '1.2.0',
        sha256: SHA_1,
        minCrabVersion: '1.0.0',
        driver: 'http',
        title: '协同办公',
        status: 'PENDING',
        submitNote: '更新流程',
        submittedBy: 'bob',
        submittedAt: '2026-12-01T00:00:00Z',
        reviewedBy: null,
        reviewedAt: null,
        reviewComment: null,
        warningCount: 0,
        iconSha256: null,
        readmeSha256: SHA_1,
      },
    ])
    reefApi.submission.mockResolvedValue({
      id: 7,
      conch: 'corp_oa',
      version: '1.2.0',
      sha256: SHA_1,
      minCrabVersion: '1.0.0',
      driver: 'http',
      title: '协同办公',
      status: 'PENDING',
      submitNote: '更新流程',
      submittedBy: 'bob',
      submittedAt: '2026-12-01T00:00:00Z',
      reviewedBy: null,
      reviewedAt: null,
      reviewComment: null,
      warnings: [],
      diff: {},
      currentPublishedVersion: '1.0.0',
      conchDisabled: false,
      versionConflict: false,
      iconSha256: null,
      currentIconSha256: null,
      readmeSha256: SHA_1,
      currentReadmeSha256: null,
      currentOwner: 'alice',
      ownerConflict: true,
    })
    reefApi.submissionReadme.mockResolvedValue({
      id: 7,
      conch: 'corp_oa',
      sha256: SHA_1,
      markdown: '### 提交附带说明\n\n审批时预览',
    })

    const wrapper = await mountPage(SubmissionsView, { attach: true })
    await flushPromises()
    expect(wrapper.find('[data-test="submission-has-readme-tag"]').exists()).toBe(true)

    await wrapper.find('[data-test="view-submission-btn"]').trigger('click')
    await flushPromises()

    expect(reefApi.submissionReadme).toHaveBeenCalledWith(7)
    const conflict = document.body.querySelector('[data-test="submission-owner-conflict"]')
    expect(conflict?.textContent).toContain('alice')
    expect(conflict?.textContent).toContain('bob')

    const preview = document.body.querySelector('[data-test="submission-readme-preview"]')
    expect(preview?.textContent).toContain('审批时预览')

    const approveBtn = document.body.querySelector('[data-test="approve-btn"]') as HTMLButtonElement | null
    expect(approveBtn?.disabled).toBe(true)
    wrapper.unmount()
  })
})

describe('Crab 商店订阅前说明抽屉、详情说明与提交审批附带说明', () => {
  it('商店展示负责人并在订阅前按需打开 Markdown 使用说明抽屉', async () => {
    crabApi.catalog.mockResolvedValue({
      configured: true,
      syncedAt: '2026-12-01T00:00:00Z',
      conches: [
        {
          conch: 'corp_oa',
          version: '1.0.0',
          title: '协同办公',
          description: 'OA 审批',
          capabilityCount: 2,
          subscribed: false,
          installed: false,
          installedVersion: null,
          disabled: false,
          localConflict: false,
          updateAvailable: false,
          latestVersion: '1.0.0',
          newRequiredCredentials: [],
          repairRequired: false,
          repairReason: null,
          message: null,
          ruleDisabled: false,
          driver: 'http',
          authUse: null,
          iconSha256: null,
          owner: 'alice',
          readmeSha256: SHA_1,
        },
      ],
    })
    crabApi.syncStatus.mockResolvedValue({ report: { conches: [] } })
    crabApi.authenticators.mockResolvedValue({ authenticators: [] })
    crabApi.catalogReadme.mockResolvedValue({
      conch: 'corp_oa',
      sha256: SHA_1,
      markdown: '## 订阅前必读\n\n需提前开通 OA 账号',
    })

    const wrapper = await mountPage(CatalogView, { attach: true })
    await flushPromises()
    expect(wrapper.find('[data-test="catalog-owner"]').text()).toContain('alice')

    await wrapper.find('[data-test="catalog-readme-btn"]').trigger('click')
    await flushPromises()
    expect(crabApi.catalogReadme).toHaveBeenCalledWith('corp_oa')
    const drawer = document.body.querySelector('[data-test="catalog-readme-drawer"]')
    expect(drawer?.textContent).toContain('需提前开通 OA 账号')
    expect(document.body.querySelector('[data-test="catalog-readme-subscribe"]')).not.toBeNull()
    wrapper.unmount()
  })

  it('Crab 正式包详情展示负责人与 Markdown 说明，本地包提交审批可附带说明', async () => {
    vi.spyOn(ElMessage, 'success').mockImplementation(() => ({ close: () => {} }) as never)
    crabApi.accounts.mockResolvedValue({ accounts: [] })
    crabApi.config.mockResolvedValue({ fields: {} })
    crabApi.debug.mockResolvedValue({ enabled: false, expiresAt: null })
    crabApi.authenticators.mockResolvedValue({ authenticators: [] })
    crabApi.identities.mockResolvedValue({ identities: [] })
    crabApi.localConchHistory.mockResolvedValue({ history: [] })

    // 1. 正式包展示负责人和 Markdown 使用说明卡片
    crabApi.conch.mockResolvedValue({
      conch: 'corp_oa',
      version: '1.0.0',
      title: '协同办公',
      description: 'OA',
      credentials: [],
      config: [],
      capabilities: [],
      subscribed: true,
      needsConfiguration: false,
      loginPaused: false,
      source: 'REEF',
      driver: 'http',
      reefDisabled: false,
      reefDisabledAt: null,
      updateAvailable: false,
      latestVersion: '1.0.0',
      newRequiredCredentials: [],
      owner: 'alice',
      readmeSha256: SHA_1,
    })
    crabApi.conchReadme.mockResolvedValue({
      conch: 'corp_oa',
      sha256: SHA_1,
      markdown: '### 正式包人工说明\n\n仅在控制台展示',
    })

    const official = await mountPage(CrabConchDetailView, { props: { conch: 'corp_oa' } })
    await flushPromises()
    expect(official.find('[data-test="detail-owner"]').text()).toContain('alice')
    expect(crabApi.conchReadme).toHaveBeenCalledWith('corp_oa', 'REEF')
    expect(official.find('[data-test="conch-readme-card"]').text()).toContain('仅在控制台展示')
    official.unmount()

    // 2. 本地包提交到 Reef 审批附带可选 Markdown 说明
    crabApi.conch.mockResolvedValue({
      conch: 'local_oa',
      version: '1.0.0',
      title: '本地 OA',
      description: 'OA',
      credentials: [],
      config: [],
      capabilities: [],
      subscribed: false,
      needsConfiguration: false,
      loginPaused: false,
      source: 'LOCAL',
      driver: 'http',
      reefConnected: true,
      reefDisabled: false,
      reefDisabledAt: null,
      updateAvailable: false,
      latestVersion: null,
      newRequiredCredentials: [],
      owner: null,
      readmeSha256: null,
    })
    crabApi.submitLocalConch.mockResolvedValue({
      id: 9,
      conch: 'local_oa',
      version: '1.0.0',
      status: 'PENDING',
      submittedBy: 'alice',
      warnings: [],
    })

    const local = await mountPage(CrabConchDetailView, { props: { conch: 'local_oa' }, attach: true })
    await flushPromises()
    await local.find('[data-test="submit-to-reef"]').trigger('click')
    await flushPromises()
    const noteEl = document.body.querySelector('[data-test="submit-reef-note"]') as HTMLTextAreaElement | null
    const readmeEl = document.body.querySelector('[data-test="submit-reef-readme"]') as HTMLTextAreaElement | null
    expect(noteEl).not.toBeNull()
    expect(readmeEl).not.toBeNull()
    noteEl!.value = '首版提审'
    noteEl!.dispatchEvent(new Event('input'))
    readmeEl!.value = '# 首次发布说明'
    readmeEl!.dispatchEvent(new Event('input'))
    await flushPromises()
    ;(document.body.querySelector('[data-test="submit-reef-confirm"]') as HTMLButtonElement).click()
    await flushPromises()
    expect(crabApi.submitLocalConch).toHaveBeenCalledWith('local_oa', '首版提审', '# 首次发布说明')
    local.unmount()
  })
})
