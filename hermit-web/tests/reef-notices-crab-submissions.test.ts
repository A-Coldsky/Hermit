import { flushPromises } from '@vue/test-utils'
import { ElMessageBox } from 'element-plus'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '../shared/http'
import { mountPage } from './helpers'
import { session, setRole } from '../apps/reef-admin/src/auth'

const reef = vi.hoisted(() => ({
  conches: vi.fn(),
  tideSummary: vi.fn(),
  alerts: vi.fn(),
  tideRollbacks: vi.fn(),
  announcements: vi.fn(),
  createAnnouncement: vi.fn(),
  updateAnnouncement: vi.fn(),
  deleteAnnouncement: vi.fn(),
  crabDownloadInfo: vi.fn(),
  downloadCrabJar: vi.fn(),
  uploadCrabJar: vi.fn(),
  rollbackCrabJar: vi.fn(),
  resetCrabJar: vi.fn(),
  submissions: vi.fn(),
  pendingSubmissionsCount: vi.fn(),
  submission: vi.fn(),
  submissionYaml: vi.fn(),
  submitConch: vi.fn(),
  withdrawSubmission: vi.fn(),
  approveSubmission: vi.fn(),
  rejectSubmission: vi.fn(),
}))

vi.mock('../apps/reef-admin/src/api', () => ({ api: reef }))
vi.mock('../apps/reef-admin/src/alerts', () => ({ refreshOpenAlerts: vi.fn() }))
vi.mock('../apps/reef-admin/src/submissions', () => ({
  pendingSubmissions: { value: 0 },
  refreshPendingSubmissions: vi.fn(),
}))

import CrabDownloadView from '../apps/reef-admin/src/views/CrabDownloadView.vue'
import DashboardView from '../apps/reef-admin/src/views/DashboardView.vue'
import GuideView from '../apps/reef-admin/src/views/GuideView.vue'
import SubmissionsView from '../apps/reef-admin/src/views/SubmissionsView.vue'

beforeEach(() => {
  vi.resetAllMocks()
  session.user = 'admin'
  setRole('ADMIN')
  reef.conches.mockResolvedValue([])
  reef.tideSummary.mockResolvedValue({ bucket: 'day', from: '2026-11-17T00:00:00Z', to: '2026-11-24T00:00:00Z', p95Note: '', series: [] })
  reef.alerts.mockResolvedValue({ alerts: [] })
  reef.tideRollbacks.mockResolvedValue({ events: [] })
  reef.announcements.mockResolvedValue([])
  reef.submissions.mockResolvedValue([])
  reef.pendingSubmissionsCount.mockResolvedValue({ count: 0 })
})

afterEach(() => {
  vi.restoreAllMocks()
  document.body.innerHTML = ''
})

describe('DashboardView 公共公告', () => {
  it('普通用户只读公告，空公告时隐藏公告卡片', async () => {
    setRole('USER')
    session.user = 'alice'
    reef.announcements.mockResolvedValueOnce([])
    const emptyWrap = await mountPage(DashboardView)
    await flushPromises()
    expect(emptyWrap.find('[data-test="announcements-card"]').exists()).toBe(false)
    emptyWrap.unmount()

    reef.announcements.mockResolvedValueOnce([
      {
        id: 1,
        title: 'Crab 新版已就绪',
        body: '请下载独立 JAR 包运行',
        level: 'IMPORTANT',
        pinned: true,
        createdBy: 'admin',
        createdAt: '2026-11-24T00:00:00Z',
        updatedBy: 'admin',
        updatedAt: '2026-11-24T00:00:00Z',
      },
    ])
    const wrap = await mountPage(DashboardView)
    await flushPromises()
    expect(wrap.find('[data-test="announcements-card"]').exists()).toBe(true)
    expect(wrap.text()).toContain('Crab 新版已就绪')
    expect(wrap.text()).toContain('请下载独立 JAR 包运行')
    expect(wrap.find('[data-test="create-notice-btn"]').exists()).toBe(false)
    expect(wrap.find('[data-test="edit-notice-btn"]').exists()).toBe(false)
    wrap.unmount()
  })

  it('管理员发布公告时会拦截空标题/空正文，并能正常提交', async () => {
    reef.createAnnouncement.mockResolvedValue({
      id: 2,
      title: '维护通知',
      body: '今晚更新',
      level: 'INFO',
      pinned: false,
      createdBy: 'admin',
      createdAt: '2026-11-24T00:00:00Z',
      updatedBy: 'admin',
      updatedAt: '2026-11-24T00:00:00Z',
    })
    const wrap = await mountPage(DashboardView, { attach: true })
    await flushPromises()

    await wrap.get('[data-test="create-notice-btn"]').trigger('click')
    await flushPromises()

    // 空表单拦截，不发请求
    ;(document.body.querySelector('[data-test="save-notice-btn"]') as HTMLButtonElement).click()
    await flushPromises()
    expect(reef.createAnnouncement).not.toHaveBeenCalled()
    expect(document.body.textContent).toContain('请填写公告标题')

    const titleInput = document.body.querySelector('[data-test="notice-title-input"] input, input[data-test="notice-title-input"]') as HTMLInputElement
    const bodyInput = document.body.querySelector('[data-test="notice-body-input"] textarea, textarea[data-test="notice-body-input"]') as HTMLTextAreaElement
    titleInput.value = '维护通知'
    titleInput.dispatchEvent(new Event('input'))
    bodyInput.value = '今晚更新'
    bodyInput.dispatchEvent(new Event('input'))
    await flushPromises()

    reef.announcements.mockResolvedValueOnce([
      {
        id: 2,
        title: '维护通知',
        body: '今晚更新',
        level: 'INFO',
        pinned: false,
        createdBy: 'admin',
        createdAt: '2026-11-24T00:00:00Z',
        updatedBy: 'admin',
        updatedAt: '2026-11-24T00:00:00Z',
      },
    ])
    ;(document.body.querySelector('[data-test="save-notice-btn"]') as HTMLButtonElement).click()
    await flushPromises()

    expect(reef.createAnnouncement).toHaveBeenCalledWith({
      title: '维护通知',
      body: '今晚更新',
      level: 'INFO',
      pinned: false,
    })
    wrap.unmount()
  })
})

describe('CrabDownloadView 独立 JAR 下载', () => {
  it('本地 JAR 存在时展示文件元数据、SHA-256、JDK 17 启动命令并支持流式下载', async () => {
    reef.crabDownloadInfo.mockResolvedValue({
      available: true,
      source: 'LOCAL',
      fileName: 'hermit-crab-0.1.0-all.jar',
      sizeBytes: 21 * 1024 * 1024,
      sha256: 'a'.repeat(64),
      updatedAt: '2026-11-24T08:00:00Z',
      latestCrabVersion: '1.12.0',
      downloadUrl: '/api/admin/crab/download',
      externalUrl: null,
    })
    reef.downloadCrabJar.mockResolvedValue(new Blob(['jar']))
    const createUrl = vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:test-jar')
    vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {})
    const clickSpy = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})

    const wrap = await mountPage(CrabDownloadView)
    await flushPromises()

    expect(wrap.get('[data-test="jar-filename"]').text()).toBe('hermit-crab-0.1.0-all.jar')
    expect(wrap.get('[data-test="jar-sha256"]').text()).toBe('a'.repeat(64))
    expect(wrap.text()).toContain('java -jar hermit-crab-0.1.0-all.jar serve')
    expect(wrap.text()).toContain('$env:HERMIT_HOME=".\\crab-data"; java -jar .\\hermit-crab-0.1.0-all.jar serve')
    expect(wrap.text()).toContain('选择「保留」并核对上方 SHA-256 校验和')
    expect(wrap.text()).toContain('http://127.0.0.1:7777/console/')
    expect(wrap.text()).not.toContain('--port')

    await wrap.get('[data-test="download-jar-btn"]').trigger('click')
    await flushPromises()
    expect(reef.downloadCrabJar).toHaveBeenCalledTimes(1)
    expect(createUrl).toHaveBeenCalledTimes(1)
    expect(clickSpy).toHaveBeenCalledTimes(1)
    wrap.unmount()
  })

  it('未放置本地 JAR 且无外链时管理员看到 downloads/ 放置指引', async () => {
    setRole('ADMIN')
    reef.crabDownloadInfo.mockResolvedValue({
      available: false,
      source: 'NONE',
      fileName: null,
      sizeBytes: null,
      sha256: null,
      updatedAt: null,
      latestCrabVersion: null,
      downloadUrl: null,
      externalUrl: null,
    })
    const wrap = await mountPage(CrabDownloadView)
    await flushPromises()
    expect(wrap.find('[data-test="no-jar-state"]').exists()).toBe(true)
    expect(wrap.text()).toContain('downloads/')
    expect(wrap.text()).toContain('hermit-crab-*-all.jar')
    wrap.unmount()
  })

  it('内置默认版本开箱可直接下载，且普通用户不显示管理区', async () => {
    setRole('USER')
    reef.crabDownloadInfo.mockResolvedValue({
      available: true,
      source: 'BUNDLED',
      fileName: 'hermit-crab-0.1.0-all.jar',
      sizeBytes: 21 * 1024 * 1024,
      sha256: 'c'.repeat(64),
      updatedAt: '2026-11-24T08:00:00Z',
      latestCrabVersion: null,
      downloadUrl: '/api/admin/crab/download',
      externalUrl: null,
      bundledAvailable: true,
      bundledFileName: 'hermit-crab-0.1.0-all.jar',
      bundledSizeBytes: 21 * 1024 * 1024,
      bundledSha256: 'c'.repeat(64),
      previousUpload: null,
      pinnedByConfig: false,
    })

    const wrap = await mountPage(CrabDownloadView)
    await flushPromises()

    expect(wrap.get('[data-test="jar-source-tag"]').text()).toContain('内置默认版本')
    expect(wrap.find('[data-test="download-jar-btn"]').exists()).toBe(true)
    expect(wrap.find('[data-test="crab-admin-manage"]').exists()).toBe(false)
    wrap.unmount()
  })

  it('管理员可上传新版 Crab、回退到上一版本并恢复内置默认版本', async () => {
    setRole('ADMIN')
    vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as never)

    const bundledState = {
      available: true,
      source: 'BUNDLED' as const,
      fileName: 'hermit-crab-0.1.0-all.jar',
      sizeBytes: 21 * 1024 * 1024,
      sha256: '0'.repeat(64),
      updatedAt: '2026-11-24T08:00:00Z',
      latestCrabVersion: null,
      downloadUrl: '/api/admin/crab/download',
      externalUrl: null,
      uploadedBy: null,
      bundledAvailable: true,
      bundledFileName: 'hermit-crab-0.1.0-all.jar',
      bundledSizeBytes: 21 * 1024 * 1024,
      bundledSha256: '0'.repeat(64),
      previousUpload: null,
      pinnedByConfig: false,
    }
    const uploadedState = {
      ...bundledState,
      source: 'UPLOADED' as const,
      fileName: 'hermit-crab-1.13.0-all.jar',
      sha256: '2'.repeat(64),
      uploadedBy: 'admin',
      previousUpload: {
        fileName: 'hermit-crab-1.12.0-all.jar',
        sizeBytes: 20 * 1024 * 1024,
        sha256: '1'.repeat(64),
        uploadedAt: '2026-11-24T07:00:00Z',
        uploadedBy: 'admin',
      },
    }
    const rolledBackState = {
      ...uploadedState,
      fileName: 'hermit-crab-1.12.0-all.jar',
      sha256: '1'.repeat(64),
      previousUpload: {
        fileName: 'hermit-crab-1.13.0-all.jar',
        sizeBytes: 21 * 1024 * 1024,
        sha256: '2'.repeat(64),
        uploadedAt: '2026-11-24T08:00:00Z',
        uploadedBy: 'admin',
      },
    }

    reef.crabDownloadInfo.mockResolvedValue(bundledState)
    reef.uploadCrabJar.mockResolvedValue(uploadedState)
    reef.rollbackCrabJar.mockResolvedValue(rolledBackState)
    reef.resetCrabJar.mockResolvedValue(bundledState)

    const wrap = await mountPage(CrabDownloadView)
    await flushPromises()
    expect(wrap.find('[data-test="crab-admin-manage"]').exists()).toBe(true)

    // 选择文件并上传
    const file = new File([new Uint8Array([1, 2, 3])], 'hermit-crab-1.13.0-all.jar', {
      type: 'application/java-archive',
    })
    const input = wrap.get('[data-test="crab-file-input"]').element as HTMLInputElement
    Object.defineProperty(input, 'files', { value: [file], configurable: true })
    await wrap.get('[data-test="crab-file-input"]').trigger('change')
    await wrap.get('[data-test="upload-jar-btn"]').trigger('click')
    await flushPromises()

    expect(reef.uploadCrabJar).toHaveBeenCalledWith(file)
    expect(wrap.get('[data-test="jar-source-tag"]').text()).toContain('管理员已上传')
    expect(wrap.get('[data-test="jar-filename"]').text()).toBe('hermit-crab-1.13.0-all.jar')
    expect(wrap.find('[data-test="previous-upload-row"]').exists()).toBe(true)

    // 回退到上一版本
    await wrap.get('[data-test="rollback-jar-btn"]').trigger('click')
    await flushPromises()
    expect(reef.rollbackCrabJar).toHaveBeenCalledTimes(1)
    expect(wrap.get('[data-test="jar-filename"]').text()).toBe('hermit-crab-1.12.0-all.jar')

    // 恢复内置默认版本
    await wrap.get('[data-test="reset-jar-btn"]').trigger('click')
    await flushPromises()
    expect(reef.resetCrabJar).toHaveBeenCalledTimes(1)
    expect(wrap.get('[data-test="jar-source-tag"]').text()).toContain('内置默认版本')
    wrap.unmount()
  })
})

describe('SubmissionsView 规则提交与审批', () => {
  const samplePending = {
    id: 11,
    conch: 'demo_oa',
    version: '1.1.0',
    sha256: 'b'.repeat(64),
    minCrabVersion: '1.0.0',
    driver: 'http',
    title: '协同办公 OA',
    status: 'PENDING' as const,
    submitNote: '新增已办查询',
    submittedBy: 'alice',
    submittedAt: '2026-11-24T08:00:00Z',
    reviewedBy: null,
    reviewedAt: null,
    reviewComment: null,
    warningCount: 1,
  }

  const sampleDetail = {
    ...samplePending,
    warnings: [{ code: 'MISSING_RELATED', path: 'actions.list_done.related', message: '缺少 related' }],
    diff: { addedActions: ['list_done'] },
    currentPublishedVersion: '1.0.0',
    conchDisabled: false,
    versionConflict: false,
  }

  it('管理员可查看详情、加载 YAML、空驳回原因被拦截，确认后可批准并发布', async () => {
    setRole('ADMIN')
    session.user = 'admin'
    reef.submissions.mockResolvedValue([samplePending])
    reef.submission.mockResolvedValue(sampleDetail)
    reef.submissionYaml.mockResolvedValue('conch: demo_oa\nversion: 1.1.0\n')
    reef.approveSubmission.mockResolvedValue({
      ...sampleDetail,
      status: 'APPROVED',
      reviewedBy: 'admin',
      reviewedAt: '2026-11-24T09:00:00Z',
    })
    vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as never)

    const wrap = await mountPage(SubmissionsView, { attach: true })
    await flushPromises()
    expect(wrap.text()).toContain('规则审批')
    expect(wrap.text()).toContain('demo_oa')

    await wrap.get('[data-test="view-submission-btn"]').trigger('click')
    await flushPromises()
    expect(reef.submission).toHaveBeenCalledWith(11)
    expect(document.body.textContent).toContain('list_done')

    // 加载 YAML
    ;(document.body.querySelector('[data-test="toggle-yaml-btn"]') as HTMLButtonElement).click()
    await flushPromises()
    expect(reef.submissionYaml).toHaveBeenCalledWith(11)
    expect(document.body.querySelector('[data-test="submission-yaml"]')?.textContent).toContain('conch: demo_oa')

    // 空原因驳回被拦截
    ;(document.body.querySelector('[data-test="reject-btn"]') as HTMLButtonElement).click()
    await flushPromises()
    expect(reef.rejectSubmission).not.toHaveBeenCalled()
    expect(document.body.textContent).toContain('驳回提交时请填写驳回原因')

    // 批准并发布
    ;(document.body.querySelector('[data-test="approve-btn"]') as HTMLButtonElement).click()
    await flushPromises()
    expect(reef.approveSubmission).toHaveBeenCalledWith(11, undefined)
    wrap.unmount()
  })

  it('普通用户看到规则提交标题，能撤回自己待审批的提交且看不到管理员审批按钮', async () => {
    setRole('USER')
    session.user = 'alice'
    reef.submissions.mockResolvedValue([samplePending])
    reef.submission.mockResolvedValue(sampleDetail)
    reef.withdrawSubmission.mockResolvedValue({ ...sampleDetail, status: 'WITHDRAWN' })
    vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as never)

    const wrap = await mountPage(SubmissionsView, { attach: true })
    await flushPromises()
    expect(wrap.text()).toContain('规则提交')

    await wrap.get('[data-test="view-submission-btn"]').trigger('click')
    await flushPromises()
    expect(document.body.querySelector('[data-test="approve-btn"]')).toBeNull()
    expect(document.body.querySelector('[data-test="reject-btn"]')).toBeNull()

    ;(document.body.querySelector('[data-test="withdraw-drawer-btn"]') as HTMLButtonElement).click()
    await flushPromises()
    expect(reef.withdrawSubmission).toHaveBeenCalledWith(11)
    wrap.unmount()
  })

  it('提交校验失败 422 时展示结构化错误列表', async () => {
    setRole('USER')
    session.user = 'alice'
    reef.submitConch.mockRejectedValue(
      new ApiError(422, 'INVALID_INPUT', '规则包校验失败', {
        errors: [{ code: 'CONCH_NAME', path: 'conch', message: '规则包名不合法' }],
        warnings: [],
      }),
    )

    const wrap = await mountPage(SubmissionsView, { attach: true })
    await flushPromises()
    await wrap.get('[data-test="open-submit-btn"]').trigger('click')
    await flushPromises()

    // 未选文件直接提交被拦截
    ;(document.body.querySelector('[data-test="confirm-submit-btn"]') as HTMLButtonElement).click()
    await flushPromises()
    expect(reef.submitConch).not.toHaveBeenCalled()
    expect(document.body.textContent).toContain('请先选择要提交的规则包文件')
    wrap.unmount()
  })
})

describe('GuideView 图文使用教程', () => {
  it('默认页展示完整 6 步新手手把手手册、两把钥匙对照、客户端配置切换与 JDK 17 启动命令', async () => {
    reef.crabDownloadInfo.mockResolvedValue({
      available: true,
      source: 'BUNDLED',
      fileName: 'hermit-crab-0.1.0-all.jar',
    })
    const wrap = await mountPage(GuideView)
    await flushPromises()

    expect(wrap.findAll('[data-test="guide-tabs"] button')).toHaveLength(4)
    expect(wrap.find('[data-test="guide-panel-quickstart"] svg').exists()).toBe(true)
    expect(wrap.get('[data-test="guide-two-keys"]').text()).toContain('Reef 接入令牌')
    expect(wrap.get('[data-test="guide-two-keys"]').text()).toContain('Crab API Key')
    expect(wrap.findAll('[data-test="guide-roadmap"] button')).toHaveLength(6)
    for (let i = 1; i <= 6; i++) {
      expect(wrap.find(`[data-test="handbook-step-${i}"]`).exists()).toBe(true)
    }
    expect(wrap.get('[data-test="handbook-step-1"]').text()).toContain('下载可执行 JAR 包')
    expect(wrap.get('[data-test="handbook-step-2"]').text()).toContain('生成令牌')
    expect(wrap.get('[data-test="handbook-step-2"]').text()).toContain('复制 JSON')
    expect(wrap.get('[data-test="handbook-step-3"]').text()).toContain('java -jar hermit-crab-0.1.0-all.jar serve')
    expect(wrap.get('[data-test="handbook-step-3"]').text()).toContain('签名公钥指纹')
    expect(wrap.get('[data-test="handbook-step-4"]').text()).toContain('可订阅规则包')
    expect(wrap.get('[data-test="handbook-step-4"]').text()).toContain('使用说明')
    expect(wrap.get('[data-test="handbook-step-4"]').text()).not.toContain('查看说明')
    expect(wrap.get('[data-test="handbook-step-5"]').text()).toContain('创建 API Key')
    expect(wrap.get('[data-test="handbook-step-6"]').text()).toContain('Agent 接入提示词')
    expect(wrap.text()).not.toContain('证书指纹')
    expect(wrap.text()).toContain('Claude Code')
    expect(wrap.text()).toContain('mcp.servers.hermit')
    expect(wrap.text()).toContain('外层不是 mcpServers')
    expect(wrap.text()).toContain('"oauth": false')
    expect(wrap.text()).toContain('[mcp_servers.hermit]')

    await wrap.get('[data-test="guide-client-opencode"]').trigger('click')
    expect(wrap.get('[data-test="guide-client-panel-opencode"]').isVisible()).toBe(true)
    await wrap.get('[data-test="guide-client-codex"]').trigger('click')
    expect(wrap.get('[data-test="guide-client-panel-codex"]').isVisible()).toBe(true)

    await wrap.get('[data-test="guide-tab-subscribe"]').trigger('click')
    expect(wrap.get('[data-test="guide-panel-subscribe"]').isVisible()).toBe(true)
    expect(wrap.get('[data-test="guide-console-confirm"]').text()).toContain('mcp.console_confirm: true')
    expect(wrap.get('[data-test="guide-console-confirm"]').text()).toContain('hermit_reason')
    expect(wrap.get('[data-test="guide-console-confirm"]').text()).toContain('X-Hermit-Reason')
    expect(wrap.get('[data-test="guide-console-confirm"]').text()).toContain('待办事项')

    await wrap.get('[data-test="guide-tab-authoring"]').trigger('click')
    expect(wrap.get('[data-test="guide-panel-authoring"]').isVisible()).toBe(true)
    expect(wrap.text()).toContain('浏览器录制')
    expect(wrap.text()).toContain('开发者工具（写规则包用）')
    expect(wrap.text()).toContain('min_crab_version: 1.21.0')
    expect(wrap.text()).toContain('console_confirm: true')
    expect(wrap.text()).toContain('health_check:')
    expect(wrap.text()).toContain('MISSING_MANUAL')
    expect(wrap.text()).toContain('4,000 字符')
    expect(wrap.text()).toContain('32,000 字符')
    expect(wrap.text()).toContain('全部权限')
    expect(wrap.text()).toContain('只允许调用只读能力')
    expect(wrap.text()).toContain('个人连接令牌')
    expect(wrap.text()).toContain('批准并签名发布')

    await wrap.get('[data-test="guide-tab-intranet"]').trigger('click')
    expect(wrap.get('[data-test="guide-panel-intranet"]').isVisible()).toBe(true)
    expect(wrap.text()).toContain('auth.origins')
    expect(wrap.text()).toContain('重新加载')
    expect(wrap.text()).toContain('auth.expired_when')
    expect(wrap.text()).toContain('health_check')
    expect(wrap.text()).toContain('download.from_json')
    expect(wrap.text()).toContain('使用说明')
    wrap.unmount()
  })

  it('启动命令用「下载 Crab」实际给出的文件名，和下载页一致', async () => {
    reef.crabDownloadInfo.mockResolvedValue({
      available: true,
      source: 'UPLOADED',
      fileName: 'crab-custom-2.jar',
    })
    const wrap = await mountPage(GuideView)
    await flushPromises()

    expect(wrap.text()).toContain('java -jar crab-custom-2.jar serve')
    expect(wrap.text()).toContain('java -jar .\\crab-custom-2.jar serve')
    expect(wrap.text()).not.toContain('hermit-crab-0.1.0-all.jar serve')
    expect(wrap.find('[data-test="guide-jar-placeholder"]').exists()).toBe(false)
    wrap.unmount()
  })

  it('取不到下载信息时回退到通配文件名，并提示换成实际文件名', async () => {
    reef.crabDownloadInfo.mockRejectedValue(new ApiError(503, 'UNAVAILABLE', 'Crab 下载暂不可用'))
    const wrap = await mountPage(GuideView)
    await flushPromises()

    expect(wrap.text()).toContain('java -jar hermit-crab-*-all.jar serve')
    expect(wrap.text()).not.toContain('hermit-crab-0.1.0-all.jar serve')
    expect(wrap.get('[data-test="guide-jar-placeholder"]').text()).toContain('换成实际下载到的文件名')
    wrap.unmount()
  })
})
