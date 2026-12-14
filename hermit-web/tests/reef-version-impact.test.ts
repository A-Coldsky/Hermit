import { flushPromises } from '@vue/test-utils'
import { ElMessageBox } from 'element-plus'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { computed, reactive } from 'vue'
import { mountPage } from './helpers'

const reef = vi.hoisted(() => ({
  meta: vi.fn(),
  siteSettings: vi.fn(),
  updateSiteSettings: vi.fn(),
  crabVersionImpact: vi.fn(),
  signingKey: vi.fn(),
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

function impactReply(overrides: Record<string, unknown> = {}) {
  return {
    candidateMinVersion: null,
    activeDays: 7,
    totalInstances: 4,
    activeInstances: 3,
    affectedActiveCount: 0,
    affectedTotalCount: 0,
    unknownVersionActiveCount: 0,
    unknownVersionTotalCount: 0,
    versionDistribution: [
      { version: '1.18.0', activeCount: 1, totalCount: 1, belowMin: false, unknown: false },
      { version: '1.16.0', activeCount: 2, totalCount: 3, belowMin: false, unknown: false },
    ],
    affectedSamples: [],
    ...overrides,
  }
}

beforeEach(() => {
  vi.clearAllMocks()
  resetSiteMetaForTest()
  setRole('ADMIN')
  reef.signingKey.mockResolvedValue({ publicKey: '-----BEGIN PUBLIC KEY-----\nabc\n-----END PUBLIC KEY-----' })
  reef.siteSettings.mockResolvedValue({
    author: 'Team',
    latestCrabVersion: '1.18.0',
    minCrabVersion: null,
    offlineGraceHours: 8,
  })
  reef.crabVersionImpact.mockResolvedValue(impactReply())
})

afterEach(() => {
  vi.useRealTimers()
  vi.restoreAllMocks()
  document.body.innerHTML = ''
})

describe('Reef 最低版本门禁受影响客户端预览', () => {
  it('加载设置时展示版本分布，输入候选版本后实时预览受影响活跃客户端，保存前二次确认', async () => {
    vi.useFakeTimers()
    const confirmSpy = vi.spyOn(ElMessageBox, 'confirm')
      .mockRejectedValueOnce('cancel')
      .mockResolvedValueOnce('confirm' as never)

    const wrapper = await mountPage(SettingsView)
    await flushPromises()

    expect(reef.crabVersionImpact).toHaveBeenCalledWith({ activeDays: 7 })
    expect(wrapper.get('[data-test="version-dist-chips"]').text()).toContain('v1.18.0')
    expect(wrapper.get('[data-test="version-dist-chips"]').text()).toContain('v1.16.0')

    // 输入候选门禁 1.18.0 -> 防抖后触发受影响预览
    reef.crabVersionImpact.mockResolvedValueOnce(
      impactReply({
        candidateMinVersion: '1.18.0',
        affectedActiveCount: 2,
        affectedTotalCount: 3,
        unknownVersionActiveCount: 1,
        unknownVersionTotalCount: 1,
        versionDistribution: [
          { version: '1.18.0', activeCount: 1, totalCount: 1, belowMin: false, unknown: false },
          { version: '1.16.0', activeCount: 2, totalCount: 3, belowMin: true, unknown: false },
        ],
        affectedSamples: [
          {
            owner: 'alice',
            instanceId: 'inst-old-001',
            tokenName: 'laptop',
            crabVersion: '1.16.0',
            lastSeenAt: new Date().toISOString(),
            active: true,
            reason: 'BELOW_MIN',
          },
        ],
      }),
    )

    const minInput = wrapper.get('input[data-test="min-version-input"]')
    await minInput.setValue('1.18.0')
    vi.advanceTimersByTime(250)
    await flushPromises()

    expect(reef.crabVersionImpact).toHaveBeenLastCalledWith({ activeDays: 7, minVersion: '1.18.0' })
    const warning = wrapper.get('[data-test="version-impact-warning"]')
    expect(warning.text()).toContain('近 7 天有 2 台活跃 Crab 将被门禁锁定')
    expect(warning.text()).toContain('历史累计 3 台')
    expect(warning.text()).toContain('另有 1 台活跃客户端未上报版本号')
    expect(wrapper.get('[data-test="affected-samples"]').text()).toContain('alice')
    expect(wrapper.get('[data-test="affected-samples"]').text()).toContain('v1.16.0')

    // 第一次提交：用户在二次确认框点取消 -> 不调用 updateSiteSettings
    await wrapper.get('form.settings-form').trigger('submit')
    await flushPromises()
    expect(confirmSpy).toHaveBeenCalledTimes(1)
    expect(String(confirmSpy.mock.calls[0][0])).toContain('2 台活跃 Crab')
    expect(reef.updateSiteSettings).not.toHaveBeenCalled()

    // 第二次提交：确认启用门禁 -> 正式保存
    reef.updateSiteSettings.mockResolvedValueOnce({
      author: 'Team',
      latestCrabVersion: '1.18.0',
      minCrabVersion: '1.18.0',
      offlineGraceHours: 8,
    })
    reef.crabVersionImpact.mockResolvedValueOnce(
      impactReply({ candidateMinVersion: '1.18.0', affectedActiveCount: 2, affectedTotalCount: 3 }),
    )
    await wrapper.get('form.settings-form').trigger('submit')
    await flushPromises()
    expect(reef.updateSiteSettings).toHaveBeenCalledWith({
      author: 'Team',
      latestCrabVersion: '1.18.0',
      minCrabVersion: '1.18.0',
      offlineGraceHours: 8,
    })
    wrapper.unmount()
  })

  it('活跃客户端全部达标时显示安全提示并免二次确认，支持切换近 30 天窗口，普通用户不请求预览', async () => {
    vi.useFakeTimers()
    const confirmSpy = vi.spyOn(ElMessageBox, 'confirm')

    const wrapper = await mountPage(SettingsView)
    await flushPromises()

    reef.crabVersionImpact.mockResolvedValueOnce(
      impactReply({
        candidateMinVersion: '1.16.0',
        affectedActiveCount: 0,
        affectedTotalCount: 1,
      }),
    )
    await wrapper.get('input[data-test="min-version-input"]').setValue('1.16.0')
    vi.advanceTimersByTime(250)
    await flushPromises()

    expect(wrapper.get('[data-test="version-impact-safe"]').text()).toContain('均满足 v1.16.0 要求')
    expect(wrapper.get('[data-test="version-impact-safe"]').text()).toContain('1 台超过 7 天未活跃的旧版实例')

    // 切换近 30 天窗口
    reef.crabVersionImpact.mockResolvedValueOnce(
      impactReply({
        candidateMinVersion: '1.16.0',
        activeDays: 30,
        affectedActiveCount: 0,
        affectedTotalCount: 1,
      }),
    )
    await wrapper.get('[data-test="impact-days-30"]').trigger('click')
    await flushPromises()
    expect(reef.crabVersionImpact).toHaveBeenLastCalledWith({ activeDays: 30, minVersion: '1.16.0' })

    // 活跃受影响数为 0 且无未知版本 -> 直接保存不弹确认框
    reef.updateSiteSettings.mockResolvedValueOnce({
      author: 'Team',
      latestCrabVersion: '1.18.0',
      minCrabVersion: '1.16.0',
      offlineGraceHours: 8,
    })
    reef.crabVersionImpact.mockResolvedValueOnce(
      impactReply({ candidateMinVersion: '1.16.0', activeDays: 30, affectedActiveCount: 0 }),
    )
    await wrapper.get('form.settings-form').trigger('submit')
    await flushPromises()
    expect(confirmSpy).not.toHaveBeenCalled()
    expect(reef.updateSiteSettings).toHaveBeenCalledTimes(1)
    wrapper.unmount()

    // 普通用户进入设置页不调用预览接口
    vi.clearAllMocks()
    setRole('USER')
    const userWrapper = await mountPage(SettingsView)
    await flushPromises()
    expect(reef.crabVersionImpact).not.toHaveBeenCalled()
    expect(userWrapper.find('[data-test="version-impact-panel"]').exists()).toBe(false)
    userWrapper.unmount()
  })
})
