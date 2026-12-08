import { flushPromises } from '@vue/test-utils'
import { ElMessageBox } from 'element-plus'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { deferred, mountPage } from './helpers'

const crab = vi.hoisted(() => ({
  recorderStatus: vi.fn(),
  recorderStart: vi.fn(),
  recorderStop: vi.fn(),
  recorderEntries: vi.fn(),
  recorderEntry: vi.fn(),
  recorderImportHar: vi.fn(),
  recorderClearSession: vi.fn(),
  recorderSnapshots: vi.fn(),
  recorderCreateSnapshot: vi.fn(),
  recorderSnapshot: vi.fn(),
  recorderDownloadHar: vi.fn(),
  recorderDeleteSnapshot: vi.fn(),
}))

vi.mock('../apps/crab-console/src/api', () => ({ api: crab }))

import RecorderView from '../apps/crab-console/src/views/RecorderView.vue'

function statusBase(over: Record<string, unknown> = {}) {
  return {
    devMode: true,
    state: 'IDLE',
    sessionId: null,
    mode: null,
    source: null,
    startUrl: null,
    startedAt: null,
    stoppedAt: null,
    totalEntries: 0,
    businessEntries: 0,
    browserConnected: false,
    disconnectReason: null,
    defaultRemoteDebuggingDetected: false,
    browsers: [
      { id: 'chrome', name: 'Google Chrome', path: '/usr/bin/google-chrome' },
    ],
    snapshots: [],
    ...over,
  }
}

function detailOf(id: string) {
  return {
    id, index: 1, startedAt: '2026-11-24T12:00:00Z', durationMs: 1, method: 'GET', url: `https://oa.corp.local/${id}`,
    origin: 'https://oa.corp.local', path: `/${id}`, resourceType: 'XHR', staticAsset: false, status: 200, statusText: 'OK',
    mimeType: 'application/json', redirectTo: null, binary: false, contentDisposition: null, responseBytes: 0, errorText: null,
    hasRequestBody: false, hasResponseBody: false, requestHeaders: [], requestBody: null, requestBodyTruncated: false,
    responseHeaders: [], responseBody: null, responseBodyTruncated: false,
  }
}

beforeEach(() => {
  vi.clearAllMocks()
  document.body.innerHTML = ''
  crab.recorderStatus.mockResolvedValue(statusBase())
  crab.recorderEntries.mockResolvedValue({ entries: [] })
})

afterEach(() => {
  localStorage.clear()
  vi.restoreAllMocks()
})

describe('Crab 浏览器录制页面', () => {
  it('开发者模式关闭时展示提示并隐藏录制控制区', async () => {
    crab.recorderStatus.mockResolvedValue(statusBase({ devMode: false }))
    const wrapper = await mountPage(RecorderView)
    await flushPromises()

    expect(wrapper.get('[data-test="recorder-dev-closed"]').text()).toContain('开发者模式未开启')
    expect(wrapper.find('[data-test="recorder-controls"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('开启开发者模式后可以启动独立 Chrome 录制、停止、生成脱敏快照并删除', async () => {
    const sampleEntries = [
      {
        id: 'e1',
        index: 1,
        startedAt: '2026-11-24T12:00:00Z',
        durationMs: 25,
        method: 'POST',
        url: 'https://sso.corp.local/login',
        origin: 'https://sso.corp.local',
        path: '/login',
        resourceType: 'Document',
        staticAsset: false,
        status: 302,
        statusText: 'Found',
        mimeType: 'text/html',
        redirectTo: 'https://oa.corp.local/api/todos',
        binary: false,
        contentDisposition: null,
        responseBytes: 0,
        errorText: null,
        hasRequestBody: true,
        hasResponseBody: false,
      },
      {
        id: 'e2',
        index: 2,
        startedAt: '2026-11-24T12:00:01Z',
        durationMs: 14,
        method: 'GET',
        url: 'https://oa.corp.local/api/todos',
        origin: 'https://oa.corp.local',
        path: '/api/todos',
        resourceType: 'XHR',
        staticAsset: false,
        status: 200,
        statusText: 'OK',
        mimeType: 'application/json',
        redirectTo: null,
        binary: false,
        contentDisposition: null,
        responseBytes: 120,
        errorText: null,
        hasRequestBody: false,
        hasResponseBody: true,
      },
    ]

    crab.recorderStart.mockResolvedValue(
      statusBase({
        state: 'RECORDING',
        sessionId: 'rec_11223344',
        mode: 'launch',
        source: 'chrome_launch',
        browserConnected: true,
      }),
    )
    crab.recorderStop.mockResolvedValue(
      statusBase({
        state: 'STOPPED',
        sessionId: 'rec_11223344',
        mode: 'launch',
        source: 'chrome_launch',
        totalEntries: 3,
        businessEntries: 2,
      }),
    )
    crab.recorderEntries.mockResolvedValue({ entries: sampleEntries })

    const createdSnap = {
      id: 'cap_a1b2c3d4',
      title: 'OA 待办',
      createdAt: '2026-11-24T12:01:00Z',
      source: 'chrome_launch',
      origins: ['https://sso.corp.local', 'https://oa.corp.local'],
      cookieNames: ['OA_SESSION'],
      hasRedirects: true,
      hasDownloads: false,
      entryCount: 2,
      entries: sampleEntries,
    }
    crab.recorderCreateSnapshot.mockResolvedValue(createdSnap)
    // 上次选的「单条正文保留」记在浏览器里，生成快照时带上。
    localStorage.setItem('hermit.recorder.snapshotBodyChars', '131072')

    const wrapper = await mountPage(RecorderView)
    await flushPromises()

    expect(wrapper.get('[data-test="detected-browser-tag"]').text()).toContain('Google Chrome')
    expect(wrapper.find('[data-test="recorder-advanced-panel"]').exists()).toBe(false)

    await wrapper.get('[data-test="start-url"]').setValue('https://sso.corp.local/login')
    await wrapper.get('[data-test="start-recording"]').trigger('click')
    await flushPromises()

    expect(crab.recorderStart).toHaveBeenCalledWith({
      mode: 'launch',
      startUrl: 'https://sso.corp.local/login',
      browserPath: '/usr/bin/google-chrome',
      debugEndpoint: undefined,
    })
    expect(wrapper.get('[data-test="recording-badge"]').text()).toContain('录制中')

    await wrapper.get('[data-test="stop-recording"]').trigger('click')
    await flushPromises()

    expect(crab.recorderStop).toHaveBeenCalledTimes(1)
    expect(wrapper.text()).toContain('/api/todos')

    // Fill snapshot title & extraSecrets and confirm snapshot creation.
    crab.recorderStatus.mockResolvedValue(statusBase({ state: 'STOPPED', snapshots: [createdSnap] }))
    await wrapper.get('[data-test="snapshot-title"]').setValue('OA 待办')
    await wrapper.get('[data-test="extra-secrets"]').setValue('MySecretPass1!\n13800138000')
    await wrapper.get('[data-test="create-snapshot"]').trigger('click')
    await flushPromises()

    expect(crab.recorderCreateSnapshot).toHaveBeenCalledWith({
      title: 'OA 待办',
      entryIds: ['e1', 'e2'],
      extraSecrets: ['MySecretPass1!', '13800138000'],
      maxBodyChars: 131072,
    })

    const snapCard = wrapper.get('[data-test="snapshot-cap_a1b2c3d4"]')
    expect(snapCard.text()).toContain('cap_a1b2c3d4')
    expect(snapCard.text()).toContain('OA_SESSION')
    expect(snapCard.text()).toContain('https://sso.corp.local')

    // Copy AI prompt button works without error.
    const writeText = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true })
    await wrapper.get('[data-test="copy-ai-cap_a1b2c3d4"]').trigger('click')
    await flushPromises()
    expect(writeText).toHaveBeenCalledTimes(1)
    const copiedPrompt = String(writeText.mock.calls[0][0])
    expect(copiedPrompt).toContain('cap_a1b2c3d4')
    expect(copiedPrompt).toContain('不能直接以 hermit_dev__* 为工具名调用')
    expect(copiedPrompt).toContain('hermit_dev__guide（不带参数）')
    expect(copiedPrompt).toContain('hermit_dev__save_local')
    expect(copiedPrompt).toContain('hermit_dev__capture_list（不带参数）')
    expect(copiedPrompt).not.toContain('hermit_dev__capture_list(captureId=')
    expect(copiedPrompt).toContain('hermit_dev__capture_get')
    expect(copiedPrompt).toContain('多步联动可编排为同一个能力')

    // Delete snapshot asks for confirmation and calls API.
    vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as never)
    crab.recorderDeleteSnapshot.mockResolvedValue({ id: 'cap_a1b2c3d4', deleted: true })
    crab.recorderStatus.mockResolvedValue(statusBase({ state: 'STOPPED', snapshots: [] }))
    await wrapper.get('[data-test="delete-snap-cap_a1b2c3d4"]').trigger('click')
    await flushPromises()
    expect(crab.recorderDeleteSnapshot).toHaveBeenCalledWith('cap_a1b2c3d4')

    wrapper.unmount()
  })

  it('未检测到本机浏览器时提示为可选项、允许导入 HAR，填入自定义路径后可启用录制', async () => {
    crab.recorderStatus.mockResolvedValue(statusBase({ browsers: [] }))
    const wrapper = await mountPage(RecorderView)
    await flushPromises()

    expect(wrapper.get('[data-test="no-browser-notice"]').text()).toContain('浏览器录制为可选项')
    expect(wrapper.get('[data-test="start-recording"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-test="import-har"]').attributes('disabled')).toBeUndefined()

    await wrapper.get('[data-test="custom-browser-path"]').setValue('/opt/chrome/chrome')
    await flushPromises()
    expect(wrapper.get('[data-test="start-recording"]').attributes('disabled')).toBeUndefined()

    wrapper.unmount()
  })

  it('在高级选项勾选忽略自签名证书错误时会在开始录制请求中透传 ignoreCertErrors', async () => {
    crab.recorderStart.mockResolvedValue(
      statusBase({
        state: 'RECORDING',
        sessionId: 'rec_cert1234',
        mode: 'launch',
        source: 'chrome_launch',
        browserConnected: true,
      }),
    )

    const wrapper = await mountPage(RecorderView)
    await flushPromises()

    await wrapper.get('[data-test="toggle-advanced-recorder"]').trigger('click')
    await flushPromises()
    const certCheckbox = wrapper.get('[data-test="ignore-cert-errors"] input[type="checkbox"]')
    await certCheckbox.setValue(true)
    await wrapper.get('[data-test="start-recording"]').trigger('click')
    await flushPromises()

    expect(crab.recorderStart).toHaveBeenCalledWith({
      mode: 'launch',
      startUrl: undefined,
      browserPath: '/usr/bin/google-chrome',
      debugEndpoint: undefined,
      ignoreCertErrors: true,
    })

    wrapper.unmount()
  })

  it('F4: 卸载后才返回 RECORDING 的读取不再起轮询', async () => {
    const pending = deferred<ReturnType<typeof statusBase>>()
    crab.recorderStatus.mockReturnValueOnce(pending.promise)
    const wrapper = await mountPage(RecorderView)
    wrapper.unmount()
    vi.useFakeTimers()
    try {
      crab.recorderStatus.mockResolvedValue(statusBase({ state: 'RECORDING', sessionId: 'rec_1' }))
      pending.resolve(statusBase({ state: 'RECORDING', sessionId: 'rec_1' }))
      await vi.advanceTimersByTimeAsync(10_000)
      expect(crab.recorderStatus).toHaveBeenCalledTimes(1)
    } finally {
      vi.useRealTimers()
    }
  })

  it('F4: 停止、清空之前发出的轮询晚到时不覆盖新的状态和列表', async () => {
    const recording = statusBase({ state: 'RECORDING', sessionId: 'rec_1', browserConnected: true })
    crab.recorderStatus.mockResolvedValue(recording)
    const wrapper = await mountPage(RecorderView)
    await flushPromises()
    const vm = wrapper.vm as unknown as {
      status: { state: string } | null
      entries: { id: string }[]
      refreshQuietly: () => Promise<void>
      stopRecording: () => Promise<void>
      clearSession: () => Promise<void>
    }

    // 停止前的轮询晚于停止返回 RECORDING：界面不能退回「录制中」。
    const slowStatus = deferred<typeof recording>()
    crab.recorderStatus.mockReturnValueOnce(slowStatus.promise)
    const poll = vm.refreshQuietly()
    crab.recorderStop.mockResolvedValue(statusBase({ state: 'STOPPED', sessionId: 'rec_1', totalEntries: 1, businessEntries: 1 }))
    crab.recorderEntries.mockResolvedValue({ entries: [detailOf('e1')] })
    await vm.stopRecording()
    await flushPromises()
    expect(vm.status?.state).toBe('STOPPED')
    slowStatus.resolve(recording)
    await poll
    await flushPromises()
    expect(vm.status?.state).toBe('STOPPED')

    // 清空前的轮询的列表晚到：清空后不能写回旧列表。
    crab.recorderStatus.mockResolvedValueOnce(statusBase({ state: 'STOPPED', sessionId: 'rec_1' }))
    const slowEntries = deferred<{ entries: ReturnType<typeof detailOf>[] }>()
    crab.recorderEntries.mockReturnValueOnce(slowEntries.promise)
    const poll2 = vm.refreshQuietly()
    await flushPromises()
    crab.recorderClearSession.mockResolvedValue(statusBase())
    await vm.clearSession()
    await flushPromises()
    slowEntries.resolve({ entries: [detailOf('old')] })
    await poll2
    await flushPromises()
    expect(vm.status?.state).toBe('IDLE')
    expect(vm.entries).toEqual([])
    wrapper.unmount()
  })

  it('F4: 先点 A 再点 B 的详情，A 晚到不覆盖 B，A 失败也不关掉抽屉', async () => {
    const wrapper = await mountPage(RecorderView)
    await flushPromises()
    const vm = wrapper.vm as unknown as {
      detail: { id: string } | null
      detailOpen: boolean
      detailLoading: boolean
      openDetail: (row: { id: string }) => Promise<void>
    }
    const a = deferred<ReturnType<typeof detailOf>>()
    const b = deferred<ReturnType<typeof detailOf>>()
    crab.recorderEntry.mockReturnValueOnce(a.promise).mockReturnValueOnce(b.promise)
    const first = vm.openDetail({ id: 'e1' })
    const second = vm.openDetail({ id: 'e2' })
    b.resolve(detailOf('e2'))
    await second
    expect(vm.detailLoading).toBe(false)
    a.resolve(detailOf('e1'))
    await first
    expect(vm.detail?.id).toBe('e2')

    let failA!: (reason: unknown) => void
    crab.recorderEntry
      .mockReturnValueOnce(new Promise((_, reject) => { failA = reject }))
      .mockResolvedValueOnce(detailOf('e4'))
    const third = vm.openDetail({ id: 'e3' })
    await vm.openDetail({ id: 'e4' })
    failA(new Error('boom'))
    await third.catch(() => undefined)
    await flushPromises()
    expect(vm.detailOpen).toBe(true)
    expect(vm.detail?.id).toBe('e4')
    wrapper.unmount()
  })

  it('导入 HAR 与切换静态过滤期间，更早发出的轮询晚到时不覆盖新列表', async () => {
    const idle = statusBase({ state: 'IDLE' })
    crab.recorderStatus.mockResolvedValue(idle)
    const wrapper = await mountPage(RecorderView)
    await flushPromises()
    const vm = wrapper.vm as unknown as {
      status: { state: string } | null
      entries: { id: string }[]
      hideStatic: boolean
      refreshQuietly: () => Promise<void>
      pickedHar: (event: Event) => Promise<void>
      loadEntries: () => Promise<void>
    }

    const slowPoll = deferred<ReturnType<typeof statusBase>>()
    crab.recorderStatus.mockReturnValueOnce(slowPoll.promise)
    const poll = vm.refreshQuietly()

    const harStatus = statusBase({ state: 'STOPPED', sessionId: 'har_1', source: 'har', totalEntries: 1, businessEntries: 1 })
    crab.recorderImportHar.mockResolvedValueOnce(harStatus)
    crab.recorderEntries.mockResolvedValueOnce({ entries: [detailOf('har-e1')] })
    const file = new File(['{}'], 'sample.har', { type: 'application/json' })
    await vm.pickedHar({ target: { files: [file], value: 'sample.har' } } as unknown as Event)
    await flushPromises()
    expect(vm.status?.state).toBe('STOPPED')
    expect(vm.entries.map((e) => e.id)).toEqual(['har-e1'])

    // 之前在途的 IDLE 轮询晚到：不得把 HAR 导入结果冲回 IDLE / 空列表。
    slowPoll.resolve(idle)
    await poll
    await flushPromises()
    expect(vm.status?.state).toBe('STOPPED')
    expect(vm.entries.map((e) => e.id)).toEqual(['har-e1'])

    // 快速连续切换 hideStatic 时，晚到的旧请求不覆盖新结果。
    const slowEntries = deferred<{ entries: ReturnType<typeof detailOf>[] }>()
    crab.recorderEntries
      .mockReturnValueOnce(slowEntries.promise)
      .mockResolvedValueOnce({ entries: [detailOf('fresh-e2')] })
    const firstLoad = vm.loadEntries()
    const secondLoad = vm.loadEntries()
    await secondLoad
    slowEntries.resolve({ entries: [detailOf('stale-e1')] })
    await firstLoad
    await flushPromises()
    expect(vm.entries.map((e) => e.id)).toEqual(['fresh-e2'])
    wrapper.unmount()
  })
})
