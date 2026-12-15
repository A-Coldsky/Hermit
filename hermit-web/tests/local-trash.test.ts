import { flushPromises } from '@vue/test-utils'
import { ElMessage, ElMessageBox } from 'element-plus'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiError } from '../shared/http'
import { mountPage } from './helpers'

const crab = vi.hoisted(() => ({
  authenticators: vi.fn(async () => ({ authenticators: [] })),
  conches: vi.fn(),
  localConches: vi.fn(),
  pendingLocalOverwrites: vi.fn(),
  localOverrideGrants: vi.fn(),
  localConchHistory: vi.fn(),
  localConchTrash: vi.fn(),
  restoreLocalConchTrash: vi.fn(),
  exportLocalConchTrash: vi.fn(),
  purgeLocalConchTrash: vi.fn(),
  emptyLocalConchTrash: vi.fn(),
}))

vi.mock('../apps/crab-console/src/api', () => ({ api: crab }))
vi.mock('../apps/crab-console/src/status', () => ({ refreshPending: vi.fn() }))

import ConchesView from '../apps/crab-console/src/views/ConchesView.vue'

const baseSha = 'c'.repeat(64)

function trashItem(over: Record<string, unknown> = {}) {
  const future = new Date(Date.now() + 2 * 24 * 60 * 60 * 1000).toISOString()
  return {
    id: '20261215060000001-my_oa',
    conch: 'my_oa',
    version: '1.0.0',
    title: '内部 OA',
    driver: 'http',
    broken: false,
    hasIcon: true,
    sha256: 'a'.repeat(64),
    deletedAt: '2026-12-15T06:00:00Z',
    expiresAt: future,
    deletedBy: 'console',
    localConflict: false,
    localBroken: false,
    currentLocalVersion: null,
    sameAsCurrentLocal: false,
    officialExists: false,
    officialVersion: null,
    ...over,
  }
}

beforeEach(() => {
  vi.clearAllMocks()
  vi.spyOn(ElMessage, 'success').mockImplementation(() => ({ close: () => {} }) as never)
  vi.spyOn(ElMessage, 'warning').mockImplementation(() => ({ close: () => {} }) as never)
  vi.spyOn(ElMessage, 'error').mockImplementation(() => ({ close: () => {} }) as never)
  vi.spyOn(ElMessage, 'info').mockImplementation(() => ({ close: () => {} }) as never)
  crab.conches.mockResolvedValue({ conches: [] })
  crab.authenticators.mockResolvedValue({ authenticators: [] })
  crab.localConches.mockResolvedValue({ conches: [] })
  crab.pendingLocalOverwrites.mockResolvedValue({ pending: [] })
  crab.localOverrideGrants.mockResolvedValue({ grants: [] })
  crab.localConchHistory.mockResolvedValue({ history: [] })
  crab.localConchTrash.mockResolvedValue({ items: [], retentionDays: 3 })
})

describe('本地规则包回收站', () => {
  it('展示回收站计数、冲突与同名正式包提醒，无冲突时一键恢复并提示并存', async () => {
    const cleanItem = trashItem({
      id: '20261215060000001-corp_oa',
      conch: 'corp_oa',
      title: '企业 OA',
      version: '1.0.0',
      officialExists: true,
      officialVersion: '2.1.0',
    })
    crab.localConchTrash.mockResolvedValue({ items: [cleanItem], retentionDays: 3 })

    const wrapper = await mountPage(ConchesView)
    await flushPromises()

    expect(wrapper.get('[data-test="open-trash-btn"]').text()).toContain('回收站')
    expect(wrapper.get('[data-test="trash-count"]').text()).toContain('1')

    await wrapper.get('[data-test="open-trash-btn"]').trigger('click')
    await flushPromises()

    const drawerText = wrapper.get('[data-test="trash-list"]').text()
    expect(drawerText).toContain('企业 OA')
    expect(drawerText).toContain('含自定义图标')
    expect(drawerText).toContain('本机已有同名正式包（v2.1.0）')

    crab.restoreLocalConchTrash.mockResolvedValueOnce({
      conch: 'corp_oa',
      version: '1.0.0',
      replaced: false,
      previousVersion: null,
      backupId: null,
      warnings: [],
      sameSite: [],
      sameAuth: [],
      trashId: cleanItem.id,
      iconRestored: true,
      coexistsWithOfficial: true,
      officialVersion: '2.1.0',
      activeSource: 'OFFICIAL',
    })
    crab.localConchTrash.mockResolvedValueOnce({ items: [], retentionDays: 3 })

    await wrapper.get(`[data-test="trash-restore-${cleanItem.id}"]`).trigger('click')
    await flushPromises()

    expect(crab.restoreLocalConchTrash).toHaveBeenCalledWith(cleanItem.id, {
      confirm: false,
      expectedBaseSha: undefined,
    })
    expect(ElMessage.success).toHaveBeenCalledWith(expect.stringContaining('本机已有同名正式包'))
    wrapper.unmount()
  })

  it('恢复遇同名本地包冲突时弹出保留哪一个选择框，支持保留当前或恢复旧版（当前移入回收站）', async () => {
    const clashItem = trashItem({
      id: '20261215060000002-clash_oa',
      conch: 'clash_oa',
      title: '旧版报销',
      version: '1.0.0',
      localConflict: true,
      currentLocalVersion: '2.0.0',
      officialExists: true,
      officialVersion: '3.0.0',
    })
    crab.localConchTrash.mockResolvedValue({ items: [clashItem], retentionDays: 3 })

    const wrapper = await mountPage(ConchesView)
    await flushPromises()
    await wrapper.get('[data-test="open-trash-btn"]').trigger('click')
    await flushPromises()

    expect(wrapper.get('[data-test="trash-local-conflict"]').text()).toContain('v2.0.0')
    expect(wrapper.get(`[data-test="trash-restore-${clashItem.id}"]`).text()).toContain('选择恢复')

    const conflictErr = new ApiError(
      409,
      'CONFLICT',
      '本机已存在同名本地规则包 clash_oa（当前 v2.0.0）',
      {
        trashId: clashItem.id,
        conch: 'clash_oa',
        confirm: true,
        baseSha,
        currentVersion: '2.0.0',
        currentTitle: '新版报销',
        restoreVersion: '1.0.0',
        restoreTitle: '旧版报销',
        localBroken: false,
        sameContent: false,
        officialExists: true,
        officialVersion: '3.0.0',
        addedDestinations: ['https://wider.example:443'],
        undetermined: false,
        widened: true,
        willClearSessions: true,
        authChanged: false,
        boundIdentity: true,
        willUnbindAuth: true,
        boundOfficialAuth: false,
        upstreamHostChanged: false,
        trashHasIcon: true,
        currentHasIcon: false,
      },
    )

    crab.restoreLocalConchTrash
      .mockRejectedValueOnce(conflictErr)
      .mockRejectedValueOnce(conflictErr)
      .mockResolvedValueOnce({
        conch: 'clash_oa',
        version: '1.0.0',
        replaced: true,
        previousVersion: '2.0.0',
        backupId: null,
        warnings: [],
        sameSite: [],
        sameAuth: [],
        trashId: clashItem.id,
        iconRestored: true,
        replacedTrashId: '20261215060500001-clash_oa',
        replacedExpiresAt: new Date(Date.now() + 3 * 24 * 60 * 60 * 1000).toISOString(),
        coexistsWithOfficial: true,
        officialVersion: '3.0.0',
        activeSource: 'OFFICIAL',
      })

    // 第一次点击 -> 弹窗后点「保留当前版本」，不触发二次恢复
    await wrapper.get(`[data-test="trash-restore-${clashItem.id}"]`).trigger('click')
    await flushPromises()

    expect(wrapper.get('[data-test="trash-conflict-versions"]').text()).toContain('v2.0.0')
    expect(wrapper.get('[data-test="trash-conflict-versions"]').text()).toContain('新版报销')
    expect(wrapper.get('[data-test="trash-conflict-versions"]').text()).toContain('v1.0.0')
    expect(wrapper.get('[data-test="trash-conflict-versions"]').text()).toContain('旧版报销')
    expect(wrapper.get('[data-test="trash-conflict-effects"]').text()).toContain('清空登录会话')
    expect(wrapper.get('[data-test="trash-conflict-effects"]').text()).toContain('移出共享身份')
    expect(wrapper.get('[data-test="trash-conflict-effects"]').text()).toContain('解除不兼容的授权器绑定')
    expect(wrapper.get('[data-test="trash-conflict-official"]').text()).toContain('v3.0.0')

    await wrapper.get('[data-test="trash-conflict-keep-current"]').trigger('click')
    await flushPromises()
    expect(crab.restoreLocalConchTrash).toHaveBeenCalledTimes(1)

    // 再次点击 -> 点「恢复回收站版本（当前移入回收站）」
    await wrapper.get(`[data-test="trash-restore-${clashItem.id}"]`).trigger('click')
    await flushPromises()

    crab.localConchTrash.mockResolvedValueOnce({
      items: [trashItem({ id: '20261215060500001-clash_oa', conch: 'clash_oa', version: '2.0.0', localConflict: true, currentLocalVersion: '1.0.0' })],
      retentionDays: 3,
    })
    await wrapper.get('[data-test="trash-conflict-confirm"]').trigger('click')
    await flushPromises()

    expect(crab.restoreLocalConchTrash).toHaveBeenNthCalledWith(3, clashItem.id, {
      confirm: true,
      expectedBaseSha: baseSha,
    })
    expect(ElMessage.success).toHaveBeenCalledWith(expect.stringContaining('原本地版本已移入回收站'))
    wrapper.unmount()
  })

  it('支持单条彻底删除与一键清空回收站', async () => {
    const a = trashItem({ id: '20261215060000001-a_oa', conch: 'a_oa' })
    const b = trashItem({ id: '20261215060000002-b_oa', conch: 'b_oa' })
    crab.localConchTrash.mockResolvedValue({ items: [a, b], retentionDays: 3 })
    vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as never)
    crab.purgeLocalConchTrash.mockResolvedValue({ id: a.id, purged: true })
    crab.emptyLocalConchTrash.mockResolvedValue({ purgedCount: 1 })

    const wrapper = await mountPage(ConchesView)
    await flushPromises()
    await wrapper.get('[data-test="open-trash-btn"]').trigger('click')
    await flushPromises()

    crab.localConchTrash.mockResolvedValueOnce({ items: [b], retentionDays: 3 })
    await wrapper.get(`[data-test="trash-purge-${a.id}"]`).trigger('click')
    await flushPromises()
    expect(crab.purgeLocalConchTrash).toHaveBeenCalledWith(a.id)

    await wrapper.get('[data-test="empty-trash-btn"]').trigger('click')
    await flushPromises()
    expect(crab.emptyLocalConchTrash).toHaveBeenCalledTimes(1)
    expect(wrapper.get('[data-test="trash-empty"]').text()).toContain('回收站是空的')
    wrapper.unmount()
  })
})
