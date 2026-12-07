import { flushPromises } from '@vue/test-utils'
import { ElMessage } from 'element-plus'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '../shared/http'
import { mountPage } from './helpers'

const crab = vi.hoisted(() => ({
  reef: vi.fn(),
  importReefBootstrap: vi.fn(),
}))
const refreshPending = vi.hoisted(() => vi.fn())

vi.mock('../apps/crab-console/src/api', () => ({ api: crab }))
vi.mock('../apps/crab-console/src/status', () => ({ refreshPending, pendingConches: { value: 0 } }))

import App from '../apps/crab-console/src/App.vue'
import {
  clearReefGuideSnooze,
  isReefGuideSnoozed,
  REEF_GUIDE_SNOOZE_KEY,
  REEF_GUIDE_SNOOZE_MS,
  reefConnectedSeq,
  resetReefGuideSession,
  snoozeReefGuide,
} from '../apps/crab-console/src/reef-guide'

const instanceId = '0f8fad5b-d9cb-469f-a165-70867728950e'
const notConnected = {
  configured: false,
  source: null,
  url: null,
  owner: null,
  tokenName: null,
  tokenPrefix: null,
  publicKeyFingerprint: null,
  instanceId,
  importedAt: null,
}
const connected = {
  configured: true,
  source: 'BOOTSTRAP',
  url: 'https://reef.example.com',
  owner: 'alice',
  tokenName: '办公室 PC',
  tokenPrefix: 'hat_secret',
  publicKeyFingerprint: 'ab'.repeat(32),
  instanceId,
  importedAt: '2026-11-30T05:00:00Z',
}
const bootstrap = {
  kind: 'hermit-crab-bootstrap',
  version: 1,
  reef: {
    url: 'https://reef.example.com',
    token: 'hat_secret',
    publicKey: '-----BEGIN PUBLIC KEY-----\nMCo=\n-----END PUBLIC KEY-----\n',
  },
  owner: 'alice',
  tokenName: '办公室 PC',
  createdAt: '2026-11-30T04:00:00Z',
}

function guideDialog(): HTMLElement | null {
  return document.body.querySelector('[data-test="reef-guide-dialog"]')
}

function isGuideVisible(): boolean {
  const dialog = guideDialog()
  if (!dialog) return false
  const overlay = dialog.closest('.el-overlay') as HTMLElement | null
  if (overlay && overlay.style.display === 'none') return false
  return dialog.style.display !== 'none'
}

async function pasteInGuide(value: string) {
  const textarea = document.body.querySelector('textarea[data-test="reef-guide-text"], [data-test="reef-guide-text"] textarea') as HTMLTextAreaElement
  expect(textarea).toBeTruthy()
  textarea.value = value
  textarea.dispatchEvent(new Event('input', { bubbles: true }))
  await flushPromises()
}

beforeEach(() => {
  vi.clearAllMocks()
  vi.useRealTimers()
  clearReefGuideSnooze()
  resetReefGuideSession()
  crab.reef.mockResolvedValue(notConnected)
  crab.importReefBootstrap.mockResolvedValue(connected)
})

afterEach(() => {
  vi.useRealTimers()
  clearReefGuideSnooze()
  resetReefGuideSession()
  document.body.innerHTML = ''
})

describe('未连接 Reef 引导弹窗', () => {
  it('未连接 Reef 时弹出两步引导，并明确说明后续手动连接入口', async () => {
    const wrapper = await mountPage(App, { attach: true, path: '/' })
    await flushPromises()

    expect(isGuideVisible()).toBe(true)
    const text = guideDialog()!.textContent ?? ''
    expect(text).toContain('我的令牌')
    expect(text).toContain('生成令牌')
    expect(text).toContain('复制 JSON')
    expect(text).toContain('下载初始化 JSON')

    const reentry = document.body.querySelector('[data-test="reef-guide-reentry-hint"]')?.textContent ?? ''
    expect(reentry).toContain('左侧导航栏')
    expect(reentry).toContain('连接 Reef')
    wrapper.unmount()
  })

  it('已连接 Reef 或当前已在「连接 Reef」页时不弹出引导', async () => {
    crab.reef.mockResolvedValueOnce(connected)
    const connectedApp = await mountPage(App, { attach: true, path: '/' })
    await flushPromises()
    expect(isGuideVisible()).toBe(false)
    connectedApp.unmount()
    document.body.innerHTML = ''

    resetReefGuideSession()
    crab.reef.mockResolvedValueOnce(notConnected)
    const reefPageApp = await mountPage(App, { attach: true, path: '/reef' })
    await flushPromises()
    expect(isGuideVisible()).toBe(false)
    expect(crab.reef).toHaveBeenCalledTimes(1)
    reefPageApp.unmount()
  })

  it('勾选「3 天内不再提示」并关闭后 3 天内不再弹出，超过 3 天后恢复提示', async () => {
    const base = new Date('2026-11-30T08:00:00Z').getTime()
    vi.useFakeTimers()
    vi.setSystemTime(base)
    const info = vi.spyOn(ElMessage, 'info').mockImplementation(() => ({}) as never)

    const first = await mountPage(App, { attach: true, path: '/' })
    await flushPromises()
    expect(isGuideVisible()).toBe(true)

    const snoozeInput = document.body.querySelector('[data-test="reef-guide-snooze"] input[type="checkbox"]') as HTMLInputElement
    expect(snoozeInput).toBeTruthy()
    snoozeInput.click()
    await flushPromises()
    // 仅勾选时不立刻关闭弹窗，点「稍后再说」关闭才写入免提示
    expect(isGuideVisible()).toBe(true)

    const laterBtn = document.body.querySelector('[data-test="reef-guide-later"]') as HTMLButtonElement
    laterBtn.click()
    await flushPromises()

    expect(isGuideVisible()).toBe(false)
    expect(Number(window.localStorage.getItem(REEF_GUIDE_SNOOZE_KEY))).toBe(base + REEF_GUIDE_SNOOZE_MS)
    expect(isReefGuideSnoozed(base + REEF_GUIDE_SNOOZE_MS - 1000)).toBe(true)
    expect(info.mock.calls[0]?.[0]).toContain('连接 Reef')
    first.unmount()
    document.body.innerHTML = ''

    // 模拟刷新页面（重置会话标记），仍在 3 天内，不弹出
    resetReefGuideSession()
    vi.setSystemTime(base + 2 * 24 * 60 * 60 * 1000)
    const withinThreeDays = await mountPage(App, { attach: true, path: '/' })
    await flushPromises()
    expect(isGuideVisible()).toBe(false)
    withinThreeDays.unmount()
    document.body.innerHTML = ''

    // 超过 3 天后再次打开，恢复提示
    resetReefGuideSession()
    vi.setSystemTime(base + REEF_GUIDE_SNOOZE_MS + 1000)
    const afterThreeDays = await mountPage(App, { attach: true, path: '/' })
    await flushPromises()
    expect(isGuideVisible()).toBe(true)

    info.mockRestore()
    afterThreeDays.unmount()
  })

  it('点击「稍后再说」仅本次会话关闭，不写入 3 天免提示', async () => {
    const wrapper = await mountPage(App, { attach: true, path: '/' })
    await flushPromises()
    expect(isGuideVisible()).toBe(true)

    const laterBtn = document.body.querySelector('[data-test="reef-guide-later"]') as HTMLButtonElement
    laterBtn.click()
    await flushPromises()

    expect(isGuideVisible()).toBe(false)
    expect(window.localStorage.getItem(REEF_GUIDE_SNOOZE_KEY)).toBeNull()
    wrapper.unmount()
  })

  it('在引导弹窗内直接粘贴初始化 JSON 可预览并完成连接，同时清理免提示并通知刷新', async () => {
    snoozeReefGuide(Date.now() - REEF_GUIDE_SNOOZE_MS - 1000)
    resetReefGuideSession()
    const beforeSeq = reefConnectedSeq.value
    const success = vi.spyOn(ElMessage, 'success').mockImplementation(() => ({}) as never)

    const wrapper = await mountPage(App, { attach: true, path: '/' })
    await flushPromises()
    expect(isGuideVisible()).toBe(true)

    await pasteInGuide('{"wrong":true}')
    expect(document.body.querySelector('[data-test="reef-guide-error"]')?.textContent).toContain('不是 Reef')
    const submitBtn = document.body.querySelector('[data-test="reef-guide-submit"]') as HTMLButtonElement
    expect(submitBtn.disabled).toBe(true)

    await pasteInGuide(JSON.stringify(bootstrap))
    const preview = document.body.querySelector('[data-test="reef-guide-preview"]')?.textContent ?? ''
    expect(preview).toContain('https://reef.example.com')
    expect(preview).toContain('alice')
    expect(preview).toContain('办公室 PC')
    expect(submitBtn.disabled).toBe(false)

    submitBtn.click()
    await flushPromises()

    expect(crab.importReefBootstrap).toHaveBeenCalledWith(bootstrap)
    expect(refreshPending).toHaveBeenCalled()
    expect(reefConnectedSeq.value).toBe(beforeSeq + 1)
    expect(window.localStorage.getItem(REEF_GUIDE_SNOOZE_KEY)).toBeNull()
    expect(isGuideVisible()).toBe(false)
    expect(success).toHaveBeenCalled()

    success.mockRestore()
    wrapper.unmount()
  })

  it('引导弹窗内提交被 Reef 拒绝时展示友好中文错误并保持打开', async () => {
    crab.importReefBootstrap.mockRejectedValueOnce(new ApiError(400, 'INVALID_INPUT', 'reef rejected the token'))
    const error = vi.spyOn(ElMessage, 'error').mockImplementation(() => ({}) as never)

    const wrapper = await mountPage(App, { attach: true, path: '/' })
    await flushPromises()
    await pasteInGuide(JSON.stringify(bootstrap))
    const submitBtn = document.body.querySelector('[data-test="reef-guide-submit"]') as HTMLButtonElement
    submitBtn.click()
    await flushPromises()

    const payload = error.mock.calls[0]?.[0] as { message: string }
    expect(payload.message).toContain('Reef 拒绝了这把令牌')
    expect(isGuideVisible()).toBe(true)

    error.mockRestore()
    wrapper.unmount()
  })

  it('选择超过 64 KiB 的初始化 JSON 文件时提示 64 KiB 上限', async () => {
    const error = vi.spyOn(ElMessage, 'error').mockImplementation(() => ({}) as never)
    const wrapper = await mountPage(App, { attach: true, path: '/' })
    await flushPromises()

    const fileInput = document.body.querySelector('input[data-test="reef-guide-file"]') as HTMLInputElement
    expect(fileInput).toBeTruthy()
    const oversize = new File([new Uint8Array(64 * 1024 + 1)], 'huge.json', { type: 'application/json' })
    Object.defineProperty(fileInput, 'files', { value: [oversize], configurable: true })
    fileInput.dispatchEvent(new Event('change', { bubbles: true }))
    await flushPromises()

    expect(error).toHaveBeenCalledWith('文件太大，初始化 JSON 不会超过 64 KiB')
    error.mockRestore()
    wrapper.unmount()
  })

  it('点击「前往「连接 Reef」页」关闭弹窗并跳转到 /settings/reef', async () => {
    const wrapper = await mountPage(App, { attach: true, path: '/' })
    await flushPromises()
    expect(isGuideVisible()).toBe(true)

    const gotoBtn = document.body.querySelector('[data-test="reef-guide-goto"]') as HTMLButtonElement
    gotoBtn.click()
    await flushPromises()

    expect(isGuideVisible()).toBe(false)
    expect(wrapper.router.currentRoute.value.path).toBe('/settings/reef')
    wrapper.unmount()
  })
})
