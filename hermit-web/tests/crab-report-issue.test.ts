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

describe('Crab 控制台主动上报官方规则故障', () => {
  it('官方规则失败调用可预览脱敏内容、填写说明并提交至 Reef', async () => {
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

    const confirmBtn = document.body.querySelector('[data-test="confirm-report-issue"]') as HTMLElement
    confirmBtn.click()
    await flushPromises()

    expect(crab.reportCallIssue).toHaveBeenCalledWith('trace-fail-99', '今天 OA 接口字段改了')
    const reportedTag = document.body.querySelector('[data-test="issue-reported-tag"]') as HTMLElement
    expect(reportedTag?.textContent).toContain('#707')
    wrapper.unmount()
  })

  it('未连接或离线官方包显示不可上报原因，本地规则包不显示上报条', async () => {
    crab.call.mockResolvedValue({
      traceId: 'trace-offline-1',
      at: '2026-06-01T01:00:00Z',
      origin: 'OFFICIAL',
      conch: 'legacy_oa',
      action: 'list_todo',
      account: 'alice',
      conchVersion: '1.2.0',
      success: false,
      errorCode: 'RULE_MISMATCH',
      errorMessage: 'boom',
      durationMs: 100,
      apiKeyId: null,
      source: 'REEF',
      channel: 'HTTP',
      steps: [],
      devTrace: null,
    })
    crab.callIssuePreview.mockResolvedValue({
      canReport: false,
      reason: '当前未连接 Reef 服务，请先在「Reef 连接」配置连接后再上报',
      payload: null,
    })

    const wrapper = await mountPage(CallsView, { attach: true, path: '/calls?trace=trace-offline-1' })
    await flushPromises()

    const ineligible = document.body.querySelector('[data-test="issue-report-ineligible"]') as HTMLElement
    expect(ineligible?.textContent).toContain('未连接 Reef')
    expect(document.body.querySelector('[data-test="open-report-issue"]')).toBeNull()
    wrapper.unmount()
  })
})
