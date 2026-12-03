import { h } from 'vue'
import type { ColumnDef } from '@tanstack/vue-table'
import StatusBadge from '@/components/shared/StatusBadge.vue'
import { gwApi } from '@/api/gw'
import type { Schema } from '@/api/types'
import { useAuthStore } from '@/stores/auth'

export const gwPermissions = {
  providerRead: 'gw:provider:read',
  providerCreate: 'gw:provider:create',
  providerUpdate: 'gw:provider:update',
  providerDelete: 'gw:provider:delete',
  providerTest: 'gw:provider:test',
  routeRead: 'gw:route:read',
  routeCreate: 'gw:route:create',
  routeUpdate: 'gw:route:update',
  routeDelete: 'gw:route:delete',
  keyRead: 'gw:key:read',
  keyCreate: 'gw:key:create',
  keyUpdate: 'gw:key:update',
  keyDelete: 'gw:key:delete',
  keyRotate: 'gw:key:rotate',
  keyRevoke: 'gw:key:revoke',
  keyTransfer: 'gw:key:transfer',
  budgetRead: 'gw:budget:read',
  budgetUpdate: 'gw:budget:update',
  budgetTopUp: 'gw:budget:top-up',
  budgetSelfTemplate: 'gw:budget:self-template',
  analyticsRead: 'gw:analytics:read',
  usageLogRead: 'gw:usage-log:read',
  mediaJobRead: 'gw:media-job:read',
  mediaJobCancel: 'gw:media-job:cancel',
  monitorStream: 'gw:monitor:stream',
  catalogRead: 'gw:catalog:read',
  approvalRead: 'gw:approval:read',
  approvalCreate: 'gw:approval:create',
  approvalReview: 'gw:approval:review',
  projectRead: 'gw:project:read',
  projectCreate: 'gw:project:create',
  projectUpdate: 'gw:project:update',
  projectDelete: 'gw:project:delete',
  billingRead: 'gw:billing:read',
  billingExport: 'gw:billing:export',
  alertRead: 'gw:alert:read',
  alertManage: 'gw:alert:manage',
  alertResolve: 'gw:alert:resolve',
  reconcileRead: 'gw:reconcile:read',
  reconcileRun: 'gw:reconcile:run',
} as const

export const gwProtocols: readonly Schema<'GwProtocol'>[] = ['OPENAI', 'ANTHROPIC', 'GEMINI']
export const gwRouteTypes: readonly Schema<'GwRouteType'>[] = ['CHAT', 'EMBEDDING', 'IMAGE', 'VIDEO', 'AUDIO_STT', 'AUDIO_TTS']
export const gwMediaRouteTypes: readonly Schema<'GwMediaRouteType'>[] = ['IMAGE', 'VIDEO']
export const gwPricingModes: readonly Schema<'GwPricingMode'>[] = ['TOKEN', 'PER_IMAGE', 'PER_VIDEO_SECOND', 'PER_JOB', 'PER_AUDIO_SECOND', 'PER_1K_CHARS']
export const gwMediaJobStatuses: readonly Schema<'GwMediaJobStatus'>[] = ['QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELED']
export const gwApprovalTypes: readonly Schema<'GwApprovalRequestType'>[] = ['DEPT_BUDGET_TOP_UP', 'KEY_QUOTA_ADJUST', 'SERVICE_KEY_ISSUE']
export const gwApprovalStatuses: readonly Schema<'GwApprovalStatus'>[] = ['PENDING', 'APPROVED', 'REJECTED', 'CANCELED']
export const gwBillingGroupBys: readonly { value: Schema<'GwBillingGroupBy'>; label: string }[] = [
  { value: 'DEPT', label: '部门' },
  { value: 'PROJECT', label: '项目' },
  { value: 'KEY', label: '虚拟密钥' },
  { value: 'MODEL', label: '逻辑模型' },
]
export const gwProjectStatuses: readonly Schema<'GwProjectStatus'>[] = ['ACTIVE', 'ARCHIVED']
export const gwAlertRuleTypes: readonly Schema<'GwAlertRuleType'>[] = [
  'DEPT_BUDGET_RATIO',
  'PROJECT_BUDGET_RATIO',
  'KEY_QUOTA_RATIO',
  'PROVIDER_HEALTH',
  'RECONCILE_MISMATCH',
]
export const gwAlertSeverities: readonly Schema<'GwAlertSeverity'>[] = ['INFO', 'WARNING', 'CRITICAL']
export const gwAlertEventStatuses: readonly Schema<'GwAlertEventStatus'>[] = ['OPEN', 'ACKNOWLEDGED', 'RESOLVED']
export const gwReconcileStatuses: readonly Schema<'GwReconcileStatus'>[] = ['RUNNING', 'BALANCED', 'MISMATCH', 'ERROR']
export const gwReconcileTriggerTypes: readonly Schema<'GwReconcileTriggerType'>[] = ['SCHEDULED', 'MANUAL']

export const gwCatalogCapabilities = [
  { key: 'vision', label: '视觉理解' },
  { key: 'tools', label: '工具调用' },
  { key: 'thinking', label: '深度思考' },
  { key: 'promptCache', label: '提示词缓存' },
  { key: 'jsonSchema', label: '结构化输出' },
  { key: 'streaming', label: '流式响应' },
  { key: 'responsesApi', label: 'Responses API' },
] as const
export const gwBreakdownDimensions: readonly { value: Schema<'GwBreakdownDimension'>; label: string }[] = [
  { value: 'model', label: '模型' },
  { value: 'routeType', label: '能力域' },
  { value: 'provider', label: '上游渠道' },
  { value: 'inboundProtocol', label: '入站协议' },
  { value: 'upstreamProtocol', label: '上游协议' },
  { value: 'dept', label: '部门' },
  { value: 'key', label: '虚拟密钥' },
]

const labels: Record<string, string> = {
  OPENAI: 'OpenAI',
  OPENAI_RESPONSES: 'Responses API',
  ANTHROPIC: 'Anthropic',
  GEMINI: 'Gemini',
  CHAT: '对话 Chat',
  EMBEDDING: '向量 Embedding',
  IMAGE: '图像 Image',
  VIDEO: '视频 Video',
  AUDIO_STT: '语音转文字',
  AUDIO_TTS: '文字转语音',
  PRIORITY_WEIGHT: '优先级与权重',
  LEAST_LATENCY: '低延迟优先',
  CACHE_AFFINITY: '缓存黏性',
  TOKEN: '按 Token',
  PER_IMAGE: '按张计费',
  PER_VIDEO_SECOND: '按视频秒数',
  PER_JOB: '按次计费',
  PER_AUDIO_SECOND: '按音频秒数',
  PER_1K_CHARS: '按千字符',
  PERSONAL: '个人密钥',
  SERVICE: '服务密钥',
  ACTIVE: '启用中',
  ARCHIVED: '已归档',
  REVOKED: '已撤销',
  EXPIRED: '已过期',
  QUEUED: '排队中',
  RUNNING: '进行中',
  SUCCEEDED: '已完成',
  FAILED: '失败',
  CANCELED: '已取消',
  VALIDATION: '参数校验',
  AUTHORIZATION: '鉴权失败',
  QUOTA: '配额不足',
  RATE_LIMIT: '速率限制',
  SAFETY_BLOCK: '安全拦截',
  UPSTREAM_ERROR: '上游错误',
  UPSTREAM_TIMEOUT: '上游超时',
  CONTENT_UNAVAILABLE: '内容不可用',
  INTERNAL_ERROR: '内部错误',
  DEPT_BUDGET_TOP_UP: '部门预算追加',
  KEY_QUOTA_ADJUST: '密钥调额',
  SERVICE_KEY_ISSUE: '服务密钥申请',
  PENDING: '待审批',
  APPROVED: '已通过',
  REJECTED: '已驳回',
  DEPT_BUDGET_RATIO: '部门预算水位',
  PROJECT_BUDGET_RATIO: '项目预算水位',
  KEY_QUOTA_RATIO: '密钥配额水位',
  PROVIDER_HEALTH: '上游渠道健康度',
  RECONCILE_MISMATCH: '账实对账异常',
  INFO: '提示',
  WARNING: '警告',
  CRITICAL: '严重',
  OPEN: '未处理',
  ACKNOWLEDGED: '已确认',
  RESOLVED: '已解决',
  NONE: '无投递',
  DELIVERED: '投递成功',
  BALANCED: '账实平衡',
  MISMATCH: '发现差异',
  ERROR: '执行异常',
  SCHEDULED: '定时巡检',
  MANUAL: '手动触发',
}

export function gwLabel(value: string | null | undefined): string {
  if (!value) return '—'
  return labels[value] ?? value
}

export function gwColorTag(value: string | null | undefined): 'success' | 'warning' | 'danger' | 'info' | undefined {
  switch (value) {
    case 'ACTIVE':
    case 'SUCCEEDED':
    case 'APPROVED':
    case 'OPENAI':
    case 'RESOLVED':
    case 'DELIVERED':
    case 'BALANCED':
      return 'success'
    case 'QUEUED':
    case 'RUNNING':
    case 'ANTHROPIC':
    case 'SERVICE':
    case 'INFO':
    case 'ACKNOWLEDGED':
    case 'SCHEDULED':
      return 'info'
    case 'EXPIRED':
    case 'CANCELED':
    case 'PENDING':
    case 'SAFETY_BLOCK':
    case 'RATE_LIMIT':
    case 'QUOTA':
    case 'GEMINI':
    case 'ARCHIVED':
    case 'WARNING':
    case 'OPEN':
    case 'MANUAL':
      return 'warning'
    case 'REVOKED':
    case 'FAILED':
    case 'REJECTED':
    case 'UPSTREAM_ERROR':
    case 'UPSTREAM_TIMEOUT':
    case 'INTERNAL_ERROR':
    case 'AUTHORIZATION':
    case 'CRITICAL':
    case 'MISMATCH':
    case 'ERROR':
      return 'danger'
    default:
      return undefined
  }
}

export function gwBadge(value: string | null | undefined, customLabel?: string) {
  return h(StatusBadge, {
    label: customLabel ?? gwLabel(value),
    colorTag: gwColorTag(value),
  })
}

export function formatProtocolFlow(
  inbound: Schema<'GwProtocol'>,
  upstream: Schema<'GwProtocol'> | null | undefined,
): string {
  const inLabel = gwLabel(inbound)
  if (!upstream) return `${inLabel} (未选上游)`
  if (inbound === upstream) return `${inLabel} 直通`
  return `${inLabel} → ${gwLabel(upstream)}`
}

export function formatRatePct(rate: number | null | undefined): string {
  if (rate === null || rate === undefined) return '—'
  return `${(rate * 100).toFixed(1)}%`
}

export function formatMs(ms: number | null | undefined): string {
  if (ms === null || ms === undefined) return '—'
  if (ms >= 1000) return `${(ms / 1000).toFixed(2)} s`
  return `${Math.round(ms)} ms`
}

export function gwColumn<T>(
  id: string,
  header: string,
  render: (row: T) => string | ReturnType<typeof h>,
): ColumnDef<T> {
  return { id, header, enableSorting: false, cell: ({ row }) => render(row.original) }
}

/**
 * Fetches protected media content (/v1/media/{jobId}/content) using Authorization header
 * and returns a Blob + ObjectURL. Caller MUST call URL.revokeObjectURL(url) when done.
 */
export async function fetchMediaBlobUrl(
  jobId: string,
  bearerToken: string,
  signal?: AbortSignal,
): Promise<{ objectUrl: string; contentType: string; blob: Blob }> {
  const res = await fetch(gwApi.mediaContentUrl(jobId), {
    headers: { Authorization: `Bearer ${bearerToken}` },
    signal,
  })
  if (!res.ok) {
    let message = `媒体加载失败 (${res.status})`
    try {
      const errBody = (await res.json()) as { message?: string; error?: { message?: string } }
      message = errBody?.message ?? errBody?.error?.message ?? message
    } catch {
      // ignore non-json error body
    }
    throw new Error(message)
  }
  const blob = await res.blob()
  const contentType = res.headers.get('content-type') ?? blob.type ?? 'application/octet-stream'
  const objectUrl = URL.createObjectURL(blob)
  return { objectUrl, contentType, blob }
}

function parseContentDispositionFilename(header: string | null, fallback: string): string {
  if (!header) return fallback
  const utf8Match = /filename\*=UTF-8''([^;\r\n]+)/i.exec(header)
  if (utf8Match?.[1]) {
    try {
      return decodeURIComponent(utf8Match[1].trim())
    } catch {
      return utf8Match[1].trim()
    }
  }
  const quotedMatch = /filename="([^"]+)"/i.exec(header)
  if (quotedMatch?.[1]) return quotedMatch[1].trim()
  const bareMatch = /filename=([^;\r\n]+)/i.exec(header)
  if (bareMatch?.[1]) return bareMatch[1].trim()
  return fallback
}

let refreshDownloadFlight: { sessionId: string; task: Promise<void> } | undefined

async function fetchWithBearerRetry(path: string): Promise<Response> {
  const auth = useAuthStore()
  const sessionId = auth.sessionId
  const sentToken = auth.accessToken
  if (!sentToken) {
    throw new Error('会话已失效，请重新登录')
  }
  const res = await fetch(path, {
    headers: { Authorization: `Bearer ${sentToken}` },
  })
  if (res.status !== 401 || !sessionId) {
    return res
  }
  try {
    if (auth.accessToken === sentToken) {
      if (refreshDownloadFlight?.sessionId !== sessionId) {
        const task = auth.refresh().finally(() => {
          if (refreshDownloadFlight?.task === task) refreshDownloadFlight = undefined
        })
        refreshDownloadFlight = { sessionId, task }
      }
      await refreshDownloadFlight.task
    }
    if (auth.sessionId !== sessionId || !auth.accessToken) {
      throw new Error('会话已失效，请重新登录')
    }
    return await fetch(path, {
      headers: { Authorization: `Bearer ${auth.accessToken}` },
    })
  } catch (err) {
    if (auth.sessionId === sessionId) auth.expire()
    throw err instanceof Error ? err : new Error('会话已失效，请重新登录')
  }
}

/**
 * Downloads a protected file (such as CSV export) using Authorization: Bearer header
 * and triggers browser download via Blob ObjectURL without putting JWT in the URL.
 */
export async function downloadAuthenticatedFile(path: string, fallbackFilename: string): Promise<string> {
  const res = await fetchWithBearerRetry(path)
  if (!res.ok) {
    let message = `导出失败 (${res.status})`
    try {
      const text = await res.text()
      const errBody = JSON.parse(text) as { message?: string; error?: { message?: string } }
      message = errBody?.message ?? errBody?.error?.message ?? message
    } catch {
      // ignore non-json error body
    }
    throw new Error(message)
  }
  const blob = await res.blob()
  const filename = parseContentDispositionFilename(res.headers.get('content-disposition'), fallbackFilename)
  const objectUrl = URL.createObjectURL(blob)
  const anchor = document.createElement('a')
  anchor.href = objectUrl
  anchor.download = filename
  document.body.appendChild(anchor)
  anchor.click()
  anchor.remove()
  setTimeout(() => URL.revokeObjectURL(objectUrl), 1000)
  return filename
}
