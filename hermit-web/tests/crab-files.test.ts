import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '@shared/http'
import { mountPage } from './helpers'

const crab = vi.hoisted(() => ({
  files: vi.fn(),
  uploadFile: vi.fn(),
  downloadFile: vi.fn(),
  deleteFile: vi.fn(),
  updateFileSettings: vi.fn(),
}))

vi.mock('../apps/crab-console/src/api', () => ({ api: crab }))

import FilesView from '../apps/crab-console/src/views/FilesView.vue'

const MIB = 1024 * 1024

describe('文件暂存区页面', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    crab.files.mockResolvedValue({
      settings: { ttlSeconds: 3600, maxFileBytes: 50 * MIB, maxTotalBytes: 1024 * MIB },
      usage: { files: 1, bytes: 2048 },
      files: [
        { fileId: 'f_abc', name: '报表.pdf', size: 2048, mime: 'application/pdf', expiresAt: '2026-11-20T10:00:00Z', shared: true },
      ],
    })
    crab.updateFileSettings.mockResolvedValue({})
  })

  it('显示默认设置、用量和文件', async () => {
    const wrapper = await mountPage(FilesView)
    await flushPromises()
    expect((wrapper.find('[data-test="file-ttl"] input').element as HTMLInputElement).value).toBe('60')
    expect(wrapper.find('[data-test="file-usage"]').text()).toContain('1 个')
    expect(wrapper.text()).toContain('报表.pdf')
    expect(wrapper.text()).toContain('f_abc')
    expect(wrapper.text()).toContain('所有 API Key')
    expect(wrapper.find('[data-test="file-save"]').attributes('disabled')).toBeDefined()
  })

  it('有效期按分钟填，保存时换成秒', async () => {
    const wrapper = await mountPage(FilesView)
    await flushPromises()
    await wrapper.find('[data-test="file-ttl"] input').setValue('30')
    await wrapper.find('[data-test="file-ttl"] input').trigger('change')
    await wrapper.find('[data-test="file-save"]').trigger('click')
    await flushPromises()
    expect(crab.updateFileSettings).toHaveBeenCalledWith({
      ttlSeconds: 1800,
      maxFileBytes: 50 * MIB,
      maxTotalBytes: 1024 * MIB,
    })
  })

  it('控制台试跑下载的文件标明仅控制台可见，不误标为创建它的 Key', async () => {
    crab.files.mockResolvedValue({
      settings: { ttlSeconds: 3600, maxFileBytes: 50 * MIB, maxTotalBytes: 1024 * MIB },
      usage: { files: 2, bytes: 3072 },
      files: [
        { fileId: 'f_trial', name: '试跑导出.pdf', size: 1024, mime: 'application/pdf', expiresAt: '2026-11-20T10:00:00Z', shared: false, apiKeyId: '__console_trial__' },
        { fileId: 'f_key', name: '接口上传.pdf', size: 2048, mime: 'application/pdf', expiresAt: '2026-11-20T10:00:00Z', shared: false, apiKeyId: 'k_1' },
      ],
    })
    const wrapper = await mountPage(FilesView)
    await flushPromises()
    expect(wrapper.text()).toContain('控制台试跑（仅控制台）')
    expect(wrapper.text()).toContain('创建它的 Key')
  })

  it('支持在页面上通过控制台下载接口保存暂存区文件，404 过期时自动刷新列表', async () => {
    const blob = new Blob(['pdf-bytes'], { type: 'application/pdf' })
    crab.downloadFile.mockResolvedValueOnce(blob)
    const createUrl = vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:mock-file')
    const revokeUrl = vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {})
    const clickSpy = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})

    const wrapper = await mountPage(FilesView)
    await flushPromises()
    const downloadBtn = wrapper.get('[data-test="file-download"]')
    expect(downloadBtn.attributes('aria-label')).toBe('下载 报表.pdf')

    await downloadBtn.trigger('click')
    await flushPromises()
    expect(crab.downloadFile).toHaveBeenCalledWith('f_abc')
    expect(createUrl).toHaveBeenCalledWith(blob)
    expect(clickSpy).toHaveBeenCalledTimes(1)

    // 下载时文件恰好过期返回 404：自动刷新列表以移除过期项
    crab.files.mockClear()
    crab.downloadFile.mockRejectedValueOnce(new ApiError(404, 'NOT_FOUND', '文件不存在或已过期'))
    await downloadBtn.trigger('click')
    await flushPromises()
    expect(crab.files).toHaveBeenCalledTimes(1)

    createUrl.mockRestore()
    revokeUrl.mockRestore()
    clickSpy.mockRestore()
    wrapper.unmount()
  })
})
