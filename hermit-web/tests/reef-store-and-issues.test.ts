import { flushPromises } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { ConchDetail, ConchSummary, ConchVersion, IssueReport } from '../apps/reef-admin/src/api'
import { setRole } from '../apps/reef-admin/src/auth'
import { mountPage } from './helpers'

const reef = vi.hoisted(() => ({
  conches: vi.fn(),
  conch: vi.fn(),
  versions: vi.fn(),
  issueReports: vi.fn(),
  updateIssueReportStatus: vi.fn(),
  tideSummary: vi.fn(),
  tideFailures: vi.fn(),
  tideCompare: vi.fn(),
  tideRollbacks: vi.fn(),
}))

vi.mock('../apps/reef-admin/src/api', () => ({ api: reef }))

import ConchesView from '../apps/reef-admin/src/views/ConchesView.vue'
import ConchDetailView from '../apps/reef-admin/src/views/ConchDetailView.vue'
import IssueReportsPanel from '../apps/reef-admin/src/components/IssueReportsPanel.vue'
import VersionPanel from '../apps/reef-admin/src/components/VersionPanel.vue'

function makeSummary(overrides: Partial<ConchSummary>): ConchSummary {
  return {
    conch: 'oa_alpha',
    version: '1.0.0',
    published: true,
    title: 'OA Alpha',
    description: '内部审批与待办',
    owner: '效能团队',
    tags: ['OA'],
    capabilityCount: 3,
    publishedAt: '2026-05-20T00:00:00Z',
    disabled: false,
    disabledAt: null,
    disabledBy: null,
    disabledReason: null,
    pullCount: 5,
    pullInstanceCount: 2,
    openIssueCount: 0,
    calls7d: 100,
    failures7d: 2,
    driver: 'http',
    upstream: null,
    snapshot: null,
    tools: null,
    ...overrides,
  }
}

function makeDetail(overrides: Partial<ConchDetail> = {}): ConchDetail {
  return {
    conch: 'legacy_oa',
    version: '1.2.0',
    published: true,
    driver: 'http',
    minCrabVersion: '1.14.0',
    baseUrl: 'https://oa.example.com',
    authOrigins: [],
    title: '老 OA 审批',
    description: '查询和审批公司待办',
    owner: '效能团队',
    tags: ['OA'],
    changelog: '修复列表提取',
    credentials: {},
    config: {},
    actions: {
      list_todo: {
        name: 'list_todo',
        title: '查询待办',
        description: '查询待办列表',
        effectiveMethod: 'GET',
        inputJsonSchema: {},
        outputJsonSchema: {},
        examples: [],
        notes: null,
        related: [],
        mcp: { expose: true, readOnly: true, destructive: false },
      },
    },
    disabled: false,
    disabledAt: null,
    disabledBy: null,
    disabledReason: null,
    pullCount: 42,
    pullInstanceCount: 15,
    openIssueCount: 2,
    calls7d: 200,
    failures7d: 10,
    upstream: null,
    snapshot: null,
    tools: null,
    ...overrides,
  }
}

function makeIssue(overrides: Partial<IssueReport> = {}): IssueReport {
  return {
    id: 101,
    conch: 'legacy_oa',
    conchVersion: '1.2.0',
    action: 'list_todo',
    traceId: 'trace-issue-101',
    instanceId: '11111111-2222-3333-4444-555555555551',
    crabVersion: '1.15.0',
    reporterUserId: 2,
    reporterUsername: 'alice',
    errorCode: 'RULE_MISMATCH',
    errorMessage: 'jsonpath $.rows not found',
    stepIndex: 0,
    stepType: 'request',
    steps: [
      { index: 0, type: 'request', durationMillis: 145, method: 'GET', path: '/api/todo', status: 200, extractCount: 0 },
    ],
    userNote: 'OA 刚刚改版，返回值结构变了',
    status: 'OPEN',
    resolutionNote: null,
    fixedVersion: null,
    resolvedBy: null,
    resolvedAt: null,
    occurredAt: '2026-06-01T01:00:00Z',
    createdAt: '2026-06-01T01:02:00Z',
    canManage: true,
    ...overrides,
  }
}

beforeEach(() => {
  vi.clearAllMocks()
  setRole('USER')
  localStorage.removeItem('hermit.reef.conchesView')
})

afterEach(() => {
  document.body.innerHTML = ''
})

describe('Reef 能力商店指标与排序', () => {
  it('卡片展示拉取次数、去重客户端数与待处理故障徽标，并支持按拉取和客户端数排序', async () => {
    reef.conches.mockResolvedValue([
      makeSummary({ conch: 'alpha', title: 'Alpha', pullCount: 10, pullInstanceCount: 8, openIssueCount: 0 }),
      makeSummary({ conch: 'beta', title: 'Beta', pullCount: 50, pullInstanceCount: 4, openIssueCount: 3 }),
    ])
    const wrapper = await mountPage(ConchesView)
    await flushPromises()

    const names = () => wrapper.findAll('.conch .name .mono').map((el) => el.text())
    expect(names()).toEqual(['alpha', 'beta'])
    expect(wrapper.find('[data-test="open-issues-badge"]').text()).toContain('3 条故障待处理')
    expect(wrapper.findAll('[data-test="pull-instance-count"]').map((el) => el.text())).toEqual(['客户端 8', '客户端 4'])

    // 按最多拉取排序：beta(50) 在前
    const select = wrapper.findComponent({ name: 'ElSelect' })
    await select.vm.$emit('update:modelValue', 'pulls')
    await flushPromises()
    expect(names()).toEqual(['beta', 'alpha'])

    // 按最多客户端排序：alpha(8) 在前
    await select.vm.$emit('update:modelValue', 'clients')
    await flushPromises()
    expect(names()).toEqual(['alpha', 'beta'])
  })

  it('版本表显示每个版本的采用客户端数', async () => {
    const versions: ConchVersion[] = [
      {
        version: '1.2.0',
        status: 'PUBLISHED',
        uploadedBy: 'admin',
        uploadedAt: '2026-05-20T00:00:00Z',
        publishedBy: 'admin',
        publishedAt: '2026-05-20T00:00:00Z',
        current: true,
        warningCount: 0,
        warnings: [],
        pullCount: 12,
        pullInstanceCount: 6,
      },
    ]
    const wrapper = await mountPage(VersionPanel, { props: { conch: 'legacy_oa', versions } })
    await flushPromises()
    const headers = wrapper.findAll('.el-table__header th').map((th) => th.text())
    const col = headers.indexOf('采用客户端')
    expect(col).toBeGreaterThan(-1)
    const cells = wrapper.findAll('.el-table__body tr')[0].findAll('td').map((td) => td.text())
    expect(cells[col]).toBe('6')
  })
})

describe('Reef 规则包详情健康指标与故障报告面板', () => {
  it('概况页展示独立客户端数、近 7 天调用、成功率健康标签与待处理故障数', async () => {
    reef.versions.mockResolvedValue([
      {
        version: '1.2.0',
        status: 'PUBLISHED',
        uploadedBy: 'admin',
        uploadedAt: '2026-05-20T00:00:00Z',
        publishedBy: 'admin',
        publishedAt: '2026-05-20T00:00:00Z',
        current: true,
        warningCount: 0,
        warnings: [],
        pullCount: 42,
        pullInstanceCount: 15,
      },
    ])
    reef.conch.mockResolvedValue(makeDetail())
    reef.issueReports.mockResolvedValue({ items: [], total: 0, openCount: 2 })

    const wrapper = await mountPage(ConchDetailView, { props: { conch: 'legacy_oa' } })
    await flushPromises()

    expect(wrapper.get('[data-test="detail-pull-instances"]').text()).toContain('15')
    expect(wrapper.get('[data-test="detail-calls-7d"]').text()).toContain('200')
    expect(wrapper.get('[data-test="detail-health"]').text()).toContain('95.0%')
    expect(wrapper.get('[data-test="detail-health"]').text()).toContain('健康')
    expect(wrapper.get('[data-test="detail-open-issues"]').text()).toContain('2')
    expect(wrapper.text()).toContain('故障报告（2）')
  })

  it('故障报告面板支持一键复制给 AI 诊断并允许维护者/管理员标记已解决', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true })

    reef.issueReports.mockResolvedValue({ items: [makeIssue()], total: 1, openCount: 1 })
    reef.updateIssueReportStatus.mockResolvedValue(makeIssue({ status: 'RESOLVED', fixedVersion: '1.2.1' }))

    const wrapper = await mountPage(IssueReportsPanel, {
      attach: true,
      props: { conch: 'legacy_oa', currentVersion: '1.2.0' },
    })
    await flushPromises()

    expect(wrapper.text()).toContain('list_todo')
    expect(wrapper.text()).toContain('OA 刚刚改版')

    // 复制给 AI 诊断信息（包含规则包、错误摘要、步骤轨迹和 hermit_dev 引导，无敏感字段）
    const copyBtn = wrapper.findAll('button').find((b) => b.text().includes('复制给 AI'))!
    await copyBtn.trigger('click')
    await flushPromises()
    expect(writeText).toHaveBeenCalledTimes(1)
    const copied = writeText.mock.calls[0][0] as string
    expect(copied).toContain('legacy_oa')
    expect(copied).toContain('RULE_MISMATCH')
    expect(copied).toContain('/api/todo')
    expect(copied).toContain('hermit_dev__read_yaml')

    // 打开处理弹窗并提交已解决
    await wrapper.get('[data-test="row-manage-btn"]').trigger('click')
    await flushPromises()
    const saveBtn = document.body.querySelector('[data-test="save-issue-status"]') as HTMLElement
    expect(saveBtn).not.toBeNull()
    saveBtn.click()
    await flushPromises()

    expect(reef.updateIssueReportStatus).toHaveBeenCalledWith(101, {
      status: 'RESOLVED',
      resolutionNote: undefined,
      fixedVersion: undefined,
    })
    expect(wrapper.emitted('changed')).toBeTruthy()
    wrapper.unmount()
  })
})
