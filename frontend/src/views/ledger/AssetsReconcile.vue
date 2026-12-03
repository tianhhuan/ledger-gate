<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { Scale, CircleCheck, CircleAlert } from '@lucide/vue'
import { z } from 'zod'
import { ledger } from '@/api/ledger'
import type { Schema } from '@/api/types'
import { actions, enabledBadge, fieldClass, localTime } from '@/lib/admin'
import { usePermission } from '@/composables/usePermission'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import Input from '@/components/ui/input/Input.vue'
import DataTable from '@/components/shared/DataTable.vue'
import LoadError from '@/components/shared/LoadError.vue'
import StatusBadge from '@/components/shared/StatusBadge.vue'
import LedgerDialog from './LedgerDialog.vue'
import { amountColumn, column, optional, permissions as p } from './shared'
import type { Asset, Assets } from './shared'

const props = defineProps<{ assets: Assets; assetsPending?: boolean }>()
const emit = defineEmits<{ refreshAssets: [] }>()
const { can } = usePermission()
const editing = ref(false)
const selected = ref<Asset>()
const form = reactive({ assetCode: '', name: '', scale: 0, symbol: '', enabled: true })
const assetSchema = z.object({
  assetCode: z.string().trim().min(1, '请输入资产编码').max(32),
  name: z.string().trim().min(1, '请输入资产名称').max(64),
  scale: z.number().int().min(0).max(18),
  symbol: z.string().trim().max(16),
  enabled: z.boolean(),
})
function openEditor(asset?: Asset) {
  selected.value = asset
  Object.assign(form, { assetCode: '', name: '', scale: 0, symbol: '', enabled: true }, asset)
  if (asset?.symbol === undefined) form.symbol = ''
  if (asset) form.enabled = !asset.enabled
  editing.value = true
}
function openCreate() {
  if (can(p.assetWrite)) openEditor()
}
defineExpose({ openCreate })

async function saveAsset() {
  if (selected.value) await ledger.updateAsset(selected.value, { enabled: form.enabled })
  else {
    const result = assetSchema.safeParse(form)
    if (!result.success) throw new Error(result.error.issues[0]?.message ?? '资产信息无效')
    await ledger.createAsset({ ...result.data, symbol: optional(result.data.symbol) })
  }
  emit('refreshAssets')
}
const columns = computed(() => [
  column<Asset>('assetCode', '资产编码', asset => asset.assetCode),
  column<Asset>('name', '名称', asset => asset.name),
  column<Asset>('scale', '小数精度', asset => String(asset.scale)),
  column<Asset>('symbol', '符号', asset => asset.symbol ?? '—'),
  column<Asset>('enabled', '状态', asset => enabledBadge(asset.enabled)),
  ...(can(p.assetWrite) ? [actions<Asset>(asset => [{ label: asset.enabled ? '停用' : '启用', run: () => openEditor(asset) }], true)] : []),
])

const ledgerCode = ref('')
const checkedLedger = ref('')
const result = ref<Schema<'LedgerReconcileResult'>>()
const pending = ref(false)
const error = ref('')
async function reconcile() {
  const code = optional(ledgerCode.value)
  if (!code || pending.value) return
  pending.value = true
  error.value = ''
  result.value = undefined
  try {
    result.value = await ledger.reconcile({ ledgerCode: code })
    checkedLedger.value = code
  } catch (failure) {
    error.value = failure instanceof Error ? failure.message : '对账失败'
  } finally {
    pending.value = false
  }
}
const trialDifferences = computed(() => (result.value?.trialBalanceResults ?? []).filter(row => BigInt(row.diff) !== 0n))
const checks = computed(() => [
  { title: '全局试算平衡', ok: !trialDifferences.value.length, count: trialDifferences.value.length },
  { title: '账户余额自洽', ok: !result.value?.balanceMismatches.length, count: result.value?.balanceMismatches.length ?? 0 },
  { title: '冻结额自洽', ok: !result.value?.frozenMismatches.length, count: result.value?.frozenMismatches.length ?? 0 },
])
type Trial = Schema<'LedgerTrialBalanceResult'>
type Mismatch = Schema<'LedgerAccountMismatch'>
const trialColumns = computed(() => [
  column<Trial>('assetCode', '资产', row => row.assetCode),
  amountColumn<Trial>('totalDebit', '借方合计', () => props.assets, row => ({ assetCode: row.assetCode, amount: row.totalDebit })),
  amountColumn<Trial>('totalCredit', '贷方合计', () => props.assets, row => ({ assetCode: row.assetCode, amount: row.totalCredit })),
  amountColumn<Trial>('diff', '差额', () => props.assets, row => ({ assetCode: row.assetCode, amount: row.diff }), { tone: 'negative', zeroAsDash: true }),
])
const mismatchColumns = computed(() => [
  column<Mismatch>('accountId', '账户编号', row => row.accountId),
  column<Mismatch>('assetCode', '资产', row => row.assetCode),
  amountColumn<Mismatch>('expected', '重算值', () => props.assets, row => ({ assetCode: row.assetCode, amount: row.expected })),
  amountColumn<Mismatch>('actual', '账面值', () => props.assets, row => ({ assetCode: row.assetCode, amount: row.actual })),
  amountColumn<Mismatch>('diff', '差额', () => props.assets, row => ({ assetCode: row.assetCode, amount: row.diff }), { tone: 'negative' }),
])
</script>

<template>
  <div class="space-y-3">
    <DataTable v-if="can(p.assets)" :data="assets" :columns="columns" :get-row-id="row => row.assetCode" :loading="assetsPending" label="账本资产" />

    <Card v-if="can(p.reconcile)">
      <CardHeader><CardTitle>账实自洽对账</CardTitle></CardHeader>
      <CardContent class="space-y-4">
        <form class="flex flex-wrap items-end gap-2" @submit.prevent="reconcile">
          <label class="grid gap-1.5 text-sm">账套<Input v-model="ledgerCode" placeholder="输入账套编码" maxlength="64" /></label>
          <Button type="submit" variant="secondary" :disabled="pending || !ledgerCode.trim()"><Scale /> {{ pending ? '对账中…' : '立即对账' }}</Button>
        </form>
        <LoadError :message="error" />
        <template v-if="result">
          <div class="flex flex-wrap items-center gap-2 text-sm text-muted-foreground">
            <StatusBadge :label="result.balanced ? '账实自洽' : '发现差异'" :color-tag="result.balanced ? 'success' : 'danger'" />
            <span>{{ checkedLedger }} · {{ localTime(result.checkedAt) }}</span>
          </div>
          <div class="grid gap-3 md:grid-cols-3">
            <div v-for="check in checks" :key="check.title" class="rounded-xl border border-border bg-muted/35 p-3">
              <component :is="check.ok ? CircleCheck : CircleAlert" :class="check.ok ? 'text-success' : 'text-danger'" class="mb-2 size-5" />
              <h3 class="font-medium">{{ check.title }}</h3>
              <p class="mt-1 text-sm text-muted-foreground">{{ check.ok ? '通过' : `${check.count} 项差异` }}</p>
            </div>
          </div>
          <details v-if="result.trialBalanceResults.length" :open="trialDifferences.length > 0" class="space-y-2">
            <summary class="cursor-pointer text-sm font-medium">{{ trialDifferences.length ? '试算差异' : '试算明细' }}</summary>
            <DataTable :data="trialDifferences.length ? trialDifferences : result.trialBalanceResults" :columns="trialColumns"
              :get-row-id="row => row.assetCode" :label="trialDifferences.length ? '试算差异' : '试算明细'" />
          </details>
          <details v-if="result.balanceMismatches.length" open class="space-y-2"><summary class="cursor-pointer text-sm font-medium">账户余额差异</summary>
            <DataTable :data="result.balanceMismatches" :columns="mismatchColumns" :get-row-id="row => row.accountId" label="账户余额差异" />
          </details>
          <details v-if="result.frozenMismatches.length" open class="space-y-2"><summary class="cursor-pointer text-sm font-medium">冻结额差异</summary>
            <DataTable :data="result.frozenMismatches" :columns="mismatchColumns" :get-row-id="row => row.accountId" label="冻结额差异" />
          </details>
        </template>
      </CardContent>
    </Card>

    <LedgerDialog v-if="editing" v-model="editing" :title="selected ? (selected.enabled ? '停用资产' : '启用资产') : '新增资产'" submit-label="确认" :submit="saveAsset">
      <p v-if="selected" class="text-sm text-muted-foreground">{{ selected.assetCode }} · {{ selected.name }}</p>
      <div v-else class="grid gap-3 sm:grid-cols-2 [&_label]:grid [&_label]:gap-1.5 [&_label]:text-sm">
        <label>资产编码<Input v-model="form.assetCode" maxlength="32" required /></label>
        <label>资产名称<Input v-model="form.name" maxlength="64" required /></label>
        <label>小数精度
          <select v-model="form.scale" :class="fieldClass"><option v-for="scale in 19" :key="scale - 1" :value="scale - 1">{{ scale - 1 }}</option></select>
        </label>
        <label>符号（选填）<Input v-model="form.symbol" maxlength="16" /></label>
        <label class="!flex items-center gap-2"><input v-model="form.enabled" type="checkbox" class="accent-primary" /> 创建后启用</label>
      </div>
    </LedgerDialog>
  </div>
</template>
