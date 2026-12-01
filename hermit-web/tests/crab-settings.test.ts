import { DOMWrapper, flushPromises } from '@vue/test-utils'
import { ElMessage } from 'element-plus'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '../shared/http'
import { mountPage } from './helpers'

const crab = vi.hoisted(() => ({
  session: vi.fn(),
  logout: vi.fn(),
  setPassword: vi.fn(),
  changePassword: vi.fn(),
  clearPassword: vi.fn(),
  engineSettings: vi.fn(),
  updateEngineSettings: vi.fn(),
  reef: vi.fn(),
}))
const refreshPending = vi.hoisted(() => vi.fn())

vi.mock('../apps/crab-console/src/api', () => ({ api: crab, onUnauthorized: vi.fn() }))
vi.mock('../apps/crab-console/src/status', () => ({ refreshPending, pendingConches: { value: 0 } }))

import App from '../apps/crab-console/src/App.vue'
import PasswordDialog from '../apps/crab-console/src/components/PasswordDialog.vue'
import { auditFieldText, configAuditLabels } from '../apps/crab-console/src/labels'
import { resetReefGuideSession } from '../apps/crab-console/src/reef-guide'
import { router as crabRouter } from '../apps/crab-console/src/router'
import { consoleSession } from '../apps/crab-console/src/session'
import EngineSecurityView from '../apps/crab-console/src/views/EngineSecurityView.vue'
import SettingsView from '../apps/crab-console/src/views/SettingsView.vue'

function bodyField(name: string) {
  const element = document.body.querySelector(`[data-test="${name}"]`)
  if (!element) {
    throw new Error(`missing ${name}`)
  }
  return new DOMWrapper(element)
}

beforeEach(() => {
  vi.clearAllMocks()
  resetReefGuideSession()
  Object.assign(consoleSession, {
    checked: true,
    required: false,
    authenticated: true,
    passwordUpdatedAt: null,
    envPasswordConfigured: false,
  })
  crab.session.mockResolvedValue({
    required: false,
    authenticated: true,
    passwordUpdatedAt: null,
    envPasswordConfigured: false,
  })
  crab.engineSettings.mockResolvedValue({
    capabilityTimeoutSeconds: 60,
    configDefaultSeconds: 60,
    overridden: false,
    minSeconds: 1,
    maxSeconds: 3600,
    updatedAt: null,
  })
  crab.reef.mockResolvedValue({
    configured: true,
    source: 'BOOTSTRAP',
    url: 'https://reef.example.com',
    owner: 'alice',
    tokenName: '默认',
    tokenPrefix: 'hat_1',
    publicKeyFingerprint: 'aa'.repeat(32),
    instanceId: 'inst-1',
    importedAt: '2026-12-01T00:00:00Z',
    profiles: [],
  })
  document.body.innerHTML = ''
})

afterEach(() => {
  document.body.innerHTML = ''
})

describe('系统设置收纳导航与兼容路由', () => {
  it('侧边栏收纳为单一「系统设置」入口，SettingsView 按顺序展示四个页签', async () => {
    const app = await mountPage(App, { attach: true, path: '/' })
    await flushPromises()

    expect(app.find('a[href="/settings"]').exists()).toBe(true)
    expect(app.get('a[href="/settings"]').text()).toContain('系统设置')
    expect(app.find('a[href="/reef"]').exists()).toBe(false)
    expect(app.find('a[href="/trust"]').exists()).toBe(false)
    expect(app.find('a[href="/reports"]').exists()).toBe(false)
    // 未设置口令时顶栏直接提供「设置口令」快捷入口
    expect(app.find('[data-test="setup-password"]').exists()).toBe(true)
    app.unmount()

    const settings = await mountPage(SettingsView, { path: '/settings/general' })
    await flushPromises()
    const tabs = settings.findAll('.settings-tab').map((node) => node.text())
    expect(tabs).toEqual(['运行与安全', '连接 Reef', 'HTTPS 信任', '指标上报'])
    expect(settings.get('[data-test="settings-tab-settings-general"]').classes()).toContain('active')
    settings.unmount()
  })

  it('旧路由 /reef、/trust?host=...&port=...、/reports 均重定向到 /settings 对应页签', async () => {
    await crabRouter.push('/reef')
    expect(crabRouter.currentRoute.value.path).toBe('/settings/reef')

    await crabRouter.push('/trust?host=oa.internal&port=8443')
    expect(crabRouter.currentRoute.value.path).toBe('/settings/trust')
    expect(crabRouter.currentRoute.value.query).toEqual({ host: 'oa.internal', port: '8443' })

    await crabRouter.push('/reports')
    expect(crabRouter.currentRoute.value.path).toBe('/settings/reports')
  })

  it('配置审计标签覆盖运行参数与口令生命周期事件', () => {
    expect(configAuditLabels.ENGINE_SETTINGS_CHANGED.text).toBe('修改运行参数')
    expect(configAuditLabels.CONSOLE_PASSWORD_SET.text).toBe('启用控制台口令')
    expect(configAuditLabels.CONSOLE_PASSWORD_CHANGED.text).toBe('修改控制台口令')
    expect(configAuditLabels.CONSOLE_PASSWORD_CLEARED.text).toBe('关闭控制台口令')
    expect(auditFieldText('ENGINE_SETTINGS_CHANGED', 'capabilityTimeoutSeconds')).toBe('单个能力超时上限')
  })
})

describe('运行参数：单个能力超时上限', () => {
  it('支持快捷档位保存、展示 MCP 客户端提示，并一键恢复 config.yml 默认值', async () => {
    const success = vi.spyOn(ElMessage, 'success').mockImplementation(() => ({}) as never)
    crab.updateEngineSettings
      .mockResolvedValueOnce({
        capabilityTimeoutSeconds: 120,
        configDefaultSeconds: 60,
        overridden: true,
        minSeconds: 1,
        maxSeconds: 3600,
        updatedAt: '2026-12-01T08:00:00Z',
      })
      .mockResolvedValueOnce({
        capabilityTimeoutSeconds: 60,
        configDefaultSeconds: 60,
        overridden: false,
        minSeconds: 1,
        maxSeconds: 3600,
        updatedAt: null,
      })

    const wrapper = await mountPage(EngineSecurityView, { path: '/settings/general' })
    await flushPromises()

    expect(wrapper.find('[data-test="timeout-default-tag"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="reset-engine-timeout"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="timeout-mcp-reminder"]').exists()).toBe(false)

    await wrapper.get('[data-test="preset-120"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-test="timeout-mcp-reminder"]').exists()).toBe(true)

    await wrapper.get('[data-test="save-engine-timeout"]').trigger('click')
    await flushPromises()
    expect(crab.updateEngineSettings).toHaveBeenCalledWith(120)
    expect(wrapper.find('[data-test="timeout-overridden-tag"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="reset-engine-timeout"]').exists()).toBe(true)

    await wrapper.get('[data-test="reset-engine-timeout"]').trigger('click')
    await flushPromises()
    expect(crab.updateEngineSettings).toHaveBeenLastCalledWith(null)
    expect(wrapper.find('[data-test="timeout-default-tag"]').exists()).toBe(true)

    success.mockRestore()
    wrapper.unmount()
  })
})

describe('控制台口令在线设置、修改与关闭', () => {
  it('未设置口令时可在设置页在线首次启用并保持当前会话登录', async () => {
    const success = vi.spyOn(ElMessage, 'success').mockImplementation(() => ({}) as never)
    crab.setPassword.mockResolvedValue({
      ok: true,
      mode: 'set',
      authenticated: true,
      passwordUpdatedAt: '2026-12-01T08:10:00Z',
      envPasswordConfigured: false,
    })

    const wrapper = await mountPage(EngineSecurityView, { path: '/settings/general' })
    await flushPromises()

    expect(wrapper.get('[data-test="password-status-tag"]').text()).toContain('未设置')
    await wrapper.get('[data-test="inline-set-next"]').setValue('new-console-secret')
    await wrapper.get('[data-test="inline-set-repeat"]').setValue('new-console-secret')
    await wrapper.get('[data-test="inline-set-password-submit"]').trigger('click')
    await flushPromises()

    expect(crab.setPassword).toHaveBeenCalledWith('new-console-secret')
    expect(consoleSession.required).toBe(true)
    expect(consoleSession.authenticated).toBe(true)
    expect(wrapper.get('[data-test="password-status-tag"]').text()).toContain('已启用保护')
    expect(wrapper.find('[data-test="clear-password-zone"]').exists()).toBe(true)

    success.mockRestore()
    wrapper.unmount()
  })

  it('已设置口令时核对当前口令可关闭口令保护，错误口令会留在弹窗内提示', async () => {
    const warning = vi.spyOn(ElMessage, 'warning').mockImplementation(() => ({}) as never)
    crab.session.mockResolvedValue({
      required: true,
      authenticated: true,
      passwordUpdatedAt: '2026-12-01T08:10:00Z',
      envPasswordConfigured: true,
    })
    crab.clearPassword
      .mockRejectedValueOnce(new ApiError(401, 'AUTH_FAILED', '口令错误'))
      .mockResolvedValueOnce({ ok: true, envPasswordConfigured: true })

    const wrapper = await mountPage(EngineSecurityView, { attach: true, path: '/settings/general' })
    await flushPromises()

    expect(wrapper.find('[data-test="env-password-notice"]').exists()).toBe(true)
    await wrapper.get('[data-test="open-clear-password"]').trigger('click')
    await flushPromises()

    await bodyField('clear-password-current').setValue('wrong-secret')
    await bodyField('confirm-clear-password').trigger('click')
    await flushPromises()
    expect(bodyField('clear-password-error').text()).toContain('当前口令不正确')
    expect(consoleSession.required).toBe(true)

    await bodyField('clear-password-current').setValue('right-secret')
    await bodyField('confirm-clear-password').trigger('click')
    await flushPromises()
    expect(crab.clearPassword).toHaveBeenLastCalledWith('right-secret')
    expect(consoleSession.required).toBe(false)
    expect(warning).toHaveBeenCalled()

    warning.mockRestore()
    wrapper.unmount()
  })

  it('已设置口令时支持退出登录', async () => {
    const success = vi.spyOn(ElMessage, 'success').mockImplementation(() => ({}) as never)
    crab.session.mockResolvedValue({
      required: true,
      authenticated: true,
      passwordUpdatedAt: '2026-12-01T08:10:00Z',
      envPasswordConfigured: false,
    })
    crab.logout.mockResolvedValue({ ok: true })

    const wrapper = await mountPage(EngineSecurityView, { path: '/settings/general' })
    await flushPromises()

    await wrapper.get('[data-test="console-logout-btn"]').trigger('click')
    await flushPromises()

    expect(crab.logout).toHaveBeenCalledTimes(1)
    expect(consoleSession.authenticated).toBe(false)
    success.mockRestore()
    wrapper.unmount()
  })

  it('PasswordDialog 在 setup 模式下不要求当前口令并调用 setPassword', async () => {
    const success = vi.spyOn(ElMessage, 'success').mockImplementation(() => ({}) as never)
    crab.setPassword.mockResolvedValue({
      ok: true,
      mode: 'set',
      authenticated: true,
      passwordUpdatedAt: '2026-12-01T08:15:00Z',
      envPasswordConfigured: false,
    })

    const wrapper = await mountPage(PasswordDialog, {
      props: { modelValue: true, mode: 'setup' },
      attach: true,
    })
    await flushPromises()

    expect(document.body.querySelector('[data-test="current"]')).toBeNull()
    await bodyField('next').setValue('dialog-secret-1')
    await bodyField('repeat').setValue('dialog-secret-1')
    await bodyField('save-password').trigger('click')
    await flushPromises()

    expect(crab.setPassword).toHaveBeenCalledWith('dialog-secret-1')
    expect(consoleSession.required).toBe(true)
    expect(consoleSession.authenticated).toBe(true)
    success.mockRestore()
    wrapper.unmount()
  })
})
