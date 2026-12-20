import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { deferred, mountPage } from './helpers'
import JsonBlock from '../shared/components/JsonBlock.vue'
import { setRole } from '../apps/reef-admin/src/auth'

const reef = vi.hoisted(() => ({
  alerts: vi.fn(),
  conches: vi.fn(),
  crabDownloadInfo: vi.fn(),
}))

const crab = vi.hoisted(() => ({
  tasks: vi.fn(),
  conches: vi.fn(),
  conch: vi.fn(),
  accounts: vi.fn(),
  config: vi.fn(),
  debug: vi.fn(),
  conchReadme: vi.fn(),
  localConchHistory: vi.fn(),
}))

vi.mock('../apps/reef-admin/src/api', () => ({ api: reef }))
vi.mock('../apps/crab-console/src/api', () => ({ api: crab }))

import { openAlerts, refreshOpenAlerts } from '../apps/reef-admin/src/alerts'
import GuideView from '../apps/reef-admin/src/views/GuideView.vue'
import ReefConchesView from '../apps/reef-admin/src/views/ConchesView.vue'
import { pendingConches, refreshPending } from '../apps/crab-console/src/status'
import CrabConchDetailView from '../apps/crab-console/src/views/ConchDetailView.vue'
import TasksView from '../apps/crab-console/src/views/TasksView.vue'

beforeEach(() => {
  vi.clearAllMocks()
  setRole('ADMIN')
  openAlerts.value = 0
  pendingConches.value = 0
})

describe('性能与显示缺陷回归', () => {
  it('JsonBlock 折叠超长内容并支持展开与收起', async () => {
    const huge = 'x'.repeat(45_000)
    const wrapper = await mountPage(JsonBlock, { props: { value: huge } })

    expect(wrapper.get('pre').text()).toContain('已折叠其余 5,000 个字符')
    expect(wrapper.get('.fold-btn').text()).toContain('展开完整内容')

    await wrapper.get('.fold-btn').trigger('click')
    expect(wrapper.get('pre').text().length).toBe(45_000)
    expect(wrapper.get('.fold-btn').text()).toBe('收起预览')
  })

  it('Reef alerts 与 Crab status 支持直接写入已知计数且并发去重', async () => {
    await refreshOpenAlerts(3)
    expect(openAlerts.value).toBe(3)
    expect(reef.alerts).not.toHaveBeenCalled()

    const pendingAlerts = deferred<{ alerts: unknown[] }>()
    reef.alerts.mockReturnValue(pendingAlerts.promise)
    const p1 = refreshOpenAlerts()
    const p2 = refreshOpenAlerts()
    expect(reef.alerts).toHaveBeenCalledTimes(1)
    pendingAlerts.resolve({ alerts: [{ id: 1 }, { id: 2 }] })
    await Promise.all([p1, p2])
    expect(openAlerts.value).toBe(2)

    await refreshPending({ realtime: 1, attention: 2, updates: 1, badge: 3 })
    expect(pendingConches.value).toBe(3)
    expect(crab.tasks).not.toHaveBeenCalled()

    const pendingTasks = deferred<{ counts: { realtime: number; attention: number; updates: number; badge: number } }>()
    crab.tasks.mockReturnValue(pendingTasks.promise)
    const t1 = refreshPending()
    const t2 = refreshPending()
    expect(crab.tasks).toHaveBeenCalledTimes(1)
    pendingTasks.resolve({ counts: { realtime: 0, attention: 1, updates: 0, badge: 1 } })
    await Promise.all([t1, t2])
    expect(pendingConches.value).toBe(1)
  })

  it('Reef GuideView 惰性挂载非首屏场景页签，切入后渲染且跨页跳转可切回新手手册', async () => {
    reef.crabDownloadInfo.mockResolvedValue({ fileName: 'hermit-crab-0.1.0-all.jar' })
    const wrapper = await mountPage(GuideView)
    await flushPromises()

    expect(wrapper.find('[data-test="guide-panel-quickstart"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="guide-panel-authoring"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="guide-panel-intranet"]').exists()).toBe(false)

    await wrapper.get('[data-test="guide-tab-authoring"]').trigger('click')
    expect(wrapper.find('[data-test="guide-panel-authoring"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="guide-panel-authoring"]').isVisible()).toBe(true)

    await wrapper.get('[data-test="guide-tab-subscribe"]').trigger('click')
    expect(wrapper.get('[data-test="guide-panel-subscribe"]').isVisible()).toBe(true)
  })

  it('Reef ConchesView 在禁用 localStorage 的隐私模式下正常加载并切换视图', async () => {
    const getSpy = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new DOMException('blocked', 'SecurityError')
    })
    const setSpy = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new DOMException('blocked', 'SecurityError')
    })
    try {
      reef.conches.mockResolvedValue([])
      const wrapper = await mountPage(ReefConchesView)
      await flushPromises()
      expect(wrapper.text()).toContain('规则包')
      const tableRadio = wrapper.find('[data-test="view-switch"] input[value="table"]')
      if (tableRadio.exists()) {
        await tableRadio.setValue(true)
      }
    } finally {
      getSpy.mockRestore()
      setSpy.mockRestore()
    }
  })

  it('Crab ConchDetailView 使用说明为空时不卡在「说明加载中…」，读取失败时提供重试', async () => {
    const baseDetail = {
      conch: 'demo_oa',
      title: '演示 OA',
      version: '1.0.0',
      source: 'REEF' as const,
      driver: 'http' as const,
      readmeSha256: 'abc123',
      capabilities: [],
      credentials: [],
      config: [],
      versions: [],
    }
    crab.conch.mockResolvedValue(baseDetail)
    crab.accounts.mockResolvedValue({ accounts: [{ name: 'default', default: true, needsConfiguration: false, missingFields: [] }] })
    crab.config.mockResolvedValue({ fields: {} })
    crab.tasks.mockResolvedValue({ counts: { realtime: 0, attention: 0, updates: 0, badge: 0 } })
    crab.conchReadme.mockResolvedValueOnce({ conch: 'demo_oa', source: 'REEF', sha256: 'abc123', markdown: '' })

    const wrapper = await mountPage(CrabConchDetailView, { props: { conch: 'demo_oa' } })
    await flushPromises()

    expect(wrapper.get('[data-test="conch-readme-card"]').text()).toContain('暂无使用说明')
    expect(wrapper.get('[data-test="conch-readme-card"]').text()).not.toContain('说明加载中…')
    // 正式包不应发起无用的 /debug 请求
    expect(crab.debug).not.toHaveBeenCalled()

    crab.conchReadme.mockRejectedValueOnce(new Error('network'))
    const wrapper2 = await mountPage(CrabConchDetailView, { props: { conch: 'demo_oa' } })
    await flushPromises()
    expect(wrapper2.find('[data-test="conch-readme-failed"]').exists()).toBe(true)
  })

  it('Crab TasksView 无验证码等待时不启动每秒定时器，有等待时启动并在清空后停止', async () => {
    const setIntervalSpy = vi.spyOn(window, 'setInterval')
    const clearIntervalSpy = vi.spyOn(window, 'clearInterval')
    try {
      crab.tasks.mockResolvedValueOnce({
        loginInputs: [],
        localOverwrites: [],
        accountIssues: [],
        conchIssues: [],
        contentions: [],
        updates: [],
        counts: { realtime: 0, attention: 0, updates: 0, badge: 0 },
      })
      const oneSecCalls = () => setIntervalSpy.mock.calls.filter((args) => args[1] === 1000)
      const wrapper = await mountPage(TasksView)
      await flushPromises()
      expect(oneSecCalls()).toHaveLength(0)

      crab.tasks.mockResolvedValueOnce({
        loginInputs: [
          {
            conch: 'demo_oa',
            title: '演示 OA',
            source: 'REEF',
            account: 'work',
            kind: 'code',
            label: '短信验证码',
            hint: null,
            isAuthenticator: false,
            expiresAt: new Date(Date.now() + 60_000).toISOString(),
          },
        ],
        localOverwrites: [],
        accountIssues: [],
        conchIssues: [],
        contentions: [],
        updates: [],
        counts: { realtime: 1, attention: 0, updates: 0, badge: 1 },
      })
      await wrapper.get('[data-test="tasks-refresh"]').trigger('click')
      await flushPromises()
      expect(oneSecCalls()).toHaveLength(1)

      crab.tasks.mockResolvedValueOnce({
        loginInputs: [],
        localOverwrites: [],
        accountIssues: [],
        conchIssues: [],
        contentions: [],
        updates: [],
        counts: { realtime: 0, attention: 0, updates: 0, badge: 0 },
      })
      await wrapper.get('[data-test="tasks-refresh"]').trigger('click')
      await flushPromises()
      expect(clearIntervalSpy).toHaveBeenCalled()
      wrapper.unmount()
    } finally {
      setIntervalSpy.mockRestore()
      clearIntervalSpy.mockRestore()
    }
  })
})
