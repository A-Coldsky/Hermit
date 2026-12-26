import { flushPromises, mount } from '@vue/test-utils'
import { describe, expect, it } from 'vitest'
import AppLayout from '../shared/components/AppLayout.vue'
import appLayoutRaw from '../shared/components/AppLayout.vue?raw'
import HmEmptyState from '../shared/components/HmEmptyState.vue'
import HmSegmented from '../shared/components/HmSegmented.vue'
import HmSkeleton from '../shared/components/HmSkeleton.vue'
import HmStatusDot from '../shared/components/HmStatusDot.vue'
import * as Icons from '../shared/icons'
import { mountPage } from './helpers'

describe('Phase 1 基础组件与线性图标集', () => {
  it('HmSegmented 支持点击切换、禁用项跳过以及方向键/Home/End 导航', async () => {
    const wrapper = mount(HmSegmented, {
      props: {
        modelValue: 'all',
        ariaLabel: '规则包筛选',
        options: [
          { value: 'all', label: '全部', count: 12 },
          { value: 'http', label: 'HTTP', dot: 'brand', count: 8 },
          { value: 'disabled', label: '已禁用', disabled: true },
          { value: 'mcp', label: 'MCP', count: 4 },
        ],
      },
    })

    const tabs = wrapper.findAll('[role="tab"]')
    expect(tabs).toHaveLength(4)
    expect(tabs[0].attributes('aria-selected')).toBe('true')
    expect(tabs[0].find('.hm-seg-count').text()).toBe('12')
    expect(tabs[1].find('.hm-seg-dot.dot-brand').exists()).toBe(true)

    // 点击可用项
    await tabs[1].trigger('click')
    expect(wrapper.emitted('update:modelValue')?.[0]).toEqual(['http'])
    expect(wrapper.emitted('change')?.[0]).toEqual(['http'])

    // 点击禁用项不触发
    await tabs[2].trigger('click')
    expect(wrapper.emitted('update:modelValue')).toHaveLength(1)

    // 键盘右箭头跳过禁用项直达 mcp
    await wrapper.setProps({ modelValue: 'http' })
    await tabs[1].trigger('keydown', { key: 'ArrowRight' })
    expect(wrapper.emitted('update:modelValue')?.[1]).toEqual(['mcp'])

    // End / Home 键导航
    await tabs[1].trigger('keydown', { key: 'Home' })
    expect(wrapper.emitted('update:modelValue')?.[2]).toEqual(['all'])
    await tabs[0].trigger('keydown', { key: 'End' })
    expect(wrapper.emitted('update:modelValue')?.[3]).toEqual(['mcp'])
  })

  it('HmEmptyState 的四个品牌场景均渲染内联 SVG 并支持插槽操作区', () => {
    const scenes = ['calm', 'shell', 'search', 'offline'] as const
    for (const scene of scenes) {
      const wrapper = mount(HmEmptyState, {
        props: {
          scene,
          title: `场景-${scene}`,
          description: '补充说明文案',
        },
        slots: {
          default: '<button class="cta">立即前往</button>',
        },
      })
      expect(wrapper.attributes('data-scene')).toBe(scene)
      expect(wrapper.find('svg').exists()).toBe(true)
      expect(wrapper.find('.hm-empty-title').text()).toBe(`场景-${scene}`)
      expect(wrapper.find('.hm-empty-desc').text()).toBe('补充说明文案')
      expect(wrapper.find('.cta').exists()).toBe(true)
    }

    const searchEmpty = mount(HmEmptyState, { props: { scene: 'search', title: '无匹配' } })
    expect(searchEmpty.find('.magnifier').exists()).toBe(true)
    expect(searchEmpty.find('.crab-body').exists()).toBe(true)

    const offlineEmpty = mount(HmEmptyState, { props: { scene: 'offline', title: '离线' } })
    expect(offlineEmpty.find('.hm-duet.status-disconnected').exists()).toBe(true)
  })

  it('HmSkeleton 支持 cards、list 与 table 三种形态并标记 aria-busy', () => {
    const cards = mount(HmSkeleton, { props: { variant: 'cards', count: 3, columns: 3 } })
    expect(cards.attributes('aria-busy')).toBe('true')
    expect(cards.findAll('.sk-card')).toHaveLength(3)

    const list = mount(HmSkeleton, { props: { variant: 'list', count: 4 } })
    expect(list.findAll('.sk-list-item')).toHaveLength(4)

    const table = mount(HmSkeleton, { props: { variant: 'table', count: 5, columns: 4 } })
    expect(table.findAll('.sk-th')).toHaveLength(4)
    expect(table.findAll('.sk-table-row')).toHaveLength(5)
  })

  it('HmStatusDot 正确应用语义色调、胶囊与脉冲类', () => {
    const pill = mount(HmStatusDot, {
      props: { tone: 'ok', label: '已连接', pill: true, pulse: true },
    })
    expect(pill.classes()).toContain('tone-ok')
    expect(pill.classes()).toContain('pill')
    expect(pill.classes()).toContain('pulse')
    expect(pill.text()).toBe('已连接')

    const slotted = mount(HmStatusDot, {
      props: { tone: 'warn' },
      slots: { default: '待检查' },
    })
    expect(slotted.classes()).toContain('tone-warn')
    expect(slotted.text()).toBe('待检查')
  })

  it('线性图标集全部渲染统一 24×24 光学网格与 1.75px 描边', () => {
    const entries = Object.entries(Icons)
    expect(entries.length).toBeGreaterThanOrEqual(26)
    for (const [name, IconComp] of entries) {
      const wrapper = mount(IconComp as never)
      const svg = wrapper.find('svg')
      expect(svg.exists(), name).toBe(true)
      expect(svg.attributes('viewBox'), name).toBe('0 0 24 24')
      expect(svg.attributes('stroke-width'), name).toBe('1.75')
      expect(svg.attributes('aria-hidden'), name).toBe('true')
    }
  })

  it('快速跳转只搜索已授权菜单，支持快捷键、键盘选择和输入法组合态', async () => {
    const layout = await mountPage(AppLayout, { attach: true, props: {
      product: 'Reef', mark: 'reef', subtitle: 'Hermit 管理端',
      items: [
        { label: '概览', to: '/', icon: Icons.IconTide },
        { label: '规则包目录', to: '/conches', icon: Icons.IconConches },
        { label: '规则提交', to: '/submissions', icon: Icons.IconTasks },
      ],
    } })
    try {
      const dialog = layout.get('dialog').element as HTMLDialogElement
      dialog.showModal = () => { dialog.open = true }
      dialog.close = () => { dialog.open = false; dialog.dispatchEvent(new Event('close')) }
      expect(layout.find('[role="option"]').exists()).toBe(false)
      window.dispatchEvent(new KeyboardEvent('keydown', { key: 'k', ctrlKey: true, cancelable: true }))
      await flushPromises()
      const input = layout.get('dialog input')
      expect(document.activeElement).toBe(input.element)
      await input.setValue('用户管理')
      expect(layout.get('dialog').text()).toContain('没有匹配')
      await input.setValue('规则')
      expect(layout.findAll('[role="option"]')).toHaveLength(2)
      await input.trigger('keydown', { key: 'ArrowDown' })
      await input.trigger('keydown', { key: 'Enter', isComposing: true })
      expect(dialog.open).toBe(true)
      await input.trigger('keydown', { key: 'Enter' })
      await flushPromises()
      expect(layout.router.currentRoute.value.path).toBe('/submissions')
      expect(layout.find('[role="option"]').exists()).toBe(false)
    } finally {
      layout.unmount()
    }
  })

  it('AppLayout 标注产品标识 data-product 并渲染侧栏潮汐底纹', async () => {
    const crabLayout = await mountPage(AppLayout, {
      props: { product: 'Crab', mark: 'crab', subtitle: 'Hermit 本地控制台', items: [] },
    })
    expect(crabLayout.get('.layout').attributes('data-product')).toBe('crab')
    expect(crabLayout.find('.tidal-lines').exists()).toBe(true)

    const reefLayout = await mountPage(AppLayout, {
      props: { product: 'Reef', mark: 'reef', subtitle: 'Hermit 管理端', items: [] },
    })
    expect(reefLayout.get('.layout').attributes('data-product')).toBe('reef')
    // 防止 Vue scoped CSS 将 :global(html.dark) .child 错误坍缩为 html.dark 影响整页透明度/背景
    expect(appLayoutRaw).not.toMatch(/:global\(\s*html\.dark\s*\)/)
  })
})
