import { createClient, seg } from '@shared/http'
import { createConchIconLoader } from '@shared/conch-icon'
import type { GroupDef } from '@shared/groups'
import { router } from './router'
import { markExpiredRedirect, onSignOut, session, signOut } from './auth'

export type { GroupDef }

const http = createClient({
  headers: (): Record<string, string> => (session.token ? { Authorization: `Bearer ${session.token}` } : {}),
  onUnauthorized: () => {
    // 还握着令牌时的 401 才是会话失效。登录失败时没有令牌，不改登录页文案。
    if (session.token) {
      markExpiredRedirect()
      signOut()
      void router.replace({ name: 'login', query: { redirect: router.currentRoute.value.fullPath } })
    }
  },
})

export const conchIconLoader = createConchIconLoader((url) => http.blob(url, undefined, 'force-cache'))
onSignOut(() => conchIconLoader.clear())

export function conchIconPath(conch: string): string {
  return `/api/admin/conches/${seg(conch)}/icon`
}

export function submissionIconPath(id: number): string {
  return `/api/admin/submissions/${id}/icon`
}

// 匿名只读接口不附带 Authorization，也不触发登录失效跳转。
const publicHttp = createClient()

export interface SiteMeta {
  author: string | null
}

export interface SiteSettings {
  author: string | null
  latestCrabVersion: string | null
  minCrabVersion?: string | null
  offlineGraceHours?: number | null
}

export interface CrabVersionBucket {
  version: string | null
  activeCount: number
  totalCount: number
  belowMin: boolean
  unknown: boolean
}

export interface CrabAffectedInstance {
  owner: string
  instanceId: string
  tokenName: string | null
  crabVersion: string | null
  lastSeenAt: string
  active: boolean
  reason: 'BELOW_MIN' | 'UNKNOWN_VERSION' | string
}

export interface CrabVersionImpact {
  candidateMinVersion: string | null
  activeDays: number
  totalInstances: number
  activeInstances: number
  affectedActiveCount: number
  affectedTotalCount: number
  unknownVersionActiveCount: number
  unknownVersionTotalCount: number
  versionDistribution: CrabVersionBucket[]
  affectedSamples: CrabAffectedInstance[]
}

export interface ValidationIssue {
  code: string
  path: string
  message: string
}

export interface ActionChange {
  name: string
  input: boolean
  output: boolean
  steps: boolean
  method: boolean
  mcp: boolean
  previousConsoleConfirm?: boolean | null
  consoleConfirm?: boolean | null
}

export interface ToolChange {
  name: string
  kind: 'added' | 'removed' | 'changed' | string
  previousUpstreamName: string | null
  upstreamName: string | null
  previousSchemaSha256: string | null
  schemaSha256: string | null
  previousDescription: string | null
  description: string | null
  previousReadOnly: boolean | null
  readOnly: boolean | null
  previousDestructive: boolean | null
  destructive: boolean | null
  previousConsoleConfirm?: boolean | null
  consoleConfirm?: boolean | null
}

export interface ActionGroupChange {
  name: string
  before: string | null
  after: string | null
}

export interface ConchDiff {
  addedActions: string[]
  removedActions: string[]
  changedActions: ActionChange[]
  addedCredentials: string[]
  removedCredentials: string[]
  credentialRequiredChanges: { name: string; before: boolean; after: boolean }[]
  addedConfig: string[]
  removedConfig: string[]
  configDefaultChanges: { name: string; before: unknown; after: unknown }[]
  newRequiredCredentials: string[]
  toolChanges: ToolChange[]
  /** 脚本库名字。不含源码。 */
  addedScripts: string[]
  removedScripts: string[]
  changedScripts: string[]
  /** 能力分组路径变化。 */
  addedGroups?: string[]
  removedGroups?: string[]
  changedGroups?: string[]
  actionGroupChanges?: ActionGroupChange[]
  /** 授权器导出变量增删与登录/授权配置变化。 */
  addedExports?: string[]
  removedExports?: string[]
  authChanges?: string[]
  addedHealthChecks?: string[]
  removedHealthChecks?: string[]
  changedHealthChecks?: string[]
}

/** 只含 `auth.type`。请求头模板和 OAuth 的 client_id、端点不在这个对象里。 */
export interface McpUpstreamInfo {
  url: string | null
  transport: string | null
  auth: { type: string | null } | null
  allowedHosts: string[]
}

export interface McpSnapshotInfo {
  /** 写入规则包的时间原文，不是 Reef 读到这份包的时间。 */
  fetchedAt: string | null
  protocolVersion: string | null
  server: { name: string | null; version: string | null } | null
  toolsSha256: string | null
}

/**
 * 工具表的一行。`destructive` 与 `confirm` 是有效值。
 * `schemaSha256` 按包内 schema 计算，不看 YAML 里声明的 `schema_sha256` 原文。
 */
export interface McpToolRow {
  name: string
  upstreamName: string | null
  group?: string | null
  readOnly: boolean
  destructive: boolean
  consoleConfirm?: boolean
  upstreamAnnotations: Record<string, unknown>
  schemaSha256: string
}

export interface ConchAvailability {
  conch: string
  disabled: boolean
  disabledAt: string | null
  disabledBy: string | null
  disabledReason: string | null
}

export interface ConchSummary {
  conch: string
  /** 当前已发布版本。从未发布时为 null。 */
  version: string | null
  /** 有当前已发布版本时为 true。从未发布时为 false，不靠 version 为 null 判断。 */
  published: boolean
  title: string
  description: string
  owner: string | null
  tags: string[]
  capabilityCount: number
  publishedAt: string | null
  disabled: boolean
  disabledAt: string | null
  disabledBy: string | null
  disabledReason: string | null
  pullCount: number
  /** 按 Crab 实例去重的拉取客户端数（不因退订扣减）。 */
  pullInstanceCount?: number
  /** 当前处于 OPEN 状态的故障报告数。 */
  openIssueCount?: number
  /** 近 7 天汇总调用量（来自 Tide 小时汇总）。 */
  calls7d?: number
  /** 近 7 天汇总失败量（来自 Tide 小时汇总）。 */
  failures7d?: number
  /** 缺省或空白按 `http`。 */
  driver: string
  /** 引用的授权器名（规则里的 `auth.use`）；不引用时为 null。 */
  authUse?: string | null
  /** HTTP 包为 null。 */
  upstream: McpUpstreamInfo | null
  /** 包里没有 snapshot 时为 null。HTTP 包为 null。 */
  snapshot: McpSnapshotInfo | null
  /** HTTP 包为 null。MCP 包是工具表，可以是空数组。 */
  tools: McpToolRow[] | null
  /** 规则包自定义图标内容 SHA-256；未设置时为 null。 */
  iconSha256?: string | null
  /** 是否已在 hermit_conch_owners 中登记权威负责人（历史包未更新认领前为 false）。 */
  ownerClaimed?: boolean
  /** 规则包 Markdown 人工说明内容 SHA-256；未编写时为 null。 */
  readmeSha256?: string | null
}

export interface ConchIconInfo {
  conch: string
  iconSha256: string
  contentType: string
  sizeBytes: number
  width: number
  height: number
}

export interface ConchOwnerTransferResult {
  conch: string
  owner: string
  previousOwner: string | null
  assignedBy: string
  assignedAt: string
}

export interface ConchReadmeView {
  conch: string
  sha256: string | null
  markdown: string
  updatedBy: string | null
  updatedAt: string | null
}

export interface SubmissionReadmeView {
  id: number
  conch: string
  sha256: string | null
  markdown: string
}

export interface FieldDeclaration {
  type: string
  label: string
  required: boolean
  description: string | null
  options: string[] | null
  default?: unknown
}

export interface Capability {
  name: string
  title: string
  description: string
  /** 面向人类在页面查看的轻量 Markdown 使用说明（仅人工阅读，不注入 MCP）；存量未填写为 null。 */
  manual?: string | null
  group?: string | null
  effectiveMethod: string
  inputJsonSchema: Record<string, unknown>
  outputJsonSchema: Record<string, unknown>
  examples: { input: unknown; output: unknown }[]
  notes: string | null
  related: string[]
  mcp: { expose: boolean; readOnly: boolean; destructive: boolean; consoleConfirm?: boolean }
}

export interface ConchDetail {
  conch: string
  /** 有当前版本时是该版本；从未发布时是最高的已上传版本。 */
  version: string
  /** 没有 current 时为 false。未发布不靠 version 为 null 判断。 */
  published: boolean
  /** 缺省或空白按 `http`。 */
  driver: string
  /** 引用的授权器名（规则里的 `auth.use`）；不引用时为 null。 */
  authUse?: string | null
  /** 授权器（`driver` 为 `auth`）导出的变量名；其它包为空数组。 */
  authExports?: string[]
  /** 授权器允许引用的业务站点模式（`auth.allow_hosts`）；未配置或非授权器为空数组。 */
  authAllowHosts?: string[]
  minCrabVersion: string
  baseUrl: string | null
  /**
   * 包里写的认证地址（`auth.origins`），登录步骤除了 `baseUrl` 还会访问它们。
   * 每项是 `scheme://host[:port]`，或整项 `{{config.NAME}}`（由每台 Crab 在配置里填）。没有为空数组。
   */
  authOrigins: string[]
  title: string
  description: string
  owner: string | null
  /** 是否已在服务端登记权威负责人。 */
  ownerClaimed?: boolean
  tags: string[]
  changelog: string | null
  credentials: Record<string, FieldDeclaration>
  config: Record<string, FieldDeclaration>
  groups?: GroupDef[]
  actions: Record<string, Capability>
  disabled: boolean
  disabledAt: string | null
  disabledBy: string | null
  disabledReason: string | null
  pullCount: number
  pullInstanceCount?: number
  openIssueCount?: number
  calls7d?: number
  failures7d?: number
  /** HTTP 包为 null。 */
  upstream: McpUpstreamInfo | null
  /** 包里没有 snapshot 时为 null。HTTP 包为 null。 */
  snapshot: McpSnapshotInfo | null
  /** HTTP 包为 null。MCP 包是工具表，可以是空数组。 */
  tools: McpToolRow[] | null
  /** 规则包自定义图标内容 SHA-256；未设置时为 null。 */
  iconSha256?: string | null
  /** 当前登录用户是否有权修改/删除该包图标（管理员或该包负责人）。 */
  canEditIcon?: boolean
  /** 规则包 Markdown 人工说明内容 SHA-256；未编写时为 null。 */
  readmeSha256?: string | null
  /** 当前登录用户是否有权在线编辑/清空该包人工说明（管理员或该包负责人）。 */
  canEditReadme?: boolean
  /** HTTP 规则包声明的 health_check 只读检查项摘要。 */
  healthActions?: { action: string; input?: Record<string, unknown> }[]
}

export interface ConchVersion {
  version: string
  status: 'UPLOADED' | 'PUBLISHED' | string
  uploadedBy: string
  uploadedAt: string
  publishedBy: string | null
  publishedAt: string | null
  current: boolean
  warningCount: number
  warnings: ValidationIssue[]
  pullCount: number
  /** 最近一次拉取停留在该版本的 Crab 客户端数（不扣减退订）。 */
  pullInstanceCount?: number
}

export type IssueReportStatus = 'OPEN' | 'RESOLVED' | 'WONT_FIX'

export interface IssueReportStep {
  index: number
  type: string
  durationMillis: number
  method: string | null
  path: string | null
  status: number | null
  extractCount: number | null
}

export interface IssueReport {
  id: number
  conch: string
  conchVersion: string
  action: string
  traceId: string
  instanceId: string
  crabVersion: string
  reporterUserId: number | null
  reporterUsername: string | null
  errorCode: string
  errorMessage: string | null
  stepIndex: number | null
  stepType: string | null
  steps: IssueReportStep[]
  userNote: string | null
  status: IssueReportStatus
  resolutionNote: string | null
  fixedVersion: string | null
  resolvedBy: string | null
  resolvedAt: string | null
  occurredAt: string
  createdAt: string
  canManage: boolean
}

export interface IssueReportList {
  items: IssueReport[]
  total: number
  openCount: number
}

export interface UploadResult {
  conch: string
  version: string
  warnings: ValidationIssue[]
  diff: Partial<ConchDiff>
}

export interface TidePoint {
  conch: string
  action: string
  bucketStart: string
  success: number
  failure: number
  failureRate: number
  avgMillis: number | null
  p95Millis: number | null
}

export interface TideSummary {
  bucket: string
  from: string
  to: string
  p95Note: string
  series: TidePoint[]
}

export interface FailureGroup {
  conch: string
  conchVersion: string
  action: string
  stepIndex: number | null
  stepType: string | null
  errorCode: string
  owner: string | null
  count: number
  recent: { summary: string | null; traceId: string; owner: string | null }[]
}

export interface VersionStats {
  version: string
  calls: number
  failures: number
  failureRate: number
}

export interface RollbackEvent {
  id: number
  instanceId: string
  conch: string
  fromVersion: string
  toVersion: string
  reason: string
  occurredAt: string
  receivedAt: string
  owner: string | null
}

export type AdminRole = 'ADMIN' | 'USER'

export interface LoginFailureData {
  remainingAttempts?: number
  locked?: boolean
}

export interface AdminUser {
  username: string
  role: AdminRole
  disabled: boolean
  locked?: boolean
  createdAt: string
  tokenCount: number
}

export interface AgentToken {
  id: number | null
  owner: string
  name: string
  prefix: string | null
  createdAt: string | null
  lastUsedAt: string | null
  revokedAt: string | null
  source: 'DATABASE' | 'CONFIG'
}

export interface IssuedAgentToken {
  token: AgentToken
  secret: string
  publicKey: string
}

export interface CrabInstance {
  owner: string
  instanceId: string
  tokenName: string | null
  firstSeenAt: string
  lastSeenAt: string
  crabVersion: string | null
}

export interface Alert {
  id: number
  createdAt: string
  kind: string
  conch: string
  conchVersion: string | null
  detail: Record<string, unknown> | null
  acknowledgedAt: string | null
  acknowledgedBy: string | null
}

export interface AuditEntry {
  id: number
  at: string
  actor: string
  action: string
  conch: string | null
  version: string | null
  detail: string | null
}

export interface AuditPage {
  items: AuditEntry[]
  page: number
  size: number
  total: number
}

export interface PurgeCounts {
  failureReports: number
  rollbackEvents: number
  loginFailures: number
  hourlyCounts: number
  auditLogs: number
  alerts: number
  issueReports: number
}

export interface RetentionPolicy {
  cron: string
  zone: string
  reportRetentionDays: number
  hourlyCountRetentionDays: number
  auditRetentionDays: number
  alertRetentionDays: number
  issueReportRetentionDays: number
  loginFailureLockMinutes: number
}

export type AnnouncementLevel = 'INFO' | 'WARNING' | 'IMPORTANT'

export interface Announcement {
  id: number
  title: string
  body: string
  level: AnnouncementLevel
  pinned: boolean
  createdBy: string
  createdAt: string
  updatedBy: string
  updatedAt: string
}

export type CrabDownloadSource = 'UPLOADED' | 'LOCAL' | 'BUNDLED' | 'EXTERNAL' | 'NONE'

export interface CrabPreviousUpload {
  fileName: string
  sizeBytes: number
  sha256: string
  uploadedAt: string
  uploadedBy: string | null
}

export interface CrabDownloadInfo {
  available: boolean
  source: CrabDownloadSource
  fileName: string | null
  sizeBytes: number | null
  sha256: string | null
  updatedAt: string | null
  latestCrabVersion: string | null
  downloadUrl: string | null
  externalUrl: string | null
  uploadedBy?: string | null
  bundledAvailable?: boolean
  bundledFileName?: string | null
  bundledSizeBytes?: number | null
  bundledSha256?: string | null
  previousUpload?: CrabPreviousUpload | null
  pinnedByConfig?: boolean
}

export type SubmissionStatus = 'PENDING' | 'APPROVED' | 'REJECTED' | 'WITHDRAWN'

export interface SubmissionSummary {
  id: number
  conch: string
  version: string
  sha256: string
  minCrabVersion: string
  driver: string
  title: string
  status: SubmissionStatus
  submitNote: string | null
  submittedBy: string
  submittedAt: string
  reviewedBy: string | null
  reviewedAt: string | null
  reviewComment: string | null
  warningCount: number
  iconSha256?: string | null
  readmeSha256?: string | null
}

export interface SubmissionDetail {
  id: number
  conch: string
  version: string
  sha256: string
  minCrabVersion: string
  driver: string
  authUse?: string | null
  authMinVersion?: string | null
  authExports?: string[]
  authAllowHosts?: string[]
  title: string
  status: SubmissionStatus
  submitNote: string | null
  submittedBy: string
  submittedAt: string
  reviewedBy: string | null
  reviewedAt: string | null
  reviewComment: string | null
  warnings: ValidationIssue[]
  diff: Partial<ConchDiff>
  currentPublishedVersion: string | null
  conchDisabled: boolean
  versionConflict: boolean
  iconSha256?: string | null
  currentIconSha256?: string | null
  readmeSha256?: string | null
  currentReadmeSha256?: string | null
  currentOwner?: string | null
  ownerConflict?: boolean
}

function browserZone(): string | undefined {
  try {
    return Intl.DateTimeFormat().resolvedOptions().timeZone || undefined
  } catch {
    return undefined
  }
}

export const api = {
  meta: () => publicHttp.get<SiteMeta>('/api/admin/meta'),
  siteSettings: () => http.get<SiteSettings>('/api/admin/settings'),
  updateSiteSettings: (body: SiteSettings) => http.put<SiteSettings>('/api/admin/settings', body),
  crabVersionImpact: (query?: { minVersion?: string; activeDays?: number }) =>
    http.get<CrabVersionImpact>('/api/admin/settings/crab-version-impact', query),
  login: (username: string, password: string) =>
    http.post<{ token: string; expiresAt: string }>('/api/admin/login', { username, password }),
  me: () => http.get<{ username: string; role: AdminRole }>('/api/admin/me'),
  changePassword: (oldPassword: string, newPassword: string) =>
    http.post<AdminUser>('/api/admin/me/password', { oldPassword, newPassword }),
  signingKey: () => http.get<{ publicKey: string }>('/api/admin/signing-key'),

  users: () => http.get<AdminUser[]>('/api/admin/users'),
  createUser: (username: string, password: string, role: AdminRole) =>
    http.post<AdminUser>('/api/admin/users', { username, password, role }),
  updateUser: (username: string, body: { role?: AdminRole; disabled?: boolean }) =>
    http.patch<AdminUser>(`/api/admin/users/${seg(username)}`, body),
  resetPassword: (username: string, password: string) =>
    http.post<AdminUser>(`/api/admin/users/${seg(username)}/password`, { password }),

  tokens: (all = false) => http.get<AgentToken[]>('/api/admin/tokens', all ? { all: true } : undefined),
  createToken: (name: string) => http.post<IssuedAgentToken>('/api/admin/tokens', { name }),
  revokeToken: (id: number) => http.del<AgentToken>(`/api/admin/tokens/${id}`),
  voidConfigToken: () => http.post<AgentToken>('/api/admin/tokens/config/revoke'),
  crabs: () => http.get<CrabInstance[]>('/api/admin/crabs'),

  conches: () => http.get<ConchSummary[]>('/api/admin/conches'),
  conch: (conch: string) => http.get<ConchDetail>(`/api/admin/conches/${seg(conch)}`),
  transferConchOwner: (conch: string, owner: string) =>
    http.put<ConchOwnerTransferResult>(`/api/admin/conches/${seg(conch)}/owner`, { owner }),
  conchReadme: (conch: string) => http.get<ConchReadmeView>(`/api/admin/conches/${seg(conch)}/readme`),
  saveConchReadme: (conch: string, markdown: string) =>
    http.put<ConchReadmeView>(`/api/admin/conches/${seg(conch)}/readme`, { markdown }),
  uploadConchIcon: (conch: string, file: File) => {
    const form = new FormData()
    form.append('file', file)
    return http.putForm<ConchIconInfo>(`/api/admin/conches/${seg(conch)}/icon`, form)
  },
  deleteConchIcon: (conch: string) =>
    http.del<{ conch: string; deleted: boolean }>(`/api/admin/conches/${seg(conch)}/icon`),
  versions: (conch: string) => http.get<ConchVersion[]>(`/api/admin/conches/${seg(conch)}/versions`),
  yaml: (conch: string, version: string) =>
    http.text(`/api/admin/conches/${seg(conch)}/versions/${seg(version)}/yaml`),
  /** 都不传时对比该包 semver 最高的两个版本，高的为 to。只传一个仍是 400。少于两个版本也是 400。 */
  diff: (conch: string, from?: string, to?: string) =>
    http.get<ConchDiff>(`/api/admin/conches/${seg(conch)}/diff`, { from, to }),
  upload: (file: File) => {
    const form = new FormData()
    form.append('file', file)
    return http.upload<UploadResult>('/api/admin/conches', form)
  },
  publish: (conch: string, version: string) =>
    http.post<{ conch: string; version: string }>(
      `/api/admin/conches/${seg(conch)}/versions/${seg(version)}/publish`,
    ),
  discardVersion: (conch: string, version: string) =>
    http.del<{ conch: string; version: string }>(`/api/admin/conches/${seg(conch)}/versions/${seg(version)}`),
  disableConch: (conch: string, reason: string) =>
    http.post<ConchAvailability>(`/api/admin/conches/${seg(conch)}/disable`, { reason }),
  enableConch: (conch: string, reason: string) =>
    http.post<ConchAvailability>(`/api/admin/conches/${seg(conch)}/enable`, { reason }),

  announcements: () => http.get<Announcement[]>('/api/admin/announcements'),
  createAnnouncement: (body: { title: string; body: string; level: AnnouncementLevel; pinned: boolean }) =>
    http.post<Announcement>('/api/admin/announcements', body),
  updateAnnouncement: (id: number, body: { title: string; body: string; level: AnnouncementLevel; pinned: boolean }) =>
    http.put<Announcement>(`/api/admin/announcements/${id}`, body),
  deleteAnnouncement: (id: number) => http.del<{ id: number }>(`/api/admin/announcements/${id}`),

  crabDownloadInfo: () => http.get<CrabDownloadInfo>('/api/admin/crab/download-info'),
  downloadCrabJar: () => http.blob('/api/admin/crab/download'),
  uploadCrabJar: (file: File) => http.raw<CrabDownloadInfo>('/api/admin/crab/upload', file, { name: file.name }),
  rollbackCrabJar: () => http.post<CrabDownloadInfo>('/api/admin/crab/rollback'),
  resetCrabJar: () => http.del<CrabDownloadInfo>('/api/admin/crab/override'),

  submissions: (status?: SubmissionStatus | 'ALL') =>
    http.get<SubmissionSummary[]>('/api/admin/submissions', status && status !== 'ALL' ? { status } : undefined),
  pendingSubmissionsCount: () => http.get<{ count: number }>('/api/admin/submissions/pending-count'),
  submission: (id: number) => http.get<SubmissionDetail>(`/api/admin/submissions/${id}`),
  submissionYaml: (id: number) => http.text(`/api/admin/submissions/${id}/yaml`),
  submissionReadme: (id: number) => http.get<SubmissionReadmeView>(`/api/admin/submissions/${id}/readme`),
  submitConch: (file: File, note?: string, iconFile?: File | null, readme?: string) => {
    const form = new FormData()
    form.append('file', file)
    if (note && note.trim()) {
      form.append('note', note.trim())
    }
    if (iconFile) {
      form.append('icon', iconFile)
    }
    if (readme && readme.trim()) {
      form.append('readme', readme)
    }
    return http.upload<SubmissionDetail>('/api/admin/submissions', form)
  },
  withdrawSubmission: (id: number) => http.post<SubmissionDetail>(`/api/admin/submissions/${id}/withdraw`),
  approveSubmission: (id: number, comment?: string) =>
    http.post<SubmissionDetail>(`/api/admin/submissions/${id}/approve`, comment ? { comment } : {}),
  rejectSubmission: (id: number, comment: string) =>
    http.post<SubmissionDetail>(`/api/admin/submissions/${id}/reject`, { comment }),

  /** 按浏览器所在时区切日，北京时间凌晨的调用记在当天。 */
  tideSummary: (query: { conch?: string; from?: string; to?: string; bucket?: string }) =>
    http.get<TideSummary>('/api/admin/tide/summary', { tz: browserZone(), ...query }),
  tideFailures: (query: { conch?: string; version?: string; action?: string; from?: string; to?: string }) =>
    http.get<{ groups: FailureGroup[] }>('/api/admin/tide/failures', query),
  tideCompare: (conch: string, versions?: string) =>
    http.get<{ conch: string; versions: VersionStats[] }>('/api/admin/tide/compare', { conch, versions }),
  tideRollbacks: (query: { conch?: string; from?: string; to?: string }) =>
    http.get<{ events: RollbackEvent[] }>('/api/admin/tide/rollbacks', query),

  alerts: (status?: 'open' | 'all') => http.get<{ alerts: Alert[] }>('/api/admin/alerts', { status }),
  ackAlert: (id: number) => http.post<Alert>(`/api/admin/alerts/${id}/ack`),

  audit: (query: { conch?: string | undefined; page: number; size: number }) => http.get<AuditPage>('/api/admin/audit', query),

  issueReports: (query?: { conch?: string; status?: IssueReportStatus | 'ALL'; page?: number; limit?: number }) =>
    http.get<IssueReportList>('/api/admin/issue-reports', {
      conch: query?.conch,
      status: query?.status && query.status !== 'ALL' ? query.status : undefined,
      page: query?.page,
      limit: query?.limit,
    }),
  issueReportOpenCount: (conch?: string) =>
    http.get<{ openCount: number }>('/api/admin/issue-reports/open-count', conch ? { conch } : undefined),
  issueReport: (id: number) => http.get<IssueReport>(`/api/admin/issue-reports/${id}`),
  updateIssueReportStatus: (
    id: number,
    body: { status: IssueReportStatus; resolutionNote?: string; fixedVersion?: string },
  ) => http.post<IssueReport>(`/api/admin/issue-reports/${id}/status`, body),

  retentionPolicy: () => http.get<RetentionPolicy>('/api/admin/retention/policy'),
  purgeRetention: () => http.post<PurgeCounts>('/api/admin/retention/purge'),
}
