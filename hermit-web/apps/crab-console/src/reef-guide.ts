import { ref } from 'vue'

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

/** 导入 Reef 引导文件成功后递增，方便概览、可订阅目录等页面立即刷新连接态。 */
export const reefConnectedSeq = ref(0)

let dismissedInSession = false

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
}

export function notifyReefConnected(): void {
  clearReefGuideSnooze()
  dismissedInSession = true
  reefConnectedSeq.value += 1
}
