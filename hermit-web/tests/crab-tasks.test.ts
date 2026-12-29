import { flushPromises } from '@vue/test-utils'
import { ElMessageBox } from 'element-plus'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '../shared/http'
import { deferred, mountPage } from './helpers'
import { notifyReefChanged } from '../apps/crab-console/src/reef-guide'

const crab = vi.hoisted(() => ({
  tasks: vi.fn(),
  conches: vi.fn(),
  calls: vi.fn(),
  debug: vi.fn(),
  syncStatus: vi.fn(),
  apiKeys: vi.fn(),
  authenticators: vi.fn(),
  reef: vi.fn(),
  lease: vi.fn(),
  loginInput: vi.fn(),
  loginInputImage: vi.fn(),
  submitLoginInput: vi.fn(),
  resendLoginInput: vi.fn(),
  abandonLoginInput: vi.fn(),
  confirmPendingOverwrite: vi.fn(),
  rejectPendingOverwrite: vi.fn(),
  update: vi.fn(),
}))

vi.mock('../apps/crab-console/src/api', () => ({ api: crab }))

import App from '../apps/crab-console/src/App.vue'
import { pendingConches, refreshPending, taskCounts } from '../apps/crab-console/src/status'
import OverviewView from '../apps/crab-console/src/views/OverviewView.vue'
import TasksView from '../apps/crab-console/src/views/TasksView.vue'

function emptyTasks() {
  return {
    loginInputs: [],
    localOverwrites: [],
    accountIssues: [],
    conchIssues: [],
    contentions: [],
    updates: [],
    counts: { realtime: 0, attention: 0, updates: 0, badge: 0 },
  }
}

function futureIso(seconds = 240) {
  return new Date(Date.now() + seconds * 1000).toISOString()
}

const origCreateObjectURL = URL.createObjectURL
const origRevokeObjectURL = URL.revokeObjectURL

beforeEach(() => {
  vi.clearAllMocks()
  pendingConches.value = 0
  taskCounts.value = null
  document.body.innerHTML = ''
  URL.createObjectURL = vi.fn(() => 'blob:mock-captcha')
  URL.revokeObjectURL = vi.fn()
  crab.tasks.mockResolvedValue(emptyTasks())
  crab.conches.mockResolvedValue({ conches: [], contention: [] })
  crab.calls.mockResolvedValue({ calls: [] })
  crab.debug.mockResolvedValue({ enabled: false, expiresAt: null })
  crab.syncStatus.mockResolvedValue({ report: null, latestCrab: null })
  crab.apiKeys.mockResolvedValue({ apiKeys: [] })
  crab.authenticators.mockResolvedValue({ authenticators: [] })
  crab.reef.mockResolvedValue({ configured: true })
  crab.lease.mockResolvedValue({ managed: false, locked: false })
})

afterEach(() => {
  vi.restoreAllMocks()
  URL.createObjectURL = origCreateObjectURL
  URL.revokeObjectURL = origRevokeObjectURL
  document.body.innerHTML = ''
})

describe('Crab 控制台「待办事项」与统一红点', () => {
  it('全部就绪时展示空态并清零红点', async () => {
    const wrapper = await mountPage(TasksView)
    await flushPromises()

    expect(wrapper.find('[data-test="tasks-empty"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('全部就绪，当前没有需要处理的事项')
    expect(wrapper.find('[data-test="section-realtime"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="section-attention"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="section-updates"]').exists()).toBe(false)
    expect(pendingConches.value).toBe(0)
    wrapper.unmount()
  })

  it('按三级分区展示全部事项，且侧栏红点不包含可选更新', async () => {
    crab.tasks.mockResolvedValue({
      loginInputs: [
        {
          conch: 'corp_sso',
          title: '企业统一认证',
          source: 'REEF',
          driver: 'auth',
          isAuthenticator: true,
          account: 'alice',
          kind: 'image',
          label: '图形验证码',
          hint: '请输入 4 位字符',
          expiresAt: futureIso(180),
          hasImage: true,
          canResend: true,
          resendAfter: 0,
        },
      ],
      localOverwrites: [
        {
          conch: 'draft_oa',
          sha256: 'a'.repeat(64),
          addedDestinations: ['https://extra.corp.local:443'],
          fromVersion: '1.0.0',
          toVersion: '1.1.0',
          keyName: 'dev-agent',
          submittedAt: new Date().toISOString(),
          expiresAt: futureIso(1800),
          undetermined: false,
          authChanged: false,
          boundIdentity: false,
          boundOfficialAuth: true,
          willUnbindAuth: false,
        },
      ],
      accountIssues: [
        {
          conch: 'crm_oa',
          title: '客户系统',
          source: 'REEF',
          driver: 'http',
          isAuthenticator: false,
          accountCount: 1,
          loginPaused: true,
          reasons: ['LOGIN_PAUSED', 'MISSING_CREDENTIALS'],
          targetTab: 'accounts',
        },
      ],
      conchIssues: [
        {
          conch: 'broken_oa',
          title: '损坏 OA',
          source: 'REEF',
          driver: 'http',
          isAuthenticator: false,
          kind: 'REPAIR_REQUIRED',
          version: '1.0.0',
          reason: 'BAD_SIGNATURE',
          message: '签名已损坏',
          fixHint: '请点击修复',
        },
      ],
      contentions: [
        {
          site: 'https://oa.corp.local:443',
          conches: ['oa_a', 'oa_b'],
          lastAt: new Date().toISOString(),
        },
      ],
      updates: [
        {
          conch: 'hr_oa',
          title: '人事系统',
          driver: 'http',
          isAuthenticator: false,
          installedVersion: '1.0.0',
          latestVersion: '1.2.0',
          newRequiredCredentials: ['mfa_seed'],
        },
      ],
      counts: { realtime: 2, attention: 3, updates: 1, badge: 5 },
    })

    const wrapper = await mountPage(TasksView)
    await flushPromises()

    expect(wrapper.find('[data-test="section-realtime"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="section-attention"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="section-updates"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="task-login-input"]').text()).toContain('企业统一认证')
    expect(wrapper.get('[data-test="task-login-input"]').text()).toContain('授权器')
    expect(wrapper.get('[data-test="task-local-overwrite"]').text()).toContain('https://extra.corp.local:443')
    expect(wrapper.get('[data-test="task-account-issue"]').text()).toContain('自动登录已暂停')
    expect(wrapper.get('[data-test="task-account-issue"]').text()).toContain('缺少必填凭证')
    expect(wrapper.get('[data-test="task-conch-issue"]').text()).toContain('需要修复')
    expect(wrapper.get('[data-test="task-contention"]').text()).toContain('oa_a')
    expect(wrapper.get('[data-test="task-update"]').text()).toContain('v1.2.0')
    expect(wrapper.get('[data-test="task-update"]').text()).toContain('mfa_seed')

    // 红点严格等于 realtime + attention = 5，不含 updates(1)
    expect(pendingConches.value).toBe(5)
    expect(taskCounts.value?.updates).toBe(1)
    wrapper.unmount()
  })

  it('支持在待办页原地弹窗完成两步验证码（图形码 → 短信码）提交', async () => {
    crab.tasks.mockResolvedValueOnce({
      ...emptyTasks(),
      loginInputs: [
        {
          conch: 'captcha_oa',
          title: '验证码 OA',
          source: 'LOCAL',
          driver: 'http',
          isAuthenticator: false,
          account: 'alice',
          kind: 'image',
          label: '第一步：图形验证码',
          hint: '看图输入',
          expiresAt: futureIso(200),
          hasImage: true,
          canResend: true,
          resendAfter: 0,
        },
      ],
      counts: { realtime: 1, attention: 0, updates: 0, badge: 1 },
    })
    crab.loginInput
      .mockResolvedValueOnce({
        kind: 'image',
        label: '第一步：图形验证码',
        hint: '看图输入',
        expiresAt: futureIso(200),
        hasImage: true,
        canResend: true,
        resendAfter: 0,
      })
      .mockResolvedValueOnce({
        kind: 'code',
        label: '第二步：手机短信验证码',
        hint: '查看手机短信',
        expiresAt: futureIso(200),
        hasImage: false,
        canResend: true,
        resendAfter: 60,
      })
    crab.loginInputImage.mockResolvedValue(new Blob(['png'], { type: 'image/png' }))
    crab.submitLoginInput
      .mockRejectedValueOnce(new ApiError(409, 'LOGIN_INPUT_REQUIRED', '需要下一步验证码', null, null, null))
      .mockResolvedValueOnce({ ok: true })
    crab.tasks.mockResolvedValue(emptyTasks())

    const wrapper = await mountPage(TasksView)
    await flushPromises()

    await wrapper.get('[data-test="open-login-input"]').trigger('click')
    await flushPromises()

    expect(crab.loginInput).toHaveBeenCalledWith('captcha_oa', 'alice')
    expect(crab.loginInputImage).toHaveBeenCalledWith('captcha_oa', 'alice')
    expect(wrapper.find('[data-test="login-input-img"]').exists()).toBe(true)

    // 第一步提交触发两步串联 LOGIN_INPUT_REQUIRED -> 自动切到第二步短信码
    await wrapper.get('input[data-test="login-input-field"]').setValue('AB12')
    await wrapper.get('[data-test="login-input-submit"]').trigger('click')
    await flushPromises()

    expect(crab.submitLoginInput).toHaveBeenNthCalledWith(1, 'captcha_oa', 'alice', 'AB12')
    expect(wrapper.text()).toContain('第二步：手机短信验证码')
    expect(wrapper.find('[data-test="login-input-img"]').exists()).toBe(false)

    // 第二步提交成功，关闭弹窗并清空待办
    await wrapper.get('input[data-test="login-input-field"]').setValue('654321')
    await wrapper.get('[data-test="login-input-submit"]').trigger('click')
    await flushPromises()

    expect(crab.submitLoginInput).toHaveBeenNthCalledWith(2, 'captcha_oa', 'alice', '654321')
    expect(pendingConches.value).toBe(0)
    wrapper.unmount()
  })

  it('支持原地确认（含记住选择）与拒绝本地包待确认覆盖，以及原地修复与更新', async () => {
    vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as never)
    const sha = 'b'.repeat(64)
    crab.tasks
      .mockResolvedValueOnce({
        ...emptyTasks(),
        localOverwrites: [
          {
            conch: 'dev_oa',
            sha256: sha,
            addedDestinations: ['https://api2.corp.local:443'],
            fromVersion: '1.0.0',
            toVersion: '1.1.0',
            keyName: 'author-key',
            submittedAt: new Date().toISOString(),
            expiresAt: futureIso(1500),
            undetermined: false,
            authChanged: false,
            boundIdentity: false,
            boundOfficialAuth: false,
            willUnbindAuth: false,
          },
        ],
        conchIssues: [
          {
            conch: 'repair_oa',
            title: '需修复 OA',
            source: 'REEF',
            driver: 'http',
            isAuthenticator: false,
            kind: 'REPAIR_REQUIRED',
            version: '1.0.0',
            reason: 'POINTER_MISSING',
            message: null,
            fixHint: '点击修复',
          },
        ],
        updates: [
          {
            conch: 'upd_oa',
            title: '可更新 OA',
            driver: 'http',
            isAuthenticator: false,
            installedVersion: '1.0.0',
            latestVersion: '2.0.0',
            newRequiredCredentials: [],
          },
        ],
        counts: { realtime: 1, attention: 1, updates: 1, badge: 2 },
      })
      .mockResolvedValue(emptyTasks())
    crab.confirmPendingOverwrite.mockResolvedValue({ conch: 'dev_oa', version: '1.1.0', replaced: true, warnings: [] })
    crab.update.mockResolvedValue({ conch: 'repair_oa', outcome: { kind: 'REPAIRED', version: '1.0.0' } })

    const wrapper = await mountPage(TasksView)
    await flushPromises()

    // 勾选「本次开发者模式内不再询问」并点确认覆盖
    const rememberBox = wrapper.get('[data-test="task-overwrite-remember"] input[type="checkbox"]')
    await rememberBox.setValue(true)
    await wrapper.get('[data-test="task-overwrite-confirm"]').trigger('click')
    await flushPromises()

    expect(crab.confirmPendingOverwrite).toHaveBeenCalledWith('dev_oa', sha, true)
    wrapper.unmount()

    // 再测试拒绝、修复和更新
    crab.tasks.mockResolvedValueOnce({
      ...emptyTasks(),
      localOverwrites: [
        {
          conch: 'dev_oa_2',
          sha256: sha,
          addedDestinations: [],
          fromVersion: '1.0.0',
          toVersion: '1.0.1',
          keyName: 'author-key',
          submittedAt: new Date().toISOString(),
          expiresAt: futureIso(1500),
          undetermined: false,
          boundIdentity: true,
        },
      ],
      conchIssues: [
        {
          conch: 'repair_oa',
          title: '需修复 OA',
          source: 'REEF',
          driver: 'http',
          isAuthenticator: false,
          kind: 'REPAIR_REQUIRED',
          version: '1.0.0',
          reason: 'POINTER_MISSING',
          message: null,
          fixHint: null,
        },
      ],
      updates: [
        {
          conch: 'upd_oa',
          title: '可更新 OA',
          driver: 'http',
          isAuthenticator: false,
          installedVersion: '1.0.0',
          latestVersion: '2.0.0',
          newRequiredCredentials: [],
        },
      ],
      counts: { realtime: 1, attention: 1, updates: 1, badge: 2 },
    })
    crab.rejectPendingOverwrite.mockResolvedValue({ conch: 'dev_oa_2', rejected: true })
    crab.update.mockResolvedValue({ conch: 'upd_oa', outcome: { kind: 'INSTALLED', version: '2.0.0' } })

    const w2 = await mountPage(TasksView)
    await flushPromises()
    // 绑定共享身份时不显示「不再询问」复选框
    expect(w2.find('[data-test="task-overwrite-remember"]').exists()).toBe(false)

    await w2.get('[data-test="task-overwrite-reject"]').trigger('click')
    await flushPromises()
    expect(crab.rejectPendingOverwrite).toHaveBeenCalledWith('dev_oa_2')
    w2.unmount()

    // 独立验证修复和更新按钮
    crab.tasks.mockResolvedValueOnce({
      ...emptyTasks(),
      conchIssues: [
        {
          conch: 'repair_oa',
          title: '需修复 OA',
          source: 'REEF',
          driver: 'http',
          isAuthenticator: false,
          kind: 'REPAIR_REQUIRED',
          version: '1.0.0',
          reason: 'POINTER_MISSING',
          message: null,
          fixHint: null,
        },
      ],
      updates: [
        {
          conch: 'upd_oa',
          title: '可更新 OA',
          driver: 'http',
          isAuthenticator: false,
          installedVersion: '1.0.0',
          latestVersion: '2.0.0',
          newRequiredCredentials: [],
        },
      ],
      counts: { realtime: 0, attention: 1, updates: 1, badge: 1 },
    })
    const w3 = await mountPage(TasksView)
    await flushPromises()
    await w3.get('[data-test="task-repair-btn"]').trigger('click')
    await flushPromises()
    expect(crab.update).toHaveBeenCalledWith('repair_oa')
    w3.unmount()

    crab.tasks.mockResolvedValueOnce({
      ...emptyTasks(),
      updates: [
        {
          conch: 'upd_oa',
          title: '可更新 OA',
          driver: 'http',
          isAuthenticator: false,
          installedVersion: '1.0.0',
          latestVersion: '2.0.0',
          newRequiredCredentials: [],
        },
      ],
      counts: { realtime: 0, attention: 0, updates: 1, badge: 0 },
    })
    const w4 = await mountPage(TasksView)
    await flushPromises()
    await w4.get('[data-test="task-update-btn"]').trigger('click')
    await flushPromises()
    expect(crab.update).toHaveBeenCalledWith('upd_oa')
    w4.unmount()
  })

  it('侧栏将「待办事项」放在概览正下方，展示红点并在切回标签页时自动刷新', async () => {
    crab.tasks.mockResolvedValue({
      ...emptyTasks(),
      counts: { realtime: 1, attention: 2, updates: 4, badge: 3 },
    })

    const wrapper = await mountPage(App)
    await flushPromises()

    const navItems = wrapper.findAll('.nav-item')
    expect(navItems[0].text()).toContain('概览')
    expect(navItems[1].text()).toContain('待办事项')
    expect(navItems[1].find('.badge').text()).toBe('3')
    // 规则包与账号不再重复展示红点
    const conchesNav = navItems.find((item) => item.text().includes('规则包与账号'))
    expect(conchesNav?.find('.badge').exists()).toBe(false)

    // 模拟切回浏览器标签页 -> 触发 visibilitychange 自动刷新角标
    crab.tasks.mockResolvedValue({
      ...emptyTasks(),
      counts: { realtime: 2, attention: 2, updates: 4, badge: 4 },
    })
    Object.defineProperty(document, 'visibilityState', { value: 'visible', configurable: true })
    document.dispatchEvent(new Event('visibilitychange'))
    await flushPromises()

    expect(wrapper.findAll('.nav-item')[1].find('.badge').text()).toBe('4')
    wrapper.unmount()
  })

  it('授权器在账号异常与可选更新行里只显示一个「授权器」徽标，不与 KindBadge 重复', async () => {
    crab.tasks.mockResolvedValue({
      ...emptyTasks(),
      accountIssues: [
        {
          conch: 'corp_sso',
          title: '统一认证',
          source: 'REEF',
          driver: 'auth',
          isAuthenticator: true,
          accountCount: 0,
          loginPaused: false,
          reasons: ['NO_ACCOUNT'],
          targetTab: 'accounts',
        },
      ],
      updates: [
        {
          conch: 'corp_sso',
          title: '统一认证',
          driver: 'auth',
          isAuthenticator: true,
          installedVersion: '1.0.0',
          latestVersion: '1.1.0',
          newRequiredCredentials: [],
        },
      ],
      counts: { realtime: 0, attention: 1, updates: 1, badge: 1 },
    })
    const wrapper = await mountPage(TasksView)
    await flushPromises()

    const accountText = wrapper.get('[data-test="task-account-issue"] .task-title-row').text()
    expect(accountText.match(/授权器/g)).toHaveLength(1)
    const updateText = wrapper.get('[data-test="task-update"] .task-title-row').text()
    expect(updateText.match(/授权器/g)).toHaveLength(1)
    wrapper.unmount()
  })

  it('概览只显示高风险调用摘要并跳转待办核对，最近调用按时间正序绘制', async () => {
    crab.tasks.mockResolvedValue({
      ...emptyTasks(),
      consoleApprovals: [{
        id: 'approval-1', conch: 'finance', title: '财务报销', action: 'submit', actionTitle: '提交申请',
        account: 'work', apiKeyName: '本机助手', expiresAt: futureIso(180), input: { memo: '仅供核对' },
      }],
    })
    crab.calls.mockResolvedValue({ calls: [
      { success: false, conch: 'erp', action: 'list', traceId: 'trace_11', at: futureIso(0), errorCode: 'TIMEOUT' },
      { success: true, conch: 'erp', action: 'list', traceId: 'trace_10', at: futureIso(-50) },
    ] })
    const wrapper = await mountPage(OverviewView)
    try {
      await flushPromises()
      const summary = wrapper.get('[data-test="overview-tasks-summary"]').text()
      expect(summary).toContain('财务报销 · 提交申请')
      expect(summary).toContain('本机助手 · work')
      expect(summary).toContain('剩余')
      expect(wrapper.html()).not.toContain('仅供核对')
      expect(wrapper.get('.strip').attributes('aria-label')).toContain('成功 1 次，失败 1 次')
      const paths = wrapper.findAll('.strip path')
      expect(paths[0].attributes('d')).toMatch(/^M0[.]5 /)
      expect(paths[1].attributes('d')).toMatch(/^M1[.]5 /)
      expect(crab.calls).toHaveBeenCalledTimes(1)
      expect(crab.tasks).toHaveBeenCalledTimes(1)
      await wrapper.get('[data-test="overview-tasks-go"]').trigger('click')
      await flushPromises()
      expect(wrapper.router.currentRoute.value.path).toBe('/tasks')
    } finally {
      wrapper.unmount()
    }
  })

  it('概览复用待办的授权器更新，失败调用优先展示并可用键盘打开详情', async () => {
    crab.tasks.mockResolvedValue({
      ...emptyTasks(),
      updates: [{ conch: 'sso', isAuthenticator: true, latestVersion: '1.2.0' }],
    })
    crab.syncStatus.mockResolvedValue({ report: { notModified: true, conches: [], removed: [], credentialChanges: [] } })
    crab.calls.mockResolvedValue({ calls: [
      { success: false, conch: 'crm', action: 'list', traceId: 'trace_10', at: futureIso(0), errorCode: 'TIMEOUT' },
    ] })
    const wrapper = await mountPage(OverviewView)
    await flushPromises()
    expect(crab.authenticators).not.toHaveBeenCalled()
    expect(wrapper.get('[data-test="updatable"]').text()).toContain('sso')
    expect(wrapper.get('.failure-detail').attributes('href')).toContain('trace=trace_10')
    expect(wrapper.html().indexOf('recent-failures-card')).toBeLessThan(wrapper.html().indexOf('sync-card'))
    wrapper.unmount()
  })

  it('切换 Reef 时重新请求待办，上一连接的慢响应不覆盖新角标', async () => {
    const wait = deferred<ReturnType<typeof emptyTasks>>()
    crab.tasks.mockReturnValueOnce(wait.promise)
    const pending = refreshPending()
    notifyReefChanged()
    await refreshPending()
    expect(crab.tasks).toHaveBeenCalledTimes(2)
    wait.resolve({ ...emptyTasks(), counts: { badge: 4, realtime: 4, attention: 0, updates: 0 } })
    await pending
    expect(pendingConches.value).toBe(0)
  })

  it('概览页将实时等待与各类异常收拢为单条统一待办汇总条，不堆叠多条横幅', async () => {
    crab.tasks.mockResolvedValue({
      ...emptyTasks(),
      loginInputs: [
        {
          conch: 'captcha_oa',
          title: '验证码 OA',
          source: 'LOCAL',
          driver: 'http',
          isAuthenticator: false,
          account: 'alice',
          kind: 'image',
          label: '验证码',
          hint: null,
          expiresAt: futureIso(120),
          hasImage: true,
          canResend: false,
          resendAfter: 0,
        },
      ],
      accountIssues: [
        {
          conch: 'crm_oa',
          title: '客户系统',
          source: 'REEF',
          driver: 'http',
          isAuthenticator: false,
          accountCount: 1,
          loginPaused: true,
          reasons: ['LOGIN_PAUSED'],
          targetTab: 'accounts',
        },
      ],
      contentions: [
        {
          site: 'https://oa.corp.local:443',
          conches: ['oa_a', 'oa_b'],
          lastAt: new Date().toISOString(),
        },
      ],
      counts: { realtime: 1, attention: 2, updates: 0, badge: 3 },
    })
    const wrapper = await mountPage(OverviewView)
    await flushPromises()

    const banners = wrapper.findAll('[data-test="overview-tasks-summary"]')
    expect(banners).toHaveLength(1)
    expect(banners[0].text()).toContain('有实时待办需要立即处理')
    expect(banners[0].text()).toContain('1 项待输入验证码')
    expect(banners[0].text()).toContain('1 个规则包有账号暂停自动登录（crm_oa）')
    expect(banners[0].text()).toContain('1 组同站疑似登录互踢（oa_a / oa_b）')
    // 顶部仅此一条待办汇总 alert，不再叠多个独立 warning alert
    expect(wrapper.findAll('.el-alert')).toHaveLength(1)
    wrapper.unmount()
  })

  it('refreshPending 直接读取 tasks.counts.badge 并忽略可选更新数', async () => {
    crab.tasks.mockResolvedValueOnce({
      ...emptyTasks(),
      counts: { realtime: 0, attention: 0, updates: 5, badge: 0 },
    })
    await refreshPending()
    expect(pendingConches.value).toBe(0)

    crab.tasks.mockResolvedValueOnce({
      ...emptyTasks(),
      counts: { realtime: 1, attention: 1, updates: 5, badge: 2 },
    })
    await refreshPending()
    expect(pendingConches.value).toBe(2)
  })

  it('待信任的 HTTPS 证书归入异常与待配置，支持筛选、搜索、概览汇总并一键跳去信任页', async () => {
    const tlsPayload = {
      ...emptyTasks(),
      tlsIssues: [
        {
          host: 'oa.corp.internal',
          port: 8443,
          kind: 'TLS_UNTRUSTED',
          message: '上游证书不受信任：颁发者 CN=Corp Root CA',
          at: new Date().toISOString(),
          subject: 'CN=oa.corp.internal',
          issuer: 'CN=Corp Root CA',
          notAfter: futureIso(86400),
        },
      ],
      counts: { realtime: 0, attention: 1, updates: 0, badge: 1 },
    }
    crab.tasks.mockResolvedValue(tlsPayload)

    const wrapper = await mountPage(TasksView)
    await flushPromises()

    expect(wrapper.find('[data-test="section-attention"]').exists()).toBe(true)
    const card = wrapper.get('[data-test="task-tls-issue"]')
    expect(card.text()).toContain('HTTPS 证书待信任')
    expect(card.text()).toContain('oa.corp.internal:8443')
    expect(card.text()).toContain('证书不受信任')
    expect(card.text()).toContain('CN=Corp Root CA')
    expect(pendingConches.value).toBe(1)

    // 关键词搜索支持按站点、颁发者与「证书」匹配
    await wrapper.get('input[data-test="tasks-search"]').setValue('Corp Root')
    await flushPromises()
    expect(wrapper.findAll('[data-test="task-tls-issue"]')).toHaveLength(1)

    await wrapper.get('input[data-test="tasks-search"]').setValue('unrelated-host')
    await flushPromises()
    expect(wrapper.findAll('[data-test="task-tls-issue"]')).toHaveLength(0)
    expect(wrapper.find('[data-test="tasks-filter-empty"]').exists()).toBe(true)

    await wrapper.get('[data-test="tasks-clear-filter"]').trigger('click')
    await flushPromises()

    // 点「前往信任」直达 /settings/trust?host=...&port=...
    await wrapper.get('[data-test="task-tls-go"]').trigger('click')
    await flushPromises()
    expect(wrapper.vm.$route.path).toBe('/settings/trust')
    expect(wrapper.vm.$route.query).toEqual({ host: 'oa.corp.internal', port: '8443' })
    wrapper.unmount()

    // 概览页顶部汇总横幅也同步计入待信任 HTTPS 证书
    const overview = await mountPage(OverviewView)
    await flushPromises()
    const banner = overview.get('[data-test="overview-tasks-summary"]')
    expect(banner.text()).toContain('1 个站点 HTTPS 证书待信任（oa.corp.internal:8443）')
    overview.unmount()
  })
})
