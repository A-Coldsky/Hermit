import { ref } from 'vue'
import type { ReefConnection } from './api'

export const REEF_GUIDE_SNOOZE_KEY = 'hermit.crab.reefGuideSnoozeUntil'
export const REEF_GUIDE_SNOOZE_DAYS = 3
export const REEF_GUIDE_SNOOZE_MS = REEF_GUIDE_SNOOZE_DAYS * 24 * 60 * 60 * 1000
export const BOOTSTRAP_MAX_BYTES = 64 * 1024

export interface BootstrapPreview {
  url: string
  owner: string
  tokenName: string
}

export interface ParsedBootstrap {
  value: unknown
  error: string | null
  preview: BootstrapPreview | null
}

/** 连接、切换或断开 Reef 后递增，方便概览、可订阅目录、规则包页立即刷新状态。 */
export const reefConnectedSeq = ref(0)

/** 全局共享的 Reef 连接状态（供顶栏状态/切换器与连接页同步，不放入 status.ts 以兼容既有测试 mock）。 */
export const reefStatusState = ref<ReefConnection | null>(null)

let dismissedInSession = false

export function updateReefStatus(next: ReefConnection | null): void {
  reefStatusState.value = next
}

/** 已配置的 Reef 连接总数（已保存配置 + config.yml 连接）。单 Reef 为 1，多 Reef >= 2。 */
export function reefConnectionCount(conn: ReefConnection | null | undefined): number {
  if (!conn) return 0
  const saved = Array.isArray(conn.profiles) ? conn.profiles.length : 0
  const cfg = conn.hasConfigConnection ? 1 : 0
  if (saved + cfg > 0) return saved + cfg
  return conn.configured ? 1 : 0
}

/** 顶栏展示用的简洁连接名称，优先用户自定义名，其次地址主机名。 */
export function reefActiveLabel(conn: ReefConnection | null | undefined): string {
  if (!conn || !conn.configured) {
    return conn?.explicitlyDisconnected ? '已断开 Reef' : '未连接 Reef'
  }
  if (conn.activeProfileName && conn.activeProfileName.trim()) {
    return conn.activeProfileName.trim()
  }
  if (conn.source === 'CONFIG') return '配置文件（config.yml）'
  if (conn.url) {
    try {
      return new URL(conn.url).host
    } catch {
      return conn.url
    }
  }
  return '已连接 Reef'
}

export function parseReefBootstrap(rawText: string): ParsedBootstrap {
  const raw = rawText.trim()
  if (!raw) return { value: null, error: null, preview: null }
  try {
    const value = JSON.parse(raw)
    if (!value || typeof value !== 'object' || (value as { kind?: unknown }).kind !== 'hermit-crab-bootstrap') {
      return { value: null, error: '这不是 Reef「我的令牌」生成的初始化 JSON', preview: null }
    }
    const record = value as { reef?: { url?: string }; owner?: string; tokenName?: string }
    return {
      value,
      error: null,
      preview: {
        url: record.reef?.url ?? '—',
        owner: record.owner ?? '—',
        tokenName: record.tokenName ?? '—',
      },
    }
  } catch {
    return { value: null, error: '不是有效的 JSON，请整份粘贴，不要删改', preview: null }
  }
}

export function readReefGuideSnoozeUntil(): number | null {
  try {
    const raw = window.localStorage.getItem(REEF_GUIDE_SNOOZE_KEY)
    if (!raw) return null
    const parsed = Number(raw)
    return Number.isFinite(parsed) && parsed > 0 ? parsed : null
  } catch {
    return null
  }
}

export function isReefGuideSnoozed(now = Date.now()): boolean {
  const until = readReefGuideSnoozeUntil()
  return until !== null && until > now
}

export function snoozeReefGuide(now = Date.now()): number {
  const until = now + REEF_GUIDE_SNOOZE_MS
  dismissedInSession = true
  try {
    window.localStorage.setItem(REEF_GUIDE_SNOOZE_KEY, String(until))
  } catch {
    // 禁用存储时退化为本次会话内不提示
  }
  return until
}

export function clearReefGuideSnooze(): void {
  try {
    window.localStorage.removeItem(REEF_GUIDE_SNOOZE_KEY)
  } catch {
    // 忽略存储异常
  }
}

export function isReefGuideDismissed(): boolean {
  return dismissedInSession
}

export function dismissReefGuideForSession(): void {
  dismissedInSession = true
}

export function resetReefGuideSession(): void {
  dismissedInSession = false
  reefStatusState.value = null
}

export function notifyReefConnected(): void {
  clearReefGuideSnooze()
  dismissedInSession = true
  reefConnectedSeq.value += 1
}

export function notifyReefChanged(): void {
  reefConnectedSeq.value += 1
}
