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
  document.body.innerHTML = ''
})

describe('高风险能力控制台强确认（mcp.console_confirm）', () => {
  it('共享错误码与审计事件文案已登记', () => {
    expect(errorCodeLabels.CONSOLE_CONFIRM_REQUIRED).toBe('需控制台确认')
    expect(configAuditLabels.CONSOLE_CONFIRM_APPROVED?.text).toBe('批准高风险调用')
    expect(configAuditLabels.CONSOLE_CONFIRM_REJECTED?.text).toBe('拒绝高风险调用')
  })

  it('Crab 待办事项展示高风险审批卡片，支持核对脱敏参数后批准与拒绝', async () => {
    const approval = sampleApproval('appr-abcd1234')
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
    expect(card.get('[data-test="approval-input"]').text()).toContain('Acme Corp')
    expect(card.get('[data-test="approval-input"]').text()).toContain('50000')
    expect(pendingConches.value).toBe(1)

    await card.get('[data-test="task-approval-approve"]').trigger('click')
    await flushPromises()

    expect(crab.approveConsoleCall).toHaveBeenCalledWith('appr-abcd1234')
    expect(wrapper.find('[data-test="task-console-approval"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="tasks-empty"]').exists()).toBe(true)
    expect(pendingConches.value).toBe(0)
    wrapper.unmount()
  })

  it('Crab 待办事项点击拒绝会调用 rejectConsoleCall 并刷新队列', async () => {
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

    await wrapper.get('[data-test="task-approval-reject"]').trigger('click')
    await flushPromises()

    expect(crab.rejectConsoleCall).toHaveBeenCalledWith('appr-reject99')
    expect(wrapper.find('[data-test="tasks-empty"]').exists()).toBe(true)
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
