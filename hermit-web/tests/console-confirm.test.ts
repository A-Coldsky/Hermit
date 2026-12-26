import { flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { errorCodeLabels } from '../shared/format'
import { configAuditLabels } from '../apps/crab-console/src/labels'
import CapabilityToggleTable from '../apps/crab-console/src/components/CapabilityToggleTable.vue'
import CapabilityItems from '../apps/reef-admin/src/components/CapabilityItems.vue'
import DiffSummary from '../apps/reef-admin/src/components/DiffSummary.vue'
import McpToolTable from '../apps/reef-admin/src/components/McpToolTable.vue'
import { mountPage } from './helpers'

const crab = vi.hoisted(() => ({
  tasks: vi.fn(),
  approveConsoleCall: vi.fn(),
  rejectConsoleCall: vi.fn(),
}))

vi.mock('../apps/crab-console/src/api', () => ({ api: crab }))

import { pendingConches, taskCounts } from '../apps/crab-console/src/status'
import TasksView from '../apps/crab-console/src/views/TasksView.vue'

function sampleApproval(id = 'appr-12345678') {
  return {
    id,
    conch: 'finance_ops',
    title: '财务打款系统',
    version: '1.0.0',
    source: 'REEF' as const,
    driver: 'http',
    action: 'wire_transfer',
    actionTitle: '发起对公转账',
    actionManual: '执行真实资金划转，请逐项核对收款方与金额。',
    account: 'treasury',
    apiKeyName: 'agent-prod',
    channel: 'MCP',
    input: { recipient: 'Acme Corp', amount: 50000 },
    createdAt: new Date().toISOString(),
    expiresAt: new Date(Date.now() + 280_000).toISOString(),
  }
}

function emptyTasks() {
  return {
    consoleApprovals: [],
    loginInputs: [],
    localOverwrites: [],
    accountIssues: [],
    conchIssues: [],
    contentions: [],
    updates: [],
    counts: { realtime: 0, attention: 0, updates: 0, badge: 0 },
  }
}

beforeEach(() => {
  vi.clearAllMocks()
  pendingConches.value = 0
  taskCounts.value = null
  document.body.innerHTML = ''
})

afterEach(() => {
  vi.useRealTimers()
  document.body.innerHTML = ''
})

describe('高风险能力控制台强确认（mcp.console_confirm）', () => {
  it('共享错误码与审计事件文案已登记', () => {
    expect(errorCodeLabels.CONSOLE_CONFIRM_REQUIRED).toBe('需控制台确认')
    expect(configAuditLabels.CONSOLE_CONFIRM_APPROVED?.text).toBe('批准高风险调用')
    expect(configAuditLabels.CONSOLE_CONFIRM_REJECTED?.text).toBe('拒绝高风险调用')
  })

  it('Crab 待办事项展示高风险审批卡片与纯文本调用方说明（防 HTML/Markdown 注入），支持批准与拒绝', async () => {
    const approval = {
      ...sampleApproval('appr-abcd1234'),
      reason: '按审批单 #2026-88 向 Acme 支付 12 月货款 <img src=x onerror=alert(1)>',
    }
    crab.tasks
      .mockResolvedValueOnce({
        ...emptyTasks(),
        consoleApprovals: [approval],
        counts: { realtime: 1, attention: 0, updates: 0, badge: 1 },
      })
      .mockResolvedValueOnce(emptyTasks())
    crab.approveConsoleCall.mockResolvedValue({
      ok: true,
      id: approval.id,
      conch: 'finance_ops',
      action: 'wire_transfer',
      expiresAt: new Date(Date.now() + 300_000).toISOString(),
    })

    const wrapper = await mountPage(TasksView, { path: '/tasks' })
    await flushPromises()

    const card = wrapper.get('[data-test="task-console-approval"]')
    expect(card.text()).toContain('发起对公转账')
    expect(card.text()).toContain('控制台强确认')
    expect(card.text()).toContain('treasury')
    expect(card.text()).toContain('agent-prod')
    const reasonBox = card.get('[data-test="approval-reason"]')
    expect(reasonBox.text()).toContain('调用方说明')
    expect(reasonBox.text()).toContain('AI 提供 · 仅供参考，请以实际参数为准')
    expect(reasonBox.text()).toContain('按审批单 #2026-88 向 Acme 支付 12 月货款')
    expect(reasonBox.text()).toContain('<img src=x onerror=alert(1)>')
    expect(reasonBox.find('img').exists()).toBe(false)
    expect(card.get('[data-test="approval-input"]').text()).toContain('Acme Corp')
    expect(card.get('[data-test="approval-input"]').text()).toContain('50000')
    expect(pendingConches.value).toBe(1)

    await card.get('[data-test="task-approval-approve"]').trigger('click')
    await flushPromises()

    expect(crab.approveConsoleCall).toHaveBeenCalledWith('appr-abcd1234')
    expect(wrapper.find('[data-test="task-console-approval"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="tasks-empty"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="tasks-filter-bar"]').exists()).toBe(false)
    expect(pendingConches.value).toBe(0)
    wrapper.unmount()
  })

  it('审批到期即禁用两个操作，其他审批单仍可处理', async () => {
    vi.useFakeTimers({ toFake: ['Date', 'setTimeout', 'clearTimeout', 'setInterval', 'clearInterval'] })
    const first = { ...sampleApproval('short'), expiresAt: new Date(Date.now() + 1500).toISOString() }
    crab.tasks.mockResolvedValue({
      ...emptyTasks(),
      consoleApprovals: [first, sampleApproval('valid')],
      counts: { realtime: 2, attention: 0, updates: 0, badge: 2 },
    })
    const wrapper = await mountPage(TasksView, { path: '/tasks' })
    await flushPromises()
    const [short, valid] = wrapper.findAll('[data-test="task-console-approval"]')
    await vi.advanceTimersByTimeAsync(1000)
    expect(short.text()).not.toContain('已过期')
    await vi.advanceTimersByTimeAsync(500)
    expect(short.text()).toContain('已过期')
    for (const op of ['approve', 'reject']) {
      const selector = `[data-test="task-approval-${op}"]`
      expect(short.get(selector).attributes('disabled')).toBeDefined()
      expect(valid.get(selector).attributes('disabled')).toBeUndefined()
      await short.get(selector).trigger('click')
    }
    expect(crab.approveConsoleCall).not.toHaveBeenCalled()
    expect(crab.rejectConsoleCall).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('定时器尚未执行时也会在点击时复核审批有效期', async () => {
    vi.useFakeTimers({ toFake: ['Date'] })
    crab.tasks.mockResolvedValue({
      ...emptyTasks(),
      consoleApprovals: [sampleApproval()],
      counts: { realtime: 1, attention: 0, updates: 0, badge: 1 },
    })
    const wrapper = await mountPage(TasksView, { path: '/tasks' })
    await flushPromises()
    vi.setSystemTime(Date.now() + 300_000)
    await wrapper.get('[data-test="task-approval-reject"]').trigger('click')
    await wrapper.get('[data-test="task-approval-approve"]').trigger('click')
    expect(crab.approveConsoleCall).not.toHaveBeenCalled()
    expect(crab.rejectConsoleCall).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('未传 reason 时审批卡片不渲染调用方说明区块，且点击拒绝会调用 rejectConsoleCall', async () => {
    const approval = sampleApproval('appr-reject99')
    crab.tasks
      .mockResolvedValueOnce({
        ...emptyTasks(),
        consoleApprovals: [approval],
        counts: { realtime: 1, attention: 0, updates: 0, badge: 1 },
      })
      .mockResolvedValueOnce(emptyTasks())
    crab.rejectConsoleCall.mockResolvedValue({
      ok: true,
      id: approval.id,
      conch: 'finance_ops',
      action: 'wire_transfer',
    })

    const wrapper = await mountPage(TasksView, { path: '/tasks' })
    await flushPromises()

    expect(wrapper.find('[data-test="approval-reason"]').exists()).toBe(false)
    await wrapper.get('[data-test="task-approval-reject"]').trigger('click')
    await flushPromises()

    expect(crab.rejectConsoleCall).toHaveBeenCalledWith('appr-reject99')
    expect(wrapper.find('[data-test="tasks-empty"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('Crab 待办事项支持分类分段筛选、?tab=realtime 直达、关键词搜索与清除筛选', async () => {
    const approval = {
      ...sampleApproval('appr-filter01'),
      reason: '紧急结清 12 月供应商货款',
    }
    crab.tasks.mockResolvedValue({
      ...emptyTasks(),
      consoleApprovals: [approval],
      accountIssues: [
        {
          conch: 'crm_oa',
          title: '客户系统',
          source: 'REEF' as const,
          driver: 'http',
          isAuthenticator: false,
          accountCount: 1,
          loginPaused: true,
          reasons: ['LOGIN_PAUSED'],
          targetTab: 'accounts' as const,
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
          newRequiredCredentials: [],
        },
      ],
      counts: { realtime: 1, attention: 1, updates: 1, badge: 2 },
    })

    // 1. 携带 ?tab=realtime 直达时仅展示实时等待分区
    const wrapper = await mountPage(TasksView, { path: '/tasks?tab=realtime' })
    await flushPromises()

    expect(wrapper.find('[data-test="tasks-filter-bar"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="section-realtime"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="section-attention"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="section-updates"]').exists()).toBe(false)

    // 2. 切换分段至「全部」，三个分区同时出现
    await wrapper.get('[data-test="tasks-filter-tabs"] button[data-value="all"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-test="section-realtime"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="section-attention"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="section-updates"]').exists()).toBe(true)

    // 3. 按调用方说明关键词搜索，精准命中审批卡片
    const searchInput = wrapper.get('input[data-test="tasks-search"]')
    await searchInput.setValue('供应商货款')
    await flushPromises()
    expect(wrapper.find('[data-test="section-realtime"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="section-attention"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="section-updates"]').exists()).toBe(false)

    // 4. 无匹配关键词展示搜索空态，点击「清除筛选」恢复全部
    await searchInput.setValue('不存在的关键词xyz')
    await flushPromises()
    expect(wrapper.find('[data-test="tasks-filter-empty"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="section-realtime"]').exists()).toBe(false)

    await wrapper.get('[data-test="tasks-clear-filter"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-test="tasks-filter-empty"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="section-realtime"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="section-attention"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="section-updates"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('Crab 能力列表表格对 consoleConfirm 能力额外展示「控制台确认」标签', async () => {
    const wrapper = await mountPage(CapabilityToggleTable, {
      props: {
        conch: 'finance_ops',
        busyAction: null,
        busyGroup: null,
        capabilities: [
          {
            action: 'wire_transfer',
            title: '对公转账',
            description: '划转资金',
            method: 'POST',
            readOnly: false,
            kind: 'sensitive',
            destructive: true,
            consoleConfirm: true,
            disabled: false,
          },
          {
            action: 'delete_draft',
            title: '删除草稿',
            description: '删除草稿',
            method: 'POST',
            readOnly: false,
            kind: 'sensitive',
            destructive: true,
            consoleConfirm: false,
            disabled: false,
          },
        ],
      },
    })
    await flushPromises()

    const badges = wrapper.findAll('[data-test="cap-console-confirm"]')
    expect(badges).toHaveLength(1)
    expect(badges[0].text()).toBe('控制台确认')
    wrapper.unmount()
  })

  it('Reef 能力详情、MCP 工具表与版本 Diff 清晰展示控制台强确认及其移除告警', async () => {
    const caps = await mountPage(CapabilityItems, {
      props: {
        open: [],
        items: [
          {
            name: 'wire_transfer',
            title: '发起转账',
            description: '划转资金',
            effectiveMethod: 'POST',
            inputJsonSchema: {},
            outputJsonSchema: {},
            examples: [],
            notes: null,
            related: [],
            mcp: { expose: true, readOnly: false, destructive: true, consoleConfirm: true },
          },
        ],
      },
    })
    expect(caps.get('[data-test="reef-cap-console-confirm"]').text()).toBe('控制台确认')
    caps.unmount()

    const tools = await mountPage(McpToolTable, {
      props: {
        tools: [
          {
            name: 'wire_funds',
            upstreamName: 'wireFunds',
            readOnly: false,
            destructive: true,
            consoleConfirm: true,
            upstreamAnnotations: {},
            schemaSha256: 'a'.repeat(64),
          },
        ],
      },
    })
    await flushPromises()
    expect(tools.get('[data-test="mcp-tool-console-confirm"]').text()).toBe('控制台确认')
    tools.unmount()

    const diffRemoved = await mountPage(DiffSummary, {
      props: {
        diff: {
          changedActions: [
            {
              name: 'wire_transfer',
              input: false,
              output: false,
              steps: false,
              method: false,
              mcp: true,
              previousConsoleConfirm: true,
              consoleConfirm: false,
            },
          ],
          toolChanges: [
            {
              name: 'grant_admin',
              kind: 'changed',
              previousUpstreamName: 'grantAdmin',
              upstreamName: 'grantAdmin',
              previousSchemaSha256: 'a'.repeat(64),
              schemaSha256: 'a'.repeat(64),
              previousDescription: 'd',
              description: 'd',
              previousReadOnly: false,
              readOnly: false,
              previousDestructive: true,
              destructive: true,
              previousConsoleConfirm: false,
              consoleConfirm: true,
            },
          ],
        },
      },
    })
    expect(diffRemoved.get('[data-test="diff-console-confirm-removed"]').text()).toContain('wire_transfer')
    expect(diffRemoved.get('[data-test="diff-action-console-confirm-removed"]').text()).toBe('移除控制台确认')
    expect(diffRemoved.get('[data-test="diff-tool-console-confirm-added"]').text()).toContain('控制台强确认')
    diffRemoved.unmount()
  })
})
