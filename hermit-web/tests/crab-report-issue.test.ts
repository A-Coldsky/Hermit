import { flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountPage } from './helpers'

const crab = vi.hoisted(() => ({
  conches: vi.fn(),
  calls: vi.fn(),
  call: vi.fn(),
  callIssuePreview: vi.fn(),
  reportCallIssue: vi.fn(),
}))

vi.mock('../apps/crab-console/src/api', () => ({ api: crab }))

import CallsView from '../apps/crab-console/src/views/CallsView.vue'

beforeEach(() => {
  vi.clearAllMocks()
  crab.conches.mockResolvedValue({ conches: [] })
  crab.calls.mockResolvedValue({ calls: [] })
})

afterEach(() => {
  document.body.innerHTML = ''
})

describe('Crab 控制台主动向规则作者反馈与脱敏诊断复制', () => {
  it('官方规则失败调用可预览脱敏内容、填写说明、复制诊断并提交至 Reef', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true })

    crab.call.mockResolvedValue({
      traceId: 'trace-fail-99',
      at: '2026-06-01T01:00:00Z',
      origin: 'OFFICIAL',
      conch: 'legacy_oa',
      action: 'list_todo',
      account: 'alice_secret_account',
      conchVersion: '1.2.0',
      success: false,
      errorCode: 'RULE_MISMATCH',
      errorMessage: 'jsonpath $.rows not found',
      durationMs: 210,
      apiKeyId: 'key_secret_99',
      source: 'REEF',
      channel: 'MCP',
      steps: [{ index: 0, type: 'request', durationMs: 180, method: 'GET', path: '/api/todo', status: 200, extractCount: 0 }],
      devTrace: null,
    })
    crab.callIssuePreview.mockResolvedValue({
      canReport: true,
      reason: null,
      alreadyReported: false,
      reportedIssueId: null,
      payload: {
        traceId: 'trace-fail-99',
        conch: 'legacy_oa',
        conchVersion: '1.2.0',
        action: 'list_todo',
        crabVersion: '1.15.0',
        errorCode: 'RULE_MISMATCH',
        errorMessage: 'jsonpath $.rows not found',
        stepIndex: 0,
        stepType: 'request',
        steps: [{ index: 0, type: 'request', durationMillis: 180, method: 'GET', path: '/api/todo', status: 200, extractCount: 0 }],
        occurredAt: '2026-06-01T01:00:00Z',
      },
    })
    crab.reportCallIssue.mockResolvedValue({
      id: 707,
      conch: 'legacy_oa',
      conchVersion: '1.2.0',
      action: 'list_todo',
      traceId: 'trace-fail-99',
      status: 'OPEN',
      createdAt: '2026-06-01T01:05:00Z',
    })

    const wrapper = await mountPage(CallsView, { attach: true, path: '/calls?trace=trace-fail-99' })
    await flushPromises()

    const openBtn = document.body.querySelector('[data-test="open-report-issue"]') as HTMLElement
    expect(openBtn).not.toBeNull()
    expect(openBtn.textContent).toContain('向规则作者反馈')
    openBtn.click()
    await flushPromises()

    const previewBox = document.body.querySelector('[data-test="report-preview-box"]') as HTMLElement
    expect(previewBox).not.toBeNull()
    expect(previewBox.textContent).toContain('legacy_oa v1.2.0')
    expect(previewBox.textContent).toContain('RULE_MISMATCH')
    expect(previewBox.textContent).toContain('/api/todo')
    // 所见即所发预览绝不含账号名和 API Key
    expect(previewBox.textContent).not.toContain('alice_secret_account')
    expect(previewBox.textContent).not.toContain('key_secret_99')

    const textarea = document.body.querySelector('textarea[data-test="report-user-note"], [data-test="report-user-note"] textarea') as HTMLTextAreaElement
    textarea.value = '今天 OA 接口字段改了'
    textarea.dispatchEvent(new Event('input'))
    await flushPromises()

    // 弹窗内支持一键复制脱敏诊断（带补充说明，不含敏感字段）
    const dialogCopyBtn = document.body.querySelector('[data-test="dialog-copy-diagnostic"]') as HTMLElement
    dialogCopyBtn.click()
    await flushPromises()
    expect(writeText).toHaveBeenCalledTimes(1)
    const copied = writeText.mock.calls[0][0] as string
    expect(copied).toContain('legacy_oa')
    expect(copied).toContain('今天 OA 接口字段改了')
    expect(copied).not.toContain('alice_secret_account')
    expect(copied).not.toContain('key_secret_99')

    const confirmBtn = document.body.querySelector('[data-test="confirm-report-issue"]') as HTMLElement
    confirmBtn.click()
    await flushPromises()

    expect(crab.reportCallIssue).toHaveBeenCalledWith('trace-fail-99', '今天 OA 接口字段改了')
    const reportedTag = document.body.querySelector('[data-test="issue-reported-tag"]') as HTMLElement
    expect(reportedTag?.textContent).toContain('已反馈给规则作者 #707')
    wrapper.unmount()
  })

  it('刷新后仍通过 alreadyReported 持久显示已反馈编号，不重复展示提交按钮', async () => {
    crab.call.mockResolvedValue({
      traceId: 'trace-done-1',
      at: '2026-06-01T01:00:00Z',
      origin: 'OFFICIAL',
      conch: 'legacy_oa',
      action: 'list_todo',
      account: 'alice',
      conchVersion: '1.2.0',
      success: false,
      errorCode: 'RULE_MISMATCH',
      errorMessage: 'boom',
      durationMs: 120,
      apiKeyId: null,
      source: 'REEF',
      channel: 'HTTP',
      steps: [],
      devTrace: null,
    })
    crab.callIssuePreview.mockResolvedValue({
      canReport: true,
      reason: null,
      alreadyReported: true,
      reportedIssueId: 888,
      payload: null,
    })

    const wrapper = await mountPage(CallsView, { attach: true, path: '/calls?trace=trace-done-1' })
    await flushPromises()

    const reportedTag = document.body.querySelector('[data-test="issue-reported-tag"]') as HTMLElement
    expect(reportedTag?.textContent).toContain('已反馈给规则作者 #888')
    expect(document.body.querySelector('[data-test="open-report-issue"]')).toBeNull()
    expect(document.body.querySelector('[data-test="copy-local-diagnostic"]')).not.toBeNull()
    wrapper.unmount()
  })

  it('未连接 Reef 时显示不可提交原因，但仍可复制去查询串的脱敏诊断；本地规则包同样支持本地复制', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true })

    crab.call.mockResolvedValue({
      traceId: 'trace-offline-1',
      at: '2026-06-01T01:00:00Z',
      origin: 'OFFICIAL',
      conch: 'legacy_oa',
      action: 'list_todo',
      account: 'secret_alice',
      conchVersion: '1.2.0',
      success: false,
      errorCode: 'RULE_MISMATCH',
      errorMessage: 'boom',
      durationMs: 100,
      apiKeyId: 'secret_key',
      source: 'REEF',
      channel: 'HTTP',
      steps: [{ index: 0, type: 'request', durationMs: 80, method: 'GET', path: '/api/todo?token=supersecret', status: 200, extractCount: 0 }],
      devTrace: null,
    })
    crab.callIssuePreview.mockResolvedValue({
      canReport: false,
      reason: '当前未连接 Reef 服务，请先在「系统设置 → 连接 Reef」配置连接后再提交',
      alreadyReported: false,
      reportedIssueId: null,
      payload: null,
    })

    const wrapper = await mountPage(CallsView, { attach: true, path: '/calls?trace=trace-offline-1' })
    await flushPromises()

    const ineligible = document.body.querySelector('[data-test="issue-report-ineligible"]') as HTMLElement
    expect(ineligible?.textContent).toContain('未连接 Reef')
    expect(document.body.querySelector('[data-test="open-report-issue"]')).toBeNull()

    const copyBtn = document.body.querySelector('[data-test="copy-local-diagnostic"]') as HTMLElement
    copyBtn.click()
    await flushPromises()
    expect(writeText).toHaveBeenCalledTimes(1)
    const offlineMd = writeText.mock.calls[0][0] as string
    expect(offlineMd).toContain('/api/todo')
    expect(offlineMd).not.toContain('supersecret')
    expect(offlineMd).not.toContain('secret_alice')
    expect(offlineMd).not.toContain('secret_key')
    wrapper.unmount()

    // 本地规则包失败调用：不显示提交至 Reef 按钮，但提供脱敏诊断复制
    writeText.mockClear()
    crab.call.mockResolvedValue({
      traceId: 'trace-local-1',
      at: '2026-06-01T01:10:00Z',
      origin: 'LOCAL',
      conch: 'my_local_oa',
      action: 'submit_form',
      account: 'local_secret_user',
      conchVersion: '0.1.0',
      success: false,
      errorCode: 'UPSTREAM_ERROR',
      errorMessage: '500 internal error',
      durationMs: 90,
      apiKeyId: 'local_key',
      source: 'LOCAL',
      channel: 'CONSOLE',
      steps: [],
      devTrace: null,
    })
    const localWrapper = await mountPage(CallsView, { attach: true, path: '/calls?trace=trace-local-1' })
    await flushPromises()

    expect(document.body.querySelector('[data-test="open-report-issue"]')).toBeNull()
    expect(document.body.querySelector('[data-test="local-diagnostic-hint"]')?.textContent).toContain('本地规则包不会发送到 Reef')
    const localCopyBtn = document.body.querySelector('[data-test="copy-local-diagnostic"]') as HTMLElement
    localCopyBtn.click()
    await flushPromises()
    expect(writeText).toHaveBeenCalledTimes(1)
    const localMd = writeText.mock.calls[0][0] as string
    expect(localMd).toContain('my_local_oa')
    expect(localMd).toContain('本地规则包')
    expect(localMd).not.toContain('local_secret_user')
    expect(localMd).not.toContain('local_key')
    localWrapper.unmount()
  })
})
