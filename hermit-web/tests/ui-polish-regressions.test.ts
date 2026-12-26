import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { deferred, mountPage } from './helpers'
import BarChart from '../shared/components/BarChart.vue'
import JsonBlock from '../shared/components/JsonBlock.vue'
import { setRole } from '../apps/reef-admin/src/auth'

const reef = vi.hoisted(() => ({
  alerts: vi.fn(),
  conches: vi.fn(),
  crabDownloadInfo: vi.fn(),
  versions: vi.fn(),
  conch: vi.fn(),
  conchReadme: vi.fn(),
  submissions: vi.fn(),
  submission: vi.fn(),
  submissionReadme: vi.fn(),
  pendingSubmissionsCount: vi.fn(),
}))

const crab = vi.hoisted(() => ({
  tasks: vi.fn(),
  conches: vi.fn(),
  conch: vi.fn(),
  accounts: vi.fn(),
  config: vi.fn(),
  debug: vi.fn(),
  conchReadme: vi.fn(),
  actionYaml: vi.fn(),
  localConchHistory: vi.fn(),
  setCapability: vi.fn(),
  setGroup: vi.fn(),
}))

vi.mock('../apps/reef-admin/src/api', () => ({ api: reef }))
vi.mock('../apps/crab-console/src/api', () => ({ api: crab }))

import { openAlerts, refreshOpenAlerts } from '../apps/reef-admin/src/alerts'
import GuideView from '../apps/reef-admin/src/views/GuideView.vue'
import ReefConchDetailView from '../apps/reef-admin/src/views/ConchDetailView.vue'
import ReefConchesView from '../apps/reef-admin/src/views/ConchesView.vue'
import SubmissionsView from '../apps/reef-admin/src/views/SubmissionsView.vue'
import { fetchTasks, pendingConches, refreshPending } from '../apps/crab-console/src/status'
import CapabilityToggles from '../apps/crab-console/src/components/CapabilityToggles.vue'
import CrabConchDetailView from '../apps/crab-console/src/views/ConchDetailView.vue'
import TasksView from '../apps/crab-console/src/views/TasksView.vue'

beforeEach(() => {
  vi.clearAllMocks()
  document.body.innerHTML = ''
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
    vi.useFakeTimers({ toFake: ['Date', 'setTimeout', 'clearTimeout', 'setInterval', 'clearInterval'] })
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
      const wrapper = await mountPage(TasksView)
      await flushPromises()
      await vi.advanceTimersByTimeAsync(1000)
      expect(vi.getTimerCount()).toBe(0)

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
      await vi.advanceTimersByTimeAsync(1000)
      expect(wrapper.text()).toContain('还剩 59 秒')
      expect(vi.getTimerCount()).toBe(1)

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
      await vi.advanceTimersByTimeAsync(1000)
      expect(vi.getTimerCount()).toBe(0)
      wrapper.unmount()
    } finally {
      vi.useRealTimers()
    }
  })

  it('Crab status.ts fetchTasks 与 refreshPending 并发去重并同步角标计数', async () => {
    const pending = deferred<{ counts: { realtime: number; attention: number; updates: number; badge: number } }>()
    crab.tasks.mockReturnValueOnce(pending.promise)
    const p1 = fetchTasks()
    const p2 = refreshPending()
    expect(crab.tasks).toHaveBeenCalledTimes(1)
    pending.resolve({ counts: { realtime: 1, attention: 1, updates: 0, badge: 2 } })
    const [res] = await Promise.all([p1, p2])
    expect(res.counts.badge).toBe(2)
    expect(pendingConches.value).toBe(2)
  })

  it('Crab CapabilityToggles 在能力不少于 4 个时展示搜索与类型筛选，支持按关键词和已停用过滤', async () => {
    const caps = [
      { action: 'list_todo', title: '查询待办', description: '只读查询', method: 'GET', readOnly: true, kind: 'read' as const, destructive: false, disabled: false },
      { action: 'create_note', title: '新建备忘', description: '普通写操作', method: 'POST', readOnly: false, kind: 'write' as const, destructive: false, disabled: false },
      { action: 'delete_order', title: '删除订单', description: '不可逆删除', method: 'DELETE', readOnly: false, kind: 'sensitive' as const, destructive: true, disabled: false },
      { action: 'sync_erp', title: '同步 ERP', description: '停用测试能力', method: 'POST', readOnly: false, kind: 'write' as const, destructive: false, disabled: true },
    ]
    const wrapper = await mountPage(CapabilityToggles, { props: { conch: 'demo_oa', capabilities: caps } })
    await flushPromises()

    expect(wrapper.find('[data-test="cap-toolbar"]').exists()).toBe(true)
    expect(wrapper.findAll('.el-table__row')).toHaveLength(4)

    await wrapper.get('[data-test="cap-filter-kind"] input[value="sensitive"]').setValue(true)
    await flushPromises()
    expect(wrapper.findAll('.el-table__row')).toHaveLength(1)
    expect(wrapper.text()).toContain('删除订单')

    await wrapper.get('[data-test="cap-filter-kind"] input[value="disabled"]').setValue(true)
    await flushPromises()
    expect(wrapper.findAll('.el-table__row')).toHaveLength(1)
    expect(wrapper.text()).toContain('同步 ERP')

    await wrapper.get('[data-test="cap-filter-kind"] input[value="all"]').setValue(true)
    await wrapper.get('input[data-test="cap-search"]').setValue('不存在的关键词')
    await flushPromises()
    expect(wrapper.find('[data-test="cap-filter-empty"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('Reef SubmissionsView 附带使用说明读取失败时展示错误与重试，为空时不卡在「说明加载中…」', async () => {
    const summary = {
      id: 9,
      conch: 'demo_oa',
      version: '1.1.0',
      sha256: 'abc123',
      minCrabVersion: '1.19.0',
      driver: 'http' as const,
      title: '演示 OA',
      status: 'PENDING' as const,
      submitNote: null,
      submittedBy: 'alice',
      submittedAt: '2026-12-20T00:00:00Z',
      reviewedBy: null,
      reviewedAt: null,
      reviewComment: null,
      warningCount: 0,
      iconSha256: null,
      readmeSha256: 'deadbeef',
    }
    const subDetail = {
      ...summary,
      warnings: [],
      diff: {},
      currentPublishedVersion: null,
      conchDisabled: false,
      versionConflict: false,
      currentIconSha256: null,
      currentReadmeSha256: null,
      currentOwner: null,
      ownerConflict: false,
    }
    reef.submissions.mockResolvedValue([summary])
    reef.pendingSubmissionsCount.mockResolvedValue({ pending: 1 })
    reef.submission.mockResolvedValue(subDetail)
    reef.submissionReadme
      .mockRejectedValueOnce(new Error('timeout'))
      .mockResolvedValueOnce({ id: 9, conch: 'demo_oa', sha256: 'deadbeef', markdown: '' })

    const wrapper = await mountPage(SubmissionsView, { attach: true })
    await flushPromises()
    await wrapper.get('[data-test="view-submission-btn"]').trigger('click')
    await flushPromises()

    const errBox = document.body.querySelector('[data-test="submission-readme-error"]')
    expect(errBox).not.toBeNull()
    expect(errBox?.textContent).toContain('使用说明读取失败')

    const retryBtn = errBox!.querySelector('button') as HTMLButtonElement
    retryBtn.click()
    await flushPromises()

    expect(document.body.querySelector('[data-test="submission-readme-error"]')).toBeNull()
    const preview = document.body.querySelector('[data-test="submission-readme-preview"]')
    expect(preview?.textContent).toContain('暂无使用说明')
    expect(preview?.textContent).not.toContain('说明加载中…')
    wrapper.unmount()
  })

  it('Reef ConchDetailView 并行请求详情与使用说明，且授权器隐藏空「能力」页签', async () => {
    reef.versions.mockResolvedValue([
      { version: '1.0.0', status: 'PUBLISHED', uploadedBy: 'admin', uploadedAt: '2026-12-01T00:00:00Z', publishedBy: 'admin', publishedAt: '2026-12-01T00:00:00Z', current: true, warningCount: 0, warnings: [], pullCount: 3 },
    ])
    const detailDeferred = deferred<Record<string, unknown>>()
    const readmeDeferred = deferred<Record<string, unknown>>()
    reef.conch.mockReturnValueOnce(detailDeferred.promise)
    reef.conchReadme.mockReturnValueOnce(readmeDeferred.promise)

    const wrapper = await mountPage(ReefConchDetailView, { props: { conch: 'corp_sso' } })
    await flushPromises()
    // conch 尚未返回时，conchReadme 应已并行发出
    expect(reef.conch).toHaveBeenCalledWith('corp_sso')
    expect(reef.conchReadme).toHaveBeenCalledWith('corp_sso')

    detailDeferred.resolve({
      conch: 'corp_sso',
      version: '1.0.0',
      title: '企业统一认证',
      description: 'SSO 授权器',
      driver: 'auth',
      minCrabVersion: '1.18.0',
      baseUrl: null,
      owner: 'admin',
      tags: [],
      changelog: null,
      credentials: {},
      config: {},
      actions: {},
      disabled: false,
      disabledAt: null,
      disabledBy: null,
      disabledReason: null,
      pullCount: 3,
      published: true,
    })
    readmeDeferred.resolve({ conch: 'corp_sso', sha256: null, markdown: '', updatedBy: null, updatedAt: null })
    await flushPromises()

    const tabLabels = wrapper.findAll('.el-tabs__item').map((el) => el.text())
    expect(tabLabels.some((t) => t.startsWith('能力'))).toBe(false)
    expect(tabLabels.some((t) => t.includes('概况'))).toBe(true)
    wrapper.unmount()
  })

  it('BarChart 柱条支持键盘聚焦并给首尾刻度添加边沿对齐类', async () => {
    const wrapper = await mountPage(BarChart, {
      props: {
        points: [
          { label: '12-01', success: 5, failure: 1 },
          { label: '12-02', success: 8, failure: 0 },
          { label: '12-03', success: 3, failure: 2 },
        ],
      },
    })
    await flushPromises()

    const cols = wrapper.findAll('.col')
    expect(cols).toHaveLength(3)
    expect(cols[0].attributes('tabindex')).toBe('0')

    await cols[1].trigger('focus')
    await flushPromises()
    expect(wrapper.find('.tip').text()).toContain('12-02')

    const ticks = wrapper.findAll('.tick')
    expect(ticks[0].classes()).toContain('first')
    expect(ticks[2].classes()).toContain('last')
    wrapper.unmount()
  })

  it('Crab 能力只读规则原文入口仅在开发者模式下可见，按需加载并复用缓存，失败支持重试', async () => {
    const caps = [
      {
        action: 'ping_status',
        title: '检查系统连通性',
        description: '只读探活',
        manual: '用来检查系统是否在线。',
        method: 'GET',
        readOnly: true,
        kind: 'read' as const,
        destructive: false,
        disabled: false,
      },
      {
        action: 'legacy_noop',
        title: '无说明旧能力',
        description: '没有人工说明',
        manual: null,
        method: 'POST',
        readOnly: false,
        kind: 'write' as const,
        destructive: false,
        disabled: false,
      },
    ]

    // 普通模式（devMode 关闭）：不渲染规则原文按钮，也不在说明抽屉里暴露入口，零请求
    const normal = await mountPage(CapabilityToggles, {
      props: { conch: 'demo_oa', source: 'REEF', version: '1.0.0', capabilities: caps, devMode: false },
    })
    await flushPromises()
    expect(normal.find('[data-test="cap-yaml-ping_status"]').exists()).toBe(false)
    expect(normal.find('[data-test="cap-yaml-legacy_noop"]').exists()).toBe(false)
    // 使用说明按钮带文档图标且文本仍为「使用说明」
    const manualBtn = normal.get('[data-test="cap-manual-ping_status"]')
    expect(manualBtn.text()).toBe('使用说明')
    expect(manualBtn.find('svg').exists()).toBe(true)
    await manualBtn.trigger('click')
    await flushPromises()
    expect(document.body.querySelector('[data-test="cap-manual-open-yaml"]')).toBeNull()
    expect(crab.actionYaml).not.toHaveBeenCalled()
    normal.unmount()

    // 开发者模式开启：有无 manual 的能力均有低调的 </> 原文入口；首次按需请求，再次点击命中缓存
    crab.actionYaml
      .mockRejectedValueOnce(new Error('临时网络抖动'))
      .mockResolvedValueOnce({
        conch: 'demo_oa',
        source: 'REEF',
        version: '1.0.0',
        action: 'legacy_noop',
        startLine: 18,
        endLine: 23,
        yaml: '  legacy_noop:\n    title: 无说明旧能力\n    steps:\n      - request:\n          method: POST\n          path: /noop',
        readOnly: true,
      })
      .mockResolvedValueOnce({
        conch: 'demo_oa',
        source: 'REEF',
        version: '1.0.0',
        action: 'ping_status',
        startLine: 9,
        endLine: 15,
        yaml: '  ping_status:\n    title: 检查系统连通性',
        readOnly: true,
      })

    const dev = await mountPage(CapabilityToggles, {
      attach: true,
      props: { conch: 'demo_oa', source: 'REEF', version: '1.0.0', capabilities: caps, devMode: true },
    })
    await flushPromises()
    expect(dev.find('[data-test="cap-yaml-ping_status"]').exists()).toBe(true)
    expect(dev.find('[data-test="cap-yaml-legacy_noop"]').exists()).toBe(true)

    // 点击无 manual 能力的 </>：先触发错误提示，点重试后成功渲染只读源码与行号
    await dev.get('[data-test="cap-yaml-legacy_noop"]').trigger('click')
    await flushPromises()
    expect(crab.actionYaml).toHaveBeenCalledWith('demo_oa', 'legacy_noop', 'REEF')
    expect(document.body.querySelector('[data-test="cap-yaml-error"]')?.textContent).toContain('临时网络抖动')

    const retryBtn = document.body.querySelector('[data-test="cap-yaml-retry"]') as HTMLButtonElement
    retryBtn.click()
    await flushPromises()
    expect(document.body.querySelector('[data-test="cap-yaml-readonly"]')?.textContent).toContain('只读原文')
    expect(document.body.querySelector('[data-test="cap-yaml-lines"]')?.textContent).toContain('第 18–23 行')
    expect(document.body.querySelector('[data-test="cap-yaml-code"]')?.textContent).toContain('path: /noop')
    expect(crab.actionYaml).toHaveBeenCalledTimes(2)

    // 再次点击同一能力：命中前端会话缓存，不重复请求
    await dev.get('[data-test="cap-yaml-legacy_noop"]').trigger('click')
    await flushPromises()
    expect(crab.actionYaml).toHaveBeenCalledTimes(2)

    // 从「使用说明」抽屉内的低调入口切到该能力的规则原文
    await dev.get('[data-test="cap-manual-ping_status"]').trigger('click')
    await flushPromises()
    const switchBtn = document.body.querySelector('[data-test="cap-manual-open-yaml"]') as HTMLButtonElement
    expect(switchBtn).not.toBeNull()
    switchBtn.click()
    await flushPromises()
    expect(crab.actionYaml).toHaveBeenLastCalledWith('demo_oa', 'ping_status', 'REEF')
    expect(document.body.querySelector('[data-test="cap-yaml-code"]')?.textContent).toContain('ping_status:')
    dev.unmount()
  })
})
