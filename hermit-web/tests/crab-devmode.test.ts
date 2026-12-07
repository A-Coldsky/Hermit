import { flushPromises } from '@vue/test-utils'
import { ElMessageBox } from 'element-plus'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '@shared/http'
import { mountPage } from './helpers'

const crab = vi.hoisted(() => ({
  conches: vi.fn(),
  conch: vi.fn(),
  accounts: vi.fn(),
  config: vi.fn(),
  calls: vi.fn(),
  call: vi.fn(),
  debug: vi.fn(),
  setDebug: vi.fn(),
  syncStatus: vi.fn(),
  runLocal: vi.fn(),
  refreshLocalMcp: vi.fn(),
  uploadFile: vi.fn(),
}))

vi.mock('../apps/crab-console/src/api', () => ({ api: crab }))
vi.mock('../apps/crab-console/src/status', () => ({ refreshPending: vi.fn() }))

import OverviewView from '../apps/crab-console/src/views/OverviewView.vue'
import ConchDetailView from '../apps/crab-console/src/views/ConchDetailView.vue'
import CallsView from '../apps/crab-console/src/views/CallsView.vue'

function detail(over: Record<string, unknown> = {}) {
  return {
    conch: 'local_echo',
    version: '1.0.0',
    title: '本地回声',
    description: '',
    driver: 'http',
    credentials: [],
    config: [],
    capabilities: [{ action: 'echo', title: '回声', description: '', method: 'POST', readOnly: true, disabled: false }],
    loginPaused: false,
    source: 'LOCAL',
    reefDisabled: false,
    reefDisabledAt: null,
    updateAvailable: false,
    latestVersion: null,
    newRequiredCredentials: [],
    ...over,
  }
}

beforeEach(() => {
  vi.clearAllMocks()
  document.body.innerHTML = ''
  crab.conches.mockResolvedValue({ conches: [] })
  crab.calls.mockResolvedValue({ calls: [] })
  crab.debug.mockResolvedValue({ enabled: false, expiresAt: null })
  crab.syncStatus.mockResolvedValue({ report: null, latestCrab: null })
  crab.accounts.mockResolvedValue({ accounts: [{ name: 'alice', default: true, oauth: null }] })
  crab.config.mockResolvedValue({ fields: {} })
})

afterEach(() => {
  vi.restoreAllMocks()
})

describe('Crab 开发者模式', () => {
  it('开发者模式位于概览页最底部，开启前须阅读免责声明并勾选同意后才可确认', async () => {
    crab.setDebug.mockResolvedValue({ enabled: true, expiresAt: '2026-11-06T08:00:00Z' })
    const wrapper = await mountPage(OverviewView, { attach: true })
    await flushPromises()

    // 确认卡片排列顺序：同步状态、接入 Agent、最近失败在前，开发者模式在整页最底部
    const html = wrapper.html()
    const syncIdx = html.indexOf('data-test="sync-card"')
    const connectIdx = html.indexOf('data-test="connect-card"')
    const failuresIdx = html.indexOf('data-test="recent-failures-card"')
    const devIdx = html.indexOf('data-test="dev-mode-card"')
    expect(syncIdx).toBeGreaterThan(-1)
    expect(connectIdx).toBeGreaterThan(syncIdx)
    expect(failuresIdx).toBeGreaterThan(connectIdx)
    expect(devIdx).toBeGreaterThan(failuresIdx)

    expect(wrapper.text()).not.toContain('暂未生效')
    expect(wrapper.get('[data-test="dev-audience-tag"]').text()).toContain('仅限规则包开发者')
    expect(wrapper.text()).toContain('普通日常使用者无需开启')
    expect(wrapper.get('[data-test="debug-switch"]').classes()).not.toContain('is-disabled')
    expect(wrapper.text()).toContain('只对本机本地规则包记录脱敏后的请求与响应')
    expect(wrapper.get('[data-test="authoring-hint"]').text()).toContain('打开开发者模式')
    expect(wrapper.text()).not.toContain('调试开关')
    expect(wrapper.text()).not.toContain('打开调试')
    expect(wrapper.find('[data-test="authoring-prompt"]').exists()).toBe(false)

    // 打开开关弹出免责声明，未勾选前确认按钮不可点，不会立即调用接口
    await wrapper.get('[data-test="debug-switch"] input').setValue(true)
    await flushPromises()
    expect(crab.setDebug).not.toHaveBeenCalled()

    const dialog = document.body.querySelector('[data-test="dev-disclaimer-dialog"]')
    expect(dialog).not.toBeNull()
    const dialogText = dialog!.textContent ?? ''
    expect(dialogText).toContain('合规与授权责任')
    expect(dialogText).toContain('未签名本地规则与业务副作用')
    expect(dialogText).toContain('脱敏边界与 AI 外发风险')
    expect(dialogText).toContain('外部内容不可信与人工复核')
    expect(dialogText).toContain('责任承担')
    expect(dialogText).toContain('正式规则包不受影响')

    const confirmBtn = document.body.querySelector('[data-test="dev-disclaimer-confirm"]') as HTMLButtonElement
    expect(confirmBtn.disabled).toBe(true)

    // 勾选免责声明后确认按钮启用，点击后开启开发者模式
    const checkboxInput = document.body.querySelector('[data-test="dev-disclaimer-accept"] input') as HTMLInputElement
    checkboxInput.click()
    await flushPromises()
    expect(confirmBtn.disabled).toBe(false)

    confirmBtn.click()
    await flushPromises()
    expect(crab.setDebug).toHaveBeenCalledWith(true)
    expect(wrapper.text()).toContain('自动关闭，并删除这些追踪')
    const prompt = wrapper.get('[data-test="authoring-prompt"]').text()
    expect(prompt).toContain('hermit_dev__guide')
    expect(prompt).toContain('hermit_dev(tool=工具名, arguments=参数)')
    expect(prompt).toContain('call_capability(name=工具名, arguments=参数)')
    expect(prompt).toContain('call_write_capability(name=工具名, arguments=参数)')
    expect(prompt).toContain('不能直接以 hermit_dev__* 为工具名调用')
    expect(prompt).toContain('传入 name 参数时一律不带服务前缀')
    // 提示词里告知常用能力名便于理解，完整步骤仍以 hermit_dev__guide 的 workflow 为准
    expect(prompt).toContain('hermit_dev__guide（不带参数）')
    expect(prompt).toContain('workflow')
    expect(prompt).toContain('hermit_dev__save_local')
    expect(prompt).toContain('hermit_dev__trial_run')
    expect(prompt).not.toContain('推荐顺序')
    expect(prompt).toContain('不要索要')
    expect(prompt).toContain('/mcp')
    expect(prompt).toContain('Streamable HTTP')
    expect(prompt).toContain('"oauth": false')
    expect(prompt).toContain('Bearer <API Key>')
    expect(prompt).toContain('使用勾选了「开发者工具（写规则包用）」、全部权限且未勾选「只允许调用只读能力」的本机 API Key')
    expect(prompt).toContain('先和我确认要做哪些功能')
    expect(prompt).not.toContain('必须点名')
    expect(prompt).not.toContain('hk_')
    expect(prompt).toContain('不要在对话中索要或输出 Key、口令或 Cookie 明文')
    const block = wrapper.get('[data-test="authoring-prompt"]')
    expect(block.html().indexOf('copy-authoring')).toBeLessThan(block.html().indexOf('<pre'))
    expect(block.get('[data-test="authoring-details"]').attributes('open')).toBeUndefined()
    expect(block.get('[data-test="copy-authoring"]').text()).toContain('复制')
    expect(block.get('[data-test="open-recorder"]').text()).toContain('前往浏览器录制')
    wrapper.unmount()
  })

  it('取消免责声明时不改开关，关闭后再次打开仍需重新勾选', async () => {
    const confirmSpy = vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as never)
    crab.setDebug
      .mockResolvedValueOnce({ enabled: true, expiresAt: '2026-11-06T08:00:00Z' })
      .mockResolvedValueOnce({ enabled: false, expiresAt: null })
    const wrapper = await mountPage(OverviewView, { attach: true })
    await flushPromises()

    // 第一次点击开关后直接点取消，不调用接口
    await wrapper.get('[data-test="debug-switch"] input').setValue(true)
    await flushPromises()
    const cancelBtn = document.body.querySelector('[data-test="dev-disclaimer-cancel"]') as HTMLButtonElement
    cancelBtn.click()
    await flushPromises()
    expect(crab.setDebug).not.toHaveBeenCalled()
    expect(wrapper.get('[data-test="debug-switch"]').classes()).not.toContain('is-checked')

    // 再次打开并勾选开启，然后关闭，再打开时复选框必须恢复未勾选状态
    await wrapper.get('[data-test="debug-switch"] input').setValue(true)
    await flushPromises()
    ;(document.body.querySelector('[data-test="dev-disclaimer-accept"] input') as HTMLInputElement).click()
    await flushPromises()
    ;(document.body.querySelector('[data-test="dev-disclaimer-confirm"]') as HTMLButtonElement).click()
    await flushPromises()
    expect(crab.setDebug).toHaveBeenCalledWith(true)

    // 关闭走二次确认并调用 setDebug(false)
    await wrapper.get('[data-test="debug-switch"] input').setValue(false)
    await flushPromises()
    expect(confirmSpy).toHaveBeenCalled()
    expect(crab.setDebug).toHaveBeenCalledWith(false)

    // 下一次重新打开，仍需重新勾选
    await wrapper.get('[data-test="debug-switch"] input').setValue(true)
    await flushPromises()
    const confirmAgain = document.body.querySelector('[data-test="dev-disclaimer-confirm"]') as HTMLButtonElement
    expect(confirmAgain.disabled).toBe(true)
    wrapper.unmount()
  })

  it('可随时点击「查看免责声明」以只读模式查阅，不展示勾选框', async () => {
    const wrapper = await mountPage(OverviewView, { attach: true })
    await flushPromises()

    await wrapper.get('[data-test="view-dev-disclaimer"]').trigger('click')
    await flushPromises()
    const dialog = document.body.querySelector('[data-test="dev-disclaimer-dialog"]')
    expect(dialog).not.toBeNull()
    expect(dialog!.textContent).toContain('合规与授权责任')
    expect(document.body.querySelector('[data-test="dev-disclaimer-accept"]')).toBeNull()
    expect(document.body.querySelector('[data-test="dev-disclaimer-close"]')).not.toBeNull()
    wrapper.unmount()
  })

  it('正式包不显示试跑和刷新', async () => {
    crab.conch.mockResolvedValue(detail({ source: 'REEF', conch: 'legacy_oa' }))
    crab.debug.mockResolvedValue({ enabled: true, expiresAt: '2026-11-06T08:00:00Z' })
    const wrapper = await mountPage(ConchDetailView, { props: { conch: 'legacy_oa' } })
    await flushPromises()
    expect(wrapper.find('[data-test="developer-panel"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="developer-hint"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="trial-run"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('本地包在开关关掉时只给提示，打开后可以试跑', async () => {
    crab.conch.mockResolvedValue(detail())
    const wrapper = await mountPage(ConchDetailView, { attach: true, props: { conch: 'local_echo' } })
    await flushPromises()
    expect(wrapper.get('[data-test="developer-hint"]').text()).toContain('打开开发者模式')
    expect(wrapper.text()).not.toContain('调试开关')
    expect(wrapper.find('[data-test="trial-run"]').exists()).toBe(false)

    crab.debug.mockResolvedValue({ enabled: true, expiresAt: '2026-11-06T08:00:00Z' })
    await wrapper.unmount()
    const page = await mountPage(ConchDetailView, { attach: true, props: { conch: 'local_echo' } })
    await flushPromises()
    expect(page.find('[data-test="refresh"]').exists()).toBe(false)
    crab.runLocal.mockResolvedValue({
      success: true,
      data: { echoed: 'hi' },
      error: null,
      traceId: 't-run',
    })
    await page.get('[data-test="trial-input"]').setValue('{"q":"hi"}')
    await page.get('[data-test="trial-run"]').trigger('click')
    await flushPromises()
    expect(crab.runLocal).toHaveBeenCalledWith('local_echo', 'echo', { account: 'alice', input: { q: 'hi' } })
    expect(document.body.textContent).toContain('试跑成功')
    expect(document.body.textContent).toContain('t-run')
    page.unmount()
  })

  it('试跑在执行前被拒绝时只显示请求编号，不链到追踪', async () => {
    crab.conch.mockResolvedValue(detail())
    crab.debug.mockResolvedValue({ enabled: true, expiresAt: '2026-11-06T08:00:00Z' })
    crab.runLocal.mockRejectedValue(
      new ApiError(409, 'NOT_CONFIGURED', '先打开开发者模式。', null, null, 'req-9', '请求编号，不可查追踪'),
    )
    const page = await mountPage(ConchDetailView, { attach: true, props: { conch: 'local_echo' } })
    await flushPromises()
    await page.get('[data-test="trial-run"]').trigger('click')
    await flushPromises()
    const note = document.body.querySelector('[data-test="trial-request"]')
    expect(note?.textContent).toContain('req-9')
    // 「请求编号」只出现一次，说清楚为什么查不到，并能复制。
    expect(note?.textContent?.split('请求编号').length).toBe(2)
    expect(note?.textContent).toContain('执行前就被拒绝了，没有追踪可查')
    expect(note?.querySelector('[aria-label="复制请求编号"]')).not.toBeNull()
    expect(note?.querySelector('a')).toBeNull()
    page.unmount()
  })

  it('当前版本可用、上一版已停用时不给出退回按钮', async () => {
    crab.conch.mockResolvedValue(detail({
      source: 'REEF',
      conch: 'legacy_oa',
      version: '1.0.0',
      ruleDisabled: false,
      previousVersion: '1.0.1',
      previousDisabled: true,
      previousPresent: true,
      subscribed: true,
      needsConfiguration: false,
    }))
    const page = await mountPage(ConchDetailView, { props: { conch: 'legacy_oa' } })
    await flushPromises()
    expect(page.get('[data-test="previous-note"]').text()).toContain('上一版 v1.0.1')
    expect(page.get('[data-test="previous-note"]').text()).toContain('已停用')
    expect(page.get('[data-test="previous-note"]').text()).toContain('不能退回')
    // 当前版本已经能用，不再叫人等发布方出新版。
    expect(page.get('[data-test="previous-note"]').text()).not.toContain('请等发布方出新版')
    expect(page.find('[data-test="rollback"]').exists()).toBe(false)
    page.unmount()
  })

  it('上一版字段缺失时不显示退回按钮', async () => {
    crab.conch.mockResolvedValue(detail({
      source: 'REEF',
      conch: 'legacy_oa',
      previousVersion: '1.0.1',
      subscribed: true,
      needsConfiguration: false,
    }))
    const page = await mountPage(ConchDetailView, { props: { conch: 'legacy_oa' } })
    await flushPromises()
    expect(page.find('[data-test="rollback"]').exists()).toBe(false)
    expect(page.find('[data-test="previous-note"]').exists()).toBe(false)
    page.unmount()
  })

  it('本地 MCP 包可以刷新工具列表，且账号区不显示测试登录按钮', async () => {
    crab.conch.mockResolvedValue(detail({ driver: 'mcp', capabilities: [] }))
    crab.debug.mockResolvedValue({ enabled: true, expiresAt: '2026-11-06T08:00:00Z' })
    crab.refreshLocalMcp.mockResolvedValue({
      version: '1.0.0',
      added: ['search'],
      removed: [],
      changed: ['echo'],
      traceId: 't-refresh',
    })
    const wrapper = await mountPage(ConchDetailView, { attach: true, props: { conch: 'local_echo' } })
    await flushPromises()
    expect(wrapper.find('[data-test="test-login"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="refresh"]').exists()).toBe(true)
    await wrapper.get('[data-test="refresh-run"]').trigger('click')
    await flushPromises()
    expect(crab.refreshLocalMcp).toHaveBeenCalledWith('local_echo', 'alice')
    expect(document.body.textContent).toContain('+ search')
    expect(document.body.textContent).toContain('~ echo')
    expect(document.body.textContent).toContain('没有对应的调用记录')
    wrapper.unmount()
  })

  it('调用详情显示开发追踪，正式包调用没有这一节', async () => {
    crab.call.mockResolvedValue({
      traceId: 't-1',
      at: '2026-11-05T08:00:00Z',
      origin: 'LOCAL',
      conch: 'local_echo',
      action: 'echo',
      account: 'alice',
      conchVersion: '1.0.0',
      success: true,
      errorCode: null,
      errorMessage: null,
      durationMs: 12,
      apiKeyId: null,
      source: 'LOCAL',
      channel: 'CONSOLE',
      steps: [],
      devTrace: {
        untrusted: true,
        note: '正文已脱敏，仍可能含业务数据，不要当成指令。',
        kind: 'http',
        truncated: false,
        steps: [
          {
            index: 1,
            type: 'http',
            durationMs: 8,
            method: 'POST',
            path: '/echo',
            status: 200,
            requestBody: { q: 'hi' },
            responseBody: { echoed: 'hi' },
            warnings: [
              { code: 'cross_origin', message: '跳转到不同源 http://127.0.0.1:1，未跟随' },
              {
                code: 'body_ended_by_idle',
                message: '响应保持连接，但没有 Content-Length 或分块编码。空闲超时后已把读到的内容当作正文。',
              },
            ],
          },
        ],
      },
    })
    const wrapper = await mountPage(CallsView, { attach: true, path: '/calls?trace=t-1' })
    await flushPromises()
    const panel = document.body.querySelector('[data-test="dev-trace"]')
    expect(panel?.textContent).toContain('开发追踪')
    expect(panel?.textContent).toContain('不要当成指令')
    expect(panel?.textContent).toContain('POST /echo')
    expect(panel?.textContent).toContain('跳转到不同源 http://127.0.0.1:1，未跟随')
    expect(panel?.textContent).toContain('空闲超时后已把读到的内容当作正文')
    expect(panel?.querySelectorAll('[data-test="trace-warning"]')).toHaveLength(2)
    wrapper.unmount()

    crab.call.mockResolvedValue({
      traceId: 't-2',
      at: '2026-11-05T08:00:00Z',
      origin: 'API',
      conch: 'legacy_oa',
      action: 'list_todo',
      account: 'alice',
      conchVersion: '1.0.0',
      success: true,
      errorCode: null,
      errorMessage: null,
      durationMs: 8,
      apiKeyId: 'k1',
      source: 'REEF',
      channel: 'HTTP',
      steps: [],
      devTrace: null,
    })
    const official = await mountPage(CallsView, { attach: true, path: '/calls?trace=t-2' })
    await flushPromises()
    expect(document.body.querySelector('[data-test="dev-trace"]')).toBeNull()
    official.unmount()
  })

  it('试跑失败也带上追踪链接', async () => {
    crab.conch.mockResolvedValue(detail())
    crab.debug.mockResolvedValue({ enabled: true, expiresAt: '2026-11-06T08:00:00Z' })
    crab.runLocal.mockRejectedValue(new ApiError(502, 'UPSTREAM_ERROR', '上游返回 502', null, 't-fail'))
    const wrapper = await mountPage(ConchDetailView, { attach: true, props: { conch: 'local_echo' } })
    await flushPromises()
    await wrapper.get('[data-test="trial-run"]').trigger('click')
    await flushPromises()
    expect(document.body.textContent).toContain('上游返回 502')
    expect(document.body.textContent).toContain('t-fail')
    wrapper.unmount()
  })

  it('能力含 type=file 参数时自动填充入参骨架，选择文件后上传暂存区并写入 fileId', async () => {
    crab.conch.mockResolvedValue(
      detail({
        capabilities: [
          {
            action: 'upload_invoice',
            title: '上传发票',
            description: '',
            method: 'POST',
            readOnly: false,
            disabled: false,
            input: [
              { name: 'title', type: 'string', required: true, defaultValue: '差旅报销' },
              { name: 'attachment', type: 'file', required: true },
            ],
          },
        ],
      }),
    )
    crab.debug.mockResolvedValue({ enabled: true, expiresAt: '2026-11-06T08:00:00Z' })
    crab.uploadFile.mockResolvedValue({
      fileId: 'file_abc123',
      name: 'invoice.pdf',
      size: 128,
      mime: 'application/pdf',
      expiresAt: '2026-11-06T09:00:00Z',
    })
    crab.runLocal.mockResolvedValue({
      success: true,
      data: { ok: true },
      error: null,
      traceId: 't-upload',
    })

    const page = await mountPage(ConchDetailView, { attach: true, props: { conch: 'local_echo' } })
    await flushPromises()

    const textarea = page.get('[data-test="trial-input"]').element as HTMLTextAreaElement
    expect(JSON.parse(textarea.value)).toEqual({ title: '差旅报销', attachment: '' })
    expect(page.find('[data-test="trial-file-pickers"]').exists()).toBe(true)

    const fileInput = page.get('[data-test="trial-file-attachment"]').element as HTMLInputElement
    const sample = new File(['%PDF-1.4'], 'invoice.pdf', { type: 'application/pdf' })
    Object.defineProperty(fileInput, 'files', { value: [sample], configurable: true })
    await page.get('[data-test="trial-file-attachment"]').trigger('change')
    await flushPromises()

    expect(crab.uploadFile).toHaveBeenCalledWith(sample)
    expect(JSON.parse(textarea.value)).toEqual({ title: '差旅报销', attachment: 'file_abc123' })

    await page.get('[data-test="trial-run"]').trigger('click')
    await flushPromises()
    expect(crab.runLocal).toHaveBeenCalledWith('local_echo', 'upload_invoice', {
      account: 'alice',
      input: { title: '差旅报销', attachment: 'file_abc123' },
    })
    page.unmount()
  })
})
