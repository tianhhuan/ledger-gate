<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { Search, Timer } from '@lucide/vue'
import { toast } from 'vue-sonner'
import { ledger } from '@/api/ledger'
import type { Query } from '@/api/types'
import { actions, fieldClass, idOf, localTime } from '@/lib/admin'
import { cn } from '@/lib/utils'
import { usePermission } from '@/composables/usePermission'
import Input from '@/components/ui/input/Input.vue'
import { Button } from '@/components/ui/button'
import DataTable from '@/components/shared/DataTable.vue'
import LoadError from '@/components/shared/LoadError.vue'
import TablePager from '@/components/shared/TablePager.vue'
import LedgerDialog from './LedgerDialog.vue'
import { amountColumn, badge, column, idempotencyKey, label, optional, permissions as p, useLedgerPage } from './shared'
import type { Assets, Hold } from './shared'

const props = defineProps<{ assets: Assets; assetsPending?: boolean }>()
const { can } = usePermission()
const statuses = ['OPEN', 'SETTLED', 'VOIDED', 'EXPIRED']
const initial = () => ({ ledgerCode: '', status: '', bizRefId: '' })
const filters = reactive(initial())
const table = useLedgerPage<Query<'listLedgerHolds'>, Hold>(ledger.holds, () => can(p.holds))
const { data, pending, error, pager } = table
function apply() {
  table.apply({ ledgerCode: optional(filters.ledgerCode), status: optional(filters.status), bizRefId: optional(filters.bizRefId) })
}
function reset() {
  Object.assign(filters, initial())
  table.apply()
}

const expiring = ref(false)
async function releaseOverdue() {
  expiring.value = true
  try {
    const { releasedCount } = await ledger.expireOverdueLedgerHolds()
    toast.success(`本次释放 ${releasedCount} 笔过期预占`)
    table.refresh()
  } catch (error) {
    toast.error(error instanceof Error ? error.message : '释放过期预占失败')
  } finally {
    expiring.value = false
  }
}

const releasing = ref(false)
const target = ref<Hold>()
const memo = ref('')
let key: string
function openRelease(row: Hold) {
  target.value = row
  memo.value = ''
  key = idempotencyKey()
  releasing.value = true
}
async function release() {
  if (!target.value || !memo.value.trim()) return false
  await ledger.release(target.value, { idempotencyKey: key, memo: memo.value.trim() })
  table.refresh()
}
const columns = computed(() => [
  column<Hold>('id', '预占单号', row => row.id),
  column<Hold>('ledgerCode', '账套', row => row.ledgerCode),
  column<Hold>('accountId', '账户编号', row => row.accountId),
  column<Hold>('assetCode', '资产', row => row.assetCode),
  column<Hold>('status', '状态', row => badge(row.status)),
  column<Hold>('bizRefId', '业务单号', row => row.bizRefId ?? '—'),
  amountColumn<Hold>('holdAmount', '预占额', () => props.assets, row => ({ assetCode: row.assetCode, amount: row.holdAmount })),
  amountColumn<Hold>('settledAmount', '实结额', () => props.assets, row => ({ assetCode: row.assetCode, amount: row.settledAmount })),
  column<Hold>('expiresAt', '过期时间', row => localTime(row.expiresAt)),
  column<Hold>('settleTxId', '关联凭证', row => row.settleTxId ?? '—'),
  ...(can(p.release) ? [actions<Hold>(row => row.status === 'OPEN' ? [
    { label: '手动释放', destructive: true, run: () => openRelease(row) },
  ] : [], true)] : []),
])
</script>

<template>
  <div class="space-y-3">
    <LoadError :message="error" :retry="table.refresh" />
    <Button v-if="can(p.release) && !can(p.holds)" type="button" :disabled="expiring" @click="releaseOverdue">
      <Timer /> {{ expiring ? '释放中…' : '释放过期预占' }}
    </Button>
    <DataTable v-if="can(p.holds)" :data="data?.items ?? []" :columns="columns" :get-row-id="idOf" :loading="pending" label="预占冻结">
      <template #toolbar>
        <form class="flex min-w-0 flex-wrap items-center gap-2" aria-label="筛选预占冻结" @submit.prevent="apply">
          <Input v-model="filters.ledgerCode" aria-label="账套" placeholder="账套" maxlength="64" class="h-8 w-24" />
          <select v-model="filters.status" :class="cn(fieldClass, 'h-8 px-2')" aria-label="状态">
            <option value="">全部状态</option><option v-for="status in statuses" :key="status" :value="status">{{ label(status) }}</option>
          </select>
          <Input v-model="filters.bizRefId" aria-label="业务单号" placeholder="业务单号" maxlength="128" class="h-8 w-32" />
          <Button type="submit" variant="secondary" size="sm" :disabled="pending"><Search /> 查询</Button>
          <Button type="button" variant="ghost" size="sm" @click="reset">重置</Button>
          <Button v-if="can(p.release)" type="button" variant="outline" size="sm" :disabled="expiring" @click="releaseOverdue">
            <Timer /> {{ expiring ? '释放中…' : '释放过期预占' }}
          </Button>
        </form>
      </template>
      <template #footer><TablePager v-bind="pager" @page="table.setPage" @size="table.setSize" /></template>
    </DataTable>
    <LedgerDialog v-if="releasing" v-model="releasing" title="确认手动释放" submit-label="确认释放" :disabled="!memo.trim()" :submit="release">
      <p class="text-sm text-muted-foreground">预占单 {{ target?.id }} · {{ target?.ledgerCode }}。释放后，账户可用余额将恢复。</p>
      <label class="grid gap-1.5 text-sm">释放原因<Input v-model="memo" maxlength="500" /></label>
    </LedgerDialog>
  </div>
</template>
