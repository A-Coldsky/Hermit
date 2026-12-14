import { flushPromises } from '@vue/test-utils'
import { ElMessage, ElMessageBox } from 'element-plus'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountPage } from './helpers'

const crab = vi.hoisted(() => ({
  conches: vi.fn(),
  conch: vi.fn(),
  apiKeys: vi.fn(),
  createApiKey: vi.fn(),
  updateApiKey: vi.fn(),
  revokeApiKey: vi.fn(),
}))

vi.mock('../apps/crab-console/src/api', () => ({ api: crab }))
vi.mock('../apps/crab-console/src/status', () => ({ refreshPending: vi.fn() }))

import { auditFieldText, configAuditLabels } from '../apps/crab-console/src/labels'
import ApiKeysView from '../apps/crab-console/src/views/ApiKeysView.vue'

function conchDetail(name: string, actions: { action: string; title: string; readOnly: boolean; group?: string | null }[]) {
  return {
    conch: name,
    version: '1.0.0',
    title: name === 'legacy_oa' ? '办公系统' : '报销系统',
    description: null,
    credentials: [],
    config: [],
    groups: [],
    capabilities: actions.map((a) => ({
      action: a.action,
      title: a.title,
      readOnly: a.readOnly,
      group: a.group ?? null,
      enabled: true,
      disabledBy: null,
    })),
    subscribed: true,
    needsConfiguration: false,
    loginPaused: false,
    source: 'REEF' as const,
    driver: 'http' as const,
    reefDisabled: false,
    reefDisabledAt: null,
    updateAvailable: false,
    latestVersion: null,
    newRequiredCredentials: [],
  }
}

beforeEach(() => {
  vi.clearAllMocks()
  document.body.innerHTML = ''
  crab.conches.mockResolvedValue({
    conches: [
      { conch: 'legacy_oa', ruleDisabled: false },
      { conch: 'expense', ruleDisabled: false },
    ],
  })
  crab.conch.mockImplementation(async (name: string) => {
    if (name === 'legacy_oa') {
      return conchDetail('legacy_oa', [
        { action: 'list_todo', title: '查待办', readOnly: true },
        { action: 'approve', title: '审批', readOnly: false },
      ])
    }
    return conchDetail('expense', [
      { action: 'list_claims', title: '查报销', readOnly: true },
    ])
  })
})

afterEach(() => {
  vi.restoreAllMocks()
  document.body.innerHTML = ''
})

describe('Crab API Key 在线编辑权限范围', () => {
  it('严格回填原有范围，支持改名/收窄直接保存，已吊销 Key 不显示编辑按钮', async () => {
    const activeKey = {
      id: 'k-active',
      name: 'oa-reader',
      prefix: 'hk_1111',
      scope: {
        all: false,
        readOnly: true,
        devTools: false,
        conches: ['legacy_oa'],
        groups: [],
        actions: ['legacy_oa.list_todo'],
      },
      createdAt: '2026-12-01T00:00:00Z',
      lastUsedAt: null,
      revokedAt: null,
    }
    const revokedKey = {
      id: 'k-revoked',
      name: 'old-key',
      prefix: 'hk_2222',
      scope: { all: true, readOnly: true, devTools: false, conches: [], groups: [], actions: [] },
      createdAt: '2026-11-01T00:00:00Z',
      lastUsedAt: null,
      revokedAt: '2026-11-10T00:00:00Z',
    }
    crab.apiKeys.mockResolvedValue({ apiKeys: [activeKey, revokedKey] })
    crab.updateApiKey.mockResolvedValue({
      ...activeKey,
      name: 'oa-reader-renamed',
    })
    const confirmSpy = vi.spyOn(ElMessageBox, 'confirm')
    const successSpy = vi.spyOn(ElMessage, 'success')

    const wrapper = await mountPage(ApiKeysView, { attach: true })
    await flushPromises()

    // 勾选显示已吊销，确认已吊销行不出现编辑按钮
    await wrapper.find('.el-checkbox').trigger('click')
    await flushPromises()
    expect(wrapper.findAll('[data-test="edit-key"]')).toHaveLength(1)

    await wrapper.get('[data-test="edit-key"]').trigger('click')
    await flushPromises()

    const dialog = document.body.querySelector('.el-dialog') as HTMLElement
    expect(dialog.textContent).toContain('编辑 API Key 权限')
    expect(dialog.querySelector('[data-test="edit-key-hint"]')?.textContent).toContain('hk_1111…')
    expect(dialog.textContent).not.toContain('只显示一次')

    const nameInput = dialog.querySelector('input[placeholder^="用途说明"]') as HTMLInputElement
    expect(nameInput.value).toBe('oa-reader')
    nameInput.value = '  oa-reader-renamed  '
    nameInput.dispatchEvent(new Event('input'))
    await flushPromises()

    ;(dialog.querySelector('[data-test="apikey-submit"]') as HTMLElement).click()
    await flushPromises()

    // 未发生提权时不弹二次确认，且严格保留原 scope
    expect(confirmSpy).not.toHaveBeenCalled()
    expect(crab.updateApiKey).toHaveBeenCalledWith('k-active', {
      name: 'oa-reader-renamed',
      readOnly: true,
      all: false,
      conches: ['legacy_oa'],
      actions: ['legacy_oa.list_todo'],
      devTools: false,
    })
    expect(successSpy).toHaveBeenCalled()
    // 不会弹出明文创建成功对话框
    expect(document.body.querySelector('[data-test="created-dialog"]')).toBeNull()
    wrapper.unmount()
  })

  it('提权操作（放开只读 / 改全部权限 / 开启开发者工具）必须经二次确认，取消时不提交', async () => {
    const restrictedKey = {
      id: 'k-low',
      name: 'agent',
      prefix: 'hk_3333',
      scope: {
        all: false,
        readOnly: true,
        devTools: false,
        conches: ['legacy_oa'],
        groups: [],
        actions: ['legacy_oa.list_todo'],
      },
      createdAt: '2026-12-01T00:00:00Z',
      lastUsedAt: null,
      revokedAt: null,
    }
    crab.apiKeys.mockResolvedValue({ apiKeys: [restrictedKey] })
    crab.updateApiKey.mockResolvedValue({
      ...restrictedKey,
      scope: { all: true, readOnly: false, devTools: true, conches: [], groups: [], actions: [] },
    })

    const confirmSpy = vi.spyOn(ElMessageBox, 'confirm')
      .mockRejectedValueOnce('cancel')
      .mockResolvedValueOnce('confirm' as never)

    const wrapper = await mountPage(ApiKeysView, { attach: true })
    await flushPromises()

    await wrapper.get('[data-test="edit-key"]').trigger('click')
    await flushPromises()

    const dialog = document.body.querySelector('.el-dialog') as HTMLElement
    // 取消只读、选全部权限、开开发者工具
    ;(dialog.querySelector('.el-checkbox') as HTMLElement).click()
    ;([...dialog.querySelectorAll('.el-radio')] as HTMLElement[]).find((r) => r.textContent?.includes('全部权限'))!.click()
    ;(dialog.querySelector('[data-test="scope-dev-tools"]') as HTMLElement).click()
    await flushPromises()

    // 第一次点击 -> 取消确认 -> 不发请求
    ;(dialog.querySelector('[data-test="apikey-submit"]') as HTMLElement).click()
    await flushPromises()
    expect(confirmSpy).toHaveBeenCalledTimes(1)
    const msg = String(confirmSpy.mock.calls[0][0])
    expect(msg).toContain('全部权限')
    expect(msg).toContain('仅只读能力')
    expect(msg).toContain('开发者工具')
    expect(crab.updateApiKey).not.toHaveBeenCalled()

    // 第二次点击 -> 确认 -> 提交更新
    ;(dialog.querySelector('[data-test="apikey-submit"]') as HTMLElement).click()
    await flushPromises()
    expect(crab.updateApiKey).toHaveBeenCalledWith('k-low', {
      name: 'agent',
      readOnly: false,
      all: true,
      conches: [],
      actions: [],
      devTools: true,
    })
    wrapper.unmount()
  })

  it('历史范围含已卸载能力时绝不静默删空而悄悄扩大权限，而是显式提示告警', async () => {
    const staleKey = {
      id: 'k-stale',
      name: 'stale-action-key',
      prefix: 'hk_4444',
      scope: {
        all: false,
        readOnly: true,
        devTools: false,
        conches: ['legacy_oa'],
        groups: [],
        actions: ['legacy_oa.removed_action'],
      },
      createdAt: '2026-12-01T00:00:00Z',
      lastUsedAt: null,
      revokedAt: null,
    }
    crab.apiKeys.mockResolvedValue({ apiKeys: [staleKey] })
    crab.updateApiKey.mockRejectedValue(new Error('能力不存在: legacy_oa.removed_action'))

    const wrapper = await mountPage(ApiKeysView, { attach: true })
    await flushPromises()

    await wrapper.get('[data-test="edit-key"]').trigger('click')
    await flushPromises()

    const dialog = document.body.querySelector('.el-dialog') as HTMLElement
    const staleAlert = dialog.querySelector('[data-test="stale-scope-warning"]')
    expect(staleAlert).not.toBeNull()
    expect(staleAlert?.textContent).toContain('legacy_oa.removed_action')

    // 直接保存不会把 actions 静默清空成 []（否则会扩大为 legacy_oa 全部能力）
    ;(dialog.querySelector('[data-test="apikey-submit"]') as HTMLElement).click()
    await flushPromises()
    expect(crab.updateApiKey).toHaveBeenCalledWith('k-stale', expect.objectContaining({
      conches: ['legacy_oa'],
      actions: ['legacy_oa.removed_action'],
    }))
    wrapper.unmount()
  })

  it('配置审计中文标签涵盖 API_KEY_UPDATED 及各变更字段', () => {
    expect(configAuditLabels.API_KEY_UPDATED?.text).toBe('修改 API Key')
    expect(auditFieldText('API_KEY_UPDATED', 'readOnly')).toBe('只读限制')
    expect(auditFieldText('API_KEY_UPDATED', 'devTools')).toBe('开发者工具')
    expect(auditFieldText('API_KEY_UPDATED', 'conches')).toBe('规则包')
  })
})
