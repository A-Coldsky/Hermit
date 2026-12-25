import { defineComponent, h, type FunctionalComponent, type VNode } from 'vue'

/**
 * 轻量 1.75px 现代线性图标集（24×24 光学网格，零第三方依赖，可 tree-shake）。
 * 直接兼容 Element Plus `<el-icon>` 与 `AppLayout` 的 `NavItem.icon`。
 */
function icon(name: string, nodes: () => VNode[]) {
  return defineComponent({
    name,
    setup() {
      return () =>
        h(
          'svg',
          {
            viewBox: '0 0 24 24',
            fill: 'none',
            stroke: 'currentColor',
            'stroke-width': '1.75',
            'stroke-linecap': 'round',
            'stroke-linejoin': 'round',
            'aria-hidden': 'true',
          },
          nodes(),
        )
    },
  }) as unknown as FunctionalComponent
}

const p = (d: string) => h('path', { d })
const r = (x: number, y: number, width: number, height: number, rx = 2) => h('rect', { x, y, width, height, rx })
const c = (cx: number, cy: number, radius: number) => h('circle', { cx, cy, r: radius })
const l = (x1: number, y1: number, x2: number, y2: number) => h('line', { x1, y1, x2, y2 })

export const IconOverview = icon('IconOverview', () => [
  r(3.5, 3.5, 7, 7, 2),
  r(13.5, 3.5, 7, 7, 2),
  r(3.5, 13.5, 7, 7, 2),
  r(13.5, 13.5, 7, 7, 2),
])

export const IconTasks = icon('IconTasks', () => [
  p('M22 12h-5.2l-2 3.2h-5.6L7.2 12H2'),
  p('M5.4 5.2 2 12v6a2 2 0 0 0 2 2h16a2 2 0 0 0 2-2v-6l-3.4-6.8A2 2 0 0 0 16.8 4H7.2a2 2 0 0 0-1.8 1.2Z'),
])

export const IconCatalog = icon('IconCatalog', () => [
  c(12, 12, 9),
  p('m15.8 8.2-2.2 5.4-5.4 2.2 2.2-5.4 5.4-2.2Z'),
])

export const IconConches = icon('IconConches', () => [
  p('m12 3 8.2 4.5v9L12 21l-8.2-4.5v-9L12 3Z'),
  p('M12 12 20.2 7.5'),
  p('M12 12v9'),
  p('M12 12 3.8 7.5'),
])

export const IconIdentities = icon('IconIdentities', () => [
  p('M12 3 5 6v5.5c0 4.5 3 8 7 9.5 4-1.5 7-5 7-9.5V6l-7-3Z'),
  c(12, 10, 2.2),
  p('M8.8 15.8a4.2 4.2 0 0 1 6.4 0'),
])

export const IconKey = icon('IconKey', () => [
  c(7.5, 15.5, 4),
  p('m10.6 12.4 8.9-8.9'),
  p('m16.5 6.5 2.5 2.5'),
  p('m19.5 3.5 2 2'),
])

export const IconCalls = icon('IconCalls', () => [
  p('M3 12h4l2.5-6 4.5 12 2.5-6H21'),
])

export const IconFiles = icon('IconFiles', () => [
  p('M3 7a2 2 0 0 1 2-2h4.2l2 2.2H19a2 2 0 0 1 2 2V18a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V7Z'),
])

export const IconRecorder = icon('IconRecorder', () => [
  c(12, 12, 9),
  c(12, 12, 3.5),
])

export const IconAudit = icon('IconAudit', () => [
  p('M14 3H7a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2V8l-5-5Z'),
  p('M14 3v5h5'),
  p('m9.2 14.5 1.8 1.8 3.8-4'),
])

export const IconSettings = icon('IconSettings', () => [
  l(4, 7, 10, 7),
  l(14, 7, 20, 7),
  c(12, 7, 2),
  l(4, 17, 7, 17),
  l(11, 17, 20, 17),
  c(9, 17, 2),
])

export const IconSubmissions = icon('IconSubmissions', () => [
  p('M9 5H7a2 2 0 0 0-2 2v12a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2V7a2 2 0 0 0-2-2h-2'),
  r(9, 3, 6, 4, 1.5),
  p('m9.5 14 1.8 1.8 3.5-3.6'),
])

export const IconTide = icon('IconTide', () => [
  p('M4 19V5'),
  p('M4 19h16'),
  p('m7.5 14.5 3.5-3.8 3.2 2.6 4.8-5.8'),
  p('M16.5 7.5H19V10'),
])

export const IconAlerts = icon('IconAlerts', () => [
  p('M6 9a6 6 0 1 1 12 0c0 5.5 2 7 2 7H4s2-1.5 2-7Z'),
  p('M10 19a2 2 0 0 0 4 0'),
])

export const IconTokens = icon('IconTokens', () => [
  p('M3 9a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2v1.5a1.5 1.5 0 0 0 0 3V15a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-1.5a1.5 1.5 0 0 0 0-3V9Z'),
  l(9.5, 7.5, 9.5, 16.5),
])

export const IconDownload = icon('IconDownload', () => [
  p('M12 4v11'),
  p('m7.5 10.5 4.5 4.5 4.5-4.5'),
  p('M4.5 18.5h15'),
])

export const IconGuide = icon('IconGuide', () => [
  p('M4 5.5A2.5 2.5 0 0 1 6.5 3H12v17H6.5A2.5 2.5 0 0 0 4 22V5.5Z'),
  p('M20 5.5A2.5 2.5 0 0 0 17.5 3H12v17h5.5a2.5 2.5 0 0 1 2.5 2V5.5Z'),
])

export const IconUsers = icon('IconUsers', () => [
  c(9.5, 8.5, 3.2),
  p('M3.5 19.5a6 6 0 0 1 12 0'),
  p('M16.2 5.7a3 3 0 0 1 0 5.6'),
  p('M20.5 19.5a5.2 5.2 0 0 0-3.2-4.8'),
])

export const IconSidebarToggle = icon('IconSidebarToggle', () => [
  r(3.5, 4, 17, 16, 2.5),
  l(9.2, 4.2, 9.2, 19.8),
])

export const IconSun = icon('IconSun', () => [
  c(12, 12, 4),
  l(12, 2.8, 12, 4.8),
  l(12, 19.2, 12, 21.2),
  l(4.8, 4.8, 6.2, 6.2),
  l(17.8, 17.8, 19.2, 19.2),
  l(2.8, 12, 4.8, 12),
  l(19.2, 12, 21.2, 12),
  l(4.8, 19.2, 6.2, 17.8),
  l(17.8, 6.2, 19.2, 4.8),
])

export const IconMoon = icon('IconMoon', () => [
  p('M20.2 14.2A7.8 7.8 0 0 1 9.8 3.8a8.2 8.2 0 1 0 10.4 10.4Z'),
])

export const IconLock = icon('IconLock', () => [
  r(5, 11, 14, 10, 2.2),
  p('M8 11V7.5a4 4 0 0 1 8 0V11'),
])

export const IconUnlock = icon('IconUnlock', () => [
  r(5, 11, 14, 10, 2.2),
  p('M8 11V7.5a4 4 0 0 1 7.6-1.6'),
])

export const IconLogout = icon('IconLogout', () => [
  p('M10 4H6a2 2 0 0 0-2 2v12a2 2 0 0 0 2 2h4'),
  p('m15 16 4-4-4-4'),
  l(19, 12, 9.5, 12),
])

export const IconChevronDown = icon('IconChevronDown', () => [
  p('m6.5 9.5 5.5 5.5 5.5-5.5'),
])

export const IconCheck = icon('IconCheck', () => [
  p('m5.5 12.5 4.2 4.2L18.5 7.5'),
])

export const IconRefresh = icon('IconRefresh', () => [
  p('M20 12a8 8 0 1 1-2.3-5.6L20 8.5'),
  p('M20 4v4.5h-4.5'),
])

