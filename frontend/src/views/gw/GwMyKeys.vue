<script setup lang="ts">
import { computed, h, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import type { ColumnDef } from '@tanstack/vue-table'
import { Code2, Copy, KeyRound, Plus, RefreshCw, RotateCw, ShieldAlert, Trash2, UserCheck } from '@lucide/vue'
import { ToggleGroupItem, ToggleGroupRoot } from 'reka-ui'
import { toast } from 'vue-sonner'
import { gwApi } from '@/api/gw'
import { usersApi } from '@/api/users'
import type { Body, Schema } from '@/api/types'
import { useAdminData } from '@/composables/useAdminData'
import { useMutation } from '@/composables/useMutation'
import { usePermission } from '@/composables/usePermission'
import { localTime } from '@/lib/admin'
import { useAuthStore } from '@/stores/auth'
import {
  cidrListError, formatGracePeriod, formatGraceRemaining, maxCidrEntries, maxConcurrentRequestsLimit,
  maxGracePeriodSeconds, parseCidrList, parseConcurrentRequests, routeTypeLabels, routeTypeOptions,
} from '@/utils/gwKeyPolicy'
import { formatNanoUsd, nanoUsdToUsdInput, parseNonNegativeUsdToNanoUsd } from '@/utils/gwPricing'
import { Button } from '@/components/ui/button'
import { Card, CardContent } from '@/components/ui/card'
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog'
import Input from '@/components/ui/input/Input.vue'
import Switch from '@/components/ui/switch/Switch.vue'
import Textarea from '@/components/ui/textarea/Textarea.vue'
import SegmentedControl from '@/components/ui/segmented-control/SegmentedControl.vue'
import FilterBar from '@/components/shared/FilterBar.vue'
import FormDrawer from '@/components/shared/FormDrawer.vue'
import LoadError from '@/components/shared/LoadError.vue'
import PageHeader from '@/components/shared/PageHeader.vue'
import PagedTable from '@/components/shared/PagedTable.vue'
import StatusBadge from '@/components/shared/StatusBadge.vue'
import { confirm } from '@/components/shared/confirm'
import { gwBadge, gwColumn, gwLabel, gwPermissions } from './shared'

defineProps<{ title: string }>()

const auth = useAuthStore()
const { can } = usePermission()

const canRead = computed(() => can(gwPermissions.keyRead))
const canCreate = computed(() => can(gwPermissions.keyCreate))
const canUpdate = computed(() => can(gwPermissions.keyUpdate))
const canDelete = computed(() => can(gwPermissions.keyDelete))
const canRotate = computed(() => can(gwPermissions.keyRotate))
const canRevoke = computed(() => can(gwPermissions.keyRevoke))
const canTransfer = computed(() => can(gwPermissions.keyTransfer))
const canReadTemplate = computed(() => can(gwPermissions.budgetSelfTemplate))
const canReadRoutes = computed(() => can(gwPermissions.routeRead))
const canReadProjects = computed(() => can(gwPermissions.projectRead))

const keyword = ref('')
const deptFilter = ref('')
const projectFilter = ref('')
const page = ref(1)
const pageSize = ref(20)
const queryParams = computed(() => ({
  page: page.value,
  pageSize: pageSize.value,
  keyword: keyword.value.trim() || undefined,
  deptId: deptFilter.value.trim() || undefined,
  projectCode: projectFilter.value.trim() || undefined,
}))

const keysRes = useAdminData(
  queryParams,
  signal => gwApi.listKeys(queryParams.value, signal),
  () => canRead.value,
)

const selfTemplate = useAdminData(
  null,
  signal => gwApi.getSelfTemplate(signal),
  () => canReadTemplate.value,
)

const routesRes = useAdminData(
  null,
  signal => gwApi.listRoutes({ page: 1, pageSize: 100 }, signal),
  () => canReadRoutes.value,
)

const projectsRes = useAdminData(
  null,
  signal => gwApi.listProjects({ status: 'ACTIVE', page: 1, size: 100 }, signal),
  () => canReadProjects.value,
)

const activeProjects = computed(() => projectsRes.data.value?.items ?? [])
const deptActiveProjects = computed(() => {
  const dept = form.deptId.trim()
  if (!dept) return activeProjects.value
  return activeProjects.value.filter(p => p.deptId === dept)
})

const availableModelCodes = computed(() =>
  (routesRes.data.value?.items ?? []).filter(r => r.enabled).map(r => r.modelCode),
)

function refreshAll() {
  keysRes.refresh()
  if (canReadTemplate.value) selfTemplate.refresh()
  if (canReadProjects.value) projectsRes.refresh()
}

function applyFilter() {
  page.value = 1
  keysRes.refresh()
}

function resetFilter() {
  keyword.value = ''
  deptFilter.value = ''
  projectFilter.value = ''
  page.value = 1
}

// Quota Progress helper
function quotaPercent(usedStr: string, limitStr: string | null): number {
  if (!limitStr) return 0
  const limit = BigInt(limitStr)
  if (limit <= 0n) return 100
  const used = BigInt(usedStr)
  const pct = Number((used * 100n) / limit)
  return Math.min(100, Math.max(0, pct))
}

function renderQuotaCell(row: Schema<'GwVirtualKey'>) {
  if (row.monthlyQuotaNanoUsd === null && row.totalQuotaNanoUsd === null) {
    return h('div', { class: 'text-xs space-y-0.5' }, [
      h('div', { class: 'text-muted-foreground' }, `本月已用 ${formatNanoUsd(row.currentMonthUsedNanoUsd)}`),
      h('div', { class: 'text-muted-foreground/80' }, '月/总配额：不限'),
    ])
  }
  const hasMonthlyZero = row.monthlyQuotaNanoUsd === '0'
  const hasTotalZero = row.totalQuotaNanoUsd === '0'
  if (hasMonthlyZero || hasTotalZero) {
    return h('div', { class: 'text-xs text-danger font-medium' }, '零配额（禁止使用）')
  }
  const pct = row.monthlyQuotaNanoUsd
    ? quotaPercent(row.currentMonthUsedNanoUsd, row.monthlyQuotaNanoUsd)
    : quotaPercent(row.totalUsedNanoUsd, row.totalQuotaNanoUsd)
  const usedDisplay = row.monthlyQuotaNanoUsd
    ? `${formatNanoUsd(row.currentMonthUsedNanoUsd)} / ${formatNanoUsd(row.monthlyQuotaNanoUsd)}`
    : `${formatNanoUsd(row.totalUsedNanoUsd)} / ${formatNanoUsd(row.totalQuotaNanoUsd)}`

  return h('div', { class: 'min-w-36 space-y-1' }, [
    h('div', { class: 'flex justify-between text-xs tabular-nums' }, [
      h('span', usedDisplay),
      h('span', { class: 'text-muted-foreground' }, `${pct}%`),
    ]),
    h('div', { class: 'h-1.5 w-full overflow-hidden rounded-full bg-muted' }, [
      h('div', {
        class: `h-full rounded-full transition-all ${pct >= 90 ? 'bg-danger' : pct >= 75 ? 'bg-warning' : 'bg-primary'}`,
        style: { width: `${pct}%` },
      }),
    ]),
  ])
}

// Create / Edit Form
const editorOpen = ref(false)
const editingKey = ref<Schema<'GwVirtualKey'> | null>(null)
const formError = ref('')

const form = reactive({
  keyType: 'PERSONAL' as Schema<'GwKeyType'>,
  ownerUserId: '',
  deptId: '',
  name: '',
  allowedModelsInput: '',
  selectedModels: [] as string[],
  allowedRouteTypes: [] as Schema<'GwRouteType'>[],
  allowedCidrsInput: '',
  httpLimitEnabled: false,
  httpLimit: '1',
  rpmUnlimited: false,
  rpmLimit: '30',
  tpmUnlimited: false,
  tpmLimit: '60000',
  jobsUnlimited: false,
  maxConcurrentJobs: '2',
  monthlyUnlimited: false,
  monthlyQuotaUsd: '10',
  totalUnlimited: true,
  totalQuotaUsd: '',
  expiresAtLocal: '',
  projectCode: '',
  allowProjectOverride: false,
})

const cidrList = computed(() => parseCidrList(form.allowedCidrsInput))
const cidrError = computed(() => cidrListError(cidrList.value))

function openCreate() {
  editingKey.value = null
  formError.value = ''
  const tpl = selfTemplate.data.value
  form.keyType = 'PERSONAL'
  form.ownerUserId = auth.user?.profile.id ?? ''
  form.deptId = auth.user?.profile.deptId ?? tpl?.deptId ?? '0'
  form.name = ''
  form.selectedModels = [...availableModelCodes.value]
  form.allowedModelsInput = ''
  form.allowedRouteTypes = []
  form.allowedCidrsInput = ''
  form.httpLimitEnabled = false
  form.httpLimit = '1'
  form.rpmUnlimited = false
  form.rpmLimit = String(tpl?.selfKeyMaxRpm ?? 30)
  form.tpmUnlimited = false
  form.tpmLimit = String(tpl?.selfKeyMaxTpm ?? 60000)
  form.jobsUnlimited = false
  form.maxConcurrentJobs = String(tpl?.selfKeyMaxConcurrentJobs ?? 2)
  form.monthlyUnlimited = false
  form.monthlyQuotaUsd = tpl ? nanoUsdToUsdInput(tpl.selfKeyMaxMonthlyQuotaNanoUsd) : '10'
  form.totalUnlimited = true
  form.totalQuotaUsd = ''
  form.expiresAtLocal = ''
  form.projectCode = ''
  form.allowProjectOverride = false
  editorOpen.value = true
}

function openEdit(row: Schema<'GwVirtualKey'>) {
  editingKey.value = row
  formError.value = ''
  form.keyType = row.keyType
  form.ownerUserId = row.ownerUserId
  form.deptId = row.deptId
  form.name = row.name
  form.selectedModels = row.allowedModels.filter(m => availableModelCodes.value.includes(m))
  const extraModels = row.allowedModels.filter(m => !availableModelCodes.value.includes(m))
  form.allowedModelsInput = extraModels.join(', ')
  form.allowedRouteTypes = [...(row.allowedRouteTypes ?? [])]
  form.allowedCidrsInput = (row.allowedCidrs ?? []).join('\n')
  form.httpLimitEnabled = row.maxConcurrentRequests != null
  form.httpLimit = String(row.maxConcurrentRequests ?? 1)
  form.rpmUnlimited = row.rpmLimit === null
  form.rpmLimit = row.rpmLimit !== null ? String(row.rpmLimit) : ''
  form.tpmUnlimited = row.tpmLimit === null
  form.tpmLimit = row.tpmLimit !== null ? String(row.tpmLimit) : ''
  form.jobsUnlimited = row.maxConcurrentJobs === null
  form.maxConcurrentJobs = row.maxConcurrentJobs !== null ? String(row.maxConcurrentJobs) : ''
  form.monthlyUnlimited = row.monthlyQuotaNanoUsd === null
  form.monthlyQuotaUsd = row.monthlyQuotaNanoUsd !== null ? nanoUsdToUsdInput(row.monthlyQuotaNanoUsd) : ''
  form.totalUnlimited = row.totalQuotaNanoUsd === null
  form.totalQuotaUsd = row.totalQuotaNanoUsd !== null ? nanoUsdToUsdInput(row.totalQuotaNanoUsd) : ''
  form.expiresAtLocal = row.expiresAt ? row.expiresAt.slice(0, 16) : ''
  form.projectCode = row.projectCode ?? ''
  form.allowProjectOverride = row.allowProjectOverride ?? false
  editorOpen.value = true
}

function toggleModelSelection(code: string) {
  if (form.selectedModels.includes(code)) {
    form.selectedModels = form.selectedModels.filter(m => m !== code)
  } else {
    form.selectedModels = [...form.selectedModels, code]
  }
}

const templateViolations = computed(() => {
  const tpl = selfTemplate.data.value
  if (!tpl || form.keyType !== 'PERSONAL' || auth.superAdmin) return []
  const errors: string[] = []
  if (form.rpmUnlimited || Number(form.rpmLimit) > tpl.selfKeyMaxRpm) {
    errors.push(`RPM 不能超过部门自助上限 ${tpl.selfKeyMaxRpm}`)
  }
  if (form.tpmUnlimited || Number(form.tpmLimit) > tpl.selfKeyMaxTpm) {
    errors.push(`TPM 不能超过部门自助上限 ${tpl.selfKeyMaxTpm}`)
  }
  if (form.jobsUnlimited || Number(form.maxConcurrentJobs) > tpl.selfKeyMaxConcurrentJobs) {
    errors.push(`最大并发任务数不能超过部门自助上限 ${tpl.selfKeyMaxConcurrentJobs}`)
  }
  if (form.monthlyUnlimited) {
    errors.push(`月配额不能设为不限（上限 ${formatNanoUsd(tpl.selfKeyMaxMonthlyQuotaNanoUsd)}）`)
  } else {
    try {
      const nano = BigInt(parseNonNegativeUsdToNanoUsd(form.monthlyQuotaUsd || '0'))
      if (nano > BigInt(tpl.selfKeyMaxMonthlyQuotaNanoUsd)) {
        errors.push(`月配额不能超过部门自助上限 ${formatNanoUsd(tpl.selfKeyMaxMonthlyQuotaNanoUsd)}`)
      }
    } catch {
      errors.push('月配额格式无效')
    }
  }
  return errors
})

// One-time Plaintext Modal
const plaintextModalOpen = ref(false)
const revealedKey = ref<Schema<'GwVirtualKeyWithPlaintext'> | null>(null)

watch(plaintextModalOpen, open => {
  if (!open) revealedKey.value = null
}, { flush: 'sync' })

function showPlaintextModal(res: Schema<'GwVirtualKeyWithPlaintext'>) {
  revealedKey.value = res
  plaintextModalOpen.value = true
}

async function copyText(text: string, label = '内容') {
  try {
    await navigator.clipboard.writeText(text)
    toast.success(`已复制${label}`)
  } catch {
    toast.error('复制失败，请手动复制')
  }
}

async function submitKeyForm() {
  formError.value = ''
  if (!form.name.trim()) throw new Error('请输入密钥名称')
  if (templateViolations.value.length > 0) throw new Error(templateViolations.value[0])
  if (cidrError.value) throw new Error(cidrError.value)

  const extra = form.allowedModelsInput
    .split(',')
    .map(s => s.trim())
    .filter(Boolean)
  const allowedModels = Array.from(new Set([...form.selectedModels, ...extra]))

  const rpmLimit = form.rpmUnlimited ? null : Math.max(0, Math.floor(Number(form.rpmLimit)))
  const tpmLimit = form.tpmUnlimited ? null : Math.max(0, Math.floor(Number(form.tpmLimit)))
  const maxConcurrentJobs = form.jobsUnlimited ? null : Math.max(0, Math.floor(Number(form.maxConcurrentJobs)))
  const maxConcurrentRequests = parseConcurrentRequests(form.httpLimitEnabled, form.httpLimit)
  const monthlyQuotaNanoUsd = form.monthlyUnlimited
    ? null
    : parseNonNegativeUsdToNanoUsd(form.monthlyQuotaUsd || '0')
  const totalQuotaNanoUsd = form.totalUnlimited
    ? null
    : parseNonNegativeUsdToNanoUsd(form.totalQuotaUsd || '0')
  const expiresAt = form.expiresAtLocal ? new Date(form.expiresAtLocal).toISOString() : null

  const projectCode = form.projectCode.trim() || null

  if (editingKey.value) {
    const body: Body<'gwUpdateKey'> = {
      name: form.name.trim(),
      allowedModels,
      allowedRouteTypes: form.allowedRouteTypes,
      allowedCidrs: cidrList.value.valid,
      rpmLimit,
      tpmLimit,
      maxConcurrentJobs,
      maxConcurrentRequests,
      monthlyQuotaNanoUsd,
      totalQuotaNanoUsd,
      expiresAt,
      projectCode,
      allowProjectOverride: form.allowProjectOverride,
    }
    await gwApi.updateKey({ id: editingKey.value.id }, body)
    toast.success('密钥配置已更新')
    keysRes.refresh()
  } else {
    const body: Body<'gwCreateKey'> = {
      keyType: form.keyType,
      ownerUserId: form.ownerUserId.trim() || auth.user?.profile.id || '',
      deptId: form.deptId.trim() || auth.user?.profile.deptId || '0',
      name: form.name.trim(),
      allowedModels,
      allowedRouteTypes: form.allowedRouteTypes,
      allowedCidrs: cidrList.value.valid,
      rpmLimit,
      tpmLimit,
      maxConcurrentJobs,
      maxConcurrentRequests,
      monthlyQuotaNanoUsd,
      totalQuotaNanoUsd,
      expiresAt,
      projectCode,
      allowProjectOverride: form.allowProjectOverride,
    }
    const created = await gwApi.createKey(body)
    toast.success('密钥创建成功')
    keysRes.refresh()
    showPlaintextModal(created)
  }
}

// Key actions
const rotateOpen = ref(false)
const rotateTarget = ref<Schema<'GwVirtualKey'> | null>(null)
const rotateError = ref('')
const gracePresets = [0, 3600, 86400, maxGracePeriodSeconds]
const gracePreset = ref<number | 'custom'>(0)
const customGrace = ref('')
const rotateMutation = useMutation(
  ({ id, gracePeriodSeconds }: { id: string; gracePeriodSeconds: number }) =>
    gwApi.rotateKey({ id }, { gracePeriodSeconds }),
  { successMessage: false, errorMessage: false },
)
const revokeSecondaryMutation = useMutation(
  (id: string) => gwApi.revokeSecondaryKey({ id }),
  { successMessage: '旧密钥已吊销' },
)
const revokeMutation = useMutation(
  (id: string) => gwApi.revokeKey({ id }),
  { successMessage: '密钥已撤销' },
)
const deleteMutation = useMutation(
  (id: string) => gwApi.deleteKey({ id }),
  { successMessage: '密钥已删除' },
)

function openRotate(row: Schema<'GwVirtualKey'>) {
  rotateTarget.value = row
  gracePreset.value = 0
  customGrace.value = ''
  rotateError.value = ''
  rotateOpen.value = true
}

async function submitRotation() {
  if (!rotateTarget.value || rotateMutation.pending.value) return
  rotateError.value = ''
  const gracePeriodSeconds = gracePreset.value === 'custom'
    ? (/^\d+$/.test(customGrace.value) ? Number(customGrace.value) : NaN)
    : gracePreset.value
  if (!Number.isInteger(gracePeriodSeconds) || gracePeriodSeconds < 0 || gracePeriodSeconds > maxGracePeriodSeconds) {
    rotateError.value = `请输入 0–${maxGracePeriodSeconds} 的整数秒数`
    return
  }

  try {
    const res = await rotateMutation.mutate({ id: rotateTarget.value.id, gracePeriodSeconds })
    rotateOpen.value = false
    keysRes.refresh()
    showPlaintextModal(res)
  } catch (error) {
    rotateError.value = error instanceof Error ? error.message : '轮换失败'
  }
}

async function handleRevokeSecondary(row: Schema<'GwVirtualKey'>) {
  const ok = await confirm({
    title: `吊销「${row.name}」的旧密钥？`,
    description: `旧密钥 ${row.secondaryKeyPrefix ?? ''} 将立即失效，请确认客户端已切换到新密钥。`,
    confirmLabel: '确认吊销',
    destructive: true,
  })
  if (!ok) return
  try {
    await revokeSecondaryMutation.mutate(row.id)
    keysRes.refresh()
  } catch {
    // useMutation displays the API error.
  }
}

async function handleRevoke(row: Schema<'GwVirtualKey'>) {
  const ok = await confirm({
    title: `撤销密钥「${row.name}」？`,
    description: '撤销后该密钥将立即失效，无法恢复。',
    confirmLabel: '确认撤销',
    destructive: true,
  })
  if (!ok) return
  await revokeMutation.mutate(row.id)
  keysRes.refresh()
}

async function handleDelete(row: Schema<'GwVirtualKey'>) {
  const ok = await confirm({
    title: `删除密钥「${row.name}」？`,
    description: '仅可删除已撤销或过期的密钥，历史调用流水仍保留。',
    confirmLabel: '确认删除',
    destructive: true,
  })
  if (!ok) return
  await deleteMutation.mutate(row.id)
  keysRes.refresh()
}

// Transfer SERVICE key
const transferOpen = ref(false)
const transferTargetKey = ref<Schema<'GwVirtualKey'> | null>(null)
const transferOwnerId = ref('')
const deptUsers = ref<Schema<'User'>[]>([])

async function openTransfer(row: Schema<'GwVirtualKey'>) {
  transferTargetKey.value = row
  transferOwnerId.value = row.ownerUserId
  transferOpen.value = true
  try {
    const res = await usersApi.list({ deptId: row.deptId, page: 1, pageSize: 100 })
    deptUsers.value = res.items
  } catch {
    deptUsers.value = []
  }
}

async function submitTransfer() {
  if (!transferTargetKey.value || !transferOwnerId.value.trim()) return
  await gwApi.transferKey({ id: transferTargetKey.value.id }, { ownerUserId: transferOwnerId.value.trim() })
  toast.success('服务密钥负责人已移交')
  keysRes.refresh()
}

// Quick Connect Drawer
const quickConnectOpen = ref(false)
const quickKey = ref<Schema<'GwVirtualKey'> | null>(null)
const quickModel = ref('')
const quickSdk = ref<'openai' | 'anthropic' | 'gemini'>('openai')
const quickSdkOptions = [
  { value: 'openai', label: 'OpenAI SDK' },
  { value: 'anthropic', label: 'Anthropic SDK' },
  { value: 'gemini', label: 'Google Gemini' },
] as const

function openQuickConnect(row: Schema<'GwVirtualKey'>) {
  quickKey.value = row
  quickModel.value = row.allowedModels[0] ?? availableModelCodes.value[0] ?? 'gpt-4o-mini'
  quickConnectOpen.value = true
}

const gatewayOrigin = computed(() => (typeof window !== 'undefined' ? window.location.origin : 'https://gateway.example.com'))
const quickKeyTokenPlaceholder = computed(() => {
  if (!quickKey.value) return 'sk-hub-YOUR_KEY'
  return quickKey.value.keyPrefix
})

const quickSnippet = computed(() => {
  const origin = gatewayOrigin.value
  const key = quickKeyTokenPlaceholder.value
  const model = quickModel.value || 'gpt-4o-mini'
  if (quickSdk.value === 'openai') {
    return `import OpenAI from "openai";

const client = new OpenAI({
  apiKey: "${key}",
  baseURL: "${origin}/v1",
});

// 对话 Chat（无论上游是 OpenAI / Anthropic / Gemini，入站统一走 OpenAI 协议）
const res = await client.chat.completions.create({
  model: "${model}",
  messages: [{ role: "user", content: "Hello!" }],
  stream: true,
});`
  }
  if (quickSdk.value === 'anthropic') {
    return `import Anthropic from "@anthropic-ai/sdk";

const client = new Anthropic({
  apiKey: "${key}",
  baseURL: "${origin}",
});

const msg = await client.messages.create({
  model: "${model}",
  max_tokens: 1024,
  messages: [{ role: "user", content: "Hello!" }],
});`
  }
  return `curl -X POST "${origin}/v1beta/models/${model}:generateContent" \\
  -H "Content-Type: application/json" \\
  -H "x-goog-api-key: ${key}" \\
  -d '{
    "contents": [{ "role": "user", "parts": [{ "text": "Hello!" }] }]
  }'`
})

const now = ref(Date.now())
let clock: ReturnType<typeof setInterval>
onMounted(() => { clock = setInterval(() => { now.value = Date.now() }, 1000) })
onBeforeUnmount(() => clearInterval(clock))

const columns = computed<ColumnDef<Schema<'GwVirtualKey'>>[]>(() => [
  gwColumn('name', '密钥名称', row =>
    h('div', { class: 'space-y-1' }, [
      h('div', { class: 'flex items-center gap-2 font-medium' }, [
        h('span', row.name),
        gwBadge(row.keyType),
      ]),
      h('div', { class: 'font-mono text-xs text-muted-foreground' }, row.keyPrefix),
      row.secondaryKeyActive === true ? h('div', { class: 'space-y-0.5 text-xs text-muted-foreground' }, [
        h(StatusBadge, { label: '双活宽限中', colorTag: 'warning' }),
        h('div', { class: 'font-mono' }, row.secondaryKeyPrefix ?? '—'),
        row.secondaryKeyExpiresAt ? h('div', [
          localTime(row.secondaryKeyExpiresAt),
          ' · ',
          formatGraceRemaining(row.secondaryKeyExpiresAt, now.value),
        ]) : null,
      ]) : null,
    ])),
  gwColumn('status', '状态', row => gwBadge(row.status)),
  gwColumn('project', '归属项目', row =>
    row.projectCode
      ? h('div', { class: 'space-y-0.5 text-xs' }, [
          h('div', { class: 'font-mono font-medium' }, row.projectCode),
          row.allowProjectOverride ? h('div', { class: 'text-[11px] text-muted-foreground' }, '允许请求头覆写') : null,
        ])
      : h('span', { class: 'text-xs text-muted-foreground' }, row.allowProjectOverride ? '允许覆写' : '—')),
  gwColumn('quota', '月/总配额进度', renderQuotaCell),
  gwColumn('limits', '速率与并发', row =>
    h('div', { class: 'text-xs tabular-nums space-y-0.5 text-muted-foreground' }, [
      h('div', `RPM: ${row.rpmLimit ?? '不限'} · TPM: ${row.tpmLimit ?? '不限'}`),
      h('div', `HTTP 并发上限：${row.maxConcurrentRequests ?? '不限'}`),
      h('div', `异步媒体并发：${row.maxConcurrentJobs ?? '不限'}`),
    ])),
  gwColumn('policy', '路由 / IP 策略', row =>
    h('div', { class: 'text-xs space-y-0.5 text-muted-foreground' }, [
      h('div', row.allowedRouteTypes?.length ? row.allowedRouteTypes.map(type => routeTypeLabels[type]).join('、') : '路由：全部允许'),
      h('div', row.allowedCidrs?.length ? `${row.allowedCidrs.length} 条 CIDR` : 'IP：不限'),
    ])),
  gwColumn('models', '允许模型', row =>
    row.allowedModels.length === 0
      ? h('span', { class: 'text-xs text-danger' }, '禁止所有模型')
      : h('div', { class: 'flex flex-wrap gap-1 max-w-56' },
          row.allowedModels.slice(0, 4).map(m =>
            h('span', { class: 'rounded-md bg-muted px-1.5 py-0.5 font-mono text-[11px]' }, m),
          ).concat(
            row.allowedModels.length > 4
              ? [h('span', { class: 'text-[11px] text-muted-foreground' }, `+${row.allowedModels.length - 4}`)]
              : [],
          ))),
  gwColumn('updatedAt', '更新时间', row => h('span', { class: 'text-xs text-muted-foreground' }, localTime(row.updatedAt))),
  gwColumn('actions', '操作', row => {
    const btns = [
      h(Button, { size: 'sm', variant: 'outline', onClick: () => openQuickConnect(row) }, () => [
        h(Code2, { class: 'size-3.5' }),
        '接入',
      ]),
    ]
    if (canUpdate.value && row.status === 'ACTIVE') {
      btns.push(h(Button, { size: 'sm', variant: 'outline', onClick: () => openEdit(row) }, () => '编辑'))
    }
    if (canRotate.value && row.status === 'ACTIVE') {
      btns.push(h(Button, { size: 'sm', variant: 'outline', onClick: () => openRotate(row) }, () => [
        h(RotateCw, { class: 'size-3.5' }),
        '轮换',
      ]))
    }
    if (canRotate.value && row.secondaryKeyActive === true) {
      btns.push(h(Button, {
        size: 'sm', variant: 'outline', class: 'text-danger', disabled: revokeSecondaryMutation.pending.value,
        onClick: () => handleRevokeSecondary(row),
      }, () => '吊销旧密钥'))
    }
    if (canTransfer.value && row.keyType === 'SERVICE' && row.status === 'ACTIVE') {
      btns.push(h(Button, { size: 'sm', variant: 'outline', onClick: () => openTransfer(row) }, () => [
        h(UserCheck, { class: 'size-3.5' }),
        '移交',
      ]))
    }
    if (canRevoke.value && row.status === 'ACTIVE') {
      btns.push(h(Button, { size: 'sm', variant: 'outline', class: 'text-danger', onClick: () => handleRevoke(row) }, () => '撤销'))
    }
    if (canDelete.value && row.status !== 'ACTIVE') {
      btns.push(h(Button, { size: 'sm', variant: 'outline', class: 'text-danger', onClick: () => handleDelete(row) }, () => [
        h(Trash2, { class: 'size-3.5' }),
      ]))
    }
    return h('div', { class: 'flex flex-wrap gap-1.5' }, btns)
  }),
])
</script>

<template>
  <div class="space-y-5">
    <PageHeader :title="title" description="自助管理虚拟 API Key、配额限流与多协议快速接入">
      <Button variant="outline" :disabled="keysRes.pending.value" @click="refreshAll">
        <RefreshCw class="size-4" :class="{ 'animate-spin': keysRes.pending.value }" />
        刷新
      </Button>
      <Button v-if="canCreate" @click="openCreate">
        <Plus class="size-4" />
        创建密钥
      </Button>
    </PageHeader>

    <!-- Self-template Banner -->
    <Card v-if="canReadTemplate && selfTemplate.data.value">
      <CardContent class="flex flex-wrap items-center justify-between gap-3 p-4 text-sm">
        <div class="flex items-center gap-2.5">
          <KeyRound class="size-4 text-primary" />
          <span class="font-medium">当前部门自助建 Key 上限模板</span>
          <span class="text-xs text-muted-foreground">(部门 ID: {{ selfTemplate.data.value.deptId ?? '未分配' }})</span>
        </div>
        <div class="flex flex-wrap items-center gap-4 text-xs text-muted-foreground tabular-nums">
          <span>月配额上限: <strong class="text-foreground">{{ formatNanoUsd(selfTemplate.data.value.selfKeyMaxMonthlyQuotaNanoUsd) }}</strong></span>
          <span>RPM 上限: <strong class="text-foreground">{{ selfTemplate.data.value.selfKeyMaxRpm }}</strong></span>
          <span>TPM 上限: <strong class="text-foreground">{{ selfTemplate.data.value.selfKeyMaxTpm }}</strong></span>
          <span>并发任务上限: <strong class="text-foreground">{{ selfTemplate.data.value.selfKeyMaxConcurrentJobs }}</strong></span>
        </div>
      </CardContent>
    </Card>

    <LoadError :message="keysRes.error.value" :retry="keysRes.refresh" />

    <FilterBar v-if="canRead" @apply="applyFilter" @reset="resetFilter">
      <Input v-model="keyword" placeholder="搜索密钥名称…" class="w-56" />
      <Input v-model="deptFilter" placeholder="部门 ID（可选）" class="w-40" />
      <select
        v-if="canReadProjects && activeProjects.length"
        v-model="projectFilter"
        aria-label="项目筛选"
        class="h-9 rounded-md border border-input bg-background px-2.5 text-xs"
      >
        <option value="">全部项目</option>
        <option v-for="p in activeProjects" :key="p.id" :value="p.projectCode">
          {{ p.name }} ({{ p.projectCode }})
        </option>
      </select>
      <Input v-else v-model="projectFilter" placeholder="项目编码（可选）" class="w-40 font-mono text-xs" />
    </FilterBar>

    <PagedTable
      v-if="canRead"
      :data="keysRes.data.value?.items ?? []"
      :columns="columns"
      :row-id="row => row.id"
      :pending="keysRes.pending.value"
      :ready="!!keysRes.data.value && !keysRes.error.value"
      :page="page"
      :page-size="pageSize"
      :total="keysRes.data.value?.total ?? 0"
      label="虚拟密钥列表"
      @page="page = $event"
      @size="pageSize = $event; page = 1"
    />

    <!-- Create / Edit Key Drawer -->
    <FormDrawer
      v-model:open="editorOpen"
      :title="editingKey ? '编辑虚拟密钥' : '创建虚拟密钥'"
      description="配置允许模型、速率限制与预算配额（0 表示禁止使用，留空/勾选不限表示不设独立上限）"
      :on-submit="submitKeyForm"
      @error="formError = $event instanceof Error ? $event.message : '保存密钥失败'"
    >
      <div v-if="formError" class="rounded-lg border border-danger/40 bg-danger/10 p-3 text-xs text-danger">
        {{ formError }}
      </div>
      <div v-if="templateViolations.length" class="rounded-lg border border-warning/40 bg-warning/10 p-3 text-xs text-warning space-y-1">
        <p class="font-medium">超出部门自助模板限制：</p>
        <p v-for="msg in templateViolations" :key="msg">• {{ msg }}</p>
      </div>

      <div class="space-y-3">
        <div>
          <label class="mb-1 block text-xs font-medium text-muted-foreground">密钥名称</label>
          <Input v-model="form.name" placeholder="例如：研发测试密钥" />
        </div>

        <div v-if="!editingKey" class="grid grid-cols-2 gap-3">
          <div>
            <label class="mb-1 block text-xs font-medium text-muted-foreground">密钥类型</label>
            <select v-model="form.keyType" class="h-9 w-full rounded-md border border-input bg-background px-3 text-sm">
              <option value="PERSONAL">{{ gwLabel('PERSONAL') }}</option>
              <option value="SERVICE">{{ gwLabel('SERVICE') }}</option>
            </select>
          </div>
          <div>
            <label class="mb-1 block text-xs font-medium text-muted-foreground">归属部门 ID</label>
            <Input v-model="form.deptId" placeholder="部门 ID" />
          </div>
        </div>

        <div v-if="canReadProjects" class="space-y-2 rounded-lg border border-border/70 bg-muted/20 p-3">
          <div>
            <label class="mb-1 block text-xs font-medium text-muted-foreground">归属项目（可选）</label>
            <select
              v-model="form.projectCode"
              aria-label="归属项目"
              class="h-9 w-full rounded-md border border-input bg-background px-3 text-sm"
            >
              <option value="">不归属特定项目</option>
              <option v-for="p in deptActiveProjects" :key="p.id" :value="p.projectCode">
                {{ p.name }} ({{ p.projectCode }})
              </option>
            </select>
          </div>
          <label class="flex items-center gap-2 text-xs text-muted-foreground">
            <Switch v-model="form.allowProjectOverride" label="允许请求头覆写项目" />
            <span>允许通过 X-Gw-Project 请求头覆写归属项目（需同部门启用项目）</span>
          </label>
        </div>

        <div>
          <label class="mb-1.5 block text-xs font-medium text-muted-foreground">允许访问的逻辑模型</label>
          <div v-if="availableModelCodes.length" class="mb-2 flex flex-wrap gap-1.5">
            <button
              v-for="code in availableModelCodes"
              :key="code"
              type="button"
              class="rounded-md border px-2 py-1 font-mono text-xs transition-colors"
              :class="form.selectedModels.includes(code)
                ? 'border-primary bg-accent text-accent-foreground'
                : 'border-border bg-background text-muted-foreground hover:text-foreground'"
              @click="toggleModelSelection(code)"
            >
              {{ code }}
            </button>
          </div>
          <Input v-model="form.allowedModelsInput" placeholder="补充模型编码，逗号分隔（如 gpt-4o, claude-3-7）" />
        </div>

        <div class="space-y-2">
          <p class="text-xs font-medium text-muted-foreground">允许路由 / 模态（全不选表示不限）</p>
          <ToggleGroupRoot v-model="form.allowedRouteTypes" type="multiple" aria-label="允许路由与模态" class="flex flex-wrap gap-1.5">
            <ToggleGroupItem v-for="type in routeTypeOptions" :key="type" :value="type" as-child>
              <Button type="button" size="sm" :variant="form.allowedRouteTypes.includes(type) ? 'default' : 'outline'">
                {{ routeTypeLabels[type] }}
              </Button>
            </ToggleGroupItem>
          </ToggleGroupRoot>
        </div>

        <div class="space-y-1">
          <label class="block space-y-1 text-xs font-medium text-muted-foreground">
            <span>IP CIDR 白名单</span>
            <Textarea
              v-model="form.allowedCidrsInput"
              :aria-invalid="!!cidrError"
              aria-describedby="cidr-feedback"
              rows="3"
              placeholder="例如 192.0.2.0/24, 2001:db8::/32"
              class="font-mono text-xs"
            />
          </label>
          <div id="cidr-feedback" class="space-y-1 text-xs text-muted-foreground" aria-live="polite">
            <p>已解析 {{ cidrList.valid.length }} / {{ maxCidrEntries }} 条。用换行、逗号或空格分隔，留空表示不限。</p>
            <p v-if="cidrError" class="break-all text-danger">{{ cidrError }}</p>
          </div>
          <p class="text-xs text-muted-foreground">需在后端配置可信代理 CIDR 后对反代真实 IP 生效。</p>
        </div>

        <div class="space-y-1">
          <div class="flex items-center justify-between gap-2 text-xs">
            <span class="font-medium text-muted-foreground">HTTP 并发请求上限</span>
            <label class="flex items-center gap-2">
              <Switch v-model="form.httpLimitEnabled" label="启用 HTTP 并发请求上限" />
              {{ form.httpLimitEnabled ? '已启用' : '不限' }}
            </label>
          </div>
          <Input
            v-if="form.httpLimitEnabled"
            v-model="form.httpLimit"
            aria-label="HTTP 并发请求上限"
            type="number"
            min="1"
            :max="maxConcurrentRequestsLimit"
            step="1"
            required
            class="w-full"
          />
          <p class="text-xs text-muted-foreground">此上限独立于异步媒体并发上限。</p>
        </div>

        <div class="grid grid-cols-2 gap-3">
          <div>
            <div class="mb-1 flex items-center justify-between">
              <label class="text-xs font-medium text-muted-foreground">RPM 上限</label>
              <label class="flex items-center gap-1.5 text-xs text-muted-foreground">
                <Switch v-model="form.rpmUnlimited" label="RPM 不限" /> 不限
              </label>
            </div>
            <Input v-model="form.rpmLimit" :disabled="form.rpmUnlimited" type="number" min="0" />
          </div>
          <div>
            <div class="mb-1 flex items-center justify-between">
              <label class="text-xs font-medium text-muted-foreground">TPM 上限</label>
              <label class="flex items-center gap-1.5 text-xs text-muted-foreground">
                <Switch v-model="form.tpmUnlimited" label="TPM 不限" /> 不限
              </label>
            </div>
            <Input v-model="form.tpmLimit" :disabled="form.tpmUnlimited" type="number" min="0" />
          </div>
        </div>

        <div class="grid grid-cols-2 gap-3">
          <div>
            <div class="mb-1 flex items-center justify-between">
              <label class="text-xs font-medium text-muted-foreground">异步媒体并发上限</label>
              <label class="flex items-center gap-1.5 text-xs text-muted-foreground">
                <Switch v-model="form.jobsUnlimited" label="并发任务不限" /> 不限
              </label>
            </div>
            <Input v-model="form.maxConcurrentJobs" :disabled="form.jobsUnlimited" type="number" min="0" />
          </div>
          <div>
            <label class="mb-1 block text-xs font-medium text-muted-foreground">过期时间（可选，UTC）</label>
            <Input v-model="form.expiresAtLocal" type="datetime-local" />
          </div>
        </div>

        <div class="grid grid-cols-2 gap-3">
          <div>
            <div class="mb-1 flex items-center justify-between">
              <label class="text-xs font-medium text-muted-foreground">月配额（USD）</label>
              <label class="flex items-center gap-1.5 text-xs text-muted-foreground">
                <Switch v-model="form.monthlyUnlimited" label="月配额不限" /> 不限
              </label>
            </div>
            <Input v-model="form.monthlyQuotaUsd" :disabled="form.monthlyUnlimited" placeholder="例如 10.00" />
          </div>
          <div>
            <div class="mb-1 flex items-center justify-between">
              <label class="text-xs font-medium text-muted-foreground">总配额（USD）</label>
              <label class="flex items-center gap-1.5 text-xs text-muted-foreground">
                <Switch v-model="form.totalUnlimited" label="总配额不限" /> 不限
              </label>
            </div>
            <Input v-model="form.totalQuotaUsd" :disabled="form.totalUnlimited" placeholder="例如 50.00" />
          </div>
        </div>
      </div>
    </FormDrawer>

    <Dialog :open="rotateOpen" @update:open="open => { if (!rotateMutation.pending.value) rotateOpen = open }">
      <DialogContent :show-close="!rotateMutation.pending.value">
        <DialogHeader>
          <DialogTitle>轮换密钥「{{ rotateTarget?.name }}」</DialogTitle>
          <DialogDescription>签发新的密钥。宽限期内，本次轮换前的主密钥可继续使用。</DialogDescription>
        </DialogHeader>
        <p v-if="rotateTarget?.secondaryKeyActive" class="text-xs text-warning">
          已处于宽限期的旧密钥将在本次轮换时立即失效。
        </p>
        <fieldset :disabled="rotateMutation.pending.value" class="space-y-2">
          <legend class="mb-2 text-sm font-medium">旧密钥宽限期</legend>
          <div class="flex flex-wrap gap-2">
            <Button
              v-for="seconds in gracePresets"
              :key="seconds"
              type="button"
              size="sm"
              :variant="gracePreset === seconds ? 'default' : 'outline'"
              :aria-pressed="gracePreset === seconds"
              @click="gracePreset = seconds"
            >
              {{ seconds === 0 ? '立即失效' : formatGracePeriod(seconds) }} ({{ seconds }}s)
            </Button>
            <Button
              type="button"
              size="sm"
              :variant="gracePreset === 'custom' ? 'default' : 'outline'"
              :aria-pressed="gracePreset === 'custom'"
              @click="gracePreset = 'custom'"
            >自定义</Button>
          </div>
          <label v-if="gracePreset === 'custom'" class="block space-y-1 text-xs">
            <span>宽限期秒数（0–{{ maxGracePeriodSeconds }}）</span>
            <Input v-model="customGrace" type="number" min="0" :max="maxGracePeriodSeconds" step="1" class="w-full" />
          </label>
        </fieldset>
        <p v-if="rotateError" role="alert" class="text-xs text-danger">{{ rotateError }}</p>
        <DialogFooter>
          <Button variant="outline" :disabled="rotateMutation.pending.value" @click="rotateOpen = false">取消</Button>
          <Button :disabled="rotateMutation.pending.value" @click="submitRotation">
            {{ rotateMutation.pending.value ? '轮换中…' : '确认轮换' }}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>

    <!-- One-time Plaintext Key Modal -->
    <Dialog v-model:open="plaintextModalOpen">
      <DialogContent>
        <DialogHeader>
          <DialogTitle>明文密钥仅展示一次</DialogTitle>
          <DialogDescription>
            请立即复制并妥善保存。出于安全策略，后端仅存储哈希摘要，关闭此弹窗后将无法再次查看完整明文。
          </DialogDescription>
        </DialogHeader>
        <div v-if="revealedKey" class="space-y-4 py-2">
          <div class="flex items-center gap-2 rounded-lg border border-warning/40 bg-warning/10 p-3 text-xs text-warning">
            <ShieldAlert class="size-4 shrink-0" />
            <span>请勿将此密钥提交至代码仓库或保存在浏览器持久化存储中。</span>
          </div>
          <div class="flex items-center gap-2">
            <Input :model-value="revealedKey.plaintextKey" readonly class="font-mono text-xs" />
            <Button variant="outline" @click="copyText(revealedKey.plaintextKey, '明文密钥')">
              <Copy class="size-4" />
              复制
            </Button>
          </div>
          <p v-if="revealedKey.secondaryKeyExpiresAt" class="rounded-lg bg-muted/60 p-3 text-sm">
            旧密钥 <span class="font-mono">{{ revealedKey.secondaryKeyPrefix }}</span>
            将在 {{ localTime(revealedKey.secondaryKeyExpiresAt) }} 自动失效。
            宽限期内，主密钥与旧密钥共享配额和并发槽。
          </p>
        </div>
        <DialogFooter>
          <Button @click="plaintextModalOpen = false">我已保存，关闭</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>

    <!-- Transfer SERVICE Key Dialog -->
    <FormDrawer
      v-model:open="transferOpen"
      title="移交服务密钥负责人"
      description="仅允许移交至同归属部门下的有效用户，保留部门归属与累计用量。"
      submit-label="确认移交"
      :on-submit="submitTransfer"
    >
      <div class="space-y-3">
        <p class="text-sm">目标密钥：<strong>{{ transferTargetKey?.name }}</strong></p>
        <div v-if="deptUsers.length">
          <label class="mb-1 block text-xs font-medium text-muted-foreground">选择新负责人</label>
          <select v-model="transferOwnerId" class="h-9 w-full rounded-md border border-input bg-background px-3 text-sm">
            <option v-for="u in deptUsers" :key="u.id" :value="u.id">
              {{ u.nickname || u.username }} ({{ u.id }})
            </option>
          </select>
        </div>
        <div v-else>
          <label class="mb-1 block text-xs font-medium text-muted-foreground">新负责人用户 ID</label>
          <Input v-model="transferOwnerId" placeholder="输入同部门用户 ID" />
        </div>
      </div>
    </FormDrawer>

    <!-- Quick Connect Drawer -->
    <Dialog v-model:open="quickConnectOpen">
      <DialogContent side="right" class="sm:max-w-xl">
        <DialogHeader>
          <DialogTitle>快速接入指南</DialogTitle>
          <DialogDescription>
            入站协议与上游渠道完全解耦：任意模型均可通过 OpenAI / Anthropic / Gemini 任一协议调用。
          </DialogDescription>
        </DialogHeader>
        <div class="space-y-4 overflow-y-auto py-3">
          <div class="grid grid-cols-2 gap-3">
            <div>
              <label class="mb-1 block text-xs font-medium text-muted-foreground">目标密钥</label>
              <Input :model-value="quickKey ? `${quickKey.name} (${quickKey.keyPrefix})` : ''" readonly />
            </div>
            <div>
              <label class="mb-1 block text-xs font-medium text-muted-foreground">逻辑模型</label>
              <Input v-model="quickModel" placeholder="输入逻辑模型编码" />
            </div>
          </div>

          <SegmentedControl v-model="quickSdk" label="接入协议" :options="quickSdkOptions" />

          <div class="relative rounded-xl border border-border bg-muted/60 p-3">
            <Button
              size="sm"
              variant="outline"
              class="absolute right-2.5 top-2.5"
              @click="copyText(quickSnippet, '接入代码')"
            >
              <Copy class="size-3.5" />
              复制
            </Button>
            <pre class="overflow-x-auto pr-16 font-mono text-xs leading-relaxed">{{ quickSnippet }}</pre>
          </div>
        </div>
      </DialogContent>
    </Dialog>
  </div>
</template>
