import { flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountPage } from './helpers'

const crab = vi.hoisted(() => ({
  conch: vi.fn(),
  accounts: vi.fn(),
  config: vi.fn(),
  debugStatus: vi.fn(),
  healthCheck: vi.fn(),
  testLogin: vi.fn(),
  loginInput: vi.fn(),
  authenticators: vi.fn(),
  conchReadme: vi.fn(),
}))

vi.mock('../apps/crab-console/src/api', () => ({ api: crab }))

import CrabConchDetailView from '../apps/crab-console/src/views/ConchDetailView.vue'
import AccountsPanel from '../apps/crab-console/src/components/AccountsPanel.vue'
import DiffSummary from '../apps/reef-admin/src/components/DiffSummary.vue'

beforeEach(() => {
  vi.clearAllMocks()
  crab.debugStatus.mockResolvedValue({ enabled: false, expiresAt: null, remainSeconds: 0 })
  crab.config.mockResolvedValue({ fields: {} })
  crab.accounts.mockResolvedValue({
    accounts: [
      {
        name: 'alice',
        default: true,
        needsConfiguration: false,
        missingFields: [],
        missingLabels: [],
        credentialsUnreadable: false,
        credentialMessage: null,
        loginPaused: false,
        loginPauseReason: null,
        loginInputRequired: false,
        loginInputExpiresAt: null,
        oauth: null,
        identity: null,
        authBinding: null,
      },
    ],
  })
  crab.conch.mockResolvedValue({
    conch: 'legacy_oa',
    version: '1.0.0',
    title: '老 OA',
    description: '只读待办测试',
    driver: 'http',
    source: 'REEF',
    subscribed: true,
    switchedOff: false,
    ruleDisabled: false,
    credentials: [],
    config: [],
    groups: [],
    capabilities: [
      {
        action: 'list_todo',
        title: '查询待办',
        description: '查询待办列表',
        method: 'GET',
        readOnly: true,
        kind: 'read',
        destructive: false,
        disabled: false,
        group: null,
      },
    ],
    healthChecks: [{ action: 'list_todo', title: '查询待办', input: { page: 1 } }],
    newRequiredCredentials: [],
    updateAvailable: false,
    latestVersion: null,
    previousPresent: false,
    previousVersion: null,
    previousDisabled: false,
    previousUpdatedAt: null,
    reefDisabled: false,
    reefDisabledAt: null,
    isAuthenticator: false,
    authUse: null,
  })
  crab.healthCheck.mockResolvedValue({
    conch: 'legacy_oa',
    version: '1.0.0',
    source: 'REEF',
    account: 'alice',
    passed: true,
    loginInputRequired: false,
    passedCount: 1,
    failedCount: 0,
    skippedCount: 0,
    totalDurationMillis: 42,
    checkedAt: '2026-12-25T03:00:00Z',
    items: [
      {
        action: 'list_todo',
        title: '查询待办',
        input: { page: 1 },
        status: 'PASSED',
        durationMillis: 42,
        traceId: 'trace-hc-001',
        errorCode: null,
        message: null,
      },
    ],
  })
})

afterEach(() => {
  vi.restoreAllMocks()
  document.body.innerHTML = ''
})

describe('health_check 页面联动', () => {
  it('Crab 规则包详情页顶部按钮联动默认账号执行健康检查并展示逐项结果与追踪链接', async () => {
    const wrapper = await mountPage(CrabConchDetailView, { props: { conch: 'legacy_oa' } })
    await flushPromises()

    const headerBtn = wrapper.get('[data-test="conch-health-check-btn"]')
    await headerBtn.trigger('click')
    await flushPromises()

    expect(crab.healthCheck).toHaveBeenCalledWith('legacy_oa', 'alice')
    const text = wrapper.text()
    expect(text).toContain('全部通过（1 项，耗时 42 ms）')
    expect(text).toContain('list_todo')
    expect(text).toContain('trace-hc-001')
  })

  it('Crab 账号面板仅在声明 healthChecks 时展示账号行「健康检查」按钮', async () => {
    const account = {
      name: 'alice',
      default: true,
      needsConfiguration: false,
      missingFields: [],
      missingLabels: [],
      credentialsUnreadable: false,
      credentialMessage: null,
      loginPaused: false,
      loginPauseReason: null,
      loginInputRequired: false,
      loginInputExpiresAt: null,
      oauth: null,
      identity: null,
      authBinding: null,
    }

    const withoutHealth = await mountPage(AccountsPanel, {
      props: { conch: 'legacy_oa', driver: 'http', accounts: [account], credentials: [], healthChecks: [] },
    })
    await flushPromises()
    expect(withoutHealth.find('[data-test="health-check"]').exists()).toBe(false)

    const withHealth = await mountPage(AccountsPanel, {
      props: {
        conch: 'legacy_oa',
        driver: 'http',
        accounts: [account],
        credentials: [],
        healthChecks: [{ action: 'list_todo', title: '查询待办', input: {} }],
      },
    })
    await flushPromises()
    await withHealth.get('[data-test="health-check"]').trigger('click')
    await flushPromises()
    expect(crab.healthCheck).toHaveBeenCalledWith('legacy_oa', 'alice')
  })

  it('Reef DiffSummary 展示健康检查的新增、移除与入参变更', async () => {
    const wrapper = await mountPage(DiffSummary, {
      props: {
        diff: {
          addedHealthChecks: ['ping_status'],
          removedHealthChecks: ['old_check'],
          changedHealthChecks: ['list_todo'],
        },
      },
    })
    const section = wrapper.get('[data-test="health-check-changes"]')
    expect(section.text()).toContain('健康检查')
    expect(section.text()).toContain('+ ping_status')
    expect(section.text()).toContain('− old_check')
    expect(section.text()).toContain('~ list_todo')
  })
})
