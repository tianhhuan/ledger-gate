<script setup lang="ts">
import { computed, h, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import type { ColumnDef, ExpandedState } from '@tanstack/vue-table'
import { ChevronDown, ChevronRight, Columns2, Copy, Download, Eye, Film, ImageIcon, KeyRound, MessageSquare, Play, RefreshCw, Send, Square, XCircle } from '@lucide/vue'
import { toast } from 'vue-sonner'
import GwAttemptTimeline from './GwAttemptTimeline.vue'
import { failureLocation } from './failureLocation'
import { gwApi } from '@/api/gw'
import type { Schema } from '@/api/types'
import { useAdminData } from '@/composables/useAdminData'
import { usePermission } from '@/composables/usePermission'
import { localTime } from '@/lib/admin'
import { useAuthStore } from '@/stores/auth'
import { estimateTokenCostNanoUsd, formatNanoUsd, type TokenUsageCounts } from '@/utils/gwPricing'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog'
import Input from '@/components/ui/input/Input.vue'
import SegmentedControl from '@/components/ui/segmented-control/SegmentedControl.vue'
import Switch from '@/components/ui/switch/Switch.vue'
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs'
import Textarea from '@/components/ui/textarea/Textarea.vue'
import DataTable from '@/components/shared/DataTable.vue'
import FilterBar from '@/components/shared/FilterBar.vue'
import LoadError from '@/components/shared/LoadError.vue'
import PageHeader from '@/components/shared/PageHeader.vue'
import PagedTable from '@/components/shared/PagedTable.vue'
import StatusBadge from '@/components/shared/StatusBadge.vue'
import TablePager from '@/components/shared/TablePager.vue'
import { confirm } from '@/components/shared/confirm'
import {
  fetchMediaBlobUrl,
  formatMs,
  formatProtocolFlow,
  gwBadge,
  gwColumn,
  gwLabel,
  gwMediaJobStatuses,
  gwMediaRouteTypes,
  gwPermissions,
  gwProtocols,
  gwRouteTypes,
} from './shared'

defineProps<{ title: string }>()

const route = useRoute()
const auth = useAuthStore()
const playgroundKey = ref('')
const { can } = usePermission()

const canReadLogs = computed(() => can(gwPermissions.usageLogRead))
const canReadJobs = computed(() => can(gwPermissions.mediaJobRead))
const canCancelJob = computed(() => can(gwPermissions.mediaJobCancel))
const canReadRoutes = computed(() => can(gwPermissions.routeRead))
const canReadCatalog = computed(() => can(gwPermissions.catalogRead))

const activeTab = ref<'logs' | 'media-jobs' | 'playground'>('playground')

const routesRes = useAdminData(
  null,
  signal => gwApi.listRoutes({ page: 1, pageSize: 100 }, signal),
  () => canReadRoutes.value,
)
const catalogRes = useAdminData(
  null,
  signal => gwApi.listCatalogModels({}, signal),
  () => canReadCatalog.value,
)
const enabledRoutes = computed(() => (routesRes.data.value?.items ?? []).filter(r => r.enabled))
const routeMap = computed(() => new Map(enabledRoutes.value.map(r => [r.modelCode, r])))

// ==================== TAB 1: SYNC USAGE LOGS ====================
const logFilters = reactive({
  routeType: '' as '' | Schema<'GwRouteType'>,
  inboundProtocol: '' as '' | Schema<'GwProtocol'>,
  upstreamProtocol: '' as '' | Schema<'GwProtocol'>,
  transcoded: '' as '' | 'true' | 'false',
  modelCode: '',
  statusCode: '',
  failedOnly: false,
  requestId: '',
  traceId: '',
  virtualKeyId: '',
  deptId: '',
  projectCode: '',
})
const logPage = ref(1)
const logPageSize = ref(20)
const expandedLogs = ref<ExpandedState>({})

const logQuery = computed(() => ({
  page: logPage.value,
  pageSize: logPageSize.value,
  routeType: logFilters.routeType || undefined,
  inboundProtocol: logFilters.inboundProtocol || undefined,
  upstreamProtocol: logFilters.upstreamProtocol || undefined,
  transcoded: logFilters.transcoded === '' ? undefined : logFilters.transcoded === 'true',
  modelCode: logFilters.modelCode.trim() || undefined,
  failedOnly: logFilters.failedOnly || undefined,
  requestId: logFilters.requestId.trim() || undefined,
  traceId: logFilters.traceId.trim() || undefined,
  statusCode: logFilters.statusCode.trim() ? Number(logFilters.statusCode.trim()) : undefined,
  virtualKeyId: logFilters.virtualKeyId.trim() || undefined,
  deptId: logFilters.deptId.trim() || undefined,
  projectCode: logFilters.projectCode.trim() || undefined,
}))

const logsRes = useAdminData(
  logQuery,
  signal => gwApi.listUsageLogs(logQuery.value, signal),
  () => canReadLogs.value,
)

function resetLogFilters() {
  logFilters.routeType = ''
  logFilters.inboundProtocol = ''
  logFilters.upstreamProtocol = ''
  logFilters.transcoded = ''
  logFilters.modelCode = ''
  logFilters.statusCode = ''
  logFilters.failedOnly = false
  logFilters.requestId = ''
  logFilters.traceId = ''
  logFilters.virtualKeyId = ''
  logFilters.deptId = ''
  logFilters.projectCode = ''
  logPage.value = 1
}

function toggleExpandLog(id: string) {
  const current = typeof expandedLogs.value === 'object' ? { ...expandedLogs.value } : {}
  current[id] = !current[id]
  expandedLogs.value = current
}

async function copyTraceId(traceId: string) {
  try {
    if (navigator.clipboard) {
      await navigator.clipboard.writeText(traceId)
    } else {
      const focused = document.activeElement
      const field = document.createElement('textarea')
      field.value = traceId
      field.readOnly = true
      field.className = 'fixed left-0 top-0 opacity-0'
      document.body.append(field)
      try {
        field.select()
        if (!document.execCommand('copy')) throw new Error('Copy failed')
      } finally {
        field.remove()
        if (focused instanceof HTMLElement) focused.focus({ preventScroll: true })
      }
    }
    toast.success('已复制 Trace ID')
  } catch {
    toast.error('复制失败，请手动复制 Trace ID')
  }
}

const logColumns = computed<ColumnDef<Schema<'GwUsageLog'>>[]>(() => [
  gwColumn('expand', '', row => {
    const isOpen = typeof expandedLogs.value === 'object' && !!expandedLogs.value[row.id]
    return h(Button, {
      size: 'sm',
      variant: 'ghost',
      ariaLabel: isOpen ? '收起详情' : '展开详情',
      onClick: () => toggleExpandLog(row.id),
    }, () => h(isOpen ? ChevronDown : ChevronRight, { class: 'size-4' }))
  }),
  gwColumn('occurredAt', '时间', row => h('span', { class: 'text-xs text-muted-foreground tabular-nums' }, localTime(row.occurredAt))),
  gwColumn('traceId', 'Trace ID', row => {
    const traceId = row.traceId
    return traceId ? h(Button, {
      size: 'sm',
      variant: 'ghost',
      class: 'h-auto px-1.5 font-mono text-xs',
      title: `复制 Trace ID ${traceId}`,
      onClick: () => copyTraceId(traceId),
    }, () => [traceId, h(Copy, { class: 'size-3.5', 'aria-hidden': 'true' })]) : '-'
  }),
  gwColumn('flow', '协议流向', row =>
    h(StatusBadge, {
      label: formatProtocolFlow(row.inboundProtocol, row.upstreamProtocol),
      colorTag: row.transcoded ? 'warning' : 'success',
    })),
  gwColumn('model', '模型 / 能力域', row =>
    h('div', { class: 'flex items-center gap-2' }, [
      h('span', { class: 'font-mono text-xs font-medium' }, row.modelCode),
      gwBadge(row.routeType),
    ])),
  gwColumn('project', '项目', row =>
    row.projectCode
      ? h('span', { class: 'rounded bg-muted px-1.5 py-0.5 font-mono text-xs' }, row.projectCode)
      : h('span', { class: 'text-xs text-muted-foreground' }, '—')),
  gwColumn('status', '状态 / 归因', row =>
    h('div', { class: 'flex items-center gap-1.5' }, [
      h(StatusBadge, {
        label: String(row.statusCode),
        colorTag: !failureLocation(row) && row.statusCode >= 200 && row.statusCode < 300 ? 'success' : 'danger',
      }),
      (row.diagnostics?.attempts.length ?? 0) > 1
        ? h('span', { class: 'text-xs text-muted-foreground' }, `重试 ${row.diagnostics!.attempts.length - 1} 次`) : null,
      failureLocation(row) ? h('span', { class: 'text-xs text-destructive' }, failureLocation(row)) : null,
    ])),
  gwColumn('latency', 'TTFT / 总耗时', row =>
    h('span', { class: 'text-xs tabular-nums text-muted-foreground' }, `${formatMs(row.ttftMs)} / ${formatMs(row.durationMs)}`)),
  gwColumn('cost', '费用', row =>
    h('div', { class: 'text-xs tabular-nums' }, [
      h('div', { class: 'font-semibold' }, formatNanoUsd(row.billedNanoUsd)),
      row.upstreamCostNanoUsd !== undefined
        ? h('div', { class: 'text-muted-foreground' }, `采购 ${formatNanoUsd(row.upstreamCostNanoUsd)}`)
        : null,
    ])),
])

// ==================== TAB 2: ASYNC MEDIA JOBS ====================
const jobFilters = reactive({
  status: '' as '' | Schema<'GwMediaJobStatus'>,
  routeType: '' as '' | Schema<'GwMediaRouteType'>,
  inboundProtocol: '' as '' | Schema<'GwProtocol'>,
  upstreamProtocol: '' as '' | Schema<'GwProtocol'>,
  modelCode: '',
})
const jobPage = ref(1)
const jobPageSize = ref(20)
const jobQuery = computed(() => ({
  page: jobPage.value,
  pageSize: jobPageSize.value,
  status: jobFilters.status || undefined,
  routeType: jobFilters.routeType || undefined,
  inboundProtocol: jobFilters.inboundProtocol || undefined,
  upstreamProtocol: jobFilters.upstreamProtocol || undefined,
  modelCode: jobFilters.modelCode.trim() || undefined,
}))

const jobsRes = useAdminData(
  jobQuery,
  signal => gwApi.listMediaJobs(jobQuery.value, signal),
  () => canReadJobs.value,
)

function resetJobFilters() {
  jobFilters.status = ''
  jobFilters.routeType = ''
  jobFilters.inboundProtocol = ''
  jobFilters.upstreamProtocol = ''
  jobFilters.modelCode = ''
  jobPage.value = 1
}

// Authenticated Media Preview Modal (with strict ObjectURL cleanup)
const previewOpen = ref(false)
const previewJob = ref<Schema<'GwMediaJob'> | null>(null)
const previewLoading = ref(false)
const previewError = ref('')
const previewObjectUrl = ref<string | null>(null)
const previewContentType = ref('')

function revokePreviewUrl() {
  if (previewObjectUrl.value) {
    URL.revokeObjectURL(previewObjectUrl.value)
    previewObjectUrl.value = null
  }
}

watch(previewOpen, isOpen => {
  if (!isOpen) revokePreviewUrl()
})

async function openMediaPreview(row: Schema<'GwMediaJob'>) {
  revokePreviewUrl()
  previewJob.value = row
  previewError.value = ''
  previewContentType.value = ''
  previewOpen.value = true
  if (!row.contentAvailable || !auth.accessToken) return
  previewLoading.value = true
  try {
    const res = await fetchMediaBlobUrl(row.jobId, auth.accessToken)
    previewObjectUrl.value = res.objectUrl
    previewContentType.value = res.contentType
  } catch (err) {
    previewError.value = err instanceof Error ? err.message : '加载媒体产物失败'
  } finally {
    previewLoading.value = false
  }
}

function downloadPreview() {
  if (!previewObjectUrl.value || !previewJob.value) return
  const a = document.createElement('a')
  a.href = previewObjectUrl.value
  a.download = `${previewJob.value.jobId}.${previewJob.value.routeType === 'VIDEO' ? 'mp4' : 'png'}`
  a.click()
}

async function handleCancelJob(row: Schema<'GwMediaJob'>) {
  const ok = await confirm({
    title: `取消媒体任务「${row.jobId}」？`,
    description: '将请求取消排队或执行中的媒体生成任务，并按最终结算结果释放或核销账本 Hold。',
    confirmLabel: '确认取消',
    destructive: true,
  })
  if (!ok) return
  try {
    await gwApi.cancelMediaJob({ jobId: row.jobId })
    toast.success('已请求取消任务')
    jobsRes.refresh()
  } catch (err) {
    toast.error(err instanceof Error ? err.message : '取消失败')
  }
}

const jobColumns = computed<ColumnDef<Schema<'GwMediaJob'>>[]>(() => [
  gwColumn('jobId', '任务 ID / 模型', row =>
    h('div', { class: 'space-y-0.5' }, [
      h('div', { class: 'font-mono text-xs font-medium' }, row.jobId),
      h('div', { class: 'flex items-center gap-1.5 text-xs text-muted-foreground' }, [
        gwBadge(row.routeType),
        h('span', { class: 'font-mono' }, row.modelCode),
      ]),
    ])),
  gwColumn('flow', '协议流向', row =>
    h('span', { class: 'text-xs' }, formatProtocolFlow(row.inboundProtocol, row.upstreamProtocol))),
  gwColumn('status', '状态与进度', row =>
    h('div', { class: 'space-y-1 min-w-28' }, [
      h('div', { class: 'flex items-center gap-1.5' }, [
        gwBadge(row.status),
        row.failureCategory ? gwBadge(row.failureCategory) : null,
      ]),
      row.progressPct !== null
        ? h('div', { class: 'h-1.5 w-full overflow-hidden rounded-full bg-muted' }, [
            h('div', { class: 'h-full bg-primary transition-all', style: { width: `${row.progressPct}%` } }),
          ])
        : null,
    ])),
  gwColumn('cost', '预估 / 实结费用', row =>
    h('div', { class: 'text-xs tabular-nums space-y-0.5' }, [
      h('div', `实结: ${row.billedNanoUsd ? formatNanoUsd(row.billedNanoUsd) : '待结算'}`),
      h('div', { class: 'text-muted-foreground' }, `预估: ${formatNanoUsd(row.estimatedCostNanoUsd)}`),
      row.ledgerHoldId ? h('div', { class: 'font-mono text-[11px] text-muted-foreground' }, `Hold #${row.ledgerHoldId}`) : null,
    ])),
  gwColumn('createdAt', '创建时间', row => h('span', { class: 'text-xs text-muted-foreground' }, localTime(row.createdAt))),
  gwColumn('actions', '操作', row => {
    const btns = []
    if (row.contentAvailable) {
      btns.push(h(Button, { size: 'sm', variant: 'outline', onClick: () => openMediaPreview(row) }, () => [
        h(Eye, { class: 'size-3.5' }),
        '预览产物',
      ]))
    }
    if (canCancelJob.value && (row.status === 'QUEUED' || row.status === 'RUNNING')) {
      btns.push(h(Button, { size: 'sm', variant: 'outline', class: 'text-danger', onClick: () => handleCancelJob(row) }, () => [
        h(XCircle, { class: 'size-3.5' }),
        '取消',
      ]))
    }
    return h('div', { class: 'flex flex-wrap gap-1.5' }, btns)
  }),
])

// ==================== TAB 3: MULTIMODAL PLAYGROUND ====================
const pgMode = ref<'chat' | 'image' | 'video'>('chat')
const pgModeOptions = [
  { value: 'chat', label: '多协议对话 (Chat)' },
  { value: 'image', label: '文生图 (Image)' },
  { value: 'video', label: '文生视频 (Video)' },
] as const

function modelsByType(type: Schema<'GwRouteType'>): string[] {
  const fromCatalog = (catalogRes.data.value ?? []).filter(m => m.routeType === type).map(m => m.modelCode)
  const fromRoutes = enabledRoutes.value.filter(r => r.routeType === type).map(r => r.modelCode)
  return Array.from(new Set([...fromRoutes, ...fromCatalog]))
}

const chatModels = computed(() => modelsByType('CHAT'))
const imageModels = computed(() => modelsByType('IMAGE'))
const videoModels = computed(() => modelsByType('VIDEO'))

// Chat Playground State (Single / Dual Comparison)
type ChatInboundProtocol = 'OPENAI' | 'OPENAI_RESPONSES' | 'ANTHROPIC' | 'GEMINI'

const chatInboundOptions: { value: ChatInboundProtocol; label: string }[] = [
  { value: 'OPENAI', label: 'OpenAI Chat (/v1/chat/completions)' },
  { value: 'OPENAI_RESPONSES', label: 'OpenAI Responses (/v1/responses)' },
  { value: 'ANTHROPIC', label: 'Anthropic (/v1/messages)' },
  { value: 'GEMINI', label: 'Gemini (:streamGenerateContent)' },
]

interface ChatLaneState {
  label: string
  model: string
  protocol: ChatInboundProtocol
  sending: boolean
  thinking: string
  answer: string
  error: string
  ttftMs: number | null
  totalMs: number | null
  usage: TokenUsageCounts | null
  abort?: AbortController
}

function createLane(label: string, protocol: ChatInboundProtocol): ChatLaneState {
  return {
    label,
    model: '',
    protocol,
    sending: false,
    thinking: '',
    answer: '',
    error: '',
    ttftMs: null,
    totalMs: null,
    usage: null,
  }
}

const compareMode = ref(false)
const chatSystemPrompt = ref('')
const chatPrompt = ref('')
const chatTemperature = ref('')
const chatMaxTokens = ref('2048')
const leftLane = reactive(createLane('模型 A', 'OPENAI'))
const rightLane = reactive(createLane('模型 B', 'ANTHROPIC'))

const activeLanes = computed(() => (compareMode.value ? [leftLane, rightLane] : [leftLane]))
const anyChatSending = computed(() => activeLanes.value.some(l => l.sending))

watch(chatModels, list => {
  if (!leftLane.model && list.length > 0) leftLane.model = list[0]!
  if (!rightLane.model && list.length > 0) rightLane.model = list[1] ?? list[0]!
}, { immediate: true })

function applyRouteQueryModel() {
  const modelParam = typeof route.query.model === 'string' ? route.query.model.trim() : ''
  if (!modelParam) return
  activeTab.value = 'playground'
  const rt = typeof route.query.routeType === 'string' ? route.query.routeType : ''
  if (rt === 'IMAGE') {
    pgMode.value = 'image'
    imageModel.value = modelParam
  } else if (rt === 'VIDEO') {
    pgMode.value = 'video'
    videoModel.value = modelParam
  } else {
    pgMode.value = 'chat'
    leftLane.model = modelParam
  }
}

watch(() => [route.query.model, route.query.routeType], () => applyRouteQueryModel(), { immediate: true })

function laneCostEstimate(lane: ChatLaneState): { costNanoUsd: string; tieredApplied: boolean } | null {
  if (!lane.usage) return null
  const schedule = routeMap.value.get(lane.model)
  if (!schedule || schedule.pricingMode !== 'TOKEN') return null
  return estimateTokenCostNanoUsd(lane.usage, {
    inputPriceNanoUsdPerMillionTokens: schedule.inputPriceNanoUsdPerMillionTokens ?? '0',
    outputPriceNanoUsdPerMillionTokens: schedule.outputPriceNanoUsdPerMillionTokens ?? '0',
    reasoningPriceNanoUsdPerMillionTokens: schedule.reasoningPriceNanoUsdPerMillionTokens,
    cacheReadPriceNanoUsdPerMillionTokens: schedule.cacheReadPriceNanoUsdPerMillionTokens ?? '0',
    cacheWritePriceNanoUsdPerMillionTokens: schedule.cacheWritePriceNanoUsdPerMillionTokens ?? '0',
    tieredPricing: schedule.tieredPricing,
  })
}

function protocolDisplayName(p: ChatInboundProtocol): string {
  return chatInboundOptions.find(opt => opt.value === p)?.label.split(' ')[0] ?? p
}

function stopLane(lane: ChatLaneState) {
  lane.abort?.abort()
}

function stopAllChats() {
  leftLane.abort?.abort()
  rightLane.abort?.abort()
}

function parseChatDeltaAndUsage(protocol: ChatInboundProtocol, json: Record<string, unknown>, lane: ChatLaneState, markFirstToken: () => void) {
  if (protocol === 'OPENAI') {
    const choices = json.choices as { delta?: { content?: string; reasoning_content?: string } }[] | undefined
    const delta = choices?.[0]?.delta
    if (delta?.reasoning_content) {
      markFirstToken()
      lane.thinking += delta.reasoning_content
    }
    if (delta?.content) {
      markFirstToken()
      lane.answer += delta.content
    }
    const u = json.usage as {
      prompt_tokens?: number
      completion_tokens?: number
      cache_creation_input_tokens?: number
      prompt_tokens_details?: { cached_tokens?: number }
      completion_tokens_details?: { reasoning_tokens?: number }
    } | undefined
    if (u) {
      const cacheRead = u.prompt_tokens_details?.cached_tokens ?? 0
      const cacheWrite = u.cache_creation_input_tokens ?? 0
      const reasoning = u.completion_tokens_details?.reasoning_tokens ?? 0
      lane.usage = {
        inputTokens: Math.max(0, (u.prompt_tokens ?? 0) - cacheRead - cacheWrite),
        outputTokens: Math.max(0, (u.completion_tokens ?? 0) - reasoning),
        reasoningTokens: reasoning,
        cacheReadTokens: cacheRead,
        cacheWriteTokens: cacheWrite,
      }
    }
    return
  }

  if (protocol === 'OPENAI_RESPONSES') {
    const eventType = json.type as string | undefined
    if (eventType === 'response.reasoning_summary_text.delta' && typeof json.delta === 'string') {
      markFirstToken()
      lane.thinking += json.delta
    } else if (eventType === 'response.output_text.delta' && typeof json.delta === 'string') {
      markFirstToken()
      lane.answer += json.delta
    } else if (eventType === 'response.completed') {
      const resp = json.response as {
        usage?: {
          input_tokens?: number
          output_tokens?: number
          input_tokens_details?: { cached_tokens?: number }
          output_tokens_details?: { reasoning_tokens?: number }
        }
      } | undefined
      const u = resp?.usage
      if (u) {
        const cacheRead = u.input_tokens_details?.cached_tokens ?? 0
        const reasoning = u.output_tokens_details?.reasoning_tokens ?? 0
        lane.usage = {
          inputTokens: Math.max(0, (u.input_tokens ?? 0) - cacheRead),
          outputTokens: Math.max(0, (u.output_tokens ?? 0) - reasoning),
          reasoningTokens: reasoning,
          cacheReadTokens: cacheRead,
          cacheWriteTokens: 0,
        }
      }
    }
    return
  }

  if (protocol === 'ANTHROPIC') {
    if (json.type === 'content_block_delta') {
      const delta = json.delta as { type?: string; text?: string; thinking?: string } | undefined
      if (delta?.type === 'thinking_delta' && delta.thinking) {
        markFirstToken()
        lane.thinking += delta.thinking
      } else if (delta?.type === 'text_delta' && delta.text) {
        markFirstToken()
        lane.answer += delta.text
      }
    } else if (json.type === 'message_start') {
      const u = (json.message as { usage?: { input_tokens?: number; cache_read_input_tokens?: number; cache_creation_input_tokens?: number } } | undefined)?.usage
      if (u) {
        lane.usage = {
          inputTokens: u.input_tokens ?? 0,
          outputTokens: lane.usage?.outputTokens ?? 0,
          reasoningTokens: lane.usage?.reasoningTokens ?? 0,
          cacheReadTokens: u.cache_read_input_tokens ?? 0,
          cacheWriteTokens: u.cache_creation_input_tokens ?? 0,
        }
      }
    } else if (json.type === 'message_delta') {
      const u = json.usage as {
        input_tokens?: number
        output_tokens?: number
        cache_read_input_tokens?: number
        cache_creation_input_tokens?: number
      } | undefined
      if (u) {
        lane.usage = {
          inputTokens: u.input_tokens ?? lane.usage?.inputTokens ?? 0,
          outputTokens: u.output_tokens ?? lane.usage?.outputTokens ?? 0,
          reasoningTokens: lane.usage?.reasoningTokens ?? 0,
          cacheReadTokens: u.cache_read_input_tokens ?? lane.usage?.cacheReadTokens ?? 0,
          cacheWriteTokens: u.cache_creation_input_tokens ?? lane.usage?.cacheWriteTokens ?? 0,
        }
      }
    }
    return
  }

  // GEMINI
  const candidates = json.candidates as { content?: { parts?: { text?: string; thought?: boolean }[] } }[] | undefined
  const parts = candidates?.[0]?.content?.parts ?? []
  for (const part of parts) {
    if (part.text) {
      markFirstToken()
      if (part.thought) lane.thinking += part.text
      else lane.answer += part.text
    }
  }
  const u = json.usageMetadata as {
    promptTokenCount?: number
    candidatesTokenCount?: number
    thoughtsTokenCount?: number
    cachedContentTokenCount?: number
  } | undefined
  if (u) {
    const cacheRead = u.cachedContentTokenCount ?? 0
    lane.usage = {
      inputTokens: Math.max(0, (u.promptTokenCount ?? 0) - cacheRead),
      outputTokens: u.candidatesTokenCount ?? 0,
      reasoningTokens: u.thoughtsTokenCount ?? 0,
      cacheReadTokens: cacheRead,
      cacheWriteTokens: 0,
    }
  }
}

async function runChatLane(lane: ChatLaneState, key: string, prompt: string) {
  const model = lane.model.trim()
  if (!model) {
    lane.error = '请选择或输入模型编码'
    return
  }

  lane.abort?.abort()
  lane.abort = new AbortController()
  lane.sending = true
  lane.thinking = ''
  lane.answer = ''
  lane.error = ''
  lane.ttftMs = null
  lane.totalMs = null
  lane.usage = null

  const startAt = performance.now()
  const markFirstToken = () => {
    if (lane.ttftMs === null) lane.ttftMs = Math.round(performance.now() - startAt)
  }

  const system = chatSystemPrompt.value.trim()
  const tempRaw = chatTemperature.value.trim()
  const temp = tempRaw !== '' && Number.isFinite(Number(tempRaw)) ? Number(tempRaw) : undefined
  const maxRaw = chatMaxTokens.value.trim()
  const maxTokens = maxRaw !== '' && Number.isFinite(Number(maxRaw)) && Number(maxRaw) > 0
    ? Math.floor(Number(maxRaw))
    : undefined

  try {
    let url = '/v1/chat/completions'
    const headers: Record<string, string> = { 'Content-Type': 'application/json' }
    let payload: unknown

    if (lane.protocol === 'OPENAI') {
      headers.Authorization = `Bearer ${key}`
      const messages = system
        ? [{ role: 'system', content: system }, { role: 'user', content: prompt }]
        : [{ role: 'user', content: prompt }]
      payload = {
        model,
        messages,
        ...(temp !== undefined ? { temperature: temp } : {}),
        ...(maxTokens !== undefined ? { max_tokens: maxTokens } : {}),
        stream: true,
        stream_options: { include_usage: true },
      }
    } else if (lane.protocol === 'OPENAI_RESPONSES') {
      url = '/v1/responses'
      headers.Authorization = `Bearer ${key}`
      payload = {
        model,
        input: prompt,
        ...(system ? { instructions: system } : {}),
        ...(temp !== undefined ? { temperature: temp } : {}),
        ...(maxTokens !== undefined ? { max_output_tokens: maxTokens } : {}),
        stream: true,
      }
    } else if (lane.protocol === 'ANTHROPIC') {
      url = '/v1/messages'
      headers['x-api-key'] = key
      headers['anthropic-version'] = '2023-06-01'
      payload = {
        model,
        max_tokens: maxTokens ?? 2048,
        ...(system ? { system } : {}),
        ...(temp !== undefined ? { temperature: temp } : {}),
        messages: [{ role: 'user', content: prompt }],
        stream: true,
      }
    } else {
      url = `/v1beta/models/${encodeURIComponent(model)}:streamGenerateContent?alt=sse`
      headers['x-goog-api-key'] = key
      const generationConfig: Record<string, number> = {}
      if (temp !== undefined) generationConfig.temperature = temp
      if (maxTokens !== undefined) generationConfig.maxOutputTokens = maxTokens
      payload = {
        ...(system ? { systemInstruction: { parts: [{ text: system }] } } : {}),
        contents: [{ role: 'user', parts: [{ text: prompt }] }],
        ...(Object.keys(generationConfig).length > 0 ? { generationConfig } : {}),
      }
    }

    const res = await fetch(url, {
      method: 'POST',
      headers,
      body: JSON.stringify(payload),
      signal: lane.abort.signal,
    })

    if (!res.ok) {
      throw new Error(`HTTP ${res.status}: ${await res.text()}`)
    }
    if (!res.body) throw new Error('响应体为空')

    const reader = res.body.getReader()
    const decoder = new TextDecoder()
    let buffer = ''

    while (true) {
      const { value, done } = await reader.read()
      if (done) break
      buffer += decoder.decode(value, { stream: true })
      const lines = buffer.split(/\r?\n/)
      buffer = lines.pop() ?? ''

      for (const line of lines) {
        if (!line.startsWith('data:')) continue
        const raw = line.slice(5).trim()
        if (!raw || raw === '[DONE]') continue
        try {
          const json = JSON.parse(raw) as Record<string, unknown>
          parseChatDeltaAndUsage(lane.protocol, json, lane, markFirstToken)
        } catch {
          // ignore malformed partial json
        }
      }
    }
    lane.totalMs = Math.round(performance.now() - startAt)
  } catch (err) {
    if ((err as { name?: string })?.name !== 'AbortError') {
      lane.error = err instanceof Error ? err.message : '调用失败'
    } else {
      lane.totalMs = Math.round(performance.now() - startAt)
    }
  } finally {
    lane.sending = false
  }
}

async function sendChat() {
  const key = playgroundKey.value.trim()
  if (!key) {
    toast.error('请先选择或粘贴 sk-hub-* 虚拟密钥')
    return
  }
  const prompt = chatPrompt.value.trim()
  if (!prompt) {
    toast.error('请输入提示词')
    return
  }
  if (compareMode.value) {
    await Promise.all([runChatLane(leftLane, key, prompt), runChatLane(rightLane, key, prompt)])
  } else {
    await runChatLane(leftLane, key, prompt)
  }
}

// Image Playground State
const imageModel = ref('')
const imageSize = ref('1024x1024')
const imageQuality = ref('standard')
const imagePrompt = ref('')
const imageLoading = ref(false)
const imageResultUrl = ref<string | null>(null)
const imageDurationMs = ref<number | null>(null)
const imageError = ref('')

watch(imageModels, list => {
  if (!imageModel.value && list.length > 0) imageModel.value = list[0]!
}, { immediate: true })

function revokeImageResultUrl() {
  if (imageResultUrl.value && imageResultUrl.value.startsWith('blob:')) {
    URL.revokeObjectURL(imageResultUrl.value)
  }
  imageResultUrl.value = null
}

async function generateImage() {
  const key = playgroundKey.value.trim()
  if (!key) {
    toast.error('请先选择或粘贴 sk-hub-* 虚拟密钥')
    return
  }
  if (!imageModel.value.trim() || !imagePrompt.value.trim()) {
    toast.error('请输入图像模型与提示词')
    return
  }
  revokeImageResultUrl()
  imageLoading.value = true
  imageError.value = ''
  imageDurationMs.value = null
  const startAt = performance.now()
  try {
    const res = await fetch('/v1/images/generations', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${key}`,
      },
      body: JSON.stringify({
        model: imageModel.value.trim(),
        prompt: imagePrompt.value.trim(),
        size: imageSize.value,
        quality: imageQuality.value,
        n: 1,
      }),
    })
    if (!res.ok) throw new Error(`HTTP ${res.status}: ${await res.text()}`)
    const data = (await res.json()) as {
      data?: { b64_json?: string; url?: string }[]
      id?: string
      jobId?: string
    }
    const first = data.data?.[0]
    if (first?.b64_json) {
      imageResultUrl.value = `data:image/png;base64,${first.b64_json}`
    } else if (first?.url) {
      imageResultUrl.value = first.url
    } else if (data.jobId || data.id) {
      const fetched = await fetchMediaBlobUrl(data.jobId ?? data.id!, key)
      imageResultUrl.value = fetched.objectUrl
    }
    imageDurationMs.value = Math.round(performance.now() - startAt)
  } catch (err) {
    imageError.value = err instanceof Error ? err.message : '生图失败'
  } finally {
    imageLoading.value = false
  }
}

// Video Playground State
const videoModel = ref('')
const videoProtocol = ref<'OPENAI' | 'GEMINI'>('OPENAI')
const videoDuration = ref('5')
const videoResolution = ref('720p')
const videoAudio = ref(false)
const videoPrompt = ref('')
const videoSubmitting = ref(false)
const videoJobId = ref('')
const videoJobStatus = ref('')
const videoProgress = ref<number | null>(null)
const videoError = ref('')
const videoBlobUrl = ref<string | null>(null)
let videoPollTimer: ReturnType<typeof setTimeout> | undefined

watch(videoModels, list => {
  if (!videoModel.value && list.length > 0) videoModel.value = list[0]!
}, { immediate: true })

function revokeVideoBlobUrl() {
  if (videoBlobUrl.value) {
    URL.revokeObjectURL(videoBlobUrl.value)
    videoBlobUrl.value = null
  }
}

function stopVideoPolling() {
  if (videoPollTimer) {
    clearTimeout(videoPollTimer)
    videoPollTimer = undefined
  }
}

async function pollVideoStatus(jobId: string, protocol: 'OPENAI' | 'GEMINI', key: string) {
  try {
    const url = protocol === 'OPENAI'
      ? `/v1/videos/${encodeURIComponent(jobId)}`
      : `/v1beta/operations/${encodeURIComponent(jobId)}`
    const headers: Record<string, string> = protocol === 'OPENAI'
      ? { Authorization: `Bearer ${key}` }
      : { 'x-goog-api-key': key }
    const res = await fetch(url, { headers })
    if (!res.ok) throw new Error(`轮询失败 (${res.status})`)
    const data = (await res.json()) as {
      status?: string
      progress?: number
      done?: boolean
      error?: { message?: string }
    }

    if (protocol === 'OPENAI') {
      videoJobStatus.value = data.status ?? 'RUNNING'
      videoProgress.value = data.progress ?? null
      if (data.status === 'completed' || data.status === 'SUCCEEDED') {
        const fetched = await fetchMediaBlobUrl(jobId, key)
        videoBlobUrl.value = fetched.objectUrl
        return
      }
      if (data.status === 'failed' || data.status === 'FAILED' || data.status === 'CANCELED') {
        videoError.value = data.error?.message ?? '视频生成失败'
        return
      }
    } else {
      videoJobStatus.value = data.done ? 'SUCCEEDED' : 'RUNNING'
      if (data.done) {
        if (data.error) {
          videoError.value = data.error.message ?? '视频生成失败'
        } else {
          const fetched = await fetchMediaBlobUrl(jobId, key)
          videoBlobUrl.value = fetched.objectUrl
        }
        return
      }
    }
    videoPollTimer = setTimeout(() => void pollVideoStatus(jobId, protocol, key), 3000)
  } catch (err) {
    videoError.value = err instanceof Error ? err.message : '轮询状态失败'
  }
}

async function submitVideo() {
  const key = playgroundKey.value.trim()
  if (!key) {
    toast.error('请先选择或粘贴 sk-hub-* 虚拟密钥')
    return
  }
  if (!videoModel.value.trim() || !videoPrompt.value.trim()) {
    toast.error('请输入视频模型与提示词')
    return
  }
  stopVideoPolling()
  revokeVideoBlobUrl()
  videoSubmitting.value = true
  videoError.value = ''
  videoJobId.value = ''
  videoJobStatus.value = 'QUEUED'
  videoProgress.value = 0

  try {
    const model = videoModel.value.trim()
    let res: Response
    if (videoProtocol.value === 'OPENAI') {
      res = await fetch('/v1/videos', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${key}` },
        body: JSON.stringify({
          model,
          prompt: videoPrompt.value.trim(),
          seconds: Number(videoDuration.value) || 5,
          size: videoResolution.value,
          audio: videoAudio.value,
        }),
      })
    } else {
      res = await fetch(`/v1beta/models/${encodeURIComponent(model)}:predictLongRunning`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'x-goog-api-key': key },
        body: JSON.stringify({
          instances: [{ prompt: videoPrompt.value.trim() }],
          parameters: {
            durationSeconds: Number(videoDuration.value) || 5,
            resolution: videoResolution.value,
            generateAudio: videoAudio.value,
          },
        }),
      })
    }
    if (!res.ok) throw new Error(`HTTP ${res.status}: ${await res.text()}`)
    const data = (await res.json()) as { id?: string; name?: string; jobId?: string }
    const jobId = data.jobId ?? data.id ?? data.name?.split('/').pop() ?? ''
    if (!jobId) throw new Error('未返回任务 ID')
    videoJobId.value = jobId
    videoPollTimer = setTimeout(() => void pollVideoStatus(jobId, videoProtocol.value, key), 2000)
  } catch (err) {
    videoError.value = err instanceof Error ? err.message : '提交视频任务失败'
    videoJobStatus.value = 'FAILED'
  } finally {
    videoSubmitting.value = false
  }
}

onBeforeUnmount(() => {
  stopAllChats()
  stopVideoPolling()
  revokePreviewUrl()
  revokeImageResultUrl()
  revokeVideoBlobUrl()
})
</script>

<template>
  <div class="space-y-5">
    <PageHeader :title="title" description="同步调用流水、异步媒体任务监控与多模态多协议 Playground" />

    <Tabs v-model="activeTab" class="space-y-4">
      <TabsList>
        <TabsTrigger v-if="canReadLogs" value="logs">同步调用流水</TabsTrigger>
        <TabsTrigger v-if="canReadJobs" value="media-jobs">异步媒体任务</TabsTrigger>
        <TabsTrigger value="playground">多模态 Playground</TabsTrigger>
      </TabsList>

      <!-- Tab 1: Sync Usage Logs -->
      <TabsContent v-if="canReadLogs" value="logs" class="space-y-4">
        <div class="flex flex-wrap items-center justify-between gap-2">
          <FilterBar @apply="logPage = 1; logsRes.refresh()" @reset="resetLogFilters">
            <select v-model="logFilters.routeType" aria-label="能力域" class="h-9 rounded-md border border-input bg-background px-2.5 text-xs">
              <option value="">全部能力</option>
              <option v-for="rt in gwRouteTypes" :key="rt" :value="rt">{{ gwLabel(rt) }}</option>
            </select>
            <select v-model="logFilters.inboundProtocol" aria-label="入站协议" class="h-9 rounded-md border border-input bg-background px-2.5 text-xs">
              <option value="">全部入站</option>
              <option v-for="p in gwProtocols" :key="p" :value="p">{{ gwLabel(p) }}</option>
            </select>
            <select v-model="logFilters.upstreamProtocol" aria-label="上游协议" class="h-9 rounded-md border border-input bg-background px-2.5 text-xs">
              <option value="">全部上游</option>
              <option v-for="p in gwProtocols" :key="p" :value="p">{{ gwLabel(p) }}</option>
            </select>
            <select v-model="logFilters.transcoded" aria-label="是否跨协议" class="h-9 rounded-md border border-input bg-background px-2.5 text-xs">
              <option value="">全部流向</option>
              <option value="true">仅跨协议转换</option>
              <option value="false">仅同协议直通</option>
            </select>
            <Input v-model="logFilters.modelCode" placeholder="模型编码" class="w-36" />
            <Input v-model="logFilters.projectCode" placeholder="项目编码" class="w-36 font-mono text-xs" />
            <Input v-model="logFilters.requestId" aria-label="请求 ID" placeholder="请求 ID" class="w-40" />
            <Input v-model="logFilters.traceId" aria-label="Trace ID" placeholder="Trace ID" class="w-40" />
            <label class="flex items-center gap-2 text-xs"><input v-model="logFilters.failedOnly" type="checkbox" />仅失败（含断流）</label>
            <Input v-model="logFilters.statusCode" placeholder="状态码" class="w-24" />
          </FilterBar>
          <Button variant="outline" :disabled="logsRes.pending.value" @click="logsRes.refresh()">
            <RefreshCw class="size-4" :class="{ 'animate-spin': logsRes.pending.value }" />
            刷新
          </Button>
        </div>

        <LoadError :message="logsRes.error.value" :retry="logsRes.refresh" />

        <DataTable
          v-model:expanded="expandedLogs"
          :data="logsRes.data.value?.items ?? []"
          :columns="logColumns"
          :get-row-id="row => row.id"
          :loading="logsRes.pending.value"
          label="同步调用流水"
          manual-sorting
        >
          <template #details="{ item }">
            <div class="grid gap-3 rounded-lg bg-muted/40 p-3 text-xs sm:grid-cols-2 lg:grid-cols-4">
              <div>
                <p class="text-muted-foreground">请求 ID / 密钥 / 部门</p>
                <p class="mt-1 font-mono">{{ item.requestId }}</p>
                <p class="text-muted-foreground">Key #{{ item.virtualKeyId }} · Dept #{{ item.deptId }}</p>
                <p v-if="item.projectCode" class="font-mono text-muted-foreground">项目: {{ item.projectCode }}</p>
              </div>
              <div>
                <p class="text-muted-foreground">Trace ID</p>
                <Button
                  v-if="item.traceId"
                  size="sm"
                  variant="ghost"
                  class="h-auto px-0 font-mono text-xs"
                  :title="`复制 Trace ID ${item.traceId}`"
                  @click="copyTraceId(item.traceId)"
                >{{ item.traceId }} <Copy class="size-3.5" aria-hidden="true" /></Button>
                <p v-else>-</p>
              </div>
              <div v-if="item.tokenUsage" class="sm:col-span-2">
                <p class="text-muted-foreground">五维 Token 拆分</p>
                <p class="mt-1 tabular-nums">
                  输入 {{ item.tokenUsage.inputTokens }} · 输出 {{ item.tokenUsage.outputTokens }} ·
                  缓存命中 {{ item.tokenUsage.cacheReadTokens }} · 缓存写入 {{ item.tokenUsage.cacheWriteTokens }} ·
                  独立推理 {{ item.tokenUsage.reasoningTokens }}
                </p>
              </div>
              <div>
                <p class="text-muted-foreground">渠道与归因</p>
                <p class="mt-1">Provider #{{ item.providerId ?? '—' }}</p>
                <p>上游密钥 {{ item.providerKeyId ?? '—' }}</p>
                <p>入站接口 {{ item.apiSurface === 'DEFAULT' ? '—' : item.apiSurface ?? '—' }}</p>
                <p v-if="item.audioDurationMs != null">音频时长 {{ formatMs(item.audioDurationMs) }}</p>
                <p v-if="item.inputCharCount != null">输入字符 {{ item.inputCharCount }} 字符</p>
              </div>
              <div v-if="failureLocation(item)" class="space-y-1">
                <p class="font-medium text-destructive">失败环节：{{ failureLocation(item) }}</p>
                <p>网关 HTTP {{ item.statusCode }} · 上游 HTTP {{ item.upstreamStatus ?? '未记录' }}</p>
                <p v-if="item.errorCode">错误码：<code>{{ item.errorCode }}</code></p>
                <p v-if="item.failureCategory">错误分类：{{ gwLabel(item.failureCategory) }}</p>
                <p v-if="item.diagnostics?.exceptionType">异常：{{ item.diagnostics.exceptionType }}</p>
                <p class="text-muted-foreground">连接失败或超时无法单独判定责任方。</p>
              </div>
              <GwAttemptTimeline v-if="item.diagnostics" class="col-span-full" :details="item.diagnostics" />
            </div>
          </template>
          <template #footer>
            <TablePager
              :page="logPage"
              :page-size="logPageSize"
              :total="logsRes.data.value?.total ?? 0"
              :pending="logsRes.pending.value"
              :ready="!!logsRes.data.value && !logsRes.error.value"
              @page="logPage = $event"
              @size="logPageSize = $event; logPage = 1"
            />
          </template>
        </DataTable>
      </TabsContent>

      <!-- Tab 2: Async Media Jobs -->
      <TabsContent v-if="canReadJobs" value="media-jobs" class="space-y-4">
        <div class="flex flex-wrap items-center justify-between gap-2">
          <FilterBar @apply="jobPage = 1; jobsRes.refresh()" @reset="resetJobFilters">
            <select v-model="jobFilters.status" aria-label="任务状态" class="h-9 rounded-md border border-input bg-background px-2.5 text-xs">
              <option value="">全部状态</option>
              <option v-for="st in gwMediaJobStatuses" :key="st" :value="st">{{ gwLabel(st) }}</option>
            </select>
            <select v-model="jobFilters.routeType" aria-label="媒体类型" class="h-9 rounded-md border border-input bg-background px-2.5 text-xs">
              <option value="">全部类型</option>
              <option v-for="rt in gwMediaRouteTypes" :key="rt" :value="rt">{{ gwLabel(rt) }}</option>
            </select>
            <select v-model="jobFilters.inboundProtocol" aria-label="入站协议" class="h-9 rounded-md border border-input bg-background px-2.5 text-xs">
              <option value="">全部入站</option>
              <option v-for="p in gwProtocols" :key="p" :value="p">{{ gwLabel(p) }}</option>
            </select>
            <Input v-model="jobFilters.modelCode" placeholder="模型编码" class="w-40" />
          </FilterBar>
          <Button variant="outline" :disabled="jobsRes.pending.value" @click="jobsRes.refresh()">
            <RefreshCw class="size-4" :class="{ 'animate-spin': jobsRes.pending.value }" />
            刷新
          </Button>
        </div>

        <LoadError :message="jobsRes.error.value" :retry="jobsRes.refresh" />

        <PagedTable
          :data="jobsRes.data.value?.items ?? []"
          :columns="jobColumns"
          :row-id="row => row.jobId"
          :pending="jobsRes.pending.value"
          :ready="!!jobsRes.data.value && !jobsRes.error.value"
          :page="jobPage"
          :page-size="jobPageSize"
          :total="jobsRes.data.value?.total ?? 0"
          label="异步媒体任务列表"
          @page="jobPage = $event"
          @size="jobPageSize = $event; jobPage = 1"
        />
      </TabsContent>

      <!-- Tab 3: Multimodal Playground -->
      <TabsContent value="playground" class="space-y-4">
        <!-- Credential Bar -->
        <Card>
          <CardContent class="flex flex-wrap items-center gap-3 p-4">
            <div class="flex items-center gap-2 text-sm font-medium">
              <KeyRound class="size-4 text-primary" />
              <span>数据面虚拟密钥（纯内存不落盘）</span>
            </div>
            <Input
              v-model="playgroundKey"
              type="password"
              autocomplete="off"
              placeholder="直接粘贴 sk-hub-... 明文密钥"
              class="min-w-64 flex-1 font-mono text-xs"
            />
            <SegmentedControl v-model="pgMode" label="Playground 模式" :options="pgModeOptions" />
          </CardContent>
        </Card>

        <!-- Mode 1: Multi-protocol Chat (Single / Dual Comparison) -->
        <Card v-if="pgMode === 'chat'">
          <CardHeader class="flex flex-wrap items-center justify-between gap-3 pb-3">
            <CardTitle class="flex items-center gap-2 text-base">
              <MessageSquare class="size-4 text-primary" />
              多协议流式对话调试
            </CardTitle>
            <div class="flex items-center gap-2">
              <Columns2 class="size-4 text-muted-foreground" />
              <span class="text-xs font-medium">双模型并排对比</span>
              <Switch v-model="compareMode" label="双模型对比" />
            </div>
          </CardHeader>
          <CardContent class="space-y-4">
            <!-- Shared System Prompt & Sampling Params -->
            <div class="grid gap-3 sm:grid-cols-4">
              <div class="sm:col-span-2">
                <label class="mb-1 block text-xs font-medium text-muted-foreground">System Prompt（可选，共享）</label>
                <Input v-model="chatSystemPrompt" placeholder="设定共享的系统角色或输出规则…" class="text-xs" />
              </div>
              <div>
                <label class="mb-1 block text-xs font-medium text-muted-foreground">Temperature</label>
                <Input v-model="chatTemperature" type="number" step="0.1" min="0" max="2" placeholder="默认" class="text-xs" />
              </div>
              <div>
                <label class="mb-1 block text-xs font-medium text-muted-foreground">Max Tokens</label>
                <Input v-model="chatMaxTokens" type="number" min="1" placeholder="2048" class="text-xs" />
              </div>
            </div>

            <!-- Shared User Prompt & Action Buttons -->
            <div class="space-y-2">
              <Textarea v-model="chatPrompt" rows="3" placeholder="输入提示词，例如：请用一句话解释什么是复式记账？" />
              <div class="flex items-center justify-end gap-2">
                <Button v-if="anyChatSending" variant="outline" @click="stopAllChats">
                  <Square class="size-3.5" /> 全部停止
                </Button>
                <Button :disabled="anyChatSending" @click="sendChat">
                  <Send class="size-3.5" /> {{ anyChatSending ? '流式接收中…' : compareMode ? '并行发送对比' : '发送请求' }}
                </Button>
              </div>
            </div>

            <!-- Single or Side-by-Side Comparison Lanes -->
            <div class="grid gap-4" :class="compareMode ? 'lg:grid-cols-2' : 'grid-cols-1'">
              <div
                v-for="lane in activeLanes"
                :key="lane.label"
                class="flex flex-col justify-between space-y-3 rounded-xl border border-border bg-muted/20 p-4"
              >
                <div class="space-y-3">
                  <div class="flex items-center justify-between gap-2">
                    <span class="text-xs font-semibold text-foreground">
                      {{ compareMode ? lane.label : '模型与入站协议' }}
                    </span>
                    <Button
                      v-if="lane.sending"
                      size="sm"
                      variant="outline"
                      class="h-7 px-2 text-xs"
                      @click="stopLane(lane)"
                    >
                      <Square class="size-3" /> 停止此路
                    </Button>
                  </div>

                  <div class="grid gap-2.5 sm:grid-cols-2">
                    <div>
                      <label class="mb-1 block text-[11px] font-medium text-muted-foreground">逻辑模型</label>
                      <div class="flex gap-1.5">
                        <select
                          v-if="chatModels.length"
                          v-model="lane.model"
                          class="h-9 flex-1 rounded-md border border-input bg-background px-2 text-xs"
                        >
                          <option v-for="m in chatModels" :key="m" :value="m">{{ m }}</option>
                        </select>
                        <Input v-model="lane.model" placeholder="CHAT 模型编码" class="flex-1 font-mono text-xs" />
                      </div>
                    </div>
                    <div>
                      <label class="mb-1 block text-[11px] font-medium text-muted-foreground">入站协议</label>
                      <select v-model="lane.protocol" class="h-9 w-full rounded-md border border-input bg-background px-2 text-xs">
                        <option v-for="opt in chatInboundOptions" :key="opt.value" :value="opt.value">{{ opt.label }}</option>
                      </select>
                    </div>
                  </div>

                  <p v-if="lane.error" class="rounded-lg border border-danger/40 bg-danger/10 p-3 text-xs text-danger">
                    {{ lane.error }}
                  </p>

                  <div v-if="lane.thinking || lane.answer" class="space-y-2.5 rounded-lg border border-border bg-background/60 p-3">
                    <details v-if="lane.thinking" class="rounded-md border border-border/70 bg-muted/30 p-2.5 text-xs">
                      <summary class="cursor-pointer font-medium text-muted-foreground">思考过程 (Reasoning)</summary>
                      <pre class="mt-2 whitespace-pre-wrap font-sans leading-relaxed text-muted-foreground">{{ lane.thinking }}</pre>
                    </details>
                    <div class="min-h-16 whitespace-pre-wrap text-sm leading-relaxed">{{ lane.answer }}</div>
                  </div>
                  <div v-else-if="lane.sending" class="py-8 text-center text-xs text-muted-foreground">
                    正在等待首字响应…
                  </div>
                </div>

                <!-- Lane Telemetry & BigInt Cost Bar -->
                <div class="space-y-1.5 border-t border-border/80 pt-2.5 text-xs text-muted-foreground tabular-nums">
                  <div class="flex flex-wrap items-center gap-x-4 gap-y-1">
                    <span>协议: <strong class="text-foreground">{{ protocolDisplayName(lane.protocol) }}</strong></span>
                    <span>TTFT: <strong class="text-foreground">{{ formatMs(lane.ttftMs) }}</strong></span>
                    <span>总耗时: <strong class="text-foreground">{{ formatMs(lane.totalMs) }}</strong></span>
                    <span v-if="laneCostEstimate(lane)" class="text-primary">
                      估算费用: <strong>{{ formatNanoUsd(laneCostEstimate(lane)!.costNanoUsd) }}</strong>
                      <span v-if="laneCostEstimate(lane)!.tieredApplied" class="ml-1 text-[11px]">(长上下文阶梯价)</span>
                    </span>
                  </div>
                  <div v-if="lane.usage" class="flex flex-wrap gap-x-3 gap-y-0.5 text-[11px]">
                    <span>输入 {{ lane.usage.inputTokens }}</span>
                    <span>输出 {{ lane.usage.outputTokens }}</span>
                    <span>推理 {{ lane.usage.reasoningTokens }}</span>
                    <span>缓存读 {{ lane.usage.cacheReadTokens }}</span>
                    <span>缓存写 {{ lane.usage.cacheWriteTokens }}</span>
                  </div>
                </div>
              </div>
            </div>
          </CardContent>
        </Card>

        <!-- Mode 2: Text-to-Image -->
        <Card v-else-if="pgMode === 'image'">
          <CardHeader class="pb-3">
            <CardTitle class="flex items-center gap-2 text-base">
              <ImageIcon class="size-4 text-primary" />
              文生图调试 (/v1/images/generations)
            </CardTitle>
          </CardHeader>
          <CardContent class="space-y-4">
            <div class="grid gap-3 sm:grid-cols-3">
              <div>
                <label class="mb-1 block text-xs font-medium text-muted-foreground">IMAGE 模型</label>
                <Input v-model="imageModel" list="pg-image-models" placeholder="输入或选择图像模型" class="font-mono text-xs" />
                <datalist id="pg-image-models">
                  <option v-for="m in imageModels" :key="m" :value="m" />
                </datalist>
              </div>
              <div>
                <label class="mb-1 block text-xs font-medium text-muted-foreground">分辨率</label>
                <select v-model="imageSize" class="h-9 w-full rounded-md border border-input bg-background px-2.5 text-sm">
                  <option value="1024x1024">1024x1024</option>
                  <option value="1024x1792">1024x1792</option>
                  <option value="1792x1024">1792x1024</option>
                </select>
              </div>
              <div>
                <label class="mb-1 block text-xs font-medium text-muted-foreground">画质</label>
                <select v-model="imageQuality" class="h-9 w-full rounded-md border border-input bg-background px-2.5 text-sm">
                  <option value="standard">standard</option>
                  <option value="hd">hd</option>
                </select>
              </div>
            </div>

            <Textarea v-model="imagePrompt" rows="3" placeholder="描述你想生成的画面…" />
            <div class="flex justify-end">
              <Button :disabled="imageLoading" @click="generateImage">
                <Play class="size-3.5" /> {{ imageLoading ? '生成中…' : '生成图像' }}
              </Button>
            </div>

            <p v-if="imageError" class="rounded-lg border border-danger/40 bg-danger/10 p-3 text-xs text-danger">
              {{ imageError }}
            </p>
            <div v-if="imageResultUrl" class="space-y-2">
              <img :src="imageResultUrl" alt="Generated image" class="max-h-96 rounded-xl border border-border object-contain" />
              <p class="text-xs text-muted-foreground tabular-nums">耗时: {{ formatMs(imageDurationMs) }}</p>
            </div>
          </CardContent>
        </Card>

        <!-- Mode 3: Text-to-Video -->
        <div v-else class="grid gap-4 lg:grid-cols-2">
          <Card>
            <CardHeader class="pb-3">
              <CardTitle class="flex items-center gap-2 text-base">
                <Film class="size-4 text-primary" />
                文生视频提交
              </CardTitle>
            </CardHeader>
            <CardContent class="space-y-4">
              <div class="grid gap-3 sm:grid-cols-2">
                <div>
                  <label class="mb-1 block text-xs font-medium text-muted-foreground">VIDEO 模型</label>
                  <Input v-model="videoModel" list="pg-video-models" placeholder="输入或选择视频模型" class="font-mono text-xs" />
                  <datalist id="pg-video-models">
                    <option v-for="m in videoModels" :key="m" :value="m" />
                  </datalist>
                </div>
                <div>
                  <label class="mb-1 block text-xs font-medium text-muted-foreground">入站协议</label>
                  <select v-model="videoProtocol" class="h-9 w-full rounded-md border border-input bg-background px-2.5 text-sm">
                    <option value="OPENAI">OpenAI (/v1/videos)</option>
                    <option value="GEMINI">Gemini (:predictLongRunning)</option>
                  </select>
                </div>
                <div>
                  <label class="mb-1 block text-xs font-medium text-muted-foreground">时长（秒）</label>
                  <Input v-model="videoDuration" type="number" min="1" max="60" />
                </div>
                <div>
                  <label class="mb-1 block text-xs font-medium text-muted-foreground">分辨率</label>
                  <select v-model="videoResolution" class="h-9 w-full rounded-md border border-input bg-background px-2.5 text-sm">
                    <option value="720p">720p</option>
                    <option value="1080p">1080p</option>
                  </select>
                </div>
              </div>
              <label class="flex items-center gap-2 text-sm">
                <Switch v-model="videoAudio" label="生成伴音" />
                <span>生成伴音 (Audio)</span>
              </label>
              <Textarea v-model="videoPrompt" rows="3" placeholder="描述你想生成的视频场景与运镜…" />
              <div class="flex justify-end">
                <Button :disabled="videoSubmitting" @click="submitVideo">
                  <Play class="size-3.5" /> {{ videoSubmitting ? '提交中…' : '提交视频任务' }}
                </Button>
              </div>
            </CardContent>
          </Card>

          <Card>
            <CardHeader class="pb-3">
              <CardTitle class="text-base">任务状态与播放预览</CardTitle>
            </CardHeader>
            <CardContent class="space-y-4">
              <div v-if="!videoJobId && !videoError" class="rounded-lg border border-dashed border-border py-12 text-center text-sm text-muted-foreground">
                提交任务后将自动轮询进度，完成后经鉴权加载内嵌播放
              </div>
              <template v-else>
                <div v-if="videoJobId" class="flex items-center justify-between rounded-lg border border-border p-3 text-xs">
                  <span class="font-mono">{{ videoJobId }}</span>
                  <StatusBadge :label="gwLabel(videoJobStatus)" />
                </div>
                <div v-if="videoProgress !== null && videoJobStatus !== 'SUCCEEDED' && !videoBlobUrl" class="h-2 w-full overflow-hidden rounded-full bg-muted">
                  <div class="h-full bg-primary transition-all" :style="{ width: `${videoProgress}%` }" />
                </div>
                <p v-if="videoError" class="rounded-lg border border-danger/40 bg-danger/10 p-3 text-xs text-danger">
                  {{ videoError }}
                </p>
                <video v-if="videoBlobUrl" :src="videoBlobUrl" controls class="w-full rounded-xl border border-border" />
              </template>
            </CardContent>
          </Card>
        </div>
      </TabsContent>
    </Tabs>

    <!-- Authenticated Media Preview Dialog -->
    <Dialog v-model:open="previewOpen">
      <DialogContent class="sm:max-w-2xl">
        <DialogHeader>
          <DialogTitle>媒体产物预览：{{ previewJob?.jobId }}</DialogTitle>
          <DialogDescription>
            使用管理台 Bearer 凭据通过 Blob ObjectURL 安全拉取（关闭弹窗自动释放内存）
          </DialogDescription>
        </DialogHeader>
        <div class="space-y-3 py-2">
          <p v-if="previewLoading" class="py-12 text-center text-sm text-muted-foreground">正在鉴权拉取媒体内容…</p>
          <p v-else-if="previewError" class="rounded-lg border border-danger/40 bg-danger/10 p-3 text-xs text-danger">
            {{ previewError }}
          </p>
          <template v-else-if="previewObjectUrl">
            <video
              v-if="previewJob?.routeType === 'VIDEO' || previewContentType.startsWith('video/')"
              :src="previewObjectUrl"
              controls
              class="max-h-[65vh] w-full rounded-xl border border-border"
            />
            <img
              v-else
              :src="previewObjectUrl"
              alt="媒体产物预览"
              class="max-h-[65vh] w-full rounded-xl border border-border object-contain"
            />
          </template>
        </div>
        <DialogFooter>
          <Button v-if="previewObjectUrl" variant="outline" @click="downloadPreview">
            <Download class="size-4" /> 下载产物
          </Button>
          <Button @click="previewOpen = false">关闭</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  </div>
</template>
