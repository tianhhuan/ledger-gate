<script setup lang="ts">
import { computed, h, onScopeDispose, reactive, ref, watch } from 'vue'
import { RefreshCw, Search } from '@lucide/vue'
import { ledger } from '@/api/ledger'
import type { Query, Schema } from '@/api/types'
import { actions, fieldClass, idOf, runAction, timeColumn } from '@/lib/admin'
import { cn } from '@/lib/utils'
import { usePermission } from '@/composables/usePermission'
import { confirm } from '@/components/shared/confirm'
import { Button } from '@/components/ui/button'
import { Dialog, DialogContent, DialogDescription, DialogTitle } from '@/components/ui/dialog'
import Input from '@/components/ui/input/Input.vue'
import DataTable from '@/components/shared/DataTable.vue'
import LedgerAmountText from '@/components/shared/LedgerAmountText.vue'
import LoadError from '@/components/shared/LoadError.vue'
import TablePager from '@/components/shared/TablePager.vue'
import AccountEditor from './AccountEditor.vue'
import AccountCode from './AccountCode.vue'
import { accountStatuses, accountTypes, amountColumn, badge, column, label, optional, permissions as p, useLedgerPage } from './shared'
import type { Account, Assets } from './shared'

const props = defineProps<{ assets: Assets; assetsPending?: boolean }>()
const { can } = usePermission()
const init = () => ({ ledgerCode: '', assetCode: '', accountType: '', status: '', keyword: '' })
const filters = reactive(init())
const accounts = useLedgerPage<Query<'listLedgerAccounts'>, Account>(ledger.accounts, () => can(p.accounts))
const { data, pending, error, pager } = accounts
const hasFilters = computed(() => Object.values(filters).some(value => !!optional(value)))
let debounce: ReturnType<typeof setTimeout> | undefined
function cancelDebounce() {
  clearTimeout(debounce)
  debounce = undefined
}
onScopeDispose(cancelDebounce)
function scheduleApply() {
  cancelDebounce()
  debounce = setTimeout(apply, 300)
}
function apply() {
  cancelDebounce()
  accounts.apply({
    ledgerCode: optional(filters.ledgerCode), assetCode: optional(filters.assetCode),
    accountType: optional(filters.accountType), status: optional(filters.status), keyword: optional(filters.keyword),
  })
}
function applyOnEnter(event: KeyboardEvent) {
  if (event.isComposing) return
  event.preventDefault()
  apply()
}
function reset() {
  cancelDebounce()
  Object.assign(filters, init())
  accounts.apply()
}
function refresh() {
  if (debounce !== undefined) apply()
  else accounts.refresh()
}

const pageSummary = computed(() => {
  const items = data.value?.items ?? []
  const assetCodes = new Set(items.map(row => row.assetCode))
  const asset = assetCodes.size === 1 ? props.assets.find(item => assetCodes.has(item.assetCode)) : undefined
  let active = 0
  let frozenAccounts = 0
  let available = 0n
  let frozen = 0n
  for (const row of items) {
    if (row.status === 'ACTIVE') active++
    const frozenAmount = BigInt(row.frozen)
    if (frozenAmount > 0n) frozenAccounts++
    if (assetCodes.size === 1) {
      available += BigInt(row.available)
      frozen += frozenAmount
    }
  }
  return { asset, assetCount: assetCodes.size, active, inactive: items.length - active, frozenAccounts, available, frozen }
})
const enabledAssets = computed(() => props.assets.filter(asset => asset.enabled))
const enabledAssetCodes = computed(() => enabledAssets.value.map(asset => asset.assetCode).join(' · '))

const editor = ref(false)
function openCreate() {
  if (can(p.accountWrite)) editor.value = true
}
defineExpose({ openCreate })

const selected = ref<Account>()
const selectedAsset = computed(() => props.assets.find(asset => asset.assetCode === selected.value?.assetCode))
const statement = useLedgerPage<Query<'listLedgerAccountEntries'>, Schema<'LedgerStatementEntry'>>(
  (query, signal) => ledger.statement({ id: selected.value!.id }, query, signal),
  () => Boolean(selected.value) && can(p.accounts),
)
const { data: rows, pending: statementPending, error: statementError, pager: statementPager } = statement
function openStatement(account: Account) {
  if (selected.value?.id !== account.id) rows.value = undefined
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
  column<Account>('accountCode', '账户', row => h('div', { class: 'flex min-w-36 flex-col items-start gap-0.5' }, [
    h('button', {
      type: 'button', class: 'text-left font-medium text-foreground underline-offset-4 hover:underline',
      onClick: (event: MouseEvent) => { event.stopPropagation(); openStatement(row) },
    }, row.name),
    h(AccountCode, { code: row.accountCode }),
  ])),
  column<Account>('assetCode', '资产', row => h('span', {
    class: 'inline-flex rounded-md border border-border/60 bg-muted/50 px-1.5 py-0.5 font-mono text-xs text-muted-foreground',
  }, row.assetCode)),
  column<Account>('normalSide', '余额方向', row => badge(row.normalSide)),
  amountColumn<Account>('balance', '账面余额', () => props.assets, row => ({ assetCode: row.assetCode, amount: row.balance })),
  amountColumn<Account>('frozen', '冻结额', () => props.assets, row => ({ assetCode: row.assetCode, amount: row.frozen }), { zeroAsDash: true, tone: 'amber' }),
  amountColumn<Account>('available', '可用余额', () => props.assets, row => ({ assetCode: row.assetCode, amount: row.available }), { emphasize: true }),
  column<Account>('policy', '透支策略', row => label(row.overdraftPolicy)),
  column<Account>('status', '状态', row => badge(row.status)),
  actions<Account>(row => {
    const nextStatus = row.status === 'ACTIVE' ? 'FROZEN' : 'ACTIVE'
    const writeAllowed = can(p.accountWrite)
    const disabled = !!statusBusy.value
    return [
      { label: '查看逐笔对账单', run: () => openStatement(row) },
      ...(writeAllowed ? [{ label: nextStatus === 'FROZEN' ? '冻结' : '激活', disabled, run: () => updateStatus(row, nextStatus) }] : []),
      ...(writeAllowed && row.status !== 'CLOSED' ? [{ label: '关户', destructive: true, disabled, run: () => updateStatus(row, 'CLOSED') }] : []),
    ]
  }, true),
])

type StatementEntry = Schema<'LedgerStatementEntry'>
const statementAmounts = [
  { label: '账面余额', key: 'balance' },
  { label: '冻结额', key: 'frozen' },
  { label: '可用余额', key: 'available' },
] as const
const statementColumns = computed(() => [
  column<StatementEntry>('direction', '方向', row => badge(row.direction)),
  amountColumn<StatementEntry>('amount', '发生额', () => props.assets, row => ({ assetCode: selected.value?.assetCode, amount: row.amount })),
  amountColumn<StatementEntry>('balanceAfter', '余额快照', () => props.assets, row => ({ assetCode: selected.value?.assetCode, amount: row.balanceAfter })),
  column<StatementEntry>('reference', '业务单号', row => row.bizRefId ?? '—'),
  column<StatementEntry>('txId', '凭证编号', row => row.txId),
  timeColumn<StatementEntry>('时间'),
])
</script>

<template>
  <div class="space-y-3">
    <template v-if="can(p.accounts)">
      <dl class="grid grid-cols-2 gap-2 sm:gap-3 lg:grid-cols-4 [&>div]:rounded-xl [&>div]:border [&>div]:border-border [&>div]:bg-card [&>div]:px-3 sm:[&>div]:px-4 [&>div]:py-3
        [&_dt]:text-xs [&_dt]:text-muted-foreground [&_dd]:mt-1">
        <div class="min-w-0">
          <dt>账户总数</dt>
          <dd class="text-lg leading-6 font-semibold tabular-nums">{{ data?.total ?? '—' }}</dd>
          <dd v-if="data" class="text-xs text-muted-foreground">当前页 {{ pageSummary.active }} 正常 · {{ pageSummary.inactive }} 冻结/关户</dd>
        </div>
        <div class="min-w-0">
          <dt>本页可用余额</dt>
          <dd class="thin-scrollbar overflow-x-auto text-sm leading-6 sm:text-base">
            <LedgerAmountText v-if="pageSummary.assetCount === 1" :amount="pageSummary.available.toString()" :asset="pageSummary.asset" emphasize />
            <span v-else-if="pageSummary.assetCount > 1" class="font-medium">多资产 ({{ pageSummary.assetCount }} 种)</span>
            <span v-else class="text-muted-foreground/50">—</span>
          </dd>
        </div>
        <div class="min-w-0">
          <dt>本页冻结总额</dt>
          <dd class="thin-scrollbar overflow-x-auto text-sm leading-6 sm:text-base">
            <LedgerAmountText v-if="pageSummary.assetCount === 1 && (pageSummary.asset || pageSummary.frozen > 0n)"
              :amount="pageSummary.frozen.toString()" :asset="pageSummary.asset" tone="amber" zero-as-dash />
            <span v-else-if="pageSummary.assetCount > 1">{{ pageSummary.frozenAccounts }} 个账户有冻结</span>
            <span v-else class="text-muted-foreground/50">—</span>
          </dd>
        </div>
        <div class="min-w-0">
          <dt>已启用资产</dt>
          <dd class="text-lg leading-6 font-semibold tabular-nums">{{ assetsPending && !assets.length ? '—' : enabledAssets.length }}</dd>
          <dd v-if="enabledAssetCodes" class="break-words font-mono text-xs text-muted-foreground">{{ enabledAssetCodes }}</dd>
        </div>
      </dl>
      <LoadError :message="error" :retry="accounts.refresh" />
      <DataTable :data="data?.items ?? []" :columns="columns" :get-row-id="idOf" :loading="pending" :on-row-click="openStatement" label="账本账户">
        <template #toolbar>
          <form class="flex min-w-0 flex-wrap items-center gap-2" aria-label="筛选账本账户" @submit.prevent="apply">
            <div class="relative">
              <Search class="pointer-events-none absolute start-2.5 top-1/2 size-4 -translate-y-1/2 text-muted-foreground" aria-hidden="true" />
              <Input v-model="filters.keyword" aria-label="关键词" placeholder="编码、名称或主体编号" class="h-8 w-44 ps-8 text-xs"
                @update:model-value="scheduleApply" @keydown.enter="applyOnEnter" />
            </div>
            <Input v-model="filters.ledgerCode" aria-label="账套" placeholder="账套" maxlength="64" class="h-8 w-24"
              @update:model-value="scheduleApply" @keydown.enter="applyOnEnter" />
            <select v-if="assets.length" v-model="filters.assetCode" :class="cn(fieldClass, 'h-8 max-w-36 px-2')" aria-label="资产" @change="apply">
              <option value="">全部资产</option><option v-for="asset in assets" :key="asset.assetCode" :value="asset.assetCode">{{ asset.assetCode }}</option>
            </select>
            <Input v-else v-model="filters.assetCode" aria-label="资产编码" placeholder="资产编码" maxlength="32" class="h-8 w-28"
              @update:model-value="scheduleApply" @keydown.enter="applyOnEnter" />
            <select v-model="filters.accountType" :class="cn(fieldClass, 'h-8 px-2')" aria-label="账户类型" @change="apply">
              <option value="">全部类型</option><option v-for="type in accountTypes" :key="type" :value="type">{{ label(type) }}</option>
            </select>
            <select v-model="filters.status" :class="cn(fieldClass, 'h-8 px-2')" aria-label="状态" @change="apply">
              <option value="">全部状态</option><option v-for="status in accountStatuses" :key="status" :value="status">{{ label(status) }}</option>
            </select>
            <Button v-if="hasFilters" type="button" variant="ghost" size="sm" @click="reset">重置</Button>
            <Button type="button" variant="ghost" size="icon" class="size-8" aria-label="刷新账户" title="刷新账户" @click="refresh">
              <RefreshCw :class="{ 'motion-safe:animate-spin': pending }" />
            </Button>
          </form>
        </template>
        <template #footer><TablePager v-bind="pager" @page="accounts.setPage" @size="accounts.setSize" /></template>
      </DataTable>
    </template>
    <AccountEditor v-if="editor" v-model="editor" :assets="assets" :ledger-code="filters.ledgerCode" @saved="accounts.refresh" />
    <Dialog :open="!!selected" @update:open="open => { if (!open) selected = undefined }">
      <DialogContent side="right" class="max-w-3xl">
        <header class="border-b border-border p-5 pr-14">
          <DialogTitle class="text-lg font-semibold">逐笔对账单</DialogTitle>
          <DialogDescription class="mt-1 text-sm text-muted-foreground">账套 {{ selected?.ledgerCode }} · {{ selected?.assetCode }}</DialogDescription>
        </header>
        <div class="thin-scrollbar min-h-0 flex-1 space-y-3 overflow-auto p-4">
          <div v-if="selected" class="flex flex-wrap items-center justify-between gap-x-5 gap-y-3 rounded-xl border border-border bg-muted/35 px-4 py-3">
            <div class="min-w-0">
              <p class="font-medium text-foreground">{{ selected.name }}</p>
              <AccountCode :code="selected.accountCode" />
            </div>
            <dl class="flex flex-wrap gap-x-6 gap-y-2">
              <div v-for="{ label: amountLabel, key } in statementAmounts" :key="key">
                <dt class="text-xs text-muted-foreground">{{ amountLabel }}</dt>
                <dd class="mt-1 text-sm">
                  <LedgerAmountText :amount="selected[key]" :asset="selectedAsset" :tone="key === 'frozen' ? 'amber' : 'default'"
                    :zero-as-dash="key === 'frozen'" :emphasize="key === 'available'" />
                </dd>
              </div>
            </dl>
          </div>
          <LoadError :message="statementError" :retry="statement.refresh" />
          <DataTable :data="rows?.items ?? []" :columns="statementColumns" :get-row-id="idOf" :loading="statementPending" label="逐笔对账单">
            <template #footer><TablePager v-bind="statementPager" @page="statement.setPage" @size="statement.setSize" /></template>
          </DataTable>
        </div>
      </DialogContent>
    </Dialog>
  </div>
</template>
