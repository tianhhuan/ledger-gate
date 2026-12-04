import { computed, h, ref, shallowRef } from 'vue'
import type { ColumnDef } from '@tanstack/vue-table'
import { useAdminData } from '@/composables/useAdminData'
import LedgerAmountText from '@/components/shared/LedgerAmountText.vue'
import StatusBadge from '@/components/shared/StatusBadge.vue'
import type { Result, Schema } from '@/api/types'
import { splitMinorAmount } from '@/utils/ledgerAmount'

export type Asset = Schema<'LedgerAsset'>
export type Account = Schema<'LedgerAccount'>
export type Transaction = Schema<'LedgerTransaction'>
export type Hold = Schema<'LedgerHold'>
export type Assets = Result<'listLedgerAssets'>

export const permissions = {
  assets: 'ledger:asset:read', assetWrite: 'ledger:asset:write',
  accounts: 'ledger:account:read', accountWrite: 'ledger:account:write',
  transactions: 'ledger:tx:read', post: 'ledger:tx:post', reverse: 'ledger:tx:reverse',
  holds: 'ledger:hold:read', release: 'ledger:hold:manage', reconcile: 'ledger:reconcile:run',
  rules: 'ledger:rule:read', ruleWrite: 'ledger:rule:write', ruleExecute: 'ledger:rule:execute',
  periods: 'ledger:period:read', periodManage: 'ledger:period:manage',
} as const

export const accountTypes = ['ASSET', 'LIABILITY', 'EQUITY', 'REVENUE', 'EXPENSE'] as const
export const accountStatuses = ['ACTIVE', 'FROZEN', 'CLOSED'] as const
export const policies = ['FORBID', 'SOFT_LIMIT', 'ALLOW'] as const
export const postingTypes = ['ADJUST', 'TRANSFER', 'GRANT', 'CONSUME', 'COST_ACCRUAL'] as const

const labels: Record<string, string> = {
  ASSET: '资产', LIABILITY: '负债', EQUITY: '权益', REVENUE: '收入', EXPENSE: '费用',
  ACTIVE: '正常', FROZEN: '冻结', CLOSED: '已关闭', DEBIT: '借', CREDIT: '贷',
  FORBID: '禁止透支', SOFT_LIMIT: '软限制', ALLOW: '允许透支',
  OPEN: '预占中', SETTLED: '已结算', VOIDED: '已释放', EXPIRED: '已过期',
  ADJUST: '调整', TRANSFER: '转账', GRANT: '授信', CONSUME: '消费', COST_ACCRUAL: '成本计提',
  HOLD_SETTLE: '预占结算', REVERSAL: '红冲',
}
export const label = (value: string) => labels[value] ?? value
export const badge = (value: string) => h(StatusBadge, {
  label: label(value),
  colorTag: ['ACTIVE', 'DEBIT', 'SETTLED'].includes(value) ? 'success'
    : ['FROZEN', 'EXPIRED', 'CREDIT'].includes(value) ? 'warning' : undefined,
})
export const optional = (value: string) => value.trim() || undefined

export function display(assets: Assets, assetCode: string, amount: string) {
  const asset = assets.find(item => item.assetCode === assetCode)
  return asset ? splitMinorAmount(amount, asset.scale, asset.symbol).fullText : `${amount} 最小单位`
}

export function column<T>(id: string, header: string, render: (row: T) => string | ReturnType<typeof h>): ColumnDef<T> {
  return { id, header, enableSorting: false, cell: ({ row }) => render(row.original) }
}

export function amountColumn<T>(
  id: string,
  header: string,
  assets: () => Assets,
  read: (row: T) => { assetCode?: string; amount: string },
  options?: Pick<InstanceType<typeof LedgerAmountText>['$props'], 'zeroAsDash' | 'emphasize' | 'tone'>,
): ColumnDef<T> {
  return {
    ...column<T>(id, header, row => {
      const { assetCode, amount } = read(row)
      return h(LedgerAmountText, { ...options, amount, asset: assets().find(asset => asset.assetCode === assetCode) })
    }),
    meta: { align: 'right' },
  }
}

export function useLedgerPage<Filter extends object, Item>(
  load: (query: Filter & { page: number; pageSize: number }, signal: AbortSignal) => Promise<{ items: Item[]; total: number }>,
  enabled: () => boolean,
) {
  const filters = shallowRef<Filter>()
  const page = ref(1)
  const pageSize = ref(20)
  const query = computed(() => Object.assign({}, filters.value, { page: page.value, pageSize: pageSize.value }))
  const request = useAdminData(query, signal => load(query.value, signal), enabled)
  const pager = computed(() => ({
    page: page.value, pageSize: pageSize.value, total: request.data.value?.total ?? 0,
    pending: request.pending.value, ready: !!request.data.value && !request.error.value,
  }))
  return {
    ...request, pager,
    apply: (next?: Filter) => { filters.value = next; page.value = 1 },
    setPage: (next: number) => { page.value = next },
    setSize: (next: number) => { pageSize.value = next; page.value = 1 },
  }
}

export function idempotencyKey() {
  if (typeof crypto.randomUUID === 'function') return crypto.randomUUID()
  const bytes = crypto.getRandomValues(new Uint8Array(16))
  bytes[6] = (bytes[6]! & 0x0f) | 0x40
  bytes[8] = (bytes[8]! & 0x3f) | 0x80
  const hex = Array.from(bytes, value => value.toString(16).padStart(2, '0')).join('')
  return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-')
}
