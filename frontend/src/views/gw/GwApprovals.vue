<script setup lang="ts">
import { computed, h, reactive, ref, watch } from 'vue'
import type { ColumnDef } from '@tanstack/vue-table'
import { z } from 'zod'
import { CheckCircle2, Copy, Eye, KeyRound, Plus, RefreshCw, Undo2, XCircle } from '@lucide/vue'
import { ToggleGroupItem, ToggleGroupRoot } from 'reka-ui'
import { toast } from 'vue-sonner'
import { deptsApi } from '@/api/depts'
import { gwApi } from '@/api/gw'
import { usersApi } from '@/api/users'
import type { Body, Schema } from '@/api/types'
import { useAdminData } from '@/composables/useAdminData'
import { usePermission } from '@/composables/usePermission'
import { flattenTree, localTime } from '@/lib/admin'
import { useAuthStore } from '@/stores/auth'
import { cidrListError, maxCidrEntries, maxConcurrentRequestsLimit, parseCidrList, parseConcurrentRequests, routeTypeLabels, routeTypeOptions } from '@/utils/gwKeyPolicy'
import { formatNanoUsd, parseNonNegativeUsdToNanoUsd, parsePositiveUsdToNanoUsd } from '@/utils/gwPricing'
import { Button } from '@/components/ui/button'
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog'
import Input from '@/components/ui/input/Input.vue'
import Switch from '@/components/ui/switch/Switch.vue'
import { Tabs, TabsList, TabsTrigger } from '@/components/ui/tabs'
import Textarea from '@/components/ui/textarea/Textarea.vue'
import FilterBar from '@/components/shared/FilterBar.vue'
import FormDrawer from '@/components/shared/FormDrawer.vue'
import LoadError from '@/components/shared/LoadError.vue'
import PageHeader from '@/components/shared/PageHeader.vue'
import PagedTable from '@/components/shared/PagedTable.vue'
import { confirm } from '@/components/shared/confirm'
import { gwApprovalStatuses, gwApprovalTypes, gwBadge, gwColumn, gwLabel, gwPermissions } from './shared'

defineProps<{ title: string }>()

const auth = useAuthStore()
const { can } = usePermission()

const canRead = computed(() => can(gwPermissions.approvalRead))
const canCreate = computed(() => can(gwPermissions.approvalCreate))
const canReview = computed(() => can(gwPermissions.approvalReview))
const canReadKeys = computed(() => can(gwPermissions.keyRead))
const canReadCatalog = computed(() => can(gwPermissions.catalogRead))
const canReadProjects = computed(() => can(gwPermissions.projectRead))
const canReadDepts = computed(() => can('sys:dept:read'))
const canReadUsers = computed(() => can('sys:user:read'))

const activeTab = ref<Schema<'GwApprovalScope'>>('MINE')
const statusFilter = ref<'' | Schema<'GwApprovalStatus'>>('')
const typeFilter = ref<'' | Schema<'GwApprovalRequestType'>>('')
const deptFilter = ref('')
const page = ref(1)
const pageSize = ref(20)

const queryParams = computed(() => ({
  page: page.value,
  size: pageSize.value,
  scope: activeTab.value,
  status: statusFilter.value || undefined,
  requestType: typeFilter.value || undefined,
  deptId: deptFilter.value.trim() || undefined,
}))

const approvalsRes = useAdminData(
  queryParams,
  signal => gwApi.listApprovals(queryParams.value, signal),
  () => canRead.value,
)

const deptsRes = useAdminData(null, deptsApi.tree, () => canReadDepts.value)
const usersRes = useAdminData(null, signal => usersApi.list({ page: 1, pageSize: 100 }, signal), () => canReadUsers.value)
const keysRes = useAdminData(null, signal => gwApi.listKeys({ page: 1, pageSize: 100 }, signal), () => canReadKeys.value)
const catalogRes = useAdminData(null, signal => gwApi.listCatalogModels({}, signal), () => canReadCatalog.value)
const projectsRes = useAdminData(null, signal => gwApi.listProjects({ status: 'ACTIVE', page: 1, size: 100 }, signal), () => canReadProjects.value)

const flatDepts = computed(() => flattenTree(deptsRes.data.value ?? []).map(({ node }) => node))
const deptNameMap = computed(() => new Map(flatDepts.value.map(d => [d.id, d.name])))
const userNameMap = computed(() => new Map((usersRes.data.value?.items ?? []).map(u => [u.id, u.nickname || u.username])))
const activeKeys = computed(() => (keysRes.data.value?.items ?? []).filter(k => k.status !== 'REVOKED'))
const keyNameMap = computed(() => new Map((keysRes.data.value?.items ?? []).map(k => [k.id, `${k.name} (${k.keyPrefix})`])))
const catalogModels = computed(() => catalogRes.data.value ?? [])
const deptActiveProjects = computed(() => {
  const list = projectsRes.data.value?.items ?? []
  const dept = createForm.deptId.trim()
  return dept ? list.filter(p => p.deptId === dept) : list
})

function deptLabel(deptId: string): string {
  const name = deptNameMap.value.get(deptId)
  return name ? `${name} (#${deptId})` : `部门 #${deptId}`
}

function userLabel(userId: string | null | undefined): string {
  if (!userId) return '—'
  if (auth.user?.profile.id === userId) {
    return `${auth.user.profile.nickname || auth.user.profile.username} (我)`
  }
  const name = userNameMap.value.get(userId)
  return name ? `${name} (#${userId})` : `用户 #${userId}`
}

function keyLabel(keyId: string | null | undefined): string {
  if (!keyId) return '—'
  return keyNameMap.value.get(keyId) ?? `Key #${keyId}`
}

function switchTab(next: string | number) {
  activeTab.value = String(next) as Schema<'GwApprovalScope'>
  page.value = 1
}

function applyFilters() {
  page.value = 1
  approvalsRes.refresh()
}

function resetFilters() {
  statusFilter.value = ''
  typeFilter.value = ''
  deptFilter.value = ''
  page.value = 1
}

function summarizePayload(row: Schema<'GwApproval'>): string {
  if (row.requestType === 'DEPT_BUDGET_TOP_UP') {
    const p = row.payload as Schema<'GwApprovalBudgetTopUpPayload'>
    return `追加 ${formatNanoUsd(p.amountNanoUsd)}`
  }
  if (row.requestType === 'KEY_QUOTA_ADJUST') {
    const p = row.payload as Schema<'GwApprovalKeyQuotaAdjustPayload'>
    const parts: string[] = []
    if ('monthlyQuotaNanoUsd' in p) {
      parts.push(`月限额 ${p.monthlyQuotaNanoUsd === null ? '不限' : formatNanoUsd(p.monthlyQuotaNanoUsd)}`)
    }
    if ('totalQuotaNanoUsd' in p) {
      parts.push(`总额度 ${p.totalQuotaNanoUsd === null ? '不限' : formatNanoUsd(p.totalQuotaNanoUsd)}`)
    }
    return `${keyLabel(row.targetKeyId)} · ${parts.join(' / ')}`
  }
  const p = row.payload as Schema<'GwApprovalServiceKeyIssuePayload'>
  const quotaText = p.monthlyQuotaNanoUsd ? `月限 ${formatNanoUsd(p.monthlyQuotaNanoUsd)}` : '月限不限'
  const projText = p.projectCode ? ` · 项目 ${p.projectCode}` : ''
  return `服务密钥「${p.name}」· 负责人 ${userLabel(p.ownerUserId)}${projText} · ${quotaText}`
}

// ==================== Create Approval Drawer ====================
const createOpen = ref(false)
const createError = ref('')

const createForm = reactive({
  requestType: 'DEPT_BUDGET_TOP_UP' as Schema<'GwApprovalRequestType'>,
  deptId: '',
  reason: '',
  // DEPT_BUDGET_TOP_UP
  topUpUsd: '50',
  // KEY_QUOTA_ADJUST
  targetKeyId: '',
  adjustMonthlyMode: 'keep' as 'keep' | 'set' | 'unlimited',
  adjustMonthlyUsd: '20',
  adjustTotalMode: 'keep' as 'keep' | 'set' | 'unlimited',
  adjustTotalUsd: '100',
  // SERVICE_KEY_ISSUE
  svcName: '',
  svcOwnerUserId: '',
  svcProjectCode: '',
  svcAllowedModels: [] as string[],
  allowedRouteTypes: [] as Schema<'GwRouteType'>[],
  allowedCidrsInput: '',
  httpLimitEnabled: false,
  httpLimit: '1',
  svcRpmUnlimited: false,
  svcRpmLimit: '60',
  svcTpmUnlimited: false,
  svcTpmLimit: '120000',
  svcJobsUnlimited: false,
  svcMaxConcurrentJobs: '4',
  svcMonthlyUnlimited: false,
  svcMonthlyUsd: '100',
  svcTotalUnlimited: true,
  svcTotalUsd: '500',
  svcExpiresAtLocal: '',
})

const cidrList = computed(() => parseCidrList(createForm.allowedCidrsInput))
const cidrError = computed(() => cidrListError(cidrList.value))

function openCreateDrawer() {
  createError.value = ''
  createForm.requestType = 'DEPT_BUDGET_TOP_UP'
  createForm.deptId = auth.user?.profile.deptId ?? flatDepts.value[0]?.id ?? ''
  createForm.reason = ''
  createForm.topUpUsd = '50'
  createForm.targetKeyId = activeKeys.value[0]?.id ?? ''
  createForm.adjustMonthlyMode = 'set'
  createForm.adjustMonthlyUsd = '20'
  createForm.adjustTotalMode = 'keep'
  createForm.adjustTotalUsd = '100'
  createForm.svcName = ''
  createForm.svcOwnerUserId = auth.user?.profile.id ?? ''
  createForm.svcProjectCode = ''
  createForm.svcAllowedModels = []
  createForm.allowedRouteTypes = []
  createForm.allowedCidrsInput = ''
  createForm.httpLimitEnabled = false
  createForm.httpLimit = '1'
  createForm.svcRpmUnlimited = false
  createForm.svcRpmLimit = '60'
  createForm.svcTpmUnlimited = false
  createForm.svcTpmLimit = '120000'
  createForm.svcJobsUnlimited = false
  createForm.svcMaxConcurrentJobs = '4'
  createForm.svcMonthlyUnlimited = false
  createForm.svcMonthlyUsd = '100'
  createForm.svcTotalUnlimited = true
  createForm.svcTotalUsd = '500'
  createForm.svcExpiresAtLocal = ''
  createOpen.value = true
}

watch(() => createForm.targetKeyId, nextId => {
  const key = activeKeys.value.find(k => k.id === nextId)
  if (key && createForm.requestType === 'KEY_QUOTA_ADJUST') {
    createForm.deptId = key.deptId
  }
})

watch(() => createForm.deptId, nextDept => {
  if (createForm.svcProjectCode) {
    const match = (projectsRes.data.value?.items ?? []).some(
      p => p.projectCode === createForm.svcProjectCode && p.deptId === nextDept.trim(),
    )
    if (!match) createForm.svcProjectCode = ''
  }
})

function toggleModelSelection(modelCode: string) {
  if (createForm.svcAllowedModels.includes(modelCode)) {
    createForm.svcAllowedModels = createForm.svcAllowedModels.filter(m => m !== modelCode)
  } else {
    createForm.svcAllowedModels = [...createForm.svcAllowedModels, modelCode]
  }
}

const baseApprovalSchema = z.object({
  deptId: z.string().trim().regex(/^[1-9][0-9]*$/, '请选择或输入有效部门 ID'),
  reason: z.string().trim().min(1, '请填写申请事由').max(512, '申请事由不能超过 512 字符'),
})

function buildCreateBody(): Body<'createGwApproval'> {
  const baseParsed = baseApprovalSchema.safeParse({
    deptId: createForm.deptId,
    reason: createForm.reason,
  })
  if (!baseParsed.success) {
    throw new Error(baseParsed.error.issues[0]?.message ?? '表单参数有误')
  }
  const { deptId, reason } = baseParsed.data

  if (createForm.requestType === 'DEPT_BUDGET_TOP_UP') {
    const amountNanoUsd = parsePositiveUsdToNanoUsd(createForm.topUpUsd)
    return {
      requestType: 'DEPT_BUDGET_TOP_UP',
      deptId,
      targetKeyId: null,
      payload: { amountNanoUsd },
      reason,
    }
  }

  if (createForm.requestType === 'KEY_QUOTA_ADJUST') {
    const targetKeyId = createForm.targetKeyId.trim()
    if (!/^[1-9][0-9]*$/.test(targetKeyId)) {
      throw new Error('请选择或输入有效的目标虚拟密钥 ID')
    }
    const payload: Schema<'GwApprovalKeyQuotaAdjustPayload'> = {}
    if (createForm.adjustMonthlyMode === 'unlimited') {
      payload.monthlyQuotaNanoUsd = null
    } else if (createForm.adjustMonthlyMode === 'set') {
      payload.monthlyQuotaNanoUsd = parseNonNegativeUsdToNanoUsd(createForm.adjustMonthlyUsd)
    }
    if (createForm.adjustTotalMode === 'unlimited') {
      payload.totalQuotaNanoUsd = null
    } else if (createForm.adjustTotalMode === 'set') {
      payload.totalQuotaNanoUsd = parseNonNegativeUsdToNanoUsd(createForm.adjustTotalUsd)
    }
    if (!('monthlyQuotaNanoUsd' in payload) && !('totalQuotaNanoUsd' in payload)) {
      throw new Error('请至少修改月度配额或总配额中的一项')
    }
    return {
      requestType: 'KEY_QUOTA_ADJUST',
      deptId,
      targetKeyId,
      payload,
      reason,
    }
  }

  // SERVICE_KEY_ISSUE
  const svcName = createForm.svcName.trim()
  if (!svcName || svcName.length > 128) {
    throw new Error('请输入 1–128 字符的服务密钥名称')
  }
  const ownerUserId = createForm.svcOwnerUserId.trim()
  if (!/^[1-9][0-9]*$/.test(ownerUserId)) {
    throw new Error('请选择或输入有效的负责人用户 ID')
  }
  if (cidrError.value) throw new Error(cidrError.value)
  const maxConcurrentRequests = parseConcurrentRequests(createForm.httpLimitEnabled, createForm.httpLimit)
  const rpmLimit = createForm.svcRpmUnlimited ? null : Math.max(0, Math.floor(Number(createForm.svcRpmLimit)))
  const tpmLimit = createForm.svcTpmUnlimited ? null : Math.max(0, Math.floor(Number(createForm.svcTpmLimit)))
  const maxConcurrentJobs = createForm.svcJobsUnlimited ? null : Math.max(0, Math.floor(Number(createForm.svcMaxConcurrentJobs)))
  if ((rpmLimit !== null && !Number.isFinite(rpmLimit))
    || (tpmLimit !== null && !Number.isFinite(tpmLimit))
    || (maxConcurrentJobs !== null && !Number.isFinite(maxConcurrentJobs))) {
    throw new Error('速率或并发限制必须为有效整数')
  }
  const monthlyQuotaNanoUsd = createForm.svcMonthlyUnlimited ? null : parseNonNegativeUsdToNanoUsd(createForm.svcMonthlyUsd)
  const totalQuotaNanoUsd = createForm.svcTotalUnlimited ? null : parseNonNegativeUsdToNanoUsd(createForm.svcTotalUsd)
  let expiresAt: string | null = null
  if (createForm.svcExpiresAtLocal.trim()) {
    const parsedDate = new Date(createForm.svcExpiresAtLocal.trim())
    if (Number.isNaN(parsedDate.getTime()) || parsedDate.getTime() <= Date.now()) {
      throw new Error('过期时间必须为未来的有效日期时间')
    }
    expiresAt = parsedDate.toISOString()
  }

  return {
    requestType: 'SERVICE_KEY_ISSUE',
    deptId,
    targetKeyId: null,
    payload: {
      ownerUserId,
      name: svcName,
      projectCode: createForm.svcProjectCode.trim() || null,
      allowedModels: createForm.svcAllowedModels,
      allowedRouteTypes: createForm.allowedRouteTypes,
      allowedCidrs: cidrList.value.valid,
      maxConcurrentRequests,
      rpmLimit,
      tpmLimit,
      maxConcurrentJobs,
      monthlyQuotaNanoUsd,
      totalQuotaNanoUsd,
      expiresAt,
    },
    reason,
  }
}

async function submitCreate() {
  createError.value = ''
  const body = buildCreateBody()
  await gwApi.createApproval(body)
  toast.success('审批申请已提交')
  page.value = 1
  approvalsRes.refresh()
}

// ==================== Detail Drawer & Review Actions ====================
const detailOpen = ref(false)
const detailLoading = ref(false)
const detailItem = ref<Schema<'GwApproval'> | null>(null)
const serviceKeyPolicy = computed(() => detailItem.value?.requestType === 'SERVICE_KEY_ISSUE'
  ? detailItem.value.payload as Schema<'GwApprovalServiceKeyIssuePayload'>
  : null)
const reviewComment = ref('')
const actionPending = ref(false)

// One-time SERVICE key reveal dialog
const issuedDialogOpen = ref(false)
const issuedPlaintextKey = ref('')
watch(issuedDialogOpen, open => {
  if (!open) issuedPlaintextKey.value = ''
}, { flush: 'sync' })

async function openDetail(row: Schema<'GwApproval'>) {
  detailItem.value = row
  reviewComment.value = ''
  detailOpen.value = true
  detailLoading.value = true
  try {
    detailItem.value = await gwApi.getApproval({ approvalId: row.id })
  } catch (err) {
    toast.error(err instanceof Error ? err.message : '读取审批详情失败')
  } finally {
    detailLoading.value = false
  }
}

async function handleCancel(row: Schema<'GwApproval'>) {
  const ok = await confirm({
    title: `撤回申请「${row.requestNo}」？`,
    description: '撤回后该审批单状态将变为已撤回，无法继续审核。',
    confirmLabel: '确认撤回',
    destructive: true,
  })
  if (!ok) return
  actionPending.value = true
  try {
    const updated = await gwApi.cancelApproval({ approvalId: row.id })
    toast.success('已撤回审批申请')
    if (detailItem.value?.id === row.id) detailItem.value = updated
    approvalsRes.refresh()
  } catch (err) {
    toast.error(err instanceof Error ? err.message : '撤回失败')
  } finally {
    actionPending.value = false
  }
}

async function handleApprove(row: Schema<'GwApproval'>) {
  actionPending.value = true
  try {
    const comment = reviewComment.value.trim()
    const res = await gwApi.approveApproval(
      { approvalId: row.id },
      comment ? { reviewComment: comment } : {},
    )
    toast.success('审批已通过并执行生效')
    detailItem.value = res.approval
    detailOpen.value = false
    approvalsRes.refresh()

    if (res.issuedPlaintextKey) {
      issuedPlaintextKey.value = res.issuedPlaintextKey
      issuedDialogOpen.value = true
    }
  } catch (err) {
    toast.error(err instanceof Error ? err.message : '审批通过失败')
  } finally {
    actionPending.value = false
  }
}

async function handleReject(row: Schema<'GwApproval'>) {
  const comment = reviewComment.value.trim()
  if (!comment) {
    toast.error('驳回申请必须填写审批意见')
    return
  }
  actionPending.value = true
  try {
    const updated = await gwApi.rejectApproval({ approvalId: row.id }, { reviewComment: comment })
    toast.success('已驳回该申请')
    detailItem.value = updated
    detailOpen.value = false
    approvalsRes.refresh()
  } catch (err) {
    toast.error(err instanceof Error ? err.message : '驳回失败')
  } finally {
    actionPending.value = false
  }
}

async function copyIssuedKey() {
  try {
    await navigator.clipboard.writeText(issuedPlaintextKey.value)
    toast.success('已复制服务密钥明文')
  } catch {
    toast.error('剪贴板写入失败，请手动复制')
  }
}

const columns = computed<ColumnDef<Schema<'GwApproval'>>[]>(() => [
  gwColumn('requestNo', '申请编号 / 类型', row =>
    h('div', { class: 'space-y-1' }, [
      h('div', { class: 'font-mono text-xs font-medium' }, row.requestNo),
      gwBadge(row.requestType),
    ])),
  gwColumn('applicant', '申请人 / 部门', row =>
    h('div', { class: 'text-xs space-y-0.5' }, [
      h('div', { class: 'font-medium' }, userLabel(row.applicantUserId)),
      h('div', { class: 'text-muted-foreground' }, deptLabel(row.deptId)),
    ])),
  gwColumn('summary', '申请内容 / 事由', row =>
    h('div', { class: 'max-w-md space-y-0.5 text-xs' }, [
      h('div', { class: 'font-medium text-foreground' }, summarizePayload(row)),
      h('div', { class: 'truncate text-muted-foreground' }, row.reason),
    ])),
  gwColumn('status', '状态', row => gwBadge(row.status)),
  gwColumn('createdAt', '提交时间', row =>
    h('span', { class: 'text-xs tabular-nums text-muted-foreground' }, localTime(row.createdAt))),
  gwColumn('actions', '操作', row => {
    const btns = [
      h(Button, { size: 'sm', variant: 'outline', onClick: () => openDetail(row) }, () => [
        h(Eye, { class: 'size-3.5' }), '详情',
      ]),
    ]
    if (row.status === 'PENDING' && canCreate.value && auth.user?.profile.id === row.applicantUserId) {
      btns.push(h(Button, {
        size: 'sm',
        variant: 'ghost',
        class: 'text-danger',
        onClick: () => handleCancel(row),
      }, () => [h(Undo2, { class: 'size-3.5' }), '撤回']))
    }
    return h('div', { class: 'flex flex-wrap gap-1.5' }, btns)
  }),
])
</script>

<template>
  <div class="space-y-5">
    <PageHeader :title="title" description="提交部门预算追加、密钥配额调整或 SERVICE 密钥申请，并按部门数据范围审核">
      <Button variant="outline" :disabled="approvalsRes.pending.value" @click="approvalsRes.refresh()">
        <RefreshCw class="size-4" :class="{ 'animate-spin': approvalsRes.pending.value }" />
        刷新
      </Button>
      <Button v-if="canCreate" @click="openCreateDrawer">
        <Plus class="size-4" /> 发起申请
      </Button>
    </PageHeader>

    <Tabs :model-value="activeTab" class="space-y-4" @update:model-value="switchTab">
      <TabsList>
        <TabsTrigger value="MINE">我的申请</TabsTrigger>
        <TabsTrigger v-if="canReview" value="PENDING_REVIEW">待我审批</TabsTrigger>
        <TabsTrigger value="ALL">全部记录</TabsTrigger>
      </TabsList>
    </Tabs>

    <FilterBar @apply="applyFilters" @reset="resetFilters">
      <select v-model="typeFilter" aria-label="申请类型" class="h-9 rounded-md border border-input bg-background px-2.5 text-xs">
        <option value="">全部类型</option>
        <option v-for="t in gwApprovalTypes" :key="t" :value="t">{{ gwLabel(t) }}</option>
      </select>
      <select v-model="statusFilter" aria-label="审批状态" class="h-9 rounded-md border border-input bg-background px-2.5 text-xs">
        <option value="">全部状态</option>
        <option v-for="st in gwApprovalStatuses" :key="st" :value="st">{{ gwLabel(st) }}</option>
      </select>
      <select
        v-if="flatDepts.length"
        v-model="deptFilter"
        aria-label="部门筛选"
        class="h-9 rounded-md border border-input bg-background px-2.5 text-xs"
      >
        <option value="">全部部门</option>
        <option v-for="d in flatDepts" :key="d.id" :value="d.id">{{ d.name }} (#{{ d.id }})</option>
      </select>
      <Input v-else v-model="deptFilter" placeholder="部门 ID" class="w-32" />
    </FilterBar>

    <LoadError :message="approvalsRes.error.value" :retry="approvalsRes.refresh" />

    <PagedTable
      :data="approvalsRes.data.value?.items ?? []"
      :columns="columns"
      :row-id="row => row.id"
      :pending="approvalsRes.pending.value"
      :ready="!!approvalsRes.data.value && !approvalsRes.error.value"
      :page="page"
      :page-size="pageSize"
      :total="approvalsRes.data.value?.total ?? 0"
      label="配额与服务密钥审批列表"
      @page="page = $event"
      @size="pageSize = $event; page = 1"
    />

    <!-- Create Approval Drawer -->
    <FormDrawer
      v-model:open="createOpen"
      title="发起配额与密钥审批"
      description="提交后进入 PENDING 状态，审核通过后自动落库或入账生效。"
      submit-label="提交申请"
      :on-submit="submitCreate"
      @error="createError = $event instanceof Error ? $event.message : '提交失败'"
    >
      <div class="space-y-4">
        <p v-if="createError" class="rounded-lg border border-danger/40 bg-danger/10 p-3 text-xs text-danger">
          {{ createError }}
        </p>

        <div>
          <label class="mb-1 block text-xs font-medium text-muted-foreground">申请类型</label>
          <select v-model="createForm.requestType" class="h-9 w-full rounded-md border border-input bg-background px-2.5 text-sm">
            <option v-for="t in gwApprovalTypes" :key="t" :value="t">{{ gwLabel(t) }}</option>
          </select>
        </div>

        <div>
          <label class="mb-1 block text-xs font-medium text-muted-foreground">所属部门</label>
          <select
            v-if="flatDepts.length"
            v-model="createForm.deptId"
            :disabled="createForm.requestType === 'KEY_QUOTA_ADJUST' && !!createForm.targetKeyId"
            class="h-9 w-full rounded-md border border-input bg-background px-2.5 text-sm"
          >
            <option v-for="d in flatDepts" :key="d.id" :value="d.id">{{ d.name }} (#{{ d.id }})</option>
          </select>
          <Input
            v-else
            v-model="createForm.deptId"
            :readonly="createForm.requestType === 'KEY_QUOTA_ADJUST' && !!createForm.targetKeyId"
            placeholder="请输入部门 ID"
          />
        </div>

        <!-- DEPT_BUDGET_TOP_UP -->
        <div v-if="createForm.requestType === 'DEPT_BUDGET_TOP_UP'" class="space-y-3 rounded-lg border border-border p-3">
          <div>
            <label class="mb-1 block text-xs font-medium text-muted-foreground">追加预算金额 (USD)</label>
            <Input v-model="createForm.topUpUsd" placeholder="例如 100 或 25.5" />
            <p class="mt-1 text-[11px] text-muted-foreground">通过高精度 BigInt 无损转换为 nanoUSD 入账。</p>
          </div>
        </div>

        <!-- KEY_QUOTA_ADJUST -->
        <div v-else-if="createForm.requestType === 'KEY_QUOTA_ADJUST'" class="space-y-3 rounded-lg border border-border p-3">
          <div>
            <label class="mb-1 block text-xs font-medium text-muted-foreground">目标虚拟密钥</label>
            <select
              v-if="activeKeys.length"
              v-model="createForm.targetKeyId"
              class="h-9 w-full rounded-md border border-input bg-background px-2.5 text-sm"
            >
              <option v-for="k in activeKeys" :key="k.id" :value="k.id">
                {{ k.name }} ({{ k.keyPrefix }}) · Dept #{{ k.deptId }}
              </option>
            </select>
            <Input v-else v-model="createForm.targetKeyId" placeholder="输入目标虚拟密钥 ID" />
          </div>

          <div class="grid gap-3 sm:grid-cols-2">
            <div class="space-y-1.5">
              <label class="block text-xs font-medium text-muted-foreground">月度配额 (USD)</label>
              <select v-model="createForm.adjustMonthlyMode" class="h-9 w-full rounded-md border border-input bg-background px-2 text-xs">
                <option value="keep">保持不变</option>
                <option value="set">调整为指定金额</option>
                <option value="unlimited">不设上限 (null)</option>
              </select>
              <Input v-if="createForm.adjustMonthlyMode === 'set'" v-model="createForm.adjustMonthlyUsd" placeholder="例如 50" />
            </div>
            <div class="space-y-1.5">
              <label class="block text-xs font-medium text-muted-foreground">总配额 (USD)</label>
              <select v-model="createForm.adjustTotalMode" class="h-9 w-full rounded-md border border-input bg-background px-2 text-xs">
                <option value="keep">保持不变</option>
                <option value="set">调整为指定金额</option>
                <option value="unlimited">不设上限 (null)</option>
              </select>
              <Input v-if="createForm.adjustTotalMode === 'set'" v-model="createForm.adjustTotalUsd" placeholder="例如 200" />
            </div>
          </div>
        </div>

        <!-- SERVICE_KEY_ISSUE -->
        <div v-else class="space-y-3 rounded-lg border border-border p-3">
          <div class="grid gap-3 sm:grid-cols-2">
            <div>
              <label class="mb-1 block text-xs font-medium text-muted-foreground">服务密钥名称</label>
              <Input v-model="createForm.svcName" placeholder="例如 ci-eval-service" />
            </div>
            <div>
              <label class="mb-1 block text-xs font-medium text-muted-foreground">负责人用户</label>
              <select
                v-if="usersRes.data.value?.items?.length"
                v-model="createForm.svcOwnerUserId"
                class="h-9 w-full rounded-md border border-input bg-background px-2.5 text-sm"
              >
                <option v-for="u in usersRes.data.value.items" :key="u.id" :value="u.id">
                  {{ u.nickname || u.username }} (#{{ u.id }})
                </option>
              </select>
              <Input v-else v-model="createForm.svcOwnerUserId" placeholder="用户 ID" />
            </div>
          </div>

          <div v-if="canReadProjects && deptActiveProjects.length">
            <label class="mb-1 block text-xs font-medium text-muted-foreground">归属项目（可选）</label>
            <select
              v-model="createForm.svcProjectCode"
              aria-label="归属项目"
              class="h-9 w-full rounded-md border border-input bg-background px-2.5 text-sm"
            >
              <option value="">不归属特定项目</option>
              <option v-for="p in deptActiveProjects" :key="p.id" :value="p.projectCode">
                {{ p.name }} ({{ p.projectCode }})
              </option>
            </select>
          </div>

          <div>
            <label class="mb-1 block text-xs font-medium text-muted-foreground">
              允许访问的模型（不勾选表示允许全部已启用模型）
            </label>
            <div v-if="catalogModels.length" class="flex max-h-28 flex-wrap gap-1.5 overflow-y-auto rounded-md border border-border p-2">
              <button
                v-for="m in catalogModels"
                :key="m.modelCode"
                type="button"
                class="rounded border px-2 py-0.5 font-mono text-[11px] transition-colors"
                :class="createForm.svcAllowedModels.includes(m.modelCode)
                  ? 'border-primary bg-primary/15 text-primary'
                  : 'border-border text-muted-foreground hover:text-foreground'"
                @click="toggleModelSelection(m.modelCode)"
              >
                {{ m.modelCode }}
              </button>
            </div>
            <p v-else class="text-xs text-muted-foreground">默认允许访问全部已启用模型。</p>
          </div>

          <div class="space-y-2">
            <p class="text-xs font-medium text-muted-foreground">允许路由 / 模态（全不选表示不限）</p>
            <ToggleGroupRoot v-model="createForm.allowedRouteTypes" type="multiple" aria-label="允许路由与模态" class="flex flex-wrap gap-1.5">
              <ToggleGroupItem v-for="type in routeTypeOptions" :key="type" :value="type" as-child>
                <Button type="button" size="sm" :variant="createForm.allowedRouteTypes.includes(type) ? 'default' : 'outline'">
                  {{ routeTypeLabels[type] }}
                </Button>
              </ToggleGroupItem>
            </ToggleGroupRoot>
          </div>

          <div class="space-y-1">
            <label class="block space-y-1 text-xs font-medium text-muted-foreground">
              <span>IP CIDR 白名单</span>
              <Textarea
                v-model="createForm.allowedCidrsInput"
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
                <Switch v-model="createForm.httpLimitEnabled" label="启用 HTTP 并发请求上限" />
                {{ createForm.httpLimitEnabled ? '已启用' : '不限' }}
              </label>
            </div>
            <Input
              v-if="createForm.httpLimitEnabled"
              v-model="createForm.httpLimit"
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

          <div class="grid gap-3 sm:grid-cols-3">
            <div class="space-y-1">
              <div class="flex items-center justify-between text-xs">
                <span class="text-muted-foreground">RPM</span>
                <label class="flex items-center gap-1 text-[11px]"><Switch v-model="createForm.svcRpmUnlimited" label="不限" />不限</label>
              </div>
              <Input v-model="createForm.svcRpmLimit" :disabled="createForm.svcRpmUnlimited" type="number" min="0" />
            </div>
            <div class="space-y-1">
              <div class="flex items-center justify-between text-xs">
                <span class="text-muted-foreground">TPM</span>
                <label class="flex items-center gap-1 text-[11px]"><Switch v-model="createForm.svcTpmUnlimited" label="不限" />不限</label>
              </div>
              <Input v-model="createForm.svcTpmLimit" :disabled="createForm.svcTpmUnlimited" type="number" min="0" />
            </div>
            <div class="space-y-1">
              <div class="flex items-center justify-between text-xs">
                <span class="text-muted-foreground">并发任务</span>
                <label class="flex items-center gap-1 text-[11px]"><Switch v-model="createForm.svcJobsUnlimited" label="不限" />不限</label>
              </div>
              <Input v-model="createForm.svcMaxConcurrentJobs" :disabled="createForm.svcJobsUnlimited" type="number" min="0" />
            </div>
          </div>

          <div class="grid gap-3 sm:grid-cols-2">
            <div class="space-y-1">
              <div class="flex items-center justify-between text-xs">
                <span class="text-muted-foreground">月度配额 (USD)</span>
                <label class="flex items-center gap-1 text-[11px]"><Switch v-model="createForm.svcMonthlyUnlimited" label="不限" />不限</label>
              </div>
              <Input v-model="createForm.svcMonthlyUsd" :disabled="createForm.svcMonthlyUnlimited" placeholder="100" />
            </div>
            <div class="space-y-1">
              <div class="flex items-center justify-between text-xs">
                <span class="text-muted-foreground">总配额 (USD)</span>
                <label class="flex items-center gap-1 text-[11px]"><Switch v-model="createForm.svcTotalUnlimited" label="不限" />不限</label>
              </div>
              <Input v-model="createForm.svcTotalUsd" :disabled="createForm.svcTotalUnlimited" placeholder="500" />
            </div>
          </div>

          <div>
            <label class="mb-1 block text-xs font-medium text-muted-foreground">过期时间（可选，留空永不过期）</label>
            <Input v-model="createForm.svcExpiresAtLocal" type="datetime-local" />
          </div>
        </div>

        <div>
          <label class="mb-1 block text-xs font-medium text-muted-foreground">申请事由</label>
          <Textarea v-model="createForm.reason" rows="3" placeholder="请说明预算用途、调额背景或服务密钥使用场景…" />
        </div>
      </div>
    </FormDrawer>

    <!-- Approval Detail & Review Drawer -->
    <Dialog v-model:open="detailOpen">
      <DialogContent side="right" class="max-w-xl">
        <header class="shrink-0 border-b border-border px-5 py-5 pr-14">
          <DialogHeader>
            <DialogTitle class="flex items-center gap-2">
              <span class="font-mono">{{ detailItem?.requestNo }}</span>
              <component :is="gwBadge(detailItem?.status)" v-if="detailItem" />
            </DialogTitle>
            <DialogDescription>
              {{ detailItem ? gwLabel(detailItem.requestType) : '' }} · {{ detailItem ? deptLabel(detailItem.deptId) : '' }}
            </DialogDescription>
          </DialogHeader>
        </header>

        <div v-if="detailItem" class="min-h-0 flex-1 space-y-4 overflow-y-auto p-5 text-xs">
          <p v-if="detailLoading" class="text-muted-foreground">正在同步最新审批状态…</p>

          <div class="grid grid-cols-2 gap-3 rounded-lg bg-muted/40 p-3">
            <div>
              <span class="text-muted-foreground">申请人</span>
              <p class="mt-0.5 font-medium">{{ userLabel(detailItem.applicantUserId) }}</p>
            </div>
            <div>
              <span class="text-muted-foreground">提交时间</span>
              <p class="mt-0.5 tabular-nums">{{ localTime(detailItem.createdAt) }}</p>
            </div>
            <div>
              <span class="text-muted-foreground">审批人</span>
              <p class="mt-0.5 font-medium">{{ userLabel(detailItem.reviewerUserId) }}</p>
            </div>
            <div>
              <span class="text-muted-foreground">审批时间</span>
              <p class="mt-0.5 tabular-nums">{{ detailItem.reviewedAt ? localTime(detailItem.reviewedAt) : '—' }}</p>
            </div>
          </div>

          <div class="space-y-1.5 rounded-lg border border-border p-3">
            <p class="font-medium text-muted-foreground">申请内容明细</p>
            <p class="text-sm font-medium text-foreground">{{ summarizePayload(detailItem) }}</p>
            <p
              v-if="detailItem.requestType === 'SERVICE_KEY_ISSUE' && (detailItem.payload as Schema<'GwApprovalServiceKeyIssuePayload'>).projectCode"
              class="font-mono text-muted-foreground"
            >
              归属项目：{{ (detailItem.payload as Schema<'GwApprovalServiceKeyIssuePayload'>).projectCode }}
            </p>
            <p class="text-muted-foreground">事由：{{ detailItem.reason }}</p>
            <dl v-if="serviceKeyPolicy" class="space-y-1 rounded bg-muted/40 p-2">
              <div>
                <dt class="text-muted-foreground">允许路由 / 模态</dt>
                <dd>{{ serviceKeyPolicy.allowedRouteTypes?.map(type => routeTypeLabels[type]).join('、') || '不限' }}</dd>
              </div>
              <div>
                <dt class="text-muted-foreground">IP CIDR 白名单</dt>
                <dd class="break-words font-mono">{{ serviceKeyPolicy.allowedCidrs?.join('、') || '不限' }}</dd>
              </div>
              <div>
                <dt class="text-muted-foreground">HTTP 并发请求上限</dt>
                <dd>{{ serviceKeyPolicy.maxConcurrentRequests ?? '不限' }}</dd>
              </div>
            </dl>
            <pre class="mt-2 overflow-x-auto rounded bg-muted/50 p-2 font-mono text-[11px]">{{ JSON.stringify(detailItem.payload, null, 2) }}</pre>
          </div>

          <div v-if="detailItem.reviewComment || detailItem.executionResult" class="space-y-2 rounded-lg border border-border p-3">
            <p class="font-medium text-muted-foreground">审批结果与执行回执</p>
            <p v-if="detailItem.reviewComment">审批意见：{{ detailItem.reviewComment }}</p>
            <pre v-if="detailItem.executionResult" class="overflow-x-auto rounded bg-muted/50 p-2 font-mono text-[11px]">{{ JSON.stringify(detailItem.executionResult, null, 2) }}</pre>
          </div>

          <!-- Review Controls (for PENDING requests when reviewer has permission) -->
          <div v-if="detailItem.status === 'PENDING' && canReview" class="space-y-3 rounded-lg border border-primary/30 bg-primary/5 p-3">
            <label class="block font-medium">审批意见（驳回必填，通过选填）</label>
            <Textarea v-model="reviewComment" rows="2" placeholder="输入审批意见…" />
            <div class="flex justify-end gap-2">
              <Button variant="outline" class="text-danger" :disabled="actionPending" @click="handleReject(detailItem)">
                <XCircle class="size-3.5" /> 驳回
              </Button>
              <Button :disabled="actionPending" @click="handleApprove(detailItem)">
                <CheckCircle2 class="size-3.5" /> 通过并执行
              </Button>
            </div>
          </div>
        </div>

        <footer v-if="detailItem" class="flex shrink-0 justify-between gap-2 border-t border-border p-4">
          <Button
            v-if="detailItem.status === 'PENDING' && canCreate && auth.user?.profile.id === detailItem.applicantUserId"
            variant="outline"
            class="text-danger"
            :disabled="actionPending"
            @click="handleCancel(detailItem)"
          >
            <Undo2 class="size-3.5" /> 撤回申请
          </Button>
          <span v-else />
          <Button variant="outline" @click="detailOpen = false">关闭</Button>
        </footer>
      </DialogContent>
    </Dialog>

    <!-- One-Time Plaintext SERVICE Key Reveal Dialog -->
    <Dialog v-model:open="issuedDialogOpen">
      <DialogContent class="sm:max-w-lg">
        <DialogHeader>
          <DialogTitle class="flex items-center gap-2">
            <KeyRound class="size-5 text-primary" />
            服务密钥已签发（仅展示一次）
          </DialogTitle>
          <DialogDescription>
            审批已通过并签发服务密钥。请在关闭弹窗前复制并妥善保存明文。
          </DialogDescription>
        </DialogHeader>
        <div class="space-y-3 py-2">
          <div class="rounded-lg border border-warning/40 bg-warning/10 p-3 font-mono text-xs break-all select-all">
            {{ issuedPlaintextKey }}
          </div>
        </div>
        <DialogFooter class="flex-wrap gap-2">
          <Button variant="outline" @click="copyIssuedKey">
            <Copy class="size-3.5" /> 复制到剪贴板
          </Button>
          <Button @click="issuedDialogOpen = false">我已妥善保存</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  </div>
</template>
