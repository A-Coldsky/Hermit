import { flushPromises } from '@vue/test-utils'
import { ElMessage, ElMessageBox } from 'element-plus'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { computed, reactive } from 'vue'
import { mountPage } from './helpers'

const reef = vi.hoisted(() => ({
  meta: vi.fn(),
  siteSettings: vi.fn(),
  updateSiteSettings: vi.fn(),
  crabVersionImpact: vi.fn(),
  signingKey: vi.fn(),
  retentionPolicy: vi.fn(),
  purgeRetention: vi.fn(),
}))

vi.mock('../apps/reef-admin/src/api', () => ({ api: reef }))
vi.mock('../apps/reef-admin/src/auth', () => {
  const session = reactive({
    user: 'admin',
    role: 'ADMIN' as 'ADMIN' | 'USER',
    token: 'tok',
    expiresAt: new Date(Date.now() + 365 * 24 * 60 * 60 * 1000).toISOString(),
  })
  return {
    session,
    isAdmin: computed(() => session.role === 'ADMIN'),
    signedIn: () => true,
    setRole: (role: 'ADMIN' | 'USER') => {
      session.role = role
    },
    signIn: vi.fn(),
    signOut: vi.fn(),
    consumeExpiredRedirect: () => false,
  }
})

import { setRole } from '../apps/reef-admin/src/auth'
import { resetSiteMetaForTest } from '../apps/reef-admin/src/meta'
import SettingsView from '../apps/reef-admin/src/views/SettingsView.vue'

beforeEach(() => {
  vi.clearAllMocks()
  resetSiteMetaForTest()
  setRole('ADMIN')
  reef.signingKey.mockResolvedValue({ publicKey: '-----BEGIN PUBLIC KEY-----\nabc\n-----END PUBLIC KEY-----' })
  reef.siteSettings.mockResolvedValue({
    author: 'Team',
    latestCrabVersion: null,
    minCrabVersion: null,
    offlineGraceHours: 8,
  })
  reef.crabVersionImpact.mockResolvedValue({
    candidateMinVersion: null,
    activeDays: 7,
    totalInstances: 0,
    activeInstances: 0,
    affectedActiveCount: 0,
    affectedTotalCount: 0,
    unknownVersionActiveCount: 0,
    unknownVersionTotalCount: 0,
    versionDistribution: [],
    affectedSamples: [],
  })
  reef.retentionPolicy.mockResolvedValue({
    cron: '0 0 3 * * *',
    zone: 'UTC',
    reportRetentionDays: 90,
    hourlyCountRetentionDays: 365,
    auditRetentionDays: 0,
    alertRetentionDays: 180,
    issueReportRetentionDays: 180,
    loginFailureLockMinutes: 15,
  })
  reef.purgeRetention.mockResolvedValue({
    failureReports: 2,
    rollbackEvents: 1,
    loginFailures: 3,
    hourlyCounts: 4,
    auditLogs: 0,
    alerts: 5,
    issueReports: 6,
  })
})

afterEach(() => {
  vi.restoreAllMocks()
  document.body.innerHTML = ''
})

describe('Reef 系统设置页数据保留与清理', () => {
  it('ADMIN 可见保留策略明细，确认后可立即清理并展示分类计数', async () => {
    const confirmSpy = vi
      .spyOn(ElMessageBox, 'confirm')
      .mockRejectedValueOnce('cancel')
      .mockResolvedValueOnce('confirm' as never)
    const successSpy = vi.spyOn(ElMessage, 'success').mockImplementation(() => ({ close: () => {} }) as never)

    const wrapper = await mountPage(SettingsView)
    await flushPromises()

    expect(reef.retentionPolicy).toHaveBeenCalledTimes(1)
    const grid = wrapper.get('[data-test="retention-policy-grid"]')
    expect(grid.text()).toContain('0 0 3 * * *（UTC）')
    expect(grid.text()).toContain('90 天')
    expect(grid.text()).toContain('365 天')
    expect(grid.text()).toContain('不自动清理（0）')
    expect(grid.text()).toContain('180 天')
    expect(grid.text()).toContain('15 分钟锁定窗口外清理')

    // 取消确认时不触发清理
    await wrapper.get('[data-test="retention-purge-btn"]').trigger('click')
    await flushPromises()
    expect(confirmSpy).toHaveBeenCalledTimes(1)
    expect(reef.purgeRetention).not.toHaveBeenCalled()

    // 确认后触发清理并回显明细
    await wrapper.get('[data-test="retention-purge-btn"]').trigger('click')
    await flushPromises()
    expect(reef.purgeRetention).toHaveBeenCalledTimes(1)
    expect(successSpy).toHaveBeenCalledWith('已清理 21 条过期记录')
    const result = wrapper.get('[data-test="retention-purge-result"]')
    expect(result.text()).toContain('本次共清理 21 条过期记录')
    expect(result.text()).toContain('小时统计 4')
    expect(result.text()).toContain('已确认告警 5')
    expect(result.text()).toContain('已关闭故障报告 6')
  })

  it('普通 USER 不加载也不展示数据保留与清理卡片', async () => {
    setRole('USER')
    const wrapper = await mountPage(SettingsView)
    await flushPromises()

    expect(reef.retentionPolicy).not.toHaveBeenCalled()
    expect(wrapper.find('[data-test="retention-card"]').exists()).toBe(false)
  })
})
