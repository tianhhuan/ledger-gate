<script setup lang="ts">
import { computed, h, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import type { ColumnDef } from '@tanstack/vue-table'
import { ArrowUpRight, Coins, Plus, RefreshCw, Settings2 } from '@lucide/vue'
import { toast } from 'vue-sonner'
import { deptsApi } from '@/api/depts'
import { gwApi } from '@/api/gw'
import type { Schema } from '@/api/types'
import { useAdminData } from '@/composables/useAdminData'
import { usePermission } from '@/composables/usePermission'
import { flattenTree } from '@/lib/admin'
import { usePermissionStore } from '@/stores/permission'
import { formatNanoUsd, nanoUsdToUsdInput, parseNonNegativeUsdToNanoUsd, parsePositiveUsdToNanoUsd } from '@/utils/gwPricing'
import { Button } from '@/components/ui/button'
import Input from '@/components/ui/input/Input.vue'
import FilterBar from '@/components/shared/FilterBar.vue'
import FormDrawer from '@/components/shared/FormDrawer.vue'
import LoadError from '@/components/shared/LoadError.vue'
import PageHeader from '@/components/shared/PageHeader.vue'
import PagedTable from '@/components/shared/PagedTable.vue'
import StatusBadge from '@/components/shared/StatusBadge.vue'
import { gwColumn, gwPermissions } from './shared'

defineProps<{ title: string }>()

const router = useRouter()
const permissionStore = usePermissionStore()
const { can } = usePermission()

const canRead = computed(() => can(gwPermissions.budgetRead))
const canUpdate = computed(() => can(gwPermissions.budgetUpdate))
const canTopUp = computed(() => can(gwPermissions.budgetTopUp))
const canReadDepts = computed(() => can('sys:dept:read'))

const ledgerCenterPath = computed(() =>
  permissionStore.pages.find(p => p.componentKey === 'ledger/center')?.path,
)

const deptFilter = ref('')
const page = ref(1)
const pageSize = ref(20)
const queryParams = computed(() => ({
  page: page.value,
  pageSize: pageSize.value,
  deptId: deptFilter.value.trim() || undefined,
}))

const budgetsRes = useAdminData(
  queryParams,
  signal => gwApi.listBudgets(queryParams.value, signal),
  () => canRead.value,
)

const deptsRes = useAdminData(
  null,
  deptsApi.tree,
  () => canReadDepts.value,
)

const deptNameMap = computed(() =>
  new Map(flattenTree(deptsRes.data.value ?? []).map(({ node }) => [node.id, node.name])),
)

function deptLabel(deptId: string) {
  if (deptId === '0') return '默认全局模板 (0)'
  const name = deptNameMap.value.get(deptId)
  return name ? `${name} (${deptId})` : `部门 #${deptId}`
}

function generateUuid(): string {
  if (typeof crypto.randomUUID === 'function') return crypto.randomUUID()
  const bytes = crypto.getRandomValues(new Uint8Array(16))
  bytes[6] = (bytes[6]! & 0x0f) | 0x40
  bytes[8] = (bytes[8]! & 0x3f) | 0x80
  const hex = Array.from(bytes, b => b.toString(16).padStart(2, '0')).join('')
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`
}

function renderWaterlineBar(row: Schema<'GwDeptBudget'>) {
  const limit = BigInt(row.budgetLimitNanoUsd)
  const spent = BigInt(row.spentNanoUsd)
  const frozen = BigInt(row.frozenNanoUsd)
  const spentPct = limit > 0n ? Math.min(100, Number((spent * 100n) / limit)) : 0
  const frozenPct = limit > 0n ? Math.min(100 - spentPct, Number((frozen * 100n) / limit)) : 0
  const usedPct = limit > 0n ? Math.min(100, Number(((spent + frozen) * 100n) / limit)) : 0
  const warn = limit > 0n && usedPct >= row.warningThresholdPct

  return h('div', { class: 'min-w-52 space-y-1.5' }, [
    h('div', { class: 'flex items-center justify-between gap-2 text-xs tabular-nums' }, [
      h('span', `已用 ${formatNanoUsd(row.spentNanoUsd)} + 冻结 ${formatNanoUsd(row.frozenNanoUsd)}`),
      warn
        ? h(StatusBadge, { label: `超预警 ${usedPct}%`, colorTag: 'warning' })
        : h('span', { class: 'text-muted-foreground' }, `${usedPct}% / 阈值 ${row.warningThresholdPct}%`),
    ]),
    h('div', { class: 'flex h-2 w-full overflow-hidden rounded-full bg-muted' }, [
      h('div', { class: 'h-full bg-primary transition-all', style: { width: `${spentPct}%` } }),
      h('div', { class: 'h-full bg-warning transition-all', style: { width: `${frozenPct}%` } }),
    ]),
    h('div', { class: 'flex justify-between text-[11px] text-muted-foreground tabular-nums' }, [
      h('span', `总额度 ${formatNanoUsd(row.budgetLimitNanoUsd)}`),
      h('span', `可用 ${formatNanoUsd(row.availableNanoUsd)}`),
    ]),
  ])
}

// Configure Budget Policy Drawer
const policyOpen = ref(false)
const policyForm = reactive({
  deptId: '',
  monthlyBaseBudgetUsd: '100',
  warningThresholdPct: '80',
  selfKeyMaxMonthlyQuotaUsd: '20',
  selfKeyMaxRpm: '30',
  selfKeyMaxTpm: '60000',
  selfKeyMaxConcurrentJobs: '2',
})

function openPolicyDrawer(row?: Schema<'GwDeptBudget'>) {
  if (row) {
    policyForm.deptId = row.deptId
    policyForm.monthlyBaseBudgetUsd = nanoUsdToUsdInput(row.monthlyBaseBudgetNanoUsd)
    policyForm.warningThresholdPct = String(row.warningThresholdPct)
    policyForm.selfKeyMaxMonthlyQuotaUsd = nanoUsdToUsdInput(row.selfKeyMaxMonthlyQuotaNanoUsd)
    policyForm.selfKeyMaxRpm = String(row.selfKeyMaxRpm)
    policyForm.selfKeyMaxTpm = String(row.selfKeyMaxTpm)
    policyForm.selfKeyMaxConcurrentJobs = String(row.selfKeyMaxConcurrentJobs)
  } else {
    policyForm.deptId = ''
    policyForm.monthlyBaseBudgetUsd = '100'
    policyForm.warningThresholdPct = '80'
    policyForm.selfKeyMaxMonthlyQuotaUsd = '20'
    policyForm.selfKeyMaxRpm = '30'
    policyForm.selfKeyMaxTpm = '60000'
    policyForm.selfKeyMaxConcurrentJobs = '2'
  }
  policyOpen.value = true
}

async function submitPolicy() {
  const deptId = policyForm.deptId.trim()
  if (!deptId) throw new Error('请输入部门 ID')
  await gwApi.updateDeptBudget({ deptId }, {
    monthlyBaseBudgetNanoUsd: parseNonNegativeUsdToNanoUsd(policyForm.monthlyBaseBudgetUsd || '0'),
    warningThresholdPct: Math.min(100, Math.max(1, Math.floor(Number(policyForm.warningThresholdPct) || 80))),
    selfKeyMaxMonthlyQuotaNanoUsd: parseNonNegativeUsdToNanoUsd(policyForm.selfKeyMaxMonthlyQuotaUsd || '0'),
    selfKeyMaxRpm: Math.max(0, Math.floor(Number(policyForm.selfKeyMaxRpm) || 0)),
    selfKeyMaxTpm: Math.max(0, Math.floor(Number(policyForm.selfKeyMaxTpm) || 0)),
    selfKeyMaxConcurrentJobs: Math.max(0, Math.floor(Number(policyForm.selfKeyMaxConcurrentJobs) || 0)),
  })
  toast.success('部门预算与自助模板已保存')
  budgetsRes.refresh()
}

// Top-Up Drawer
const topUpOpen = ref(false)
const topUpDeptId = ref('')
const topUpForm = reactive({
  amountUsd: '50',
  idempotencyKey: '',
  remark: '',
})

function openTopUpDrawer(row: Schema<'GwDeptBudget'>) {
  topUpDeptId.value = row.deptId
  topUpForm.amountUsd = '50'
  topUpForm.idempotencyKey = generateUuid()
  topUpForm.remark = ''
  topUpOpen.value = true
}

async function submitTopUp() {
  const amountNanoUsd = parsePositiveUsdToNanoUsd(topUpForm.amountUsd)
  const res = await gwApi.topUpDeptBudget(
    { deptId: topUpDeptId.value },
    {
      amountNanoUsd,
      idempotencyKey: topUpForm.idempotencyKey.trim() || generateUuid(),
      remark: topUpForm.remark.trim() || undefined,
    },
  )
  toast.success(`追加成功，凭证号 #${res.ledgerTransactionId}`)
  budgetsRes.refresh()
}

const columns = computed<ColumnDef<Schema<'GwDeptBudget'>>[]>(() => [
  gwColumn('dept', '部门 / 预算月', row =>
    h('div', { class: 'space-y-0.5' }, [
      h('div', { class: 'font-medium' }, deptLabel(row.deptId)),
      h('div', { class: 'font-mono text-xs text-muted-foreground' }, `预算月 ${row.budgetMonth}`),
    ])),
  gwColumn('waterline', '已消耗 + 冻结预占水位', renderWaterlineBar),
  gwColumn('template', '自助建 Key 上限模板', row =>
    h('div', { class: 'text-xs text-muted-foreground tabular-nums space-y-0.5' }, [
      h('div', `月配额 ≤ ${formatNanoUsd(row.selfKeyMaxMonthlyQuotaNanoUsd)}`),
      h('div', `RPM ${row.selfKeyMaxRpm} · TPM ${row.selfKeyMaxTpm} · 并发 ${row.selfKeyMaxConcurrentJobs}`),
    ])),
  gwColumn('actions', '操作', row => {
    const btns = []
    if (canUpdate.value) {
      btns.push(h(Button, { size: 'sm', variant: 'outline', onClick: () => openPolicyDrawer(row) }, () => [
        h(Settings2, { class: 'size-3.5' }),
        '配置策略',
      ]))
    }
    if (canTopUp.value) {
      btns.push(h(Button, { size: 'sm', variant: 'outline', onClick: () => openTopUpDrawer(row) }, () => [
        h(Coins, { class: 'size-3.5' }),
        '追加额度',
      ]))
    }
    if (ledgerCenterPath.value && row.ledgerAccountId) {
      btns.push(h(Button, {
        size: 'sm',
        variant: 'outline',
        onClick: () => router.push({ path: ledgerCenterPath.value!, query: { accountId: row.ledgerAccountId } }),
      }, () => [
        '账本对账单',
        h(ArrowUpRight, { class: 'size-3.5' }),
      ]))
    }
    return h('div', { class: 'flex flex-wrap gap-1.5' }, btns)
  }),
])
</script>

<template>
  <div class="space-y-5">
    <PageHeader :title="title" description="管理部门月度预算水位、双段预占冻结监控与员工自助建 Key 模板">
      <Button variant="outline" :disabled="budgetsRes.pending.value" @click="budgetsRes.refresh()">
        <RefreshCw class="size-4" :class="{ 'animate-spin': budgetsRes.pending.value }" />
        刷新
      </Button>
      <Button v-if="canUpdate" @click="openPolicyDrawer()">
        <Plus class="size-4" />
        配置部门预算
      </Button>
    </PageHeader>

    <LoadError :message="budgetsRes.error.value" :retry="budgetsRes.refresh" />

    <FilterBar v-if="canRead" @apply="page = 1; budgetsRes.refresh()" @reset="deptFilter = ''; page = 1">
      <Input v-model="deptFilter" placeholder="按部门 ID 筛选…" class="w-48" />
    </FilterBar>

    <PagedTable
      v-if="canRead"
      :data="budgetsRes.data.value?.items ?? []"
      :columns="columns"
      :row-id="row => `${row.deptId}-${row.budgetMonth}`"
      :pending="budgetsRes.pending.value"
      :ready="!!budgetsRes.data.value && !budgetsRes.error.value"
      :page="page"
      :page-size="pageSize"
      :total="budgetsRes.data.value?.total ?? 0"
      label="部门预算列表"
      @page="page = $event"
      @size="pageSize = $event; page = 1"
    />

    <!-- Budget Policy Drawer -->
    <FormDrawer
      v-model:open="policyOpen"
      title="配置部门预算与自助模板"
      description="涉及当月预算额度的变更将经由复式账本入账。"
      :on-submit="submitPolicy"
    >
      <div class="space-y-3">
        <div>
          <label class="mb-1 block text-xs font-medium text-muted-foreground">部门 ID（0 代表全局默认）</label>
          <Input v-model="policyForm.deptId" placeholder="例如 1" />
        </div>
        <div class="grid grid-cols-2 gap-3">
          <div>
            <label class="mb-1 block text-xs font-medium text-muted-foreground">月度基础预算（USD）</label>
            <Input v-model="policyForm.monthlyBaseBudgetUsd" placeholder="100.00" />
          </div>
          <div>
            <label class="mb-1 block text-xs font-medium text-muted-foreground">预警阈值（%）</label>
            <Input v-model="policyForm.warningThresholdPct" type="number" min="1" max="100" />
          </div>
        </div>
        <div class="rounded-xl border border-border bg-muted/30 p-3.5 space-y-3">
          <p class="text-xs font-semibold uppercase tracking-wide text-muted-foreground">员工自助建 Key 上限模板</p>
          <div class="grid grid-cols-2 gap-3">
            <div>
              <label class="mb-1 block text-xs text-muted-foreground">单 Key 月配额上限（USD）</label>
              <Input v-model="policyForm.selfKeyMaxMonthlyQuotaUsd" placeholder="20.00" />
            </div>
            <div>
              <label class="mb-1 block text-xs text-muted-foreground">最大并发任务数</label>
              <Input v-model="policyForm.selfKeyMaxConcurrentJobs" type="number" min="0" />
            </div>
            <div>
              <label class="mb-1 block text-xs text-muted-foreground">RPM 上限</label>
              <Input v-model="policyForm.selfKeyMaxRpm" type="number" min="0" />
            </div>
            <div>
              <label class="mb-1 block text-xs text-muted-foreground">TPM 上限</label>
              <Input v-model="policyForm.selfKeyMaxTpm" type="number" min="0" />
            </div>
          </div>
        </div>
      </div>
    </FormDrawer>

    <!-- Top-Up Drawer -->
    <FormDrawer
      v-model:open="topUpOpen"
      :title="`追加当月额度 — ${deptLabel(topUpDeptId)}`"
      description="向当月部门账本户发出 GRANT 授信凭证，自动携带幂等键防重放。"
      submit-label="确认追加"
      :on-submit="submitTopUp"
    >
      <div class="space-y-3">
        <div>
          <label class="mb-1 block text-xs font-medium text-muted-foreground">追加金额（USD，必须大于 0）</label>
          <Input v-model="topUpForm.amountUsd" placeholder="50.00" />
        </div>
        <div>
          <label class="mb-1 block text-xs font-medium text-muted-foreground">幂等键 (Idempotency Key)</label>
          <Input v-model="topUpForm.idempotencyKey" class="font-mono text-xs" />
        </div>
        <div>
          <label class="mb-1 block text-xs font-medium text-muted-foreground">备注（可选）</label>
          <Input v-model="topUpForm.remark" placeholder="例如：专项活动临时扩容" />
        </div>
      </div>
    </FormDrawer>
  </div>
</template>
