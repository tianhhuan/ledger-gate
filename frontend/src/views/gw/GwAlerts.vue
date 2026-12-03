<script setup lang="ts">
import { computed, h, onBeforeUnmount, onDeactivated, onMounted, reactive, ref } from 'vue'
import type { ColumnDef, ExpandedState } from '@tanstack/vue-table'
import {
  BellRing,
  CheckCircle2,
  ChevronDown,
  ChevronRight,
  Play,
  Plus,
  Radio,
  RefreshCw,
  Scale,
  Send,
  ShieldAlert,
  Trash2,
  X,
} from '@lucide/vue'
import { toast } from 'vue-sonner'
import { deptsApi } from '@/api/depts'
import { gwApi } from '@/api/gw'
import type { Body, Schema } from '@/api/types'
import { useAdminData } from '@/composables/useAdminData'
import { usePermission } from '@/composables/usePermission'
import { flattenTree, localTime } from '@/lib/admin'
import { useAuthStore } from '@/stores/auth'
import { Button } from '@/components/ui/button'
import { Card, CardContent } from '@/components/ui/card'
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog'
import Input from '@/components/ui/input/Input.vue'
import Switch from '@/components/ui/switch/Switch.vue'
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs'
import Textarea from '@/components/ui/textarea/Textarea.vue'
import DataTable from '@/components/shared/DataTable.vue'
import FilterBar from '@/components/shared/FilterBar.vue'
import FormDrawer from '@/components/shared/FormDrawer.vue'
import LoadError from '@/components/shared/LoadError.vue'
import PageHeader from '@/components/shared/PageHeader.vue'
import PagedTable from '@/components/shared/PagedTable.vue'
import StatusBadge from '@/components/shared/StatusBadge.vue'
import TablePager from '@/components/shared/TablePager.vue'
import { confirm } from '@/components/shared/confirm'
import {
  formatMs,
  gwAlertEventStatuses,
  gwAlertRuleTypes,
  gwAlertSeverities,
  gwBadge,
  gwColumn,
  gwLabel,
  gwPermissions,
  gwReconcileStatuses,
  gwReconcileTriggerTypes,
} from './shared'

defineProps<{ title: string }>()

const auth = useAuthStore()
const { can } = usePermission()

const canReadAlerts = computed(() => can(gwPermissions.alertRead))
const canManageAlerts = computed(() => can(gwPermissions.alertManage))
const canResolveAlerts = computed(() => can(gwPermissions.alertResolve))
const canReadReconcile = computed(() => can(gwPermissions.reconcileRead))
const canRunReconcile = computed(() => can(gwPermissions.reconcileRun))
const canStreamMonitor = computed(() => can(gwPermissions.monitorStream))
const canReadDepts = computed(() => can('sys:dept:read'))
const canReadProjects = computed(() => can(gwPermissions.projectRead))
const canReadKeys = computed(() => can(gwPermissions.keyRead))
const canReadProviders = computed(() => can(gwPermissions.providerRead))

const activeTab = ref<'events' | 'rules' | 'reconcile'>(canReadAlerts.value ? 'events' : 'reconcile')

const deptsRes = useAdminData(null, deptsApi.tree, () => canReadDepts.value)
const projectsRes = useAdminData(null, signal => gwApi.listProjects({ page: 1, size: 100 }, signal), () => canReadProjects.value)
const keysRes = useAdminData(null, signal => gwApi.listKeys({ page: 1, pageSize: 100 }, signal), () => canReadKeys.value)
const providersRes = useAdminData(null, signal => gwApi.listProviders({ page: 1, pageSize: 100 }, signal), () => canReadProviders.value)

const flatDepts = computed(() => flattenTree(deptsRes.data.value ?? []).map(({ node }) => node))
const deptNameMap = computed(() => new Map(flatDepts.value.map(d => [d.id, d.name])))

function deptLabel(deptId: string | null | undefined): string {
  if (!deptId) return '全局'
  const name = deptNameMap.value.get(deptId)
  return name ? `${name} (#${deptId})` : `部门 #${deptId}`
}

// ==================== REALTIME SSE ALERT LISTENER ====================
const sseState = ref<'paused' | 'connecting' | 'live'>('paused')
const liveAlertNotice = ref<Schema<'GwAlertEvent'> | null>(null)
let sseSource: EventSource | undefined
let sseAttempt = 0

function onAlertSseEvent(event: Event) {
  if (!(event instanceof MessageEvent) || typeof event.data !== 'string') return
  try {
    const parsed = JSON.parse(event.data) as { type?: string; data?: Schema<'GwAlertEvent'> }
    const evType = parsed.type ?? event.type
    if (evType === 'gw.alert.triggered' && parsed.data) {
      liveAlertNotice.value = parsed.data
      toast.warning(`新告警触发：${parsed.data.title}`)
      if (canReadAlerts.value) eventsRes.refresh()
    }
  } catch {
    // ignore unparseable event frame
  }
}

function closeAlertSse() {
  sseAttempt++
  if (sseSource) {
    sseSource.removeEventListener('gw.alert.triggered', onAlertSseEvent)
    sseSource.close()
    sseSource = undefined
  }
  sseState.value = 'paused'
}

async function startAlertSse() {
  if (!canStreamMonitor.value || sseState.value === 'connecting') return
  closeAlertSse()
  const version = ++sseAttempt
  const session = auth.sessionId
  sseState.value = 'connecting'
  try {
    const { ticket } = await gwApi.issueMonitorTicket()
    if (version !== sseAttempt || auth.sessionId !== session) return
    const es = new EventSource(gwApi.monitorStreamUrl(ticket))
    sseSource = es
    es.addEventListener('open', () => {
      if (sseSource === es) sseState.value = 'live'
    })
    es.addEventListener('error', () => {
      if (sseSource === es) closeAlertSse()
    })
    es.addEventListener('gw.alert.triggered', onAlertSseEvent)
  } catch {
    if (version === sseAttempt) sseState.value = 'paused'
  }
}

onMounted(() => {
  if (canStreamMonitor.value && canReadAlerts.value) {
    void startAlertSse()
  }
})
onBeforeUnmount(closeAlertSse)
onDeactivated(closeAlertSse)

// ==================== TAB 1: ALERT EVENTS ====================
const eventFilters = reactive({
  status: '' as '' | Schema<'GwAlertEventStatus'>,
  severity: '' as '' | Schema<'GwAlertSeverity'>,
  ruleType: '' as '' | Schema<'GwAlertRuleType'>,
  deptId: '',
})
const eventPage = ref(1)
const eventSize = ref(20)
const expandedEvents = ref<ExpandedState>({})

const eventQuery = computed(() => ({
  page: eventPage.value,
  size: eventSize.value,
  status: eventFilters.status || undefined,
  severity: eventFilters.severity || undefined,
  ruleType: eventFilters.ruleType || undefined,
  deptId: eventFilters.deptId.trim() || undefined,
}))

const eventsRes = useAdminData(
  eventQuery,
  signal => gwApi.listAlertEvents(eventQuery.value, signal),
  () => canReadAlerts.value,
)

function resetEventFilters() {
  eventFilters.status = ''
  eventFilters.severity = ''
  eventFilters.ruleType = ''
  eventFilters.deptId = ''
  eventPage.value = 1
}

function toggleExpandEvent(id: string) {
  const current = typeof expandedEvents.value === 'object' ? { ...expandedEvents.value } : {}
  current[id] = !current[id]
  expandedEvents.value = current
}

const resolveDialogOpen = ref(false)
const resolveTarget = ref<Schema<'GwAlertEvent'> | null>(null)
const resolveNextStatus = ref<'ACKNOWLEDGED' | 'RESOLVED'>('RESOLVED')
const resolveNote = ref('')
const resolveBusy = ref(false)

function openResolveDialog(row: Schema<'GwAlertEvent'>, nextStatus: 'ACKNOWLEDGED' | 'RESOLVED') {
  resolveTarget.value = row
  resolveNextStatus.value = nextStatus
  resolveNote.value = ''
  resolveDialogOpen.value = true
}

async function submitResolveStatus() {
  if (!resolveTarget.value || resolveBusy.value) return
  resolveBusy.value = true
  try {
    await gwApi.updateAlertEventStatus(
      { eventId: resolveTarget.value.id },
      {
        status: resolveNextStatus.value,
        resolutionNote: resolveNote.value.trim() || null,
      },
    )
    toast.success(resolveNextStatus.value === 'ACKNOWLEDGED' ? '已确认告警事件' : '已解决告警事件')
    resolveDialogOpen.value = false
    eventsRes.refresh()
  } catch (err) {
    toast.error(err instanceof Error ? err.message : '更新告警状态失败')
  } finally {
    resolveBusy.value = false
  }
}

const eventColumns = computed<ColumnDef<Schema<'GwAlertEvent'>>[]>(() => [
  gwColumn('expand', '', row => {
    const isOpen = typeof expandedEvents.value === 'object' && !!expandedEvents.value[row.id]
    return h(Button, {
      size: 'sm',
      variant: 'ghost',
      ariaLabel: isOpen ? '收起详情' : '展开详情',
      onClick: () => toggleExpandEvent(row.id),
    }, () => h(isOpen ? ChevronDown : ChevronRight, { class: 'size-4' }))
  }),
  gwColumn('title', '告警标题 / 类型', row =>
    h('div', { class: 'space-y-1 max-w-md' }, [
      h('div', { class: 'font-medium text-foreground' }, row.title),
      h('div', { class: 'flex flex-wrap items-center gap-1.5' }, [
        gwBadge(row.severity),
        gwBadge(row.ruleType),
        gwBadge(row.status),
      ]),
    ])),
  gwColumn('target', '目标标识 / 部门', row =>
    h('div', { class: 'text-xs space-y-0.5' }, [
      h('div', { class: 'font-mono font-medium' }, row.targetRef),
      h('div', { class: 'text-muted-foreground' }, deptLabel(row.deptId)),
    ])),
  gwColumn('webhook', 'Webhook 投递', row =>
    h('div', { class: 'text-xs space-y-0.5 max-w-52' }, [
      h('div', { class: 'flex items-center gap-1.5' }, [
        gwBadge(row.webhookStatus),
        row.webhookHttpStatus ? h('span', { class: 'font-mono text-muted-foreground' }, `HTTP ${row.webhookHttpStatus}`) : null,
      ]),
      row.webhookLastError
        ? h('div', { class: 'truncate text-danger', title: row.webhookLastError }, row.webhookLastError)
        : null,
    ])),
  gwColumn('triggeredAt', '触发时间', row =>
    h('span', { class: 'text-xs tabular-nums text-muted-foreground' }, localTime(row.triggeredAt))),
  gwColumn('actions', '处置', row => {
    if (!canResolveAlerts.value || row.status === 'RESOLVED') {
      return h('span', { class: 'text-xs text-muted-foreground' }, row.status === 'RESOLVED' ? '已闭环' : '—')
    }
    const btns = []
    if (row.status === 'OPEN') {
      btns.push(h(Button, {
        size: 'sm',
        variant: 'outline',
        onClick: () => openResolveDialog(row, 'ACKNOWLEDGED'),
      }, () => '确认'))
    }
    btns.push(h(Button, {
      size: 'sm',
      onClick: () => openResolveDialog(row, 'RESOLVED'),
    }, () => [h(CheckCircle2, { class: 'size-3.5' }), '解决']))
    return h('div', { class: 'flex flex-wrap gap-1.5' }, btns)
  }),
])

// ==================== TAB 2: ALERT RULES ====================
const ruleFilters = reactive({
  ruleType: '' as '' | Schema<'GwAlertRuleType'>,
  enabled: '' as '' | 'true' | 'false',
  deptId: '',
})
const rulePage = ref(1)
const ruleSize = ref(20)

const ruleQuery = computed(() => ({
  page: rulePage.value,
  size: ruleSize.value,
  ruleType: ruleFilters.ruleType || undefined,
  enabled: ruleFilters.enabled === '' ? undefined : ruleFilters.enabled === 'true',
  deptId: ruleFilters.deptId.trim() || undefined,
}))

const rulesRes = useAdminData(
  ruleQuery,
  signal => gwApi.listAlertRules(ruleQuery.value, signal),
  () => canReadAlerts.value,
)

function resetRuleFilters() {
  ruleFilters.ruleType = ''
  ruleFilters.enabled = ''
  ruleFilters.deptId = ''
  rulePage.value = 1
}

const evaluating = ref(false)
async function handleEvaluateNow() {
  if (evaluating.value) return
  evaluating.value = true
  try {
    const res = await gwApi.evaluateAlerts()
    toast.success(`评估完成：规则 ${res.evaluatedRules} 条，新触发 ${res.triggeredEvents} 起，冷却抑制 ${res.suppressedEvents} 起`)
    eventsRes.refresh()
  } catch (err) {
    toast.error(err instanceof Error ? err.message : '执行告警评估失败')
  } finally {
    evaluating.value = false
  }
}

const testingWebhookId = ref<string | null>(null)
const webhookTestDialogOpen = ref(false)
const webhookTestResult = ref<Schema<'GwAlertWebhookTestResult'> | null>(null)
const webhookTestRuleName = ref('')

async function handleTestWebhook(row: Schema<'GwAlertRule'>) {
  testingWebhookId.value = row.id
  try {
    const res = await gwApi.testAlertRuleWebhook({ ruleId: row.id })
    webhookTestRuleName.value = row.name
    webhookTestResult.value = res
    webhookTestDialogOpen.value = true
  } catch (err) {
    toast.error(err instanceof Error ? err.message : '测试 Webhook 失败')
  } finally {
    testingWebhookId.value = null
  }
}

async function handleDeleteRule(row: Schema<'GwAlertRule'>) {
  const ok = await confirm({
    title: `删除告警规则「${row.name}」？`,
    description: '删除后将不再评估该规则，已生成的历史告警事件会保留。',
    confirmLabel: '确认删除',
    destructive: true,
  })
  if (!ok) return
  try {
    await gwApi.deleteAlertRule({ ruleId: row.id })
    toast.success('告警规则已删除')
    rulesRes.refresh()
  } catch (err) {
    toast.error(err instanceof Error ? err.message : '删除规则失败')
  }
}

// Create / Edit Rule Drawer
const ruleDrawerOpen = ref(false)
const editingRule = ref<Schema<'GwAlertRule'> | null>(null)
const ruleFormError = ref('')
const ruleForm = reactive({
  name: '',
  ruleType: 'DEPT_BUDGET_RATIO' as Schema<'GwAlertRuleType'>,
  severity: 'WARNING' as Schema<'GwAlertSeverity'>,
  enabled: true,
  deptId: '',
  projectCode: '',
  virtualKeyId: '',
  providerId: '',
  thresholdPercent: '80',
  minSampleCount: '10',
  cooldownSec: '3600',
  webhookUrl: '',
  clearWebhookUrl: false,
  webhookSecret: '',
  clearWebhookSecret: false,
})

function openCreateRule() {
  editingRule.value = null
  ruleFormError.value = ''
  ruleForm.name = ''
  ruleForm.ruleType = 'DEPT_BUDGET_RATIO'
  ruleForm.severity = 'WARNING'
  ruleForm.enabled = true
  ruleForm.deptId = ''
  ruleForm.projectCode = ''
  ruleForm.virtualKeyId = ''
  ruleForm.providerId = ''
  ruleForm.thresholdPercent = '80'
  ruleForm.minSampleCount = '10'
  ruleForm.cooldownSec = '3600'
  ruleForm.webhookUrl = ''
  ruleForm.clearWebhookUrl = false
  ruleForm.webhookSecret = ''
  ruleForm.clearWebhookSecret = false
  ruleDrawerOpen.value = true
}

function openEditRule(row: Schema<'GwAlertRule'>) {
  editingRule.value = row
  ruleFormError.value = ''
  ruleForm.name = row.name
  ruleForm.ruleType = row.ruleType
  ruleForm.severity = row.severity
  ruleForm.enabled = row.enabled
  ruleForm.deptId = row.deptId ?? ''
  ruleForm.projectCode = row.projectCode ?? ''
  ruleForm.virtualKeyId = row.virtualKeyId ?? ''
  ruleForm.providerId = row.providerId ?? ''
  ruleForm.thresholdPercent = row.thresholdPercent !== null ? String(row.thresholdPercent) : '80'
  ruleForm.minSampleCount = String(row.minSampleCount)
  ruleForm.cooldownSec = String(row.cooldownSec)
  ruleForm.webhookUrl = ''
  ruleForm.clearWebhookUrl = false
  ruleForm.webhookSecret = ''
  ruleForm.clearWebhookSecret = false
  ruleDrawerOpen.value = true
}

const webhookUrlPlaceholder = computed(() =>
  editingRule.value?.webhookUrlMasked ? '留空保持原有地址不变' : 'https://hooks.example.com/...',
)
const webhookSecretPlaceholder = computed(() =>
  editingRule.value?.hasWebhookSecret ? '留空保持原有签名密钥不变' : '可选，用于生成 X-Gw-Signature',
)

const showDeptScope = computed(() =>
  ruleForm.ruleType === 'DEPT_BUDGET_RATIO' || ruleForm.ruleType === 'PROJECT_BUDGET_RATIO' || ruleForm.ruleType === 'KEY_QUOTA_RATIO',
)
const showProjectScope = computed(() => ruleForm.ruleType === 'PROJECT_BUDGET_RATIO')
const showKeyScope = computed(() => ruleForm.ruleType === 'KEY_QUOTA_RATIO')
const showProviderScope = computed(() => ruleForm.ruleType === 'PROVIDER_HEALTH')
const showThreshold = computed(() => ruleForm.ruleType !== 'RECONCILE_MISMATCH')
const showMinSample = computed(() => ruleForm.ruleType === 'PROVIDER_HEALTH')

async function submitRuleForm() {
  ruleFormError.value = ''
  const name = ruleForm.name.trim()
  if (!name || name.length > 128) throw new Error('请输入 1–128 字符的规则名称')

  const thresholdPercent = showThreshold.value
    ? Math.min(100, Math.max(1, Math.floor(Number(ruleForm.thresholdPercent) || 0)))
    : null
  if (showThreshold.value && (!Number.isFinite(thresholdPercent) || thresholdPercent! < 1 || thresholdPercent! > 100)) {
    throw new Error('阈值百分比必须在 1–100 之间')
  }
  const minSampleCount = Math.max(1, Math.floor(Number(ruleForm.minSampleCount) || 10))
  const cooldownSec = Math.max(0, Math.floor(Number(ruleForm.cooldownSec) || 0))

  const deptId = showDeptScope.value && ruleForm.deptId.trim() ? ruleForm.deptId.trim() : null
  const projectCode = showProjectScope.value && ruleForm.projectCode.trim() ? ruleForm.projectCode.trim() : null
  const virtualKeyId = showKeyScope.value && ruleForm.virtualKeyId.trim() ? ruleForm.virtualKeyId.trim() : null
  const providerId = showProviderScope.value && ruleForm.providerId.trim() ? ruleForm.providerId.trim() : null

  if (editingRule.value) {
    const body: Body<'gwUpdateAlertRule'> = {
      name,
      ruleType: ruleForm.ruleType,
      severity: ruleForm.severity,
      enabled: ruleForm.enabled,
      deptId,
      projectCode,
      virtualKeyId,
      providerId,
      thresholdPercent,
      minSampleCount,
      cooldownSec,
    }
    if (ruleForm.clearWebhookUrl) {
      body.webhookUrl = ''
    } else if (ruleForm.webhookUrl.trim()) {
      body.webhookUrl = ruleForm.webhookUrl.trim()
    }
    if (ruleForm.clearWebhookSecret) {
      body.clearWebhookSecret = true
    } else if (ruleForm.webhookSecret) {
      body.webhookSecret = ruleForm.webhookSecret
    }
    await gwApi.updateAlertRule({ ruleId: editingRule.value.id }, body)
    toast.success('告警规则已更新')
  } else {
    const body: Body<'gwCreateAlertRule'> = {
      name,
      ruleType: ruleForm.ruleType,
      severity: ruleForm.severity,
      enabled: ruleForm.enabled,
      deptId,
      projectCode,
      virtualKeyId,
      providerId,
      thresholdPercent,
      minSampleCount,
      cooldownSec,
      webhookUrl: ruleForm.webhookUrl.trim() || null,
      webhookSecret: ruleForm.webhookSecret || null,
    }
    await gwApi.createAlertRule(body)
    toast.success('告警规则已创建')
  }
  rulesRes.refresh()
}

function summarizeRuleScope(row: Schema<'GwAlertRule'>): string {
  const parts: string[] = []
  if (row.deptId) parts.push(deptLabel(row.deptId))
  if (row.projectCode) parts.push(`项目 ${row.projectCode}`)
  if (row.virtualKeyId) parts.push(`Key #${row.virtualKeyId}`)
  if (row.providerId) parts.push(`渠道 #${row.providerId}`)
  return parts.length ? parts.join(' · ') : '全局范围'
}

const ruleColumns = computed<ColumnDef<Schema<'GwAlertRule'>>[]>(() => [
  gwColumn('name', '规则名称 / 类型', row =>
    h('div', { class: 'space-y-1' }, [
      h('div', { class: 'font-medium text-foreground' }, row.name),
      h('div', { class: 'flex flex-wrap items-center gap-1.5' }, [
        gwBadge(row.ruleType),
        gwBadge(row.severity),
        h(StatusBadge, { label: row.enabled ? '启用中' : '已停用', colorTag: row.enabled ? 'success' : undefined }),
      ]),
    ])),
  gwColumn('scope', '监控作用域', row =>
    h('span', { class: 'text-xs text-muted-foreground' }, summarizeRuleScope(row))),
  gwColumn('threshold', '阈值与冷却', row =>
    h('div', { class: 'text-xs tabular-nums space-y-0.5' }, [
      h('div', row.thresholdPercent !== null ? `阈值 ≥ ${row.thresholdPercent}%` : '异常即触发'),
      h('div', { class: 'text-muted-foreground' },
        `冷却 ${row.cooldownSec}s${row.ruleType === 'PROVIDER_HEALTH' ? ` · 最小样本 ${row.minSampleCount}` : ''}`),
    ])),
  gwColumn('webhook', 'Webhook（已脱敏）', row =>
    row.webhookUrlMasked
      ? h('div', { class: 'space-y-1 max-w-xs' }, [
          h('div', { class: 'truncate font-mono text-[11px] text-foreground', title: row.webhookUrlMasked }, row.webhookUrlMasked),
          row.hasWebhookSecret
            ? h(StatusBadge, { label: '已配 HMAC 签名密钥', colorTag: 'info' })
            : h('span', { class: 'text-[11px] text-muted-foreground' }, '未配置签名密钥'),
        ])
      : h('span', { class: 'text-xs text-muted-foreground' }, '未配置')),
  gwColumn('actions', '操作', row => {
    if (!canManageAlerts.value) return h('span', { class: 'text-xs text-muted-foreground' }, '只读')
    const btns = []
    if (row.webhookUrlMasked) {
      btns.push(h(Button, {
        size: 'sm',
        variant: 'outline',
        disabled: testingWebhookId.value === row.id,
        onClick: () => handleTestWebhook(row),
      }, () => [h(Send, { class: 'size-3.5' }), testingWebhookId.value === row.id ? '测试中…' : '测试 Webhook']))
    }
    btns.push(h(Button, { size: 'sm', variant: 'outline', onClick: () => openEditRule(row) }, () => '编辑'))
    btns.push(h(Button, {
      size: 'sm',
      variant: 'outline',
      class: 'text-danger',
      onClick: () => handleDeleteRule(row),
    }, () => [h(Trash2, { class: 'size-3.5' })]))
    return h('div', { class: 'flex flex-wrap gap-1.5' }, btns)
  }),
])

// ==================== TAB 3: RECONCILE RUNS ====================
const reconcileFilters = reactive({
  status: '' as '' | Schema<'GwReconcileStatus'>,
  triggerType: '' as '' | Schema<'GwReconcileTriggerType'>,
})
const reconcilePage = ref(1)
const reconcileSize = ref(20)
const expandedRuns = ref<ExpandedState>({})

const reconcileQuery = computed(() => ({
  page: reconcilePage.value,
  size: reconcileSize.value,
  status: reconcileFilters.status || undefined,
  triggerType: reconcileFilters.triggerType || undefined,
}))

const reconcileRes = useAdminData(
  reconcileQuery,
  signal => gwApi.listReconcileRuns(reconcileQuery.value, signal),
  () => canReadReconcile.value,
)

function resetReconcileFilters() {
  reconcileFilters.status = ''
  reconcileFilters.triggerType = ''
  reconcilePage.value = 1
}

function toggleExpandRun(id: string) {
  const current = typeof expandedRuns.value === 'object' ? { ...expandedRuns.value } : {}
  current[id] = !current[id]
  expandedRuns.value = current
}

const runningReconcile = ref(false)
async function handleTriggerReconcile() {
  if (runningReconcile.value) return
  runningReconcile.value = true
  try {
    const run = await gwApi.triggerReconcileRun()
    if (run.balanced) {
      toast.success(`对账巡检完成：账实平衡（耗时 ${formatMs(run.durationMs)}）`)
    } else {
      toast.warning(`对账巡检完成：状态 ${gwLabel(run.status)}，请展开查看差异明细`)
    }
    reconcileRes.refresh()
  } catch (err) {
    toast.error(err instanceof Error ? err.message : '触发对账巡检失败')
  } finally {
    runningReconcile.value = false
  }
}

const reconcileColumns = computed<ColumnDef<Schema<'GwReconcileRun'>>[]>(() => [
  gwColumn('expand', '', row => {
    const isOpen = typeof expandedRuns.value === 'object' && !!expandedRuns.value[row.id]
    return h(Button, {
      size: 'sm',
      variant: 'ghost',
      ariaLabel: isOpen ? '收起报告' : '展开报告',
      onClick: () => toggleExpandRun(row.id),
    }, () => h(isOpen ? ChevronDown : ChevronRight, { class: 'size-4' }))
  }),
  gwColumn('run', '巡检 ID / 触发方式', row =>
    h('div', { class: 'space-y-1' }, [
      h('div', { class: 'font-mono text-xs font-medium' }, `#${row.id} · ${row.ledgerCode}`),
      gwBadge(row.triggerType),
    ])),
  gwColumn('status', '对账结论', row => gwBadge(row.status)),
  gwColumn('mismatches', '试算 / 余额 / 冻结差异数', row =>
    h('div', { class: 'text-xs tabular-nums' }, [
      h('span', { class: row.trialMismatchCount > 0 ? 'font-semibold text-danger' : 'text-muted-foreground' }, `试算 ${row.trialMismatchCount}`),
      h('span', { class: 'mx-1.5 text-muted-foreground' }, '·'),
      h('span', { class: row.balanceMismatchCount > 0 ? 'font-semibold text-danger' : 'text-muted-foreground' }, `余额 ${row.balanceMismatchCount}`),
      h('span', { class: 'mx-1.5 text-muted-foreground' }, '·'),
      h('span', { class: row.frozenMismatchCount > 0 ? 'font-semibold text-danger' : 'text-muted-foreground' }, `冻结 ${row.frozenMismatchCount}`),
    ])),
  gwColumn('timing', '起止时间 / 耗时', row =>
    h('div', { class: 'text-xs tabular-nums space-y-0.5 text-muted-foreground' }, [
      h('div', `开始：${localTime(row.startedAt)}`),
      h('div', `耗时：${formatMs(row.durationMs)}`),
    ])),
])
</script>

<template>
  <div class="space-y-5">
    <PageHeader :title="title" description="告警事件处置、阈值与脱敏 Webhook 规则配置、以及复式账本对账巡检">
      <div v-if="canStreamMonitor" class="flex items-center gap-2">
        <StatusBadge
          :label="sseState === 'live' ? '告警 SSE 在线' : sseState === 'connecting' ? '连接中…' : 'SSE 未连接'"
          :color-tag="sseState === 'live' ? 'success' : sseState === 'connecting' ? 'warning' : undefined"
        />
        <Button size="sm" variant="outline" @click="sseState === 'paused' ? startAlertSse() : closeAlertSse()">
          <Radio class="size-3.5" />
          {{ sseState === 'paused' ? '重连实时告警' : '断开实时' }}
        </Button>
      </div>
    </PageHeader>

    <!-- Realtime SSE Alert Banner -->
    <div
      v-if="liveAlertNotice"
      class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-warning/50 bg-warning/10 px-4 py-3 text-sm"
    >
      <div class="flex items-center gap-2.5">
        <BellRing class="size-4 shrink-0 text-warning" />
        <div>
          <span class="font-medium">实时告警推送：{{ liveAlertNotice.title }}</span>
          <span class="ml-2 text-xs text-muted-foreground">
            {{ gwLabel(liveAlertNotice.severity) }} · {{ liveAlertNotice.targetRef }} · {{ localTime(liveAlertNotice.triggeredAt) }}
          </span>
        </div>
      </div>
      <Button size="sm" variant="ghost" aria-label="关闭通知" @click="liveAlertNotice = null">
        <X class="size-4" />
      </Button>
    </div>

    <Tabs v-model="activeTab" class="space-y-4">
      <TabsList>
        <TabsTrigger v-if="canReadAlerts" value="events">告警事件台</TabsTrigger>
        <TabsTrigger v-if="canReadAlerts" value="rules">告警规则配置</TabsTrigger>
        <TabsTrigger v-if="canReadReconcile" value="reconcile">对账巡检</TabsTrigger>
      </TabsList>

      <!-- Tab 1: Alert Events -->
      <TabsContent v-if="canReadAlerts" value="events" class="space-y-4">
        <div class="flex flex-wrap items-center justify-between gap-2">
          <FilterBar @apply="eventPage = 1; eventsRes.refresh()" @reset="resetEventFilters">
            <select v-model="eventFilters.status" aria-label="处置状态" class="h-9 rounded-md border border-input bg-background px-2.5 text-xs">
              <option value="">全部状态</option>
              <option v-for="st in gwAlertEventStatuses" :key="st" :value="st">{{ gwLabel(st) }}</option>
            </select>
            <select v-model="eventFilters.severity" aria-label="严重级" class="h-9 rounded-md border border-input bg-background px-2.5 text-xs">
              <option value="">全部严重级</option>
              <option v-for="sv in gwAlertSeverities" :key="sv" :value="sv">{{ gwLabel(sv) }}</option>
            </select>
            <select v-model="eventFilters.ruleType" aria-label="规则类型" class="h-9 rounded-md border border-input bg-background px-2.5 text-xs">
              <option value="">全部规则类型</option>
              <option v-for="rt in gwAlertRuleTypes" :key="rt" :value="rt">{{ gwLabel(rt) }}</option>
            </select>
            <select
              v-if="flatDepts.length"
              v-model="eventFilters.deptId"
              aria-label="部门筛选"
              class="h-9 rounded-md border border-input bg-background px-2.5 text-xs"
            >
              <option value="">全部部门</option>
              <option v-for="d in flatDepts" :key="d.id" :value="d.id">{{ d.name }} (#{{ d.id }})</option>
            </select>
            <Input v-else v-model="eventFilters.deptId" placeholder="部门 ID" class="w-32" />
          </FilterBar>

          <Button variant="outline" :disabled="eventsRes.pending.value" @click="eventsRes.refresh()">
            <RefreshCw class="size-4" :class="{ 'animate-spin': eventsRes.pending.value }" />
            刷新
          </Button>
        </div>

        <LoadError :message="eventsRes.error.value" :retry="eventsRes.refresh" />

        <DataTable
          v-model:expanded="expandedEvents"
          :data="eventsRes.data.value?.items ?? []"
          :columns="eventColumns"
          :get-row-id="row => row.id"
          :loading="eventsRes.pending.value"
          label="告警事件列表"
          manual-sorting
        >
          <template #details="{ item }">
            <div class="grid gap-3 rounded-lg bg-muted/40 p-3 text-xs sm:grid-cols-2">
              <div class="space-y-1">
                <p class="font-medium text-muted-foreground">追踪与处置记录</p>
                <p class="font-mono">DedupKey: {{ item.dedupKey }}</p>
                <p>Webhook 投递时间：{{ item.webhookDeliveredAt ? localTime(item.webhookDeliveredAt) : '—' }}</p>
                <p v-if="item.webhookLastError" class="text-danger">投递错误：{{ item.webhookLastError }}</p>
                <p v-if="item.acknowledgedAt">确认：用户 #{{ item.acknowledgedBy }} @ {{ localTime(item.acknowledgedAt) }}</p>
                <p v-if="item.resolvedAt">解决：用户 #{{ item.resolvedBy }} @ {{ localTime(item.resolvedAt) }}</p>
                <p v-if="item.resolutionNote">处置备注：{{ item.resolutionNote }}</p>
              </div>
              <div class="space-y-1">
                <p class="font-medium text-muted-foreground">事件上下文详情 (detail)</p>
                <pre class="max-h-48 overflow-auto rounded bg-background/70 p-2 font-mono text-[11px]">{{ JSON.stringify(item.detail, null, 2) }}</pre>
              </div>
            </div>
          </template>
          <template #footer>
            <TablePager
              :page="eventPage"
              :page-size="eventSize"
              :total="eventsRes.data.value?.total ?? 0"
              :pending="eventsRes.pending.value"
              :ready="!!eventsRes.data.value && !eventsRes.error.value"
              @page="eventPage = $event"
              @size="eventSize = $event; eventPage = 1"
            />
          </template>
        </DataTable>
      </TabsContent>

      <!-- Tab 2: Alert Rules -->
      <TabsContent v-if="canReadAlerts" value="rules" class="space-y-4">
        <div class="flex flex-wrap items-center justify-between gap-2">
          <FilterBar @apply="rulePage = 1; rulesRes.refresh()" @reset="resetRuleFilters">
            <select v-model="ruleFilters.ruleType" aria-label="规则类型" class="h-9 rounded-md border border-input bg-background px-2.5 text-xs">
              <option value="">全部类型</option>
              <option v-for="rt in gwAlertRuleTypes" :key="rt" :value="rt">{{ gwLabel(rt) }}</option>
            </select>
            <select v-model="ruleFilters.enabled" aria-label="启用状态" class="h-9 rounded-md border border-input bg-background px-2.5 text-xs">
              <option value="">全部状态</option>
              <option value="true">仅启用</option>
              <option value="false">仅停用</option>
            </select>
            <select
              v-if="flatDepts.length"
              v-model="ruleFilters.deptId"
              aria-label="部门筛选"
              class="h-9 rounded-md border border-input bg-background px-2.5 text-xs"
            >
              <option value="">全部部门</option>
              <option v-for="d in flatDepts" :key="d.id" :value="d.id">{{ d.name }} (#{{ d.id }})</option>
            </select>
            <Input v-else v-model="ruleFilters.deptId" placeholder="部门 ID" class="w-32" />
          </FilterBar>

          <div class="flex flex-wrap items-center gap-2">
            <Button variant="outline" :disabled="rulesRes.pending.value" @click="rulesRes.refresh()">
              <RefreshCw class="size-4" :class="{ 'animate-spin': rulesRes.pending.value }" />
              刷新
            </Button>
            <Button v-if="canManageAlerts" variant="outline" :disabled="evaluating" @click="handleEvaluateNow">
              <Play class="size-4" />
              {{ evaluating ? '评估中…' : '立即评估' }}
            </Button>
            <Button v-if="canManageAlerts" @click="openCreateRule">
              <Plus class="size-4" />
              新建规则
            </Button>
          </div>
        </div>

        <LoadError :message="rulesRes.error.value" :retry="rulesRes.refresh" />

        <PagedTable
          :data="rulesRes.data.value?.items ?? []"
          :columns="ruleColumns"
          :row-id="row => row.id"
          :pending="rulesRes.pending.value"
          :ready="!!rulesRes.data.value && !rulesRes.error.value"
          :page="rulePage"
          :page-size="ruleSize"
          :total="rulesRes.data.value?.total ?? 0"
          label="告警规则列表"
          @page="rulePage = $event"
          @size="ruleSize = $event; rulePage = 1"
        />
      </TabsContent>

      <!-- Tab 3: Reconciliation Runs -->
      <TabsContent v-if="canReadReconcile" value="reconcile" class="space-y-4">
        <div class="flex flex-wrap items-center justify-between gap-2">
          <FilterBar @apply="reconcilePage = 1; reconcileRes.refresh()" @reset="resetReconcileFilters">
            <select v-model="reconcileFilters.status" aria-label="巡检状态" class="h-9 rounded-md border border-input bg-background px-2.5 text-xs">
              <option value="">全部状态</option>
              <option v-for="st in gwReconcileStatuses" :key="st" :value="st">{{ gwLabel(st) }}</option>
            </select>
            <select v-model="reconcileFilters.triggerType" aria-label="触发方式" class="h-9 rounded-md border border-input bg-background px-2.5 text-xs">
              <option value="">全部触发方式</option>
              <option v-for="tt in gwReconcileTriggerTypes" :key="tt" :value="tt">{{ gwLabel(tt) }}</option>
            </select>
          </FilterBar>

          <div class="flex items-center gap-2">
            <Button variant="outline" :disabled="reconcileRes.pending.value" @click="reconcileRes.refresh()">
              <RefreshCw class="size-4" :class="{ 'animate-spin': reconcileRes.pending.value }" />
              刷新
            </Button>
            <Button v-if="canRunReconcile" :disabled="runningReconcile" @click="handleTriggerReconcile">
              <Scale class="size-4" />
              {{ runningReconcile ? '对账中…' : '立即执行对账巡检' }}
            </Button>
          </div>
        </div>

        <Card v-if="reconcileRes.error.value && /403|权限|DataScope|forbidden/i.test(reconcileRes.error.value)">
          <CardContent class="flex items-center gap-3 p-4 text-sm text-warning">
            <ShieldAlert class="size-5 shrink-0" />
            <span>账实对账巡检属于全平台复式账本审计，仅限具备全局 ALL 数据范围的管理员查看与触发。</span>
          </CardContent>
        </Card>
        <LoadError v-else :message="reconcileRes.error.value" :retry="reconcileRes.refresh" />

        <DataTable
          v-model:expanded="expandedRuns"
          :data="reconcileRes.data.value?.items ?? []"
          :columns="reconcileColumns"
          :get-row-id="row => row.id"
          :loading="reconcileRes.pending.value"
          label="对账巡检记录"
          manual-sorting
        >
          <template #details="{ item }">
            <div class="space-y-2 rounded-lg bg-muted/40 p-3 text-xs">
              <p v-if="item.errorMessage" class="rounded border border-danger/40 bg-danger/10 p-2 text-danger">
                执行异常：{{ item.errorMessage }}
              </p>
              <p class="font-medium text-muted-foreground">账实对账报告摘要 (reportJson)</p>
              <pre v-if="item.report" class="max-h-60 overflow-auto rounded bg-background/70 p-2 font-mono text-[11px]">{{ JSON.stringify(item.report, null, 2) }}</pre>
              <p v-else class="text-muted-foreground">暂无报告详情</p>
            </div>
          </template>
          <template #footer>
            <TablePager
              :page="reconcilePage"
              :page-size="reconcileSize"
              :total="reconcileRes.data.value?.total ?? 0"
              :pending="reconcileRes.pending.value"
              :ready="!!reconcileRes.data.value && !reconcileRes.error.value"
              @page="reconcilePage = $event"
              @size="reconcileSize = $event; reconcilePage = 1"
            />
          </template>
        </DataTable>
      </TabsContent>
    </Tabs>

    <!-- Resolve / Acknowledge Event Dialog -->
    <Dialog v-model:open="resolveDialogOpen">
      <DialogContent class="sm:max-w-md">
        <DialogHeader>
          <DialogTitle>
            {{ resolveNextStatus === 'ACKNOWLEDGED' ? '确认告警事件' : '解决告警事件' }}
          </DialogTitle>
          <DialogDescription>
            {{ resolveTarget?.title }}
          </DialogDescription>
        </DialogHeader>
        <div class="space-y-3 py-2">
          <div>
            <label class="mb-1 block text-xs font-medium text-muted-foreground">处置备注（可选，最多 500 字符）</label>
            <Textarea v-model="resolveNote" rows="3" placeholder="例如：已联系部门负责人追加预算或排查上游通道…" />
          </div>
        </div>
        <DialogFooter>
          <Button variant="outline" :disabled="resolveBusy" @click="resolveDialogOpen = false">取消</Button>
          <Button :disabled="resolveBusy" @click="submitResolveStatus">
            {{ resolveBusy ? '提交中…' : (resolveNextStatus === 'ACKNOWLEDGED' ? '确认已知悉' : '标记已解决') }}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>

    <!-- Webhook Test Result Dialog -->
    <Dialog v-model:open="webhookTestDialogOpen">
      <DialogContent class="sm:max-w-md">
        <DialogHeader>
          <DialogTitle>Webhook 投递测试结果</DialogTitle>
          <DialogDescription>规则：{{ webhookTestRuleName }}</DialogDescription>
        </DialogHeader>
        <div v-if="webhookTestResult" class="space-y-3 py-2 text-sm">
          <div class="flex items-center justify-between rounded-lg border border-border p-3">
            <span class="text-muted-foreground">投递状态</span>
            <StatusBadge
              :label="webhookTestResult.delivered ? '投递成功' : '投递失败'"
              :color-tag="webhookTestResult.delivered ? 'success' : 'danger'"
            />
          </div>
          <div class="grid grid-cols-2 gap-3 rounded-lg bg-muted/40 p-3 text-xs">
            <div>
              <span class="text-muted-foreground">HTTP 状态码</span>
              <p class="mt-0.5 font-mono font-medium">{{ webhookTestResult.httpStatus ?? '—' }}</p>
            </div>
            <div>
              <span class="text-muted-foreground">网络耗时</span>
              <p class="mt-0.5 font-mono font-medium">{{ webhookTestResult.latencyMs }} ms</p>
            </div>
          </div>
          <p v-if="webhookTestResult.errorMessage" class="rounded-lg border border-danger/40 bg-danger/10 p-3 text-xs text-danger">
            {{ webhookTestResult.errorMessage }}
          </p>
        </div>
        <DialogFooter>
          <Button @click="webhookTestDialogOpen = false">关闭</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>

    <!-- Create / Edit Alert Rule Drawer -->
    <FormDrawer
      v-model:open="ruleDrawerOpen"
      :title="editingRule ? '编辑告警规则' : '新建告警规则'"
      description="支持部门/项目/Key 水位、渠道健康度与复式账本对账异常五类监控；Webhook URL 与签名密钥落库加密，绝不回传明文。"
      :on-submit="submitRuleForm"
      @error="ruleFormError = $event instanceof Error ? $event.message : '保存告警规则失败'"
    >
      <div class="space-y-3.5">
        <p v-if="ruleFormError" class="rounded-lg border border-danger/40 bg-danger/10 p-3 text-xs text-danger">
          {{ ruleFormError }}
        </p>

        <div>
          <label class="mb-1 block text-xs font-medium text-muted-foreground">规则名称</label>
          <Input v-model="ruleForm.name" placeholder="例如：研发部预算 80% 预警" />
        </div>

        <div class="grid gap-3 sm:grid-cols-2">
          <div>
            <label class="mb-1 block text-xs font-medium text-muted-foreground">规则类型</label>
            <select v-model="ruleForm.ruleType" class="h-9 w-full rounded-md border border-input bg-background px-2.5 text-sm">
              <option v-for="rt in gwAlertRuleTypes" :key="rt" :value="rt">{{ gwLabel(rt) }}</option>
            </select>
          </div>
          <div>
            <label class="mb-1 block text-xs font-medium text-muted-foreground">严重级</label>
            <select v-model="ruleForm.severity" class="h-9 w-full rounded-md border border-input bg-background px-2.5 text-sm">
              <option v-for="sv in gwAlertSeverities" :key="sv" :value="sv">{{ gwLabel(sv) }}</option>
            </select>
          </div>
        </div>

        <label class="flex items-center gap-2 text-sm">
          <Switch v-model="ruleForm.enabled" label="启用规则" />
          <span>启用此告警规则</span>
        </label>

        <!-- Dynamic Scope Fields -->
        <div class="space-y-3 rounded-xl border border-border bg-muted/30 p-3">
          <p class="text-xs font-semibold text-muted-foreground">监控作用域与阈值参数</p>

          <div v-if="showDeptScope">
            <label class="mb-1 block text-xs text-muted-foreground">目标部门（ALL 范围可留空监控全部）</label>
            <select
              v-if="flatDepts.length"
              v-model="ruleForm.deptId"
              class="h-9 w-full rounded-md border border-input bg-background px-2.5 text-sm"
            >
              <option value="">不限 / 全部可见部门</option>
              <option v-for="d in flatDepts" :key="d.id" :value="d.id">{{ d.name }} (#{{ d.id }})</option>
            </select>
            <Input v-else v-model="ruleForm.deptId" placeholder="部门 ID（可选）" />
          </div>

          <div v-if="showProjectScope">
            <label class="mb-1 block text-xs text-muted-foreground">目标项目编码（可选）</label>
            <select
              v-if="projectsRes.data.value?.items?.length"
              v-model="ruleForm.projectCode"
              class="h-9 w-full rounded-md border border-input bg-background px-2.5 text-sm"
            >
              <option value="">不限具体项目</option>
              <option v-for="p in projectsRes.data.value.items" :key="p.id" :value="p.projectCode">
                {{ p.name }} ({{ p.projectCode }})
              </option>
            </select>
            <Input v-else v-model="ruleForm.projectCode" placeholder="项目编码（可选）" class="font-mono text-xs" />
          </div>

          <div v-if="showKeyScope">
            <label class="mb-1 block text-xs text-muted-foreground">目标虚拟密钥（可选）</label>
            <select
              v-if="keysRes.data.value?.items?.length"
              v-model="ruleForm.virtualKeyId"
              class="h-9 w-full rounded-md border border-input bg-background px-2.5 text-sm"
            >
              <option value="">不限具体密钥</option>
              <option v-for="k in keysRes.data.value.items" :key="k.id" :value="k.id">
                {{ k.name }} ({{ k.keyPrefix }})
              </option>
            </select>
            <Input v-else v-model="ruleForm.virtualKeyId" placeholder="虚拟密钥 ID（可选）" />
          </div>

          <div v-if="showProviderScope">
            <label class="mb-1 block text-xs text-muted-foreground">目标上游渠道（可选，需全局 ALL 权限）</label>
            <select
              v-if="providersRes.data.value?.items?.length"
              v-model="ruleForm.providerId"
              class="h-9 w-full rounded-md border border-input bg-background px-2.5 text-sm"
            >
              <option value="">全部上游渠道</option>
              <option v-for="p in providersRes.data.value.items" :key="p.id" :value="p.id">
                {{ p.name }} (#{{ p.id }})
              </option>
            </select>
            <Input v-else v-model="ruleForm.providerId" placeholder="上游渠道 ID（可选）" />
          </div>

          <div class="grid gap-3 sm:grid-cols-2">
            <div v-if="showThreshold">
              <label class="mb-1 block text-xs text-muted-foreground">
                {{ ruleForm.ruleType === 'PROVIDER_HEALTH' ? '失败率阈值 (%)' : '水位阈值 (%)' }}
              </label>
              <Input v-model="ruleForm.thresholdPercent" type="number" min="1" max="100" />
            </div>
            <div v-if="showMinSample">
              <label class="mb-1 block text-xs text-muted-foreground">最小样本数</label>
              <Input v-model="ruleForm.minSampleCount" type="number" min="1" />
            </div>
            <div>
              <label class="mb-1 block text-xs text-muted-foreground">冷却时间（秒，0 表示不抑制）</label>
              <Input v-model="ruleForm.cooldownSec" type="number" min="0" />
            </div>
          </div>
        </div>

        <!-- Webhook Config -->
        <div class="space-y-3 rounded-xl border border-border bg-muted/30 p-3">
          <p class="text-xs font-semibold text-muted-foreground">Webhook 通知与 HMAC-SHA256 签名（可选）</p>
          <p v-if="editingRule?.webhookUrlMasked" class="font-mono text-[11px] text-muted-foreground">
            当前已配置：{{ editingRule.webhookUrlMasked }}
          </p>

          <div>
            <div class="mb-1 flex items-center justify-between">
              <label class="text-xs text-muted-foreground">Webhook URL</label>
              <label v-if="editingRule?.webhookUrlMasked" class="flex items-center gap-1.5 text-[11px] text-danger">
                <Switch v-model="ruleForm.clearWebhookUrl" label="清空 Webhook 地址" /> 清空地址
              </label>
            </div>
            <Input
              v-model="ruleForm.webhookUrl"
              :disabled="ruleForm.clearWebhookUrl"
              :placeholder="webhookUrlPlaceholder"
            />
          </div>

          <div>
            <div class="mb-1 flex items-center justify-between">
              <label class="text-xs text-muted-foreground">
                签名密钥 {{ editingRule?.hasWebhookSecret ? '（已配置）' : '' }}
              </label>
              <label v-if="editingRule?.hasWebhookSecret" class="flex items-center gap-1.5 text-[11px] text-danger">
                <Switch v-model="ruleForm.clearWebhookSecret" label="清空签名密钥" /> 清空密钥
              </label>
            </div>
            <Input
              v-model="ruleForm.webhookSecret"
              type="password"
              :disabled="ruleForm.clearWebhookUrl || ruleForm.clearWebhookSecret"
              :placeholder="webhookSecretPlaceholder"
            />
          </div>
        </div>
      </div>
    </FormDrawer>
  </div>
</template>
