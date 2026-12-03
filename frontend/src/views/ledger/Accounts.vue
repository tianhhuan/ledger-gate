<script setup lang="ts">
import { computed, h, reactive, ref, watch } from 'vue'
import { Plus } from '@lucide/vue'
import { ledger } from '@/api/ledger'
import type { Query, Schema } from '@/api/types'
import { actions, fieldClass, idOf, runAction, timeColumn } from '@/lib/admin'
import { usePermission } from '@/composables/usePermission'
import { confirm } from '@/components/shared/confirm'
import { Button } from '@/components/ui/button'
import { Dialog, DialogContent, DialogDescription, DialogTitle } from '@/components/ui/dialog'
import Input from '@/components/ui/input/Input.vue'
import DataTable from '@/components/shared/DataTable.vue'
import FilterBar from '@/components/shared/FilterBar.vue'
import LoadError from '@/components/shared/LoadError.vue'
import TablePager from '@/components/shared/TablePager.vue'
import AccountEditor from './AccountEditor.vue'
import { accountStatuses, accountTypes, badge, column, display, label, optional, permissions as p, useLedgerPage } from './shared'
import type { Account, Assets } from './shared'

const props = defineProps<{ assets: Assets; assetsPending?: boolean }>()
const { can } = usePermission()
const init = () => ({ ledgerCode: '', assetCode: '', accountType: '', status: '', keyword: '' })
const filters = reactive(init())
const accounts = useLedgerPage<Query<'listLedgerAccounts'>, Account>(ledger.accounts, () => can(p.accounts))
const { data, pending, error, pager } = accounts
function apply() {
  accounts.apply({
    ledgerCode: optional(filters.ledgerCode), assetCode: optional(filters.assetCode),
    accountType: optional(filters.accountType), status: optional(filters.status), keyword: optional(filters.keyword),
  })
}
function reset() {
  Object.assign(filters, init())
  accounts.apply()
}

const editor = ref(false)
const selected = ref<Account>()
const statement = useLedgerPage<Query<'listLedgerAccountEntries'>, Schema<'LedgerStatementEntry'>>(
  (query, signal) => ledger.statement({ id: selected.value!.id }, query, signal),
  () => Boolean(selected.value) && can(p.accounts),
)
const { data: rows, pending: statementPending, error: statementError, pager: statementPager } = statement
function openStatement(account: Account) {
  statement.apply()
  selected.value = account
  statement.refresh()
}
watch(data, value => {
  if (!selected.value) return
  selected.value = value?.items.find(item => item.id === selected.value?.id) ?? selected.value
})

const statusBusy = ref<string>()
async function updateStatus(account: Account, status: Account['status']) {
  if (statusBusy.value) return
  const action = status === 'CLOSED' ? '关户' : status === 'FROZEN' ? '冻结' : '激活'
  statusBusy.value = account.id
  try {
    if (!await confirm({ title: `确认${action}账户？`, description: `${account.accountCode} · ${account.name}`, confirmLabel: action, destructive: status === 'CLOSED' })) return
    await runAction(() => ledger.accountStatus(account, { status }), accounts.refresh, `已${action}`)
  } finally {
    statusBusy.value = undefined
  }
}

const columns = computed(() => [
  column<Account>('accountCode', '账户编码', row => h('button', {
    type: 'button', class: 'font-medium text-primary underline-offset-4 hover:underline',
    onClick: (event: MouseEvent) => { event.stopPropagation(); openStatement(row) },
  }, row.accountCode)),
  column<Account>('name', '名称', row => row.name),
  column<Account>('assetCode', '资产', row => row.assetCode),
  column<Account>('normalSide', '余额方向', row => badge(row.normalSide)),
  ...(['balance', 'frozen', 'available'] as const).map((field, i) => column<Account>(field, ['账面余额', '冻结额', '可用余额'][i]!,
    row => h('span', { class: 'whitespace-nowrap tabular-nums' }, display(props.assets, row.assetCode, row[field])))),
  column<Account>('policy', '透支策略', row => label(row.overdraftPolicy)),
  column<Account>('status', '状态', row => badge(row.status)),
  ...(can(p.accountWrite) ? [actions<Account>(row => [
    ...(row.status === 'ACTIVE' ? [{ label: '冻结', disabled: !!statusBusy.value, run: () => updateStatus(row, 'FROZEN') }]
      : [{ label: '激活', disabled: !!statusBusy.value, run: () => updateStatus(row, 'ACTIVE') }]),
    ...(row.status !== 'CLOSED' ? [{ label: '关户', destructive: true, disabled: !!statusBusy.value, run: () => updateStatus(row, 'CLOSED') }] : []),
  ])] : []),
])

const statementColumns = computed(() => [
  column<Schema<'LedgerStatementEntry'>>('direction', '方向', row => badge(row.direction)),
  column<Schema<'LedgerStatementEntry'>>('amount', '发生额', row => display(props.assets, selected.value?.assetCode ?? '', row.amount)),
  column<Schema<'LedgerStatementEntry'>>('balanceAfter', '余额快照', row => display(props.assets, selected.value?.assetCode ?? '', row.balanceAfter)),
  column<Schema<'LedgerStatementEntry'>>('reference', '业务单号', row => row.bizRefId ?? '—'),
  column<Schema<'LedgerStatementEntry'>>('txId', '凭证编号', row => row.txId),
  timeColumn<Schema<'LedgerStatementEntry'>>('时间'),
])
</script>

<template>
  <div class="space-y-3">
    <div v-if="can(p.accountWrite)" class="flex justify-end"><Button @click="editor = true"><Plus /> 新建账户</Button></div>
    <template v-if="can(p.accounts)">
      <FilterBar :busy="pending" @apply="apply" @reset="reset">
        <Input v-model="filters.ledgerCode" aria-label="账套" placeholder="账套" maxlength="64" class="w-36" />
        <select v-if="assets.length" v-model="filters.assetCode" :class="fieldClass" aria-label="资产">
          <option value="">全部资产</option><option v-for="asset in assets" :key="asset.assetCode" :value="asset.assetCode">{{ asset.assetCode }}</option>
        </select>
        <Input v-else v-model="filters.assetCode" aria-label="资产编码" placeholder="资产编码" maxlength="32" class="w-32" />
        <select v-model="filters.accountType" :class="fieldClass" aria-label="账户类型">
          <option value="">全部类型</option><option v-for="type in accountTypes" :key="type" :value="type">{{ label(type) }}</option>
        </select>
        <select v-model="filters.status" :class="fieldClass" aria-label="状态">
          <option value="">全部状态</option><option v-for="status in accountStatuses" :key="status" :value="status">{{ label(status) }}</option>
        </select>
        <Input v-model="filters.keyword" aria-label="关键字" placeholder="编码、名称或主体编号" class="w-48" />
      </FilterBar>
      <LoadError :message="error" :retry="accounts.refresh" />
      <DataTable :data="data?.items ?? []" :columns="columns" :get-row-id="idOf" :loading="pending" :on-row-click="openStatement" label="账本账户">
        <template #footer><TablePager v-bind="pager" @page="accounts.setPage" @size="accounts.setSize" /></template>
      </DataTable>
    </template>
    <AccountEditor v-if="editor" v-model="editor" :assets="assets" :ledger-code="filters.ledgerCode" @saved="accounts.refresh" />
    <Dialog :open="!!selected" @update:open="open => { if (!open) selected = undefined }">
      <DialogContent side="right" class="max-w-3xl">
        <header class="border-b border-border p-5 pr-14">
          <DialogTitle class="text-lg font-semibold">逐笔对账单</DialogTitle>
          <DialogDescription class="mt-1 text-sm text-muted-foreground">{{ selected?.ledgerCode }} / {{ selected?.accountCode }} · {{ selected?.name }}</DialogDescription>
        </header>
        <div class="min-h-0 flex-1 space-y-3 overflow-auto p-4">
          <LoadError :message="statementError" :retry="statement.refresh" />
          <DataTable :data="rows?.items ?? []" :columns="statementColumns" :get-row-id="idOf" :loading="statementPending" label="逐笔对账单">
            <template #footer><TablePager v-bind="statementPager" @page="statement.setPage" @size="statement.setSize" /></template>
          </DataTable>
        </div>
      </DialogContent>
    </Dialog>
  </div>
</template>
