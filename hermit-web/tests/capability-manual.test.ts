import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountPage } from './helpers'

const crab = vi.hoisted(() => ({
  setCapability: vi.fn(),
  setGroup: vi.fn(),
}))

vi.mock('../apps/crab-console/src/api', () => ({ api: crab }))

import CapabilityToggles from '../apps/crab-console/src/components/CapabilityToggles.vue'
import CapabilityList from '../apps/reef-admin/src/components/CapabilityList.vue'
import McpToolTable from '../apps/reef-admin/src/components/McpToolTable.vue'

beforeEach(() => {
  vi.clearAllMocks()
  document.body.innerHTML = ''
})

describe('能力级人工使用说明（manual）展示与无降级边界', () => {
  it('Crab 控制台：写了 manual 的能力可点击打开抽屉并渲染 Markdown，存量未写 manual 的能力不能打开且不降级', async () => {
    const wrapper = await mountPage(CapabilityToggles, {
      props: {
        conch: 'oa',
        capabilities: [
          {
            action: 'submit_leave',
            title: '提交请假申请',
            description: '这是给 MCP 用的技术描述',
            manual: '帮你发起正式请假单。\n\n- **操作影响**：会进入直属主管审批队列。\n- <script>alert(1)</script>',
            method: 'POST',
            readOnly: false,
            kind: 'sensitive',
            destructive: true,
            disabled: false,
          },
          {
            action: 'legacy_ping',
            title: '存量心跳查询',
            description: '存量能力描述，绝不能当成 manual 展示',
            manual: null,
            method: 'GET',
            readOnly: true,
            kind: 'read',
            destructive: false,
            disabled: false,
          },
        ],
      },
    })
    await flushPromises()

    // 有 manual 的能力有「使用说明」按钮；存量未写的没有按钮
    const manualBtn = wrapper.find('[data-test="cap-manual-submit_leave"]')
    expect(manualBtn.exists()).toBe(true)
    expect(manualBtn.text()).toBe('使用说明')
    expect(wrapper.find('[data-test="cap-manual-legacy_ping"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('敏感')

    // 点击存量行不会打开抽屉，也不降级展示 description
    const rows = wrapper.findAll('.el-table__row')
    expect(rows).toHaveLength(2)
    await rows[1].trigger('click')
    await flushPromises()
    expect(document.body.querySelector('[data-test="cap-manual-body"]')).toBeNull()
    expect(document.body.textContent).not.toContain('存量能力描述，绝不能当成 manual 展示')

    // 点击有 manual 的按钮打开抽屉，渲染安全 Markdown 且标明仅人工阅读
    await wrapper.get('[data-test="cap-manual-submit_leave"]').trigger('click')
    await flushPromises()

    const title = document.body.querySelector('[data-test="cap-manual-title"]')
    const badge = document.body.querySelector('[data-test="cap-manual-human-only"]')
    const body = document.body.querySelector('[data-test="cap-manual-body"]')
    expect(title?.textContent).toContain('提交请假申请')
    expect(badge?.textContent).toContain('仅人工阅读')
    expect(body?.textContent).toContain('帮你发起正式请假单')
    expect(body?.textContent).toContain('操作影响')
    expect(body?.querySelector('script')).toBeNull()
    expect(body?.textContent).not.toContain('这是给 MCP 用的技术描述')

    wrapper.unmount()
  })

  it('Reef 管理台 HTTP 能力：使用说明仅通过抽屉打开，展开单个能力时不内联展示，无 manual 时不显示入口', async () => {
    const wrapper = await mountPage(CapabilityList, {
      props: {
        actions: {
          with_doc: {
            name: 'with_doc',
            title: '查询报销',
            description: 'HTTP 技术描述',
            manual: '帮你查自己提交过的报销单进度，**只读不改数据**。',
            effectiveMethod: 'GET',
            inputJsonSchema: { type: 'object', properties: {} },
            outputJsonSchema: { type: 'object', properties: {} },
            examples: [],
            notes: null,
            related: [],
            mcp: { expose: true, readOnly: true, destructive: false },
          },
          legacy_cap: {
            name: 'legacy_cap',
            title: '旧能力',
            description: '旧能力技术描述',
            manual: null,
            effectiveMethod: 'GET',
            inputJsonSchema: { type: 'object', properties: {} },
            outputJsonSchema: { type: 'object', properties: {} },
            examples: [],
            notes: null,
            related: [],
            mcp: { expose: true, readOnly: true, destructive: false },
          },
        },
      },
    })
    await flushPromises()

    const reefBtn = wrapper.find('[data-test="reef-cap-manual-with_doc"]')
    expect(reefBtn.exists()).toBe(true)
    expect(reefBtn.text()).toBe('使用说明')
    expect(wrapper.find('[data-test="reef-cap-manual-legacy_cap"]').exists()).toBe(false)

    // 展开两个折叠项：不在能力卡片内联展示 manual，保持技术详情清爽
    const headers = wrapper.findAll('.el-collapse-item__header')
    await headers[0].trigger('click')
    await headers[1].trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-test="reef-cap-manual-box-with_doc"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="reef-cap-manual-box-legacy_cap"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('帮你查自己提交过的报销单进度')

    // 点开「使用说明」按钮，仅通过抽屉展示
    await reefBtn.trigger('click')
    await flushPromises()
    expect(document.body.querySelector('[data-test="cap-manual-body"]')?.textContent)
      .toContain('帮你查自己提交过的报销单进度')

    wrapper.unmount()
  })

  it('Reef 管理台 MCP 工具表：有 manual 可点击打开抽屉，无 manual 显示占位且不可打开', async () => {
    const wrapper = await mountPage(McpToolTable, {
      props: {
        tools: [
          {
            name: 'search_kb',
            upstreamName: 'search',
            readOnly: true,
            destructive: false,
            upstreamAnnotations: { readOnlyHint: true },
            schemaSha256: 'abcdef0123456789',
          },
          {
            name: 'legacy_tool',
            upstreamName: 'legacy',
            readOnly: false,
            destructive: true,
            upstreamAnnotations: {},
            schemaSha256: '1234567890abcdef',
          },
        ],
        actions: {
          search_kb: {
            name: 'search_kb',
            title: '搜索知识库',
            description: 'MCP 描述',
            manual: '按关键词搜索内部百科和规章制度，纯查询。',
            effectiveMethod: 'POST',
            inputJsonSchema: {},
            outputJsonSchema: {},
            examples: [],
            notes: null,
            related: [],
            mcp: { expose: true, readOnly: true, destructive: false },
          },
          legacy_tool: {
            name: 'legacy_tool',
            title: '旧工具',
            description: '旧 MCP 描述',
            manual: null,
            effectiveMethod: 'POST',
            inputJsonSchema: {},
            outputJsonSchema: {},
            examples: [],
            notes: null,
            related: [],
            mcp: { expose: true, readOnly: false, destructive: true },
          },
        },
      },
    })
    await flushPromises()

    const mcpBtn = wrapper.find('[data-test="mcp-tool-manual-search_kb"]')
    expect(mcpBtn.exists()).toBe(true)
    expect(mcpBtn.text()).toBe('使用说明')
    expect(wrapper.find('[data-test="mcp-tool-manual-legacy_tool"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="mcp-tool-manual-empty-legacy_tool"]').text()).toBe('—')

    // 点击无 manual 的行不会打开抽屉
    const rows = wrapper.findAll('.el-table__row')
    await rows[1].trigger('click')
    await flushPromises()
    expect(document.body.querySelector('[data-test="cap-manual-body"]')).toBeNull()

    // 点击有 manual 的按钮打开抽屉
    await wrapper.get('[data-test="mcp-tool-manual-search_kb"]').trigger('click')
    await flushPromises()
    expect(document.body.querySelector('[data-test="cap-manual-title"]')?.textContent).toContain('搜索知识库')
    expect(document.body.querySelector('[data-test="cap-manual-body"]')?.textContent)
      .toContain('按关键词搜索内部百科和规章制度')

    wrapper.unmount()
  })
})
