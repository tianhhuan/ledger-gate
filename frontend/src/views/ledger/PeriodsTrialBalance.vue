<script setup lang="ts">
import { computed, h, reactive, ref, shallowRef } from 'vue'
import { Download, LockKeyhole, Search } from '@lucide/vue'
import { toast } from 'vue-sonner'
import { ledger, type TrialBalanceQuery } from '@/api/ledger'
import type { Query, Schema } from '@/api/types'
import { useAdminData } from '@/composables/useAdminData'
import { usePermission } from '@/composables/usePermission'
import { fieldClass, idOf } from '@/lib/admin'
import { cn } from '@/lib/utils'
import { downloadAuthenticatedFile } from '@/utils/download'
import DataTable from '@/components/shared/DataTable.vue'
import LedgerAmountText from '@/components/shared/LedgerAmountText.vue'
import LoadError from '@/components/shared/LoadError.vue'
import StatusBadge from '@/components/shared/StatusBadge.vue'
import TablePager from '@/components/shared/TablePager.vue'
import { Button } from '@/components/ui/button'
import Input from '@/components/ui/input/Input.vue'
import PeriodCloseDialog from './PeriodCloseDialog.vue'
import { column, label, optional, permissions as p, useLedgerPage, type Assets } from './shared'

type Period = Schema<'LedgerPeriod'>
type PeriodType = Schema<'LedgerPeriodType'>
type Item = Schema<'LedgerTrialBalanceItem'>
const props = defineProps<{ assets: Assets; assetsPending?: boolean }>()
const { can } = usePermission()
const filter = reactive({ ledgerCode: '', periodType: '' as PeriodType | '' })
const closing = ref(false)
const periods = useLedgerPage<Query<'listLedgerPeriods'>, Period>(
  ({ pageSize, ...params }, signal) => ledger.listLedgerPeriods({ ...params, size: pageSize }, signal),
  () => can(p.periods),
)
const { data: periodData, error: periodError, pending: periodPending, pager } = periods
function filterPeriods() {
  periods.apply({ ledgerCode: optional(filter.ledgerCode), periodType: filter.periodType || undefined })
}

const balanceBadge = (balanced: boolean) => h(StatusBadge, {
  label: balanced ? '平衡' : '不平衡', colorTag: balanced ? 'success' : 'danger',
})
const utc = (value: string) => value.replace('T', ' ').replace(/\.\d{3}Z$/, 'Z')
const periodColumns = [
  column<Period>('ledgerCode', '账本', row => row.ledgerCode),
  column<Period>('periodType', '类型', row => row.periodType === 'DAILY' ? '日结' : '月结'),
  column<Period>('periodKey', '期间', row => row.periodKey),
  column<Period>('window', 'UTC 区间 [起, 止)', row => `${utc(row.periodStart)} — ${utc(row.periodEnd)}`),
  column<Period>('status', '状态', row => row.status === 'CLOSED' ? '已封账' : '开放'),
  column<Period>('accountCount', '科目数', row => row.accountCount.toLocaleString()),
  column<Period>('entryCount', '分录数', row => row.entryCount.toLocaleString()),
  column<Period>('balanced', '试算', row => balanceBadge(row.balanced)),
  column<Period>('closedAt', '封账时间（UTC）', row => utc(row.closedAt)),
  column<Period>('snapshot', '快照', row => row.status === 'CLOSED'
    ? h(Button, { variant: 'ghost', size: 'sm', onClick: (event: MouseEvent) => { event.stopPropagation(); openSnapshot(row) } }, () => '查看快照') : '—'),
]

const selected = shallowRef<Period>()
const filters = reactive({ mode: 'LIVE' as 'LIVE' | 'SNAPSHOT', ledgerCode: '', assetCode: '', from: '', to: '' })
const request = shallowRef<TrialBalanceQuery>()
const message = ref('')
const exporting = ref(false)
const trial = useAdminData(request, signal => ledger.getLedgerTrialBalance(request.value!, signal),
  () => can(p.periods) && !!request.value)
const { data: report, error: trialError, pending: trialPending } = trial
const current = computed(() => trialPending.value || trialError.value ? undefined : report.value)
const assetDetails = computed(() => new Map(current.value?.assetTotals.map(total => [total.assetCode, total])))
const assetCodes = computed(() => [...new Set([
  ...props.assets.map(asset => asset.assetCode), ...(selected.value?.assetSummaries.map(asset => asset.assetCode) ?? []),
])].sort())

function loadTrial() {
  message.value = ''
  try {
    if (filters.mode === 'SNAPSHOT') {
      if (!selected.value) throw new Error('请从期间列表选择已封账快照')
      request.value = { ledgerCode: selected.value.ledgerCode, periodId: selected.value.id, assetCode: optional(filters.assetCode) }
    } else {
      const ledgerCode = optional(filters.ledgerCode)
      if (!ledgerCode) throw new Error('请输入账本')
      const from = filters.from ? new Date(filters.from).toISOString() : undefined
      const to = filters.to ? new Date(filters.to).toISOString() : undefined
      if (from && to && from >= to) throw new Error('结束时间必须晚于开始时间')
      request.value = { ledgerCode, from, to, assetCode: optional(filters.assetCode) }
    }
  } catch (error) {
    message.value = error instanceof Error ? error.message : '无法查询试算平衡'
  }
}

function openSnapshot(period: Period) {
  if (period.status !== 'CLOSED') return
  selected.value = period
  filters.mode = 'SNAPSHOT'
  filters.ledgerCode = period.ledgerCode
  filters.assetCode = ''
  loadTrial()
}

function closed(period: Period) {
  toast.success(`已封账 ${period.periodKey}`)
  if (!can(p.periods)) return
  filter.ledgerCode = period.ledgerCode
  filter.periodType = period.periodType
  filterPeriods()
  openSnapshot(period)
}

async function exportCsv() {
  if (!request.value || !current.value) return
  exporting.value = true
  const params = request.value.periodId === undefined ? { ...request.value, to: current.value.to } : request.value
  try {
    await downloadAuthenticatedFile(ledger.buildLedgerTrialBalanceCsvUrl(params), 'ledger-trial-balance.csv')
  } catch (error) {
    toast.error(error instanceof Error ? error.message : '导出试算平衡失败')
  } finally {
    exporting.value = false
  }
}

const amounts = [
  { key: 'openingBalance', title: '期初余额' }, { key: 'periodDebit', title: '本期借方' },
  { key: 'periodCredit', title: '本期贷方' }, { key: 'closingBalance', title: '期末余额' },
] as const
const totals = [
  { key: 'openingDebitNormal', title: '期初借方' }, { key: 'openingCreditNormal', title: '期初贷方' },
  { key: 'periodDebit', title: '本期借方' }, { key: 'periodCredit', title: '本期贷方' },
  { key: 'closingDebitNormal', title: '期末借方' }, { key: 'closingCreditNormal', title: '期末贷方' },
] as const
const trialColumns = [
  column<Item>('assetCode', '资产', row => row.assetCode),
  column<Item>('accountCode', '科目编码', row => row.accountCode),
  column<Item>('accountName', '科目名称', row => row.accountName),
  column<Item>('accountType', '类型', row => label(row.accountType)),
  column<Item>('normalSide', '正常方向', row => label(row.normalSide)),
  ...amounts.map(({ key, title }) => ({
    ...column<Item>(key, title, row => h(LedgerAmountText, { amount: row[key], asset: assetDetails.value.get(row.assetCode) })),
    meta: { align: 'right' as const },
  })),
]
</script>

<template>
  <div class="space-y-5">
    <section aria-labelledby="ledger-periods" class="space-y-2">
      <div class="flex items-center justify-between gap-2">
        <h2 id="ledger-periods" class="text-sm font-semibold">会计期间</h2>
        <Button v-if="can(p.periodManage)" size="sm" type="button" @click="closing = true"><LockKeyhole /> 期间封账</Button>
      </div>
      <template v-if="can(p.periods)">
        <LoadError :message="periodError" :retry="periods.refresh" />
        <DataTable :data="periodData?.items ?? []" :columns="periodColumns" :get-row-id="idOf" :loading="periodPending"
          label="会计期间" @row-click="openSnapshot">
          <template #toolbar>
            <form class="flex items-center gap-2 overflow-x-auto" aria-label="筛选会计期间" @submit.prevent="filterPeriods">
              <Input v-model="filter.ledgerCode" aria-label="账本" placeholder="账本" maxlength="64" class="h-8 w-32 shrink-0" />
              <select v-model="filter.periodType" :class="cn(fieldClass, 'h-8 shrink-0 px-2')" aria-label="期间类型">
                <option value="">全部类型</option><option value="DAILY">日结</option><option value="MONTHLY">月结</option>
              </select>
              <Button size="sm" variant="secondary" type="submit"><Search /> 查询</Button>
            </form>
          </template>
          <template #footer><TablePager v-bind="pager" @page="periods.setPage" @size="periods.setSize" /></template>
        </DataTable>
      </template>
    </section>
    <section v-if="can(p.periods)" aria-labelledby="ledger-trial" class="space-y-2">
      <div class="flex items-center gap-3">
        <h2 id="ledger-trial" class="text-sm font-semibold">试算平衡表</h2>
        <StatusBadge v-if="current" :label="current.balanced ? '平衡' : '不平衡'" :color-tag="current.balanced ? 'success' : 'danger'" />
        <span v-if="current" class="text-xs text-muted-foreground">
          {{ current.period?.periodKey ?? (current.from ? utc(current.from) : '全部历史') }} · 截至 {{ utc(current.to) }}
        </span>
      </div>
      <form class="flex items-center gap-2 overflow-x-auto rounded-xl border border-border bg-card/70 p-2 backdrop-blur"
        aria-label="筛选试算平衡表" @submit.prevent="loadTrial">
        <select v-model="filters.mode" :class="cn(fieldClass, 'h-8 shrink-0 px-2')" aria-label="试算模式">
          <option value="LIVE">实时区间 LIVE</option><option value="SNAPSHOT">已封账快照 SNAPSHOT</option>
        </select>
        <template v-if="filters.mode === 'LIVE'">
          <Input v-model="filters.ledgerCode" aria-label="账本" placeholder="账本" maxlength="64" class="h-8 w-28 shrink-0" />
          <Input v-model="filters.from" aria-label="开始时间（本地时间）" title="开始时间（本地时间）" type="datetime-local" class="h-8 w-44 shrink-0" />
          <Input v-model="filters.to" aria-label="结束时间（本地时间）" title="结束时间（本地时间）" type="datetime-local" class="h-8 w-44 shrink-0" />
        </template>
        <span v-else class="shrink-0 text-sm text-muted-foreground">{{ selected ? `${selected.ledgerCode} · ${selected.periodKey}` : '请从期间列表选择快照' }}</span>
        <Input v-model="filters.assetCode" aria-label="资产编码" placeholder="全部资产" list="ledger-trial-assets" maxlength="32" class="h-8 w-28 shrink-0" />
        <datalist id="ledger-trial-assets"><option v-for="code in assetCodes" :key="code" :value="code" /></datalist>
        <Button size="sm" type="submit" variant="secondary" :disabled="trialPending"><Search /> 查询</Button>
        <Button size="sm" type="button" variant="outline" :disabled="exporting || !current" @click="exportCsv"><Download /> 导出 CSV</Button>
      </form>
      <p v-if="message" role="alert" class="text-sm text-danger">{{ message }}</p>
      <LoadError :message="trialError" :retry="trial.refresh" />
      <div v-for="total in current?.assetTotals" :key="total.assetCode" class="flex items-center gap-4 overflow-x-auto rounded-xl border border-border bg-card/70 px-3 py-2 backdrop-blur">
        <div class="flex shrink-0 items-center gap-2">
          <strong class="text-sm">{{ total.assetCode }}</strong>
          <StatusBadge :label="total.balanced ? '平衡' : '不平衡'" :color-tag="total.balanced ? 'success' : 'danger'" />
        </div>
        <dl class="flex shrink-0 items-center gap-4 text-right">
          <div v-for="{ key, title } in totals" :key="key">
            <dt class="text-xs text-muted-foreground">{{ title }}</dt>
            <dd class="text-sm"><LedgerAmountText :amount="total[key]" :asset="total" /></dd>
          </div>
        </dl>
      </div>
      <DataTable v-if="request" :data="current?.items ?? []" :columns="trialColumns"
        :get-row-id="item => item.accountId" :loading="trialPending" label="试算平衡明细" />
    </section>
    <PeriodCloseDialog v-if="closing" v-model="closing" :ledger-code="filter.ledgerCode" @closed="closed" />
  </div>
</template>
