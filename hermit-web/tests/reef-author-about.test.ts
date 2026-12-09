import { flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { computed, reactive } from 'vue'
import { mountPage } from './helpers'

const reef = vi.hoisted(() => ({
  meta: vi.fn(),
  siteSettings: vi.fn(),
  updateSiteSettings: vi.fn(),
  signingKey: vi.fn(),
  login: vi.fn(),
  me: vi.fn(),
  alerts: vi.fn(),
  pendingSubmissionsCount: vi.fn(),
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

import ReefApp from '../apps/reef-admin/src/App.vue'
import { setRole } from '../apps/reef-admin/src/auth'
import AboutDialog from '../apps/reef-admin/src/components/AboutDialog.vue'
import { resetSiteMetaForTest, siteMeta } from '../apps/reef-admin/src/meta'
import LoginView from '../apps/reef-admin/src/views/LoginView.vue'
import SettingsView from '../apps/reef-admin/src/views/SettingsView.vue'

beforeEach(() => {
  vi.clearAllMocks()
  resetSiteMetaForTest()
  setRole('ADMIN')
  reef.me.mockResolvedValue({ username: 'admin', role: 'ADMIN' })
  reef.alerts.mockResolvedValue({ alerts: [] })
  reef.pendingSubmissionsCount.mockResolvedValue({ count: 0 })
  reef.signingKey.mockResolvedValue({ publicKey: '-----BEGIN PUBLIC KEY-----\nabc\n-----END PUBLIC KEY-----' })
})

afterEach(() => {
  document.body.innerHTML = ''
})

describe('Reef 作者署名、客户端版本提示与介绍文案', () => {
  it('登录页聚焦功能亮点、不堆砌内部领域术语，并按配置显示或隐藏作者署名', async () => {
    reef.meta.mockResolvedValueOnce({ author: 'A-Coldsky' })
    const configured = await mountPage(LoginView)
    await flushPromises()

    const brandText = configured.get('.brand').text()
    expect(brandText).toContain('OpenAPI')
    expect(brandText).toContain('MCP')
    expect(brandText).toContain('手动更新')
    expect(brandText).not.toContain('Crab')
    expect(brandText).not.toContain('Conch')
    expect(brandText).not.toContain('Tide')
    expect(brandText).not.toContain('自动切回')
    expect(configured.get('[data-test="login-author"]').text()).toBe('作者 · A-Coldsky')
    configured.unmount()

    resetSiteMetaForTest()
    reef.meta.mockResolvedValueOnce({ author: null })
    const unconfigured = await mountPage(LoginView)
    await flushPromises()
    expect(unconfigured.find('[data-test="login-author"]').exists()).toBe(false)
    unconfigured.unmount()
  })

  it('已登录侧边栏底部与「关于 Hermit」弹窗按配置展示或隐藏署名', async () => {
    reef.meta.mockResolvedValueOnce({ author: 'A-Coldsky' })
    const wrapper = await mountPage(ReefApp, { attach: true })
    await flushPromises()

    expect(wrapper.get('[data-test="sidebar-author"]').text()).toBe('by A-Coldsky')
    expect(wrapper.text()).toContain('系统设置')
    const aboutItem = document.body.querySelector('[data-test="menu-about"]') as HTMLElement | null
    expect(aboutItem).not.toBeNull()
    aboutItem!.click()
    await flushPromises()

    const dialog = document.body.querySelector('.el-dialog')
    expect(dialog).not.toBeNull()
    const dialogText = dialog!.textContent ?? ''
    expect(dialogText).toContain('关于 Hermit')
    expect(dialogText).toContain('OpenAPI')
    expect(dialogText).toContain('MCP')
    expect(dialogText).not.toContain('Crab')
    expect(dialogText).not.toContain('Conch')
    expect(dialogText).not.toContain('Tide')
    expect(document.body.querySelector('[data-test="about-author"]')?.textContent).toContain('A-Coldsky')
    wrapper.unmount()
    document.body.innerHTML = ''

    resetSiteMetaForTest()
    reef.meta.mockResolvedValueOnce({ author: null })
    const noAuthor = await mountPage(ReefApp, { attach: true })
    await flushPromises()
    expect(noAuthor.find('[data-test="sidebar-author"]').exists()).toBe(false)
    noAuthor.unmount()
    document.body.innerHTML = ''

    const aboutOnly = await mountPage(AboutDialog, { props: { modelValue: true }, attach: true })
    await flushPromises()
    expect(document.body.querySelector('[data-test="about-author"]')).toBeNull()
    aboutOnly.unmount()
  })

  it('管理员可在系统设置页修改与清空作者署名、客户端版本门禁与离线宽限期，普通用户不可见且不请求设置接口', async () => {
    reef.siteSettings.mockResolvedValueOnce({
      author: 'OldName',
      latestCrabVersion: '1.14.0',
      minCrabVersion: null,
      offlineGraceHours: 8,
    })
    const settings = await mountPage(SettingsView)
    await flushPromises()

    expect(settings.find('[data-test="site-settings-card"]').exists()).toBe(true)
    const authorInput = settings.get('input[data-test="author-input"]')
    const versionInput = settings.get('input[data-test="latest-version-input"]')
    const minVersionInput = settings.get('input[data-test="min-version-input"]')
    expect((authorInput.element as HTMLInputElement).value).toBe('OldName')
    expect((versionInput.element as HTMLInputElement).value).toBe('1.14.0')
    expect((minVersionInput.element as HTMLInputElement).value).toBe('')
    expect(settings.get('[data-test="settings-save"]').attributes('disabled')).toBeDefined()

    // 保存新署名、推荐版本与最低版本门禁，状态即时同步
    reef.updateSiteSettings.mockResolvedValueOnce({
      author: 'A-Coldsky',
      latestCrabVersion: '1.15.0',
      minCrabVersion: '1.14.0',
      offlineGraceHours: 8,
    })
    await authorInput.setValue('  A-Coldsky  ')
    await versionInput.setValue('  1.15.0  ')
    await minVersionInput.setValue('  1.14.0  ')
    await settings.get('form.settings-form').trigger('submit')
    await flushPromises()

    expect(reef.updateSiteSettings).toHaveBeenCalledWith({
      author: 'A-Coldsky',
      latestCrabVersion: '1.15.0',
      minCrabVersion: '1.14.0',
      offlineGraceHours: 8,
    })
    expect(siteMeta.author).toBe('A-Coldsky')
    expect((authorInput.element as HTMLInputElement).value).toBe('A-Coldsky')
    expect((versionInput.element as HTMLInputElement).value).toBe('1.15.0')
    expect((minVersionInput.element as HTMLInputElement).value).toBe('1.14.0')

    // 留空并保存即隐藏署名并关闭升级提示与版本门禁
    reef.updateSiteSettings.mockResolvedValueOnce({
      author: null,
      latestCrabVersion: null,
      minCrabVersion: null,
      offlineGraceHours: 8,
    })
    await authorInput.setValue('   ')
    await versionInput.setValue('')
    await minVersionInput.setValue('')
    await settings.get('form.settings-form').trigger('submit')
    await flushPromises()

    expect(reef.updateSiteSettings).toHaveBeenLastCalledWith({
      author: null,
      latestCrabVersion: null,
      minCrabVersion: null,
      offlineGraceHours: 8,
    })
    expect(siteMeta.author).toBeNull()
    expect((authorInput.element as HTMLInputElement).value).toBe('')
    expect((versionInput.element as HTMLInputElement).value).toBe('')
    expect((minVersionInput.element as HTMLInputElement).value).toBe('')
    settings.unmount()

    // 普通用户进入 /settings 只看到签名公钥，看不到站点设置卡也不调用 /api/admin/settings
    resetSiteMetaForTest()
    vi.clearAllMocks()
    setRole('USER')
    reef.signingKey.mockResolvedValue({ publicKey: '-----BEGIN PUBLIC KEY-----\nabc\n-----END PUBLIC KEY-----' })
    const userSettings = await mountPage(SettingsView)
    await flushPromises()

    expect(userSettings.find('[data-test="site-settings-card"]').exists()).toBe(false)
    expect(reef.siteSettings).not.toHaveBeenCalled()
    expect(userSettings.text()).toContain('签名公钥')
    userSettings.unmount()
  })

  it('站点设置读取失败时禁止提交保存，重试加载成功后恢复可编辑状态', async () => {
    resetSiteMetaForTest()
    vi.clearAllMocks()
    setRole('ADMIN')
    reef.signingKey.mockResolvedValue({ publicKey: '-----BEGIN PUBLIC KEY-----\nabc\n-----END PUBLIC KEY-----' })
    reef.siteSettings.mockRejectedValueOnce(new Error('network down'))

    const settings = await mountPage(SettingsView)
    await flushPromises()

    expect(settings.find('[data-test="site-settings-load-failed"]').exists()).toBe(true)
    expect(settings.find('form.settings-form').exists()).toBe(false)
    expect(reef.updateSiteSettings).not.toHaveBeenCalled()

    // 点击重试成功后恢复表单，原有 latestCrabVersion 完整保留
    reef.siteSettings.mockResolvedValueOnce({ author: 'Team', latestCrabVersion: '1.17.0' })
    await settings.get('[data-test="site-settings-load-failed"] button').trigger('click')
    await flushPromises()

    expect(settings.find('[data-test="site-settings-load-failed"]').exists()).toBe(false)
    expect((settings.get('input[data-test="latest-version-input"]').element as HTMLInputElement).value).toBe('1.17.0')
    expect(settings.get('input[data-test="latest-version-input"]').attributes('placeholder')).toContain('1.18.0')
    expect(settings.text()).toContain('1.18.0-alpha.1')
    settings.unmount()
  })

  it('元数据接口失败时静默降级不阻塞登录页', async () => {
    reef.meta.mockRejectedValueOnce(new Error('offline'))
    const wrapper = await mountPage(LoginView)
    await flushPromises()

    expect(wrapper.find('[data-test="login-author"]').exists()).toBe(false)
    expect(wrapper.find('.failure').exists()).toBe(false)
    wrapper.unmount()
  })
})
