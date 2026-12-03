<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useForm } from 'vee-validate'
import { z } from 'zod'
import { Plus, Trash2 } from '@lucide/vue'
import { ledger } from '@/api/ledger'
import type { Schema } from '@/api/types'
import { fieldClass } from '@/lib/admin'
import { usePermission } from '@/composables/usePermission'
import { useAdminData } from '@/composables/useAdminData'
import { parseDisplayAmountToMinor } from '@/utils/ledgerAmount'
import { Button } from '@/components/ui/button'
import Input from '@/components/ui/input/Input.vue'
import LedgerDialog from './LedgerDialog.vue'
import { idempotencyKey, label, optional, permissions as p, postingTypes } from './shared'
import type { Account, Assets } from './shared'

const props = defineProps<{ assets: Assets; ledgerCode: string }>()
const emit = defineEmits<{ saved: [] }>()
const open = defineModel<boolean>({ required: true })
const key = idempotencyKey()
const { can } = usePermission()
const form = z.object({
  ledgerCode: z.string().trim().min(1, '请输入账套').max(64),
  txType: z.enum(postingTypes),
  bizType: z.string().trim().max(64),
  bizRefId: z.string().trim().max(128),
  memo: z.string().trim().max(500),
})
const { defineField, handleSubmit, setErrors, errors } = useForm<z.infer<typeof form>>({
  initialValues: { ledgerCode: props.ledgerCode, txType: 'ADJUST', bizType: '', bizRefId: '', memo: '' },
})
const [ledgerCode] = defineField('ledgerCode')
const [txType] = defineField('txType')
const [bizType] = defineField('bizType')
const [bizRefId] = defineField('bizRefId')
const [memo] = defineField('memo')

let next = 0
type Direction = Schema<'LedgerDirection'>
function leg(direction: Direction) {
  return { key: next++, accountId: '', assetCode: '', direction, amount: '', memo: '' }
}
const rows = ref([leg('DEBIT'), leg('CREDIT')])
const keyword = ref('')
const request = computed(() => ({ ledgerCode: optional(ledgerCode.value), keyword: optional(keyword.value), status: 'ACTIVE', pageSize: 50 }))
const { data: matched, error: searchError } = useAdminData(request, signal => ledger.accounts(request.value, signal),
  () => can(p.accounts) && !!request.value.ledgerCode)
const accounts = new Map<string, Account>()
watch(matched, page => page?.items.forEach(item => accounts.set(item.id, item)))
watch(ledgerCode, () => {
  rows.value.forEach(row => { row.accountId = ''; row.assetCode = '' })
})
function selectAccount(row: ReturnType<typeof leg>) {
  const account = accounts.get(row.accountId)
  row.assetCode = account && account.ledgerCode === optional(ledgerCode.value) ? account.assetCode : ''
}
function precision(assetCode: string) {
  return props.assets.find(asset => asset.assetCode === assetCode)?.scale ?? 0
}

const calculated = computed(() => {
  const differences = new Map<string, bigint>()
  const errors = new Map<number, string>()
  const entries: Schema<'LedgerTransactionEntryCreate'>[] = []
  for (const [index, row] of rows.value.entries()) {
    const asset = row.assetCode.trim()
    try {
      if (!/^[1-9][0-9]*$/.test(row.accountId) || !asset) throw new Error('请填写有效账户及资产')
      const amount = parseDisplayAmountToMinor(row.amount, precision(asset))
      const value = BigInt(amount)
      if (value <= 0n) throw new Error('金额必须大于零')
      const delta = row.direction === 'DEBIT' ? value : -value
      differences.set(asset, (differences.get(asset) ?? 0n) + delta)
      entries.push({ accountId: row.accountId, direction: row.direction, amount, memo: optional(row.memo) })
    } catch (error) {
      errors.set(row.key, row.accountId || row.amount ? `第 ${index + 1} 行：${(error as Error).message}` : '请填写分录')
    }
  }
  return { entries, errors, differences: [...differences], balanced: !errors.size && [...differences.values()].every(value => value === 0n) }
})

const save = handleSubmit(async values => {
  const result = form.safeParse(values)
  if (!result.success) {
    setErrors(Object.fromEntries(result.error.issues.map(issue => [issue.path.join('.'), issue.message])))
    return false
  }
  if (!calculated.value.balanced) return false
  const data = result.data
  await ledger.post({
    ...data, bizType: optional(data.bizType), bizRefId: optional(data.bizRefId), memo: optional(data.memo),
    entries: calculated.value.entries, idempotencyKey: key,
  })
  emit('saved')
  return true
})
</script>

<template>
  <LedgerDialog v-model="open" title="手工复式过账" submit-label="过账" :disabled="!calculated.balanced" :submit="async () => (await save()) === true">
    <div class="grid gap-3 sm:grid-cols-2 [&_label]:grid [&_label]:gap-1.5 [&_label]:text-sm">
      <label>账套<Input v-model="ledgerCode" maxlength="64" /></label>
      <label>凭证类型<select v-model="txType" :class="fieldClass"><option v-for="type in postingTypes" :key="type" :value="type">{{ label(type) }}</option></select></label>
      <label>业务类型<Input v-model="bizType" maxlength="64" /></label>
      <label>业务单号<Input v-model="bizRefId" maxlength="128" /></label>
      <label class="sm:col-span-2">凭证摘要<Input v-model="memo" maxlength="500" /></label>
    </div>
    <p v-for="(message, field) in errors" :key="field" class="text-sm text-danger">{{ message }}</p>
    <section class="space-y-3 border-t border-border pt-4">
      <div class="flex flex-wrap items-center justify-between gap-2">
        <h3 class="text-sm font-semibold">借贷分录</h3>
        <Button type="button" variant="outline" size="sm" @click="rows.push(leg('DEBIT'))"><Plus /> 添加分录</Button>
      </div>
      <Input v-if="can(p.accounts)" v-model="keyword" aria-label="查找账户" placeholder="按账户编码、名称或编号查找" />
      <p v-if="searchError" class="text-sm text-danger">{{ searchError }}</p>
      <datalist id="ledger-posting-accounts">
        <option v-for="account in matched?.items ?? []" :key="account.id" :value="account.id">{{ account.accountCode }} · {{ account.name }} · {{ account.assetCode }}</option>
      </datalist>
      <div v-for="(row, index) in rows" :key="row.key" class="space-y-2 rounded-lg border border-border bg-card p-3">
        <div class="grid grid-cols-[1fr_1fr_auto] gap-2 sm:grid-cols-[minmax(0,1fr)_minmax(0,1fr)_auto_minmax(0,1fr)_auto]">
          <Input v-model="row.accountId" :aria-label="`分录 ${index + 1} 账户编号`" placeholder="账户编号" list="ledger-posting-accounts" @update:model-value="selectAccount(row)" />
          <Input v-model="row.assetCode" :aria-label="`分录 ${index + 1} 资产`" placeholder="资产编码" maxlength="32" />
          <select v-model="row.direction" :class="fieldClass" :aria-label="`分录 ${index + 1} 借贷方向`"><option value="DEBIT">借</option><option value="CREDIT">贷</option></select>
          <Input v-model="row.amount" inputmode="decimal" :aria-label="`分录 ${index + 1} 金额`"
            :placeholder="precision(row.assetCode) ? `金额 · ${precision(row.assetCode)} 位小数` : '最小单位整数'" class="col-span-2 sm:col-span-1" />
          <Button type="button" variant="ghost" size="icon" :aria-label="`删除分录 ${index + 1}`" :disabled="rows.length <= 2" @click="rows.splice(index, 1)"><Trash2 /></Button>
        </div>
        <Input v-model="row.memo" :aria-label="`分录 ${index + 1} 备注`" placeholder="分录备注（选填）" maxlength="500" />
        <p v-if="(row.accountId || row.amount) && calculated.errors.has(row.key)" class="text-xs text-danger">{{ calculated.errors.get(row.key) }}</p>
      </div>
      <div aria-live="polite" class="flex flex-wrap gap-3 text-sm">
        <span v-if="!calculated.differences.length" class="text-muted-foreground">填写分录后按资产核对借贷。</span>
        <span v-for="[asset, delta] in calculated.differences" :key="asset" :class="delta === 0n ? 'text-success' : 'text-danger'">
          {{ asset }} · {{ delta === 0n ? '借贷平衡' : `借贷差额 ${delta.toString()} 最小单位` }}
        </span>
      </div>
    </section>
  </LedgerDialog>
</template>
