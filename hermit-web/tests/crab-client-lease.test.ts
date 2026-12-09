import { flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountPage } from './helpers'

const crab = vi.hoisted(() => ({
  reef: vi.fn(),
  lease: vi.fn(),
  checkLease: vi.fn(),
  conches: vi.fn(),
  calls: vi.fn(),
  debug: vi.fn(),
  syncStatus: vi.fn(),
  apiKeys: vi.fn(),
  authenticators: vi.fn(),
}))
const refreshPending = vi.hoisted(() => vi.fn())

vi.mock('../apps/crab-console/src/api', () => ({ api: crab }))
vi.mock('../apps/crab-console/src/status', () => ({ refreshPending, pendingConches: { value: 0 } }))

import App from '../apps/crab-console/src/App.vue'
import { clientLeaseState, isSafeHttpLink, resetLeaseStateForTest } from '../apps/crab-console/src/lease'
import { resetReefGuideSession } from '../apps/crab-console/src/reef-guide'
import OverviewView from '../apps/crab-console/src/views/OverviewView.vue'

function makeLease(overrides: Record<string, unknown> = {}) {
  return {
    managed: true,
    locked: false,
    reason: null,
    message: null,
    currentVersion: '1.18.0',
    minRequiredVersion: null,
    latestVersion: '1.18.0',
    updateAvailable: false,
    downloadUrl: 'https://reef.example.com/crab',
    reefUrl: 'https://reef.example.com',
    offlineGraceHours: 8,
    reefConnected: true,
    offlineWarning: false,
    leaseExpiresAt: '2026-12-09T15:00:00Z',
    graceRemainingSeconds: 28800,
    lastVerifiedAt: '2026-12-09T07:00:00Z',
    lastCheckAt: '2026-12-09T07:00:00Z',
    lastCheckError: null,
    nextCheckAt: '2026-12-09T09:00:00Z',
    ...overrides,
  }
}

describe('Crab 客户端租约与最低版本门禁全局横幅', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    resetLeaseStateForTest()
    resetReefGuideSession()
    crab.reef.mockResolvedValue({
      configured: true,
      source: 'BOOTSTRAP',
      url: 'https://reef.example.com',
      owner: 'alice',
      tokenName: 'pc',
      tokenPrefix: 'hat_test',
      publicKeyFingerprint: 'ab'.repeat(32),
      instanceId: '0f8fad5b-d9cb-469f-a165-70867728950e',
      importedAt: '2026-12-09T06:00:00Z',
    })
  })

  afterEach(() => {
    resetLeaseStateForTest()
    resetReefGuideSession()
    document.body.innerHTML = ''
  })

  it('版本过低锁定时展示红色全局横幅、安全的 Reef 下载链接，且支持点击重新检查解锁', async () => {
    crab.lease.mockResolvedValueOnce(
      makeLease({
        locked: true,
        reason: 'VERSION_TOO_LOW',
        minRequiredVersion: '2.0.0',
        message: '当前 Crab 版本（1.18.0）低于 Reef 最低要求版本（2.0.0），本机功能已停用。',
        downloadUrl: 'https://reef.example.com/crab',
      }),
    )
    const wrapper = await mountPage(App)
    await flushPromises()

    const banner = wrapper.find('[data-test="lease-locked-banner"]')
    expect(banner.exists()).toBe(true)
    expect(banner.text()).toContain('1.18.0')
    expect(banner.text()).toContain('2.0.0')
    const link = wrapper.find('[data-test="lease-download-link"]')
    expect(link.exists()).toBe(true)
    expect(link.attributes('href')).toBe('https://reef.example.com/crab')
    expect(wrapper.find('[data-test="lease-connect-reef-btn"]').exists()).toBe(false)

    // 点击重新检查后若管理员放宽最低版本，横幅消失
    crab.checkLease.mockResolvedValueOnce(makeLease({ locked: false, reason: null }))
    await wrapper.get('[data-test="lease-recheck-btn"]').trigger('click')
    await flushPromises()
    expect(crab.checkLease).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-test="lease-locked-banner"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('过滤非 http/https 的危险 downloadUrl，拒绝渲染成可点击 href', async () => {
    expect(isSafeHttpLink('https://reef.example.com/crab')).toBe(true)
    expect(isSafeHttpLink('http://127.0.0.1:8080/crab')).toBe(true)
    expect(isSafeHttpLink('javascript:alert(1)')).toBe(false)
    expect(isSafeHttpLink('data:text/html,hi')).toBe(false)

    crab.lease.mockResolvedValueOnce(
      makeLease({
        locked: true,
        reason: 'VERSION_TOO_LOW',
        minRequiredVersion: '2.0.0',
        downloadUrl: 'javascript:alert(1)',
        message: '版本过低',
      }),
    )
    const wrapper = await mountPage(App)
    await flushPromises()

    expect(wrapper.find('[data-test="lease-locked-banner"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="lease-download-link"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('未激活或离线超期锁定时显示「前往连接 Reef」按钮；宽限期内显示黄色预警横幅', async () => {
    crab.lease.mockResolvedValueOnce(
      makeLease({
        locked: true,
        reason: 'UNACTIVATED',
        reefConnected: false,
        message: '当前 Crab 处于受控模式，尚未连接 Reef 激活。',
      }),
    )
    const locked = await mountPage(App)
    await flushPromises()
    expect(locked.find('[data-test="lease-locked-banner"]').exists()).toBe(true)
    expect(locked.find('[data-test="lease-connect-reef-btn"]').exists()).toBe(true)
    expect(locked.find('[data-test="lease-warning-banner"]').exists()).toBe(false)
    locked.unmount()

    resetLeaseStateForTest()
    crab.lease.mockResolvedValueOnce(
      makeLease({
        locked: false,
        offlineWarning: true,
        reefConnected: false,
        graceRemainingSeconds: 7200,
        message: '当前已断开 Reef 连接，处于离线宽限期（剩余约 2 小时）。',
      }),
    )
    const warn = await mountPage(App)
    await flushPromises()
    expect(warn.find('[data-test="lease-locked-banner"]').exists()).toBe(false)
    const warnBanner = warn.find('[data-test="lease-warning-banner"]')
    expect(warnBanner.exists()).toBe(true)
    expect(warnBanner.text()).toContain('剩余约 2 小时')
    warn.unmount()
  })

  it('概览页仅在未锁定且 updateAvailable 不为 false 时展示蓝色推荐升级提示', async () => {
    crab.conches.mockResolvedValue({ conches: [], contention: [] })
    crab.calls.mockResolvedValue({ calls: [] })
    crab.debug.mockResolvedValue({ enabled: false, expiresAt: null })
    crab.apiKeys.mockResolvedValue({ apiKeys: [] })
    crab.authenticators.mockResolvedValue({ authenticators: [] })

    // 同版本（updateAvailable: false）不弹蓝色升级提示
    crab.syncStatus.mockResolvedValueOnce({
      report: null,
      latestCrab: { latestVersion: '1.18.0', downloadUrl: 'https://reef.example.com/crab', updateAvailable: false },
      intervalSeconds: 300,
    })
    const sameVer = await mountPage(OverviewView)
    await flushPromises()
    expect(sameVer.find('[data-test="upgrade-banner"]').exists()).toBe(false)
    sameVer.unmount()

    // 新版本且未锁定 -> 显示蓝色升级提示
    crab.syncStatus.mockResolvedValueOnce({
      report: null,
      latestCrab: { latestVersion: '1.19.0', downloadUrl: 'https://reef.example.com/crab', updateAvailable: true },
      intervalSeconds: 300,
    })
    const newer = await mountPage(OverviewView)
    await flushPromises()
    const upgradeBanner = newer.find('[data-test="upgrade-banner"]')
    expect(upgradeBanner.exists()).toBe(true)
    expect(upgradeBanner.text()).toContain('1.19.0')

    // 若全局进入锁定态，概览页自动隐藏蓝色提示避免双横幅叠罗汉
    clientLeaseState.value = makeLease({ locked: true, reason: 'VERSION_TOO_LOW', minRequiredVersion: '1.19.0' })
    await flushPromises()
    expect(newer.find('[data-test="upgrade-banner"]').exists()).toBe(false)
    newer.unmount()
  })
})
