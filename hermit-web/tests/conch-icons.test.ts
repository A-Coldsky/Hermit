import { flushPromises, mount } from '@vue/test-utils'
import { ElMessage, ElMessageBox } from 'element-plus'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountPage } from './helpers'

const reefApi = vi.hoisted(() => ({
  conch: vi.fn(),
  versions: vi.fn(),
  uploadConchIcon: vi.fn(),
  deleteConchIcon: vi.fn(),
  submissions: vi.fn(),
  submission: vi.fn(),
  submitConch: vi.fn(),
  approveSubmission: vi.fn(),
  rejectSubmission: vi.fn(),
  withdrawSubmission: vi.fn(),
  submissionYaml: vi.fn(),
  pendingSubmissionsCount: vi.fn(async () => ({ count: 0 })),
}))

const crabApi = vi.hoisted(() => ({
  conch: vi.fn(),
  accounts: vi.fn(),
  config: vi.fn(),
  debug: vi.fn(),
  localConchHistory: vi.fn(),
  uploadLocalConchIcon: vi.fn(),
  deleteLocalConchIcon: vi.fn(),
  submitLocalConch: vi.fn(),
  authenticators: vi.fn(),
  identities: vi.fn(),
}))

vi.mock('../apps/reef-admin/src/api', () => ({ api: reefApi }))
vi.mock('../apps/reef-admin/src/submissions', () => ({ refreshPendingSubmissions: vi.fn() }))
vi.mock('../apps/crab-console/src/api', () => ({ api: crabApi }))
vi.mock('../apps/crab-console/src/status', () => ({ refreshPending: vi.fn() }))

import ConchAvatar from '../shared/components/ConchAvatar.vue'
import {
  CONCH_ICON_LOADER,
  createConchIconLoader,
  MAX_ICON_BYTES,
  validateIconFileClient,
} from '../shared/conch-icon'
import ReefConchDetailView from '../apps/reef-admin/src/views/ConchDetailView.vue'
import SubmissionsView from '../apps/reef-admin/src/views/SubmissionsView.vue'
import { session, setRole } from '../apps/reef-admin/src/auth'
import CrabConchDetailView from '../apps/crab-console/src/views/ConchDetailView.vue'

const SHA_1 = '1'.repeat(64)
const SHA_2 = '2'.repeat(64)

let urlSeq = 0
const origCreateObjectURL = URL.createObjectURL
const origRevokeObjectURL = URL.revokeObjectURL
const revokedUrls: string[] = []

beforeEach(() => {
  vi.clearAllMocks()
  document.body.innerHTML = ''
  urlSeq = 0
  revokedUrls.length = 0
  URL.createObjectURL = vi.fn(() => `blob:icon-${++urlSeq}`)
  URL.revokeObjectURL = vi.fn((u: string) => {
    revokedUrls.push(u)
  })
  session.token = 'jwt'
  session.user = 'admin'
  setRole('ADMIN')
})

afterEach(() => {
  URL.createObjectURL = origCreateObjectURL
  URL.revokeObjectURL = origRevokeObjectURL
  document.body.innerHTML = ''
})

describe('规则包自定义图标基础能力', () => {
  it('客户端校验拒绝 SVG、动图与超大文件，放行 PNG/WebP/JPEG', () => {
    const svg = new File(['<svg/>'], 'evil.svg', { type: 'image/svg+xml' })
    const gif = new File(['GIF89a'], 'anim.gif', { type: 'image/gif' })
    const empty = new File([], 'empty.png', { type: 'image/png' })
    const tooBig = new File([new Uint8Array(MAX_ICON_BYTES + 1)], 'big.png', { type: 'image/png' })
    const png = new File([new Uint8Array([1, 2, 3, 4])], 'logo.png', { type: 'image/png' })
    const webp = new File([new Uint8Array([1, 2, 3, 4])], 'logo.webp', { type: 'image/webp' })

    expect(validateIconFileClient(svg)).toContain('不支持 SVG')
    expect(validateIconFileClient(gif)).toContain('不支持 SVG')
    expect(validateIconFileClient(empty)).toContain('不能为空')
    expect(validateIconFileClient(tooBig)).toContain('64 KiB')
    expect(validateIconFileClient(png)).toBeNull()
    expect(validateIconFileClient(webp)).toBeNull()
  })

  it('带鉴权图标缓存去重并发请求、按 LRU 淘汰并支持 clear()', async () => {
    const fetcher = vi.fn(async () => new Blob([new Uint8Array([1, 2, 3])], { type: 'image/png' }))
    const loader = createConchIconLoader(fetcher, 2)

    const [a1, a2] = await Promise.all([
      loader.load('/api/admin/conches/oa/icon', SHA_1),
      loader.load('/api/admin/conches/oa/icon', SHA_1),
    ])
    expect(a1).toBe('blob:icon-1')
    expect(a2).toBe('blob:icon-1')
    expect(fetcher).toHaveBeenCalledTimes(1)
    expect(fetcher).toHaveBeenCalledWith(`/api/admin/conches/oa/icon?v=${SHA_1}`)

    await loader.load('/api/admin/conches/hr/icon', SHA_1)
    await loader.load('/api/admin/conches/crm/icon', SHA_2)
    // 超过容量 2，淘汰最早的 blob:icon-1
    expect(revokedUrls).toContain('blob:icon-1')

    loader.clear()
    expect(revokedUrls).toContain('blob:icon-2')
    expect(revokedUrls).toContain('blob:icon-3')
  })

  it('ConchAvatar 在无图标时回退字母、有图标时经 loader 渲染位图、加载失败时回退字母', async () => {
    const fetcher = vi.fn(async () => new Blob([new Uint8Array([1, 2, 3])], { type: 'image/png' }))
    const loader = createConchIconLoader(fetcher)

    const fallback = mount(ConchAvatar, {
      props: { name: 'corp_oa', title: '协同办公', iconPath: '/api/admin/conches/corp_oa/icon', iconHash: null },
      global: { provide: { [CONCH_ICON_LOADER as symbol]: loader } },
    })
    await flushPromises()
    expect(fallback.find('[data-test="conch-avatar-img"]').exists()).toBe(false)
    expect(fallback.text()).toBe('协')
    expect(fetcher).not.toHaveBeenCalled()

    const withIcon = mount(ConchAvatar, {
      props: { name: 'corp_oa', title: '协同办公', iconPath: '/api/admin/conches/corp_oa/icon', iconHash: SHA_1 },
      global: { provide: { [CONCH_ICON_LOADER as symbol]: loader } },
    })
    await flushPromises()
    const img = withIcon.find('[data-test="conch-avatar-img"]')
    expect(img.exists()).toBe(true)
    expect(img.attributes('src')).toBe('blob:icon-1')

    await img.trigger('error')
    expect(withIcon.find('[data-test="conch-avatar-img"]').exists()).toBe(false)
    expect(withIcon.text()).toBe('协')

    // 直接预览 src 优先且不触发 loader
    const direct = mount(ConchAvatar, {
      props: { name: 'corp_oa', src: 'blob:local-preview' },
      global: { provide: { [CONCH_ICON_LOADER as symbol]: loader } },
    })
    expect(direct.find('[data-test="conch-avatar-img"]').attributes('src')).toBe('blob:local-preview')
    expect(fetcher).toHaveBeenCalledTimes(1)
  })
})

describe('Reef 管理台图标管理与审批预览', () => {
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
    ...over,
  })

  it('Reef 详情页按 canEditIcon 显示上传与恢复默认按钮，并拒绝 SVG', async () => {
    const warnSpy = vi.spyOn(ElMessage, 'warning').mockImplementation(() => ({ close: () => {} }) as never)
    const okSpy = vi.spyOn(ElMessage, 'success').mockImplementation(() => ({ close: () => {} }) as never)
    vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as never)

    reefApi.versions.mockResolvedValue([
      {
        version: '1.0.0',
        status: 'PUBLISHED',
        uploadedBy: 'admin',
        uploadedAt: '2026-12-01T00:00:00Z',
        publishedBy: 'admin',
        publishedAt: '2026-12-01T00:00:00Z',
        current: true,
        warningCount: 0,
        warnings: [],
        pullCount: 1,
      },
    ])
    reefApi.conch.mockResolvedValue(sampleReefDetail({ canEditIcon: true, iconSha256: null }))
    reefApi.uploadConchIcon.mockResolvedValue({
      conch: 'corp_oa',
      iconSha256: SHA_1,
      contentType: 'image/png',
      sizeBytes: 120,
      width: 32,
      height: 32,
    })
    reefApi.deleteConchIcon.mockResolvedValue({ conch: 'corp_oa', deleted: true })

    const wrapper = await mountPage(ReefConchDetailView, { props: { conch: 'corp_oa' } })
    await flushPromises()
    expect(wrapper.find('[data-test="upload-conch-icon-btn"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="delete-conch-icon-btn"]').exists()).toBe(false)

    // 选择 SVG 被客户端拦截
    const input = wrapper.find('[data-test="conch-icon-input"]').element as HTMLInputElement
    const svgFile = new File(['<svg/>'], 'bad.svg', { type: 'image/svg+xml' })
    Object.defineProperty(input, 'files', { value: [svgFile], configurable: true })
    await wrapper.find('[data-test="conch-icon-input"]').trigger('change')
    expect(warnSpy).toHaveBeenCalled()
    expect(reefApi.uploadConchIcon).not.toHaveBeenCalled()

    // 上传 PNG 成功并出现恢复默认按钮
    const pngFile = new File([new Uint8Array([137, 80, 78, 71])], 'oa.png', { type: 'image/png' })
    Object.defineProperty(input, 'files', { value: [pngFile], configurable: true })
    await wrapper.find('[data-test="conch-icon-input"]').trigger('change')
    await flushPromises()
    expect(reefApi.uploadConchIcon).toHaveBeenCalledWith('corp_oa', pngFile)
    expect(okSpy).toHaveBeenCalled()
    expect(wrapper.find('[data-test="delete-conch-icon-btn"]').exists()).toBe(true)

    await wrapper.find('[data-test="delete-conch-icon-btn"]').trigger('click')
    await flushPromises()
    expect(reefApi.deleteConchIcon).toHaveBeenCalledWith('corp_oa')
    expect(wrapper.find('[data-test="delete-conch-icon-btn"]').exists()).toBe(false)
    wrapper.unmount()

    // 无权限时不展示上传按钮
    reefApi.conch.mockResolvedValue(sampleReefDetail({ canEditIcon: false, iconSha256: SHA_1 }))
    const readonly = await mountPage(ReefConchDetailView, { props: { conch: 'corp_oa' } })
    await flushPromises()
    expect(readonly.find('[data-test="upload-conch-icon-btn"]').exists()).toBe(false)
    expect(readonly.find('[data-test="delete-conch-icon-btn"]').exists()).toBe(false)
    readonly.unmount()
  })

  it('审批列表与抽屉展示图标对比预览，提交弹窗支持附带图标并传给 submitConch', async () => {
    const warnSpy = vi.spyOn(ElMessage, 'warning').mockImplementation(() => ({ close: () => {} }) as never)
    vi.spyOn(ElMessage, 'success').mockImplementation(() => ({ close: () => {} }) as never)

    const submissionRow = {
      id: 42,
      conch: 'corp_oa',
      version: '1.1.0',
      sha256: SHA_1,
      minCrabVersion: '1.0.0',
      driver: 'http',
      title: '协同办公',
      status: 'PENDING' as const,
      submitNote: '换新图标',
      submittedBy: 'alice',
      submittedAt: '2026-12-07T00:00:00Z',
      reviewedBy: null,
      reviewedAt: null,
      reviewComment: null,
      warningCount: 0,
      iconSha256: SHA_2,
    }
    const submissionDetail = {
      ...submissionRow,
      warnings: [],
      diff: {},
      currentPublishedVersion: '1.0.0',
      conchDisabled: false,
      versionConflict: false,
      currentIconSha256: SHA_1,
    }
    reefApi.submissions.mockResolvedValue([submissionRow])
    reefApi.submission.mockResolvedValue(submissionDetail)
    reefApi.submitConch.mockResolvedValue(submissionDetail)

    const wrapper = await mountPage(SubmissionsView, { attach: true })
    await flushPromises()
    expect(wrapper.find('[data-test="submission-has-icon-tag"]').exists()).toBe(true)

    await wrapper.find('[data-test="view-submission-btn"]').trigger('click')
    await flushPromises()
    const preview = document.body.querySelector('[data-test="submission-icon-preview"]')
    expect(preview?.textContent).toContain('当前正式图标')
    expect(preview?.textContent).toContain('本次提交图标')
    expect(preview?.textContent).toContain('批准发布后将同步更新正式包图标')

    // 切到普通用户打开提交弹窗，验证可选图标上传
    setRole('USER')
    session.user = 'alice'
    await flushPromises()
    await wrapper.get('[data-test="open-submit-btn"]').trigger('click')
    await flushPromises()

    const iconInput = document.body.querySelector('[data-test="submit-icon-input"]') as HTMLInputElement
    expect(iconInput).not.toBeNull()
    const svgFile = new File(['<svg/>'], 'bad.svg', { type: 'image/svg+xml' })
    Object.defineProperty(iconInput, 'files', { value: [svgFile], configurable: true })
    iconInput.dispatchEvent(new Event('change'))
    await flushPromises()
    expect(warnSpy).toHaveBeenCalled()

    const pngFile = new File([new Uint8Array([137, 80, 78, 71])], 'oa-new.png', { type: 'image/png' })
    Object.defineProperty(iconInput, 'files', { value: [pngFile], configurable: true })
    iconInput.dispatchEvent(new Event('change'))
    await flushPromises()
    expect(document.body.textContent).toContain('oa-new.png')

    const yamlFile = new File(['conch: corp_oa\nversion: 1.1.0\n'], 'corp_oa.yaml', { type: 'text/yaml' })
    const uploadInput = document.body.querySelector('.el-upload__input') as HTMLInputElement
    Object.defineProperty(uploadInput, 'files', { value: [yamlFile], configurable: true })
    uploadInput.dispatchEvent(new Event('change'))
    await flushPromises()

    ;(document.body.querySelector('[data-test="confirm-submit-btn"]') as HTMLButtonElement).click()
    await flushPromises()
    expect(reefApi.submitConch).toHaveBeenCalledWith(yamlFile, '', pngFile)
    wrapper.unmount()
  })
})

describe('Crab 控制台本地规则包图标管理', () => {
  const sampleCrabDetail = (over: Record<string, unknown> = {}) => ({
    conch: 'local_oa',
    version: '1.0.0',
    title: '本地 OA',
    description: '本地调试',
    driver: 'http',
    source: 'LOCAL',
    subscribed: false,
    needsConfiguration: false,
    loginPaused: false,
    reefDisabled: false,
    reefDisabledAt: null,
    updateAvailable: false,
    latestVersion: null,
    newRequiredCredentials: [],
    credentials: [],
    config: [],
    capabilities: [],
    reefConnected: true,
    iconSha256: null,
    ...over,
  })

  it('本地规则包支持上传/删除图标并在提交 Reef 弹窗展示附带提示，正式包不显示上传按钮', async () => {
    vi.spyOn(ElMessage, 'success').mockImplementation(() => ({ close: () => {} }) as never)
    vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as never)

    crabApi.accounts.mockResolvedValue({ accounts: [] })
    crabApi.config.mockResolvedValue({ fields: {} })
    crabApi.debug.mockResolvedValue({ enabled: false, expiresAt: null })
    crabApi.localConchHistory.mockResolvedValue({ history: [] })
    crabApi.authenticators.mockResolvedValue({ authenticators: [] })
    crabApi.identities.mockResolvedValue({ identities: [] })
    crabApi.conch.mockResolvedValue(sampleCrabDetail({ source: 'LOCAL', iconSha256: null }))
    crabApi.uploadLocalConchIcon.mockResolvedValue({
      conch: 'local_oa',
      iconSha256: SHA_1,
      contentType: 'image/png',
      sizeBytes: 99,
      width: 32,
      height: 32,
    })
    crabApi.deleteLocalConchIcon.mockResolvedValue({ conch: 'local_oa', deleted: true })

    const localView = await mountPage(CrabConchDetailView, { props: { conch: 'local_oa' }, attach: true })
    await flushPromises()
    expect(localView.find('[data-test="upload-local-icon-btn"]').exists()).toBe(true)
    expect(localView.find('[data-test="delete-local-icon-btn"]').exists()).toBe(false)

    const input = localView.find('[data-test="local-icon-input"]').element as HTMLInputElement
    const pngFile = new File([new Uint8Array([137, 80, 78, 71])], 'local.png', { type: 'image/png' })
    Object.defineProperty(input, 'files', { value: [pngFile], configurable: true })
    await localView.find('[data-test="local-icon-input"]').trigger('change')
    await flushPromises()
    expect(crabApi.uploadLocalConchIcon).toHaveBeenCalledWith('local_oa', pngFile)
    expect(localView.find('[data-test="delete-local-icon-btn"]').exists()).toBe(true)

    // 打开提交到 Reef 弹窗：应显示附带本地图标预览提示
    await localView.find('[data-test="submit-to-reef"]').trigger('click')
    await flushPromises()
    expect(document.body.querySelector('[data-test="submit-reef-icon-preview"]')?.textContent).toContain('附带当前本地自定义图标')

    // 恢复默认图标
    await localView.find('[data-test="delete-local-icon-btn"]').trigger('click')
    await flushPromises()
    expect(crabApi.deleteLocalConchIcon).toHaveBeenCalledWith('local_oa')
    expect(localView.find('[data-test="delete-local-icon-btn"]').exists()).toBe(false)
    localView.unmount()

    // 正式包不显示本地上传按钮
    crabApi.conch.mockResolvedValue(sampleCrabDetail({ source: 'REEF', subscribed: true, iconSha256: SHA_1 }))
    const officialView = await mountPage(CrabConchDetailView, { props: { conch: 'local_oa' } })
    await flushPromises()
    expect(officialView.find('[data-test="upload-local-icon-btn"]').exists()).toBe(false)
    expect(officialView.find('[data-test="delete-local-icon-btn"]').exists()).toBe(false)
    officialView.unmount()
  })
})
