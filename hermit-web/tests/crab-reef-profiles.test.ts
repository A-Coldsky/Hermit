import { flushPromises } from '@vue/test-utils'
import { ElMessage, ElMessageBox } from 'element-plus'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '../shared/http'
import { mountPage } from './helpers'

const crab = vi.hoisted(() => ({
  reef: vi.fn(),
  syncStatus: vi.fn(),
  importReefBootstrap: vi.fn(),
  disconnectReef: vi.fn(),
  activateReefProfile: vi.fn(),
  activateConfigReef: vi.fn(),
  renameReefProfile: vi.fn(),
  deleteReefProfile: vi.fn(),
  conches: vi.fn(),
  conch: vi.fn(),
  accounts: vi.fn(),
  config: vi.fn(),
  debug: vi.fn(),
  authenticators: vi.fn(),
  localConches: vi.fn(),
  pendingLocalOverwrites: vi.fn(),
  localOverrideGrants: vi.fn(),
  localConchHistory: vi.fn(),
  catalog: vi.fn(),
  subscribe: vi.fn(),
}))
const refreshPending = vi.hoisted(() => vi.fn())

vi.mock('../apps/crab-console/src/api', () => ({ api: crab }))
vi.mock('../apps/crab-console/src/status', () => ({ refreshPending, pendingConches: { value: 0 } }))

import App from '../apps/crab-console/src/App.vue'
import { clearReefGuideSnooze, resetReefGuideSession } from '../apps/crab-console/src/reef-guide'
import CatalogView from '../apps/crab-console/src/views/CatalogView.vue'
import ConchDetailView from '../apps/crab-console/src/views/ConchDetailView.vue'
import ConchesView from '../apps/crab-console/src/views/ConchesView.vue'
import ReefView from '../apps/crab-console/src/views/ReefView.vue'

const instanceId = '0f8fad5b-d9cb-469f-a165-70867728950e'
const bootstrapB = {
  kind: 'hermit-crab-bootstrap',
  version: 1,
  reef: {
    url: 'https://reef-b.example.com',
    token: 'hat_secret_b',
    publicKey: '-----BEGIN PUBLIC KEY-----\nMCo=\n-----END PUBLIC KEY-----\n',
  },
  owner: 'bob',
  tokenName: '测试 Reef',
  createdAt: '2026-11-30T04:00:00Z',
}

const singleConnected = {
  configured: true,
  source: 'BOOTSTRAP' as const,
  url: 'https://reef-a.example.com',
  owner: 'alice',
  tokenName: '生产令牌',
  tokenPrefix: 'hat_aaa',
  publicKeyFingerprint: 'aa'.repeat(32),
  instanceId,
  importedAt: '2026-11-30T04:00:00Z',
  activeProfileId: 'prof-a',
  activeProfileName: '生产环境',
  explicitlyDisconnected: false,
  hasConfigConnection: false,
  configConnection: null,
  profiles: [
    {
      id: 'prof-a',
      name: '生产环境',
      url: 'https://reef-a.example.com',
      owner: 'alice',
      tokenName: '生产令牌',
      tokenPrefix: 'hat_aaa',
      publicKeyFingerprint: 'aa'.repeat(32),
      active: true,
      unreadable: false,
      createdAt: '2026-11-30T04:00:00Z',
      updatedAt: '2026-11-30T04:00:00Z',
      lastConnectedAt: '2026-11-30T04:00:00Z',
    },
  ],
}

const disconnectedWithSaved = {
  ...singleConnected,
  configured: false,
  source: null,
  url: null,
  owner: null,
  tokenName: null,
  tokenPrefix: null,
  publicKeyFingerprint: null,
  importedAt: null,
  activeProfileId: null,
  activeProfileName: null,
  explicitlyDisconnected: true,
  profiles: [{ ...singleConnected.profiles[0], active: false }],
}

const multiConnected = {
  ...singleConnected,
  profiles: [
    singleConnected.profiles[0],
    {
      id: 'prof-b',
      name: '测试环境',
      url: 'https://reef-b.example.com',
      owner: 'bob',
      tokenName: '测试令牌',
      tokenPrefix: 'hat_bbb',
      publicKeyFingerprint: 'bb'.repeat(32),
      active: false,
      unreadable: false,
      createdAt: '2026-11-30T05:00:00Z',
      updatedAt: '2026-11-30T05:00:00Z',
      lastConnectedAt: null,
    },
  ],
}

function guideVisible(): boolean {
  const dialog = document.body.querySelector('[data-test="reef-guide-dialog"]') as HTMLElement | null
  if (!dialog) return false
  const overlay = dialog.closest('.el-overlay') as HTMLElement | null
  if (overlay && overlay.style.display === 'none') return false
  return dialog.style.display !== 'none'
}

beforeEach(() => {
  vi.clearAllMocks()
  clearReefGuideSnooze()
  resetReefGuideSession()
  crab.reef.mockResolvedValue(singleConnected)
  crab.syncStatus.mockResolvedValue({ report: null, latestCrab: null })
  crab.authenticators.mockResolvedValue({ authenticators: [] })
  crab.localConches.mockResolvedValue({ conches: [] })
  crab.pendingLocalOverwrites.mockResolvedValue({ pending: [] })
  crab.localOverrideGrants.mockResolvedValue({ grants: [] })
  crab.localConchHistory.mockResolvedValue({ history: [] })
  crab.debug.mockResolvedValue({ enabled: false, expiresAt: null })
  crab.accounts.mockResolvedValue({ accounts: [] })
  crab.config.mockResolvedValue({ fields: {} })
})

afterEach(() => {
  clearReefGuideSnooze()
  resetReefGuideSession()
  document.body.innerHTML = ''
})

describe('顶栏 Reef 状态与渐进式切换器', () => {
  it('单 Reef 时顶栏仅做静态展示（不可点击、无下拉切换器）', async () => {
    crab.reef.mockResolvedValue(singleConnected)
    const wrapper = await mountPage(App, { attach: true, path: '/' })
    await flushPromises()

    expect(wrapper.find('[data-test="topbar-reef-static"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="topbar-reef-switcher"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="topbar-reef-static"]').text()).toContain('生产环境')
    wrapper.unmount()
  })

  it('多 Reef（>=2 个连接）时顶栏才开放点击切换器并支持一键切换', async () => {
    const switchedToB = {
      ...multiConnected,
      url: 'https://reef-b.example.com',
      owner: 'bob',
      tokenName: '测试令牌',
      tokenPrefix: 'hat_bbb',
      publicKeyFingerprint: 'bb'.repeat(32),
      activeProfileId: 'prof-b',
      activeProfileName: '测试环境',
      profiles: [
        { ...multiConnected.profiles[0], active: false },
        { ...multiConnected.profiles[1], active: true },
      ],
    }
    crab.reef.mockResolvedValue(multiConnected)
    crab.activateReefProfile.mockResolvedValue(switchedToB)
    const success = vi.spyOn(ElMessage, 'success').mockImplementation(() => ({}) as never)

    const wrapper = await mountPage(App, { attach: true, path: '/' })
    await flushPromises()

    expect(wrapper.find('[data-test="topbar-reef-static"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="topbar-reef-switcher"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="topbar-reef-trigger"]').text()).toContain('生产环境')

    // 触发下拉菜单选中第二个连接
    const dropdown = wrapper.findComponent({ name: 'ElDropdown' })
    dropdown.vm.$emit('command', 'profile:prof-b')
    await flushPromises()

    expect(crab.activateReefProfile).toHaveBeenCalledWith('prof-b')
    expect(wrapper.get('[data-test="topbar-reef-trigger"]').text()).toContain('测试环境')
    expect(success).toHaveBeenCalled()
    success.mockRestore()
    wrapper.unmount()
  })

  it('主动断开 Reef 连接后不再自动弹出引导弹窗', async () => {
    crab.reef.mockResolvedValue(disconnectedWithSaved)
    const wrapper = await mountPage(App, { attach: true, path: '/' })
    await flushPromises()

    expect(guideVisible()).toBe(false)
    expect(wrapper.find('[data-test="topbar-reef-static"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="topbar-reef-static"]').text()).toContain('已断开 Reef')
    wrapper.unmount()
  })
})

describe('连接 Reef 页面：断开连接与多连接管理', () => {
  it('单 Reef 已连接时不显示「已保存的连接」卡片，提供断开连接按钮', async () => {
    crab.reef.mockResolvedValue(singleConnected)
    crab.disconnectReef.mockResolvedValue(disconnectedWithSaved)
    const confirm = vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as never)
    const success = vi.spyOn(ElMessage, 'success').mockImplementation(() => ({}) as never)

    const wrapper = await mountPage(ReefView)
    await flushPromises()

    expect(wrapper.find('[data-test="reef-profiles-card"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="reef-disconnect-btn"]').exists()).toBe(true)

    await wrapper.get('[data-test="reef-disconnect-btn"]').trigger('click')
    await flushPromises()

    expect(confirm).toHaveBeenCalled()
    expect(crab.disconnectReef).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-test="reef-disconnected-state"]').exists()).toBe(true)
    // 断开后展示已保存的连接以便一键重连
    expect(wrapper.find('[data-test="reef-profiles-card"]').exists()).toBe(true)

    confirm.mockRestore()
    success.mockRestore()
  })

  it('勾选「保留当前连接」导入新 JSON 时以 mode=add 提交并带可选名称', async () => {
    crab.reef.mockResolvedValue(singleConnected)
    crab.importReefBootstrap.mockResolvedValue(multiConnected)
    const success = vi.spyOn(ElMessage, 'success').mockImplementation(() => ({}) as never)

    const wrapper = await mountPage(ReefView)
    await flushPromises()

    await wrapper.get('textarea[data-test="bootstrap-text"], [data-test="bootstrap-text"] textarea').setValue(JSON.stringify(bootstrapB))
    await flushPromises()

    const checkbox = wrapper.get('[data-test="reef-keep-existing"] input[type="checkbox"]')
    await checkbox.setValue(true)
    await flushPromises()

    const nameInput = wrapper.get('input[data-test="reef-profile-name"], [data-test="reef-profile-name"] input')
    await nameInput.setValue('测试环境')
    await flushPromises()

    await wrapper.get('[data-test="bootstrap-submit"]').trigger('click')
    await flushPromises()

    expect(crab.importReefBootstrap).toHaveBeenCalledWith(bootstrapB, { mode: 'add', name: '测试环境' })
    expect(wrapper.find('[data-test="reef-profiles-card"]').exists()).toBe(true)
    expect(wrapper.findAll('[data-test="reef-profile-row"]')).toHaveLength(2)

    success.mockRestore()
  })

  it('多 Reef 列表支持切换、重命名与删除，切换失败时提示错误且保持原状', async () => {
    crab.reef.mockResolvedValue(multiConnected)
    crab.activateReefProfile.mockRejectedValueOnce(new ApiError(400, 'INVALID_INPUT', 'cannot reach reef'))
    const errorSpy = vi.spyOn(ElMessage, 'error').mockImplementation(() => ({}) as never)

    const wrapper = await mountPage(ReefView)
    await flushPromises()

    expect(wrapper.find('[data-test="reef-profiles-card"]').exists()).toBe(true)
    await wrapper.get('[data-test="profile-activate"]').trigger('click')
    await flushPromises()

    expect(crab.activateReefProfile).toHaveBeenCalledWith('prof-b')
    expect((errorSpy.mock.calls[0]?.[0] as { message: string }).message).toContain('连不上 Reef')
    // 切换失败后原连接仍保持激活
    expect(wrapper.get('[data-test="connection"]').text()).toContain('https://reef-a.example.com')

    // 重命名
    const prompt = vi.spyOn(ElMessageBox, 'prompt').mockResolvedValue({ value: '主生产', action: 'confirm' } as never)
    crab.renameReefProfile.mockResolvedValue({
      ...multiConnected,
      activeProfileName: '主生产',
      profiles: [{ ...multiConnected.profiles[0], name: '主生产' }, multiConnected.profiles[1]],
    })
    await wrapper.findAll('[data-test="profile-rename"]')[0].trigger('click')
    await flushPromises()
    expect(crab.renameReefProfile).toHaveBeenCalledWith('prof-a', '主生产')

    // 删除非激活连接
    const confirm = vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as never)
    crab.deleteReefProfile.mockResolvedValue(singleConnected)
    await wrapper.findAll('[data-test="profile-delete"]')[1].trigger('click')
    await flushPromises()
    expect(crab.deleteReefProfile).toHaveBeenCalledWith('prof-b')
    // 删到只剩 1 个活跃连接时，「已保存的连接」自动收起
    expect(wrapper.find('[data-test="reef-profiles-card"]').exists()).toBe(false)

    prompt.mockRestore()
    confirm.mockRestore()
    errorSpy.mockRestore()
  })
})

describe('离线正式包标识与跨 Reef 同名保护', () => {
  it('正式包列表与详情仅在 officialOffline 为 true 时展示离线不上报标记', async () => {
    crab.conches.mockResolvedValue({
      conches: [
        {
          conch: 'oa_offline',
          version: '1.0.0',
          title: '离线 OA',
          capabilityCount: 2,
          subscribed: true,
          accountCount: 1,
          needsConfiguration: false,
          loginPaused: false,
          source: 'REEF',
          driver: 'http',
          reefDisabled: false,
          reefDisabledAt: null,
          updateAvailable: false,
          latestVersion: null,
          newRequiredCredentials: [],
          officialOffline: true,
          sourceReefLabel: 'https://reef-a.example.com',
        },
        {
          conch: 'oa_online',
          version: '1.0.0',
          title: '在线 OA',
          capabilityCount: 1,
          subscribed: true,
          accountCount: 1,
          needsConfiguration: false,
          loginPaused: false,
          source: 'REEF',
          driver: 'http',
          reefDisabled: false,
          reefDisabledAt: null,
          updateAvailable: false,
          latestVersion: null,
          newRequiredCredentials: [],
          officialOffline: false,
        },
      ],
    })

    const listWrapper = await mountPage(ConchesView)
    await flushPromises()
    const offlineTags = listWrapper.findAll('[data-test="official-offline-tag"]')
    expect(offlineTags).toHaveLength(1)
    expect(offlineTags[0].text()).toContain('已离线（不上报）')
    expect(listWrapper.get('[data-test="official-offline-note"]').text()).toContain('https://reef-a.example.com')

    crab.conch.mockResolvedValue({
      conch: 'oa_offline',
      version: '1.0.0',
      title: '离线 OA',
      description: null,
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
      latestVersion: null,
      newRequiredCredentials: [],
      officialOffline: true,
      sourceReefLabel: 'https://reef-a.example.com',
    })
    const detailWrapper = await mountPage(ConchDetailView, { props: { conch: 'oa_offline' } })
    await flushPromises()
    expect(detailWrapper.get('[data-test="official-offline-tag"]').text()).toContain('已离线（不上报）')
    expect(detailWrapper.get('[data-test="official-offline-alert"]').text()).toContain('https://reef-a.example.com')
  })

  it('可订阅目录遇到跨 Reef 同名包冲突时禁用订阅并提示退订旧包', async () => {
    crab.catalog.mockResolvedValue({
      configured: true,
      syncedAt: '2026-11-30T06:00:00Z',
      conches: [
        {
          conch: 'shared_oa',
          version: '2.0.0',
          title: '共享 OA',
          description: null,
          capabilityCount: 3,
          subscribed: false,
          installed: true,
          installedVersion: '1.0.0',
          disabled: false,
          localConflict: false,
          otherReefConflict: true,
          updateAvailable: false,
          latestVersion: null,
          newRequiredCredentials: [],
          repairRequired: false,
          repairReason: null,
          message: null,
          ruleDisabled: false,
          driver: 'http',
          authUse: null,
        },
      ],
    })

    const wrapper = await mountPage(CatalogView)
    await flushPromises()

    expect(wrapper.get('[data-test="other-reef-conflict-tag"]').text()).toContain('来自其他 Reef')
    expect(wrapper.get('[data-test="other-reef-conflict-hint"]').text()).toContain('取消订阅')
    expect(wrapper.get('[data-test="catalog-subscribe"]').attributes('disabled')).toBeDefined()
  })
})
