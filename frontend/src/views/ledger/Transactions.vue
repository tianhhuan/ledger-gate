<script setup lang="ts">
import { computed, h, reactive, ref } from 'vue'
import { ChevronRight, ChevronDown, Search } from '@lucide/vue'
import type { ExpandedState } from '@tanstack/vue-table'
import { ledger } from '@/api/ledger'
import type { Query, Schema } from '@/api/types'
import { dateBoundary, actions, fieldClass, idOf, timeColumn } from '@/lib/admin'
import { cn } from '@/lib/utils'
import { usePermission } from '@/composables/usePermission'
import { useAdminData } from '@/composables/useAdminData'
import { Button } from '@/components/ui/button'
import { Dialog, DialogContent, DialogDescription, DialogTitle } from '@/components/ui/dialog'
import Input from '@/components/ui/input/Input.vue'
import StatusBadge from '@/components/shared/StatusBadge.vue'
import DataTable from '@/components/shared/DataTable.vue'
import DateRangePicker from '@/components/shared/DateRangePicker.vue'
import LoadError from '@/components/shared/LoadError.vue'
import TablePager from '@/components/shared/TablePager.vue'
import LedgerDialog from './LedgerDialog.vue'
import PostingEditor from './PostingEditor.vue'
import { amountColumn, badge, column, idempotencyKey, label, optional, permissions as p, postingTypes, useLedgerPage } from './shared'
import type { Assets, Transaction } from './shared'

const props = defineProps<{ assets: Assets; assetsPending?: boolean; posted?: Schema<'LedgerTransactionDetail'> }>()
const emit = defineEmits<{ 'close-posted': [] }>()
const { can } = usePermission()
const types = [...postingTypes, 'HOLD_SETTLE', 'REVERSAL']
const initial = () => ({ ledgerCode: '', txType: '', bizRefId: '', dates: {} as { from?: string; to?: string } })
const filters = reactive(initial())
const table = useLedgerPage<Query<'listLedgerTransactions'>, Transaction>(ledger.transactions, () => can(p.transactions))
const { data, pending, error, pager } = table
const expanded = ref<ExpandedState>({})
const expandedId = computed(() => Object.keys(expanded.value)[0])
const detail = useAdminData(expandedId, signal => ledger.transaction({ id: expandedId.value! }, signal), () => !!expandedId.value && can(p.transactions))
const { data: detailData, pending: detailPending, error: detailError } = detail
const entries = computed(() => detailData.value?.id === expandedId.value ? detailData.value?.entries ?? [] : [])
const balanced = computed(() => {
  const net = new Map<string, bigint>()
  for (const row of entries.value) {
    const amount = BigInt(row.amount)
    net.set(row.assetCode, (net.get(row.assetCode) ?? 0n) + (row.direction === 'DEBIT' ? amount : -amount))
  }
  return net.size > 0 && [...net.values()].every(delta => delta === 0n)
})
function apply() {
  expanded.value = {}
  table.apply({
    ledgerCode: optional(filters.ledgerCode), txType: optional(filters.txType), bizRefId: optional(filters.bizRefId),
    postedFrom: dateBoundary(filters.dates.from), postedTo: dateBoundary(filters.dates.to, true),
  })
}
function reset() {
  Object.assign(filters, initial())
  apply()
}

const posting = ref(false)
function openCreate() {
  if (can(p.post)) posting.value = true
}
defineExpose({ openCreate })

const reversing = ref(false)
const target = ref<Transaction>()
const memo = ref('')
let reverseKey: string
function openReverse(row: Transaction) {
  target.value = row
  memo.value = ''
  reverseKey = idempotencyKey()
  reversing.value = true
}
async function reverse() {
  if (!target.value || !memo.value.trim()) return false
  await ledger.reverse(target.value, { idempotencyKey: reverseKey, memo: memo.value.trim() })
  table.refresh()
  detail.refresh()
}

const columns = computed(() => [
  column<Transaction>('id', '凭证编号', row => h('button', {
    type: 'button', 'aria-expanded': expandedId.value === row.id,
    class: 'inline-flex items-center gap-1 font-medium text-primary',
    onClick: () => { expanded.value = expandedId.value === row.id ? {} : { [row.id]: true } },
  }, [h(expandedId.value === row.id ? ChevronDown : ChevronRight, { class: 'size-4' }), row.id])),
  column<Transaction>('ledger', '账套', row => row.ledgerCode),
  column<Transaction>('txType', '凭证类型', row => badge(row.txType)),
  column<Transaction>('bizRefId', '业务单号', row => row.bizRefId ?? '—'),
  column<Transaction>('memo', '摘要', row => row.memo ?? '—'),
  column<Transaction>('reversal', '红冲', row => row.reversedByTxId ? `已红冲 · ${row.reversedByTxId}` : row.reversalOfTxId ? `原凭证 · ${row.reversalOfTxId}` : '—'),
  timeColumn<Transaction>('过账时间'),
  ...(can(p.reverse) ? [actions<Transaction>(row => row.txType === 'REVERSAL' || row.reversedByTxId
    ? [] : [{ label: '红冲', destructive: true, run: () => openReverse(row) }], true)] : []),
])
type Entry = Schema<'LedgerTransactionEntry'>
const entryColumns = computed(() => [
  column<Entry>('account', '账户编号', row => row.accountId),
  column<Entry>('asset', '资产', row => row.assetCode),
  column<Entry>('direction', '方向', row => badge(row.direction)),
  amountColumn<Entry>('amount', '发生额', () => props.assets, row => ({ assetCode: row.assetCode, amount: row.amount })),
  amountColumn<Entry>('after', '余额快照', () => props.assets, row => ({ assetCode: row.assetCode, amount: row.balanceAfter })),
  column<Entry>('memo', '备注', row => row.memo ?? '—'),
  timeColumn<Entry>('时间'),
])
</script>

<template>
  <div class="space-y-3">
    <template v-if="can(p.transactions)">
      <LoadError :message="error" :retry="table.refresh" />
      <DataTable v-model:expanded="expanded" :data="data?.items ?? []" :columns="columns" :get-row-id="idOf" :loading="pending" label="复式凭证">
        <template #toolbar>
          <form class="flex min-w-0 flex-wrap items-center gap-2" aria-label="筛选复式凭证" @submit.prevent="apply">
            <Input v-model="filters.ledgerCode" aria-label="账套" placeholder="账套" maxlength="64" class="h-8 w-24" />
            <select v-model="filters.txType" :class="cn(fieldClass, 'h-8 px-2')" aria-label="凭证类型">
              <option value="">全部凭证类型</option><option v-for="type in types" :key="type" :value="type">{{ label(type) }}</option>
            </select>
            <Input v-model="filters.bizRefId" aria-label="业务单号" placeholder="业务单号" maxlength="128" class="h-8 w-32" />
            <DateRangePicker v-model="filters.dates" class="[&_input]:h-8 [&_button]:size-8" />
            <Button type="submit" variant="secondary" size="sm" :disabled="pending"><Search /> 查询</Button>
            <Button type="button" variant="ghost" size="sm" @click="reset">重置</Button>
          </form>
        </template>
        <template #details>
          <div class="space-y-2 bg-muted/30 p-3">
            <LoadError :message="detailError" :retry="detail.refresh" />
            <StatusBadge v-if="entries.length" :label="balanced ? '借贷平衡' : '借贷不平衡'" :color-tag="balanced ? 'success' : 'danger'" />
            <DataTable :data="entries" :columns="entryColumns" :get-row-id="idOf" :loading="detailPending" label="凭证借贷分录" />
          </div>
        </template>
        <template #footer><TablePager v-bind="pager" @page="page => { expanded = {}; table.setPage(page) }" @size="size => { expanded = {}; table.setSize(size) }" /></template>
      </DataTable>
    </template>
    <Dialog :open="!!posted && can(p.transactions)" @update:open="open => { if (!open) emit('close-posted') }">
      <DialogContent v-if="posted" class="max-w-3xl">
        <DialogTitle>凭证 {{ posted.id }}</DialogTitle>
        <DialogDescription class="text-sm text-muted-foreground">
          {{ posted.ledgerCode }} · {{ label(posted.txType) }}
        </DialogDescription>
        <DataTable :data="posted.entries" :columns="entryColumns" :get-row-id="idOf" label="已过账分录" />
      </DialogContent>
    </Dialog>
    <PostingEditor v-if="posting" v-model="posting" :assets="assets" :ledger-code="filters.ledgerCode" @saved="table.refresh" />
    <LedgerDialog v-if="reversing" v-model="reversing" title="确认红冲凭证" submit-label="确认红冲" :disabled="!memo.trim()" :submit="reverse">
      <p class="text-sm text-muted-foreground">凭证 {{ target?.id }} · {{ target?.ledgerCode }}。系统将登记相反方向的分录。</p>
      <label class="grid gap-1.5 text-sm">红冲原因<Input v-model="memo" maxlength="500" /></label>
    </LedgerDialog>
  </div>
</template>
