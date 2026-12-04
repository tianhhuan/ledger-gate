<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { ArrowUpRight, RefreshCw } from '@lucide/vue'
import { ledger } from '@/api/ledger'
import { ApiError } from '@/api/http'
import type { Body, Schema } from '@/api/types'
import { usePermission } from '@/composables/usePermission'
import { parseDisplayAmountToMinor } from '@/utils/ledgerAmount'
import { Button } from '@/components/ui/button'
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogTitle } from '@/components/ui/dialog'
import Input from '@/components/ui/input/Input.vue'
import LedgerAmountText from '@/components/shared/LedgerAmountText.vue'
import AccountCode from './AccountCode.vue'
import { idempotencyKey, label, optional, permissions as p } from './shared'
import type { Assets } from './shared'

type PreviewBody = Body<'previewLedgerPostingRule'>
type Preview = Schema<'LedgerPostingRulePreview'>
const props = defineProps<{ rule: Schema<'LedgerPostingRule'>; assets: Assets; assetsPending?: boolean }>()
const emit = defineEmits<{ close: []; refresh: []; 'view-posting': [Schema<'LedgerTransactionDetail'>] }>()
const { can } = usePermission()
const asset = computed(() => props.assets.find(item => item.assetCode === props.rule.assetCode))
const keys = [...new Set(props.rule.legs.filter(leg => leg.accountResolver === 'PARAM').map(leg => leg.accountRef))]
const accounts = reactive<Record<string, string>>(Object.fromEntries(keys.map(key => [key, ''])))
const fields = reactive({ amount: '', memo: '', idempotencyKey: '', bizType: '', bizRefId: '' })
const checked = ref<{ fingerprint: string; result: Preview }>()
const complete = ref<Schema<'LedgerTransactionDetail'>>()
const busy = ref<'preview' | 'execute'>()
const error = ref('')
const fieldErrors = ref<ApiError['fieldErrors']>([])
const executionAllowed = computed(() => props.rule.enabled && can(p.ruleExecute))
const request = computed((): { data?: PreviewBody; issue?: string } => {
  if (!fields.amount.trim() || props.assetsPending) return {}
  try {
    const amount = parseDisplayAmountToMinor(fields.amount, asset.value?.scale ?? 0)
    if (BigInt(amount) <= 0n) return { issue: '金额必须大于零' }
    if (keys.some(key => !accounts[key]?.trim())) return {}
    return { data: {
      ledgerCode: props.rule.ledgerCode, amount, memo: optional(fields.memo),
      accountParams: Object.fromEntries(keys.map(key => [key, accounts[key]!.trim()])),
    } }
  } catch (error) {
    return { issue: error instanceof Error ? error.message : '金额格式不正确' }
  }
})
const preview = computed(() => checked.value?.fingerprint === JSON.stringify(request.value.data) ? checked.value?.result : undefined)
const modes = { FULL: '全额', RATIO: '比例', REMAINDER: '余数' } as const

async function submit() {
  const data = request.value.data
  if (!data || busy.value || !can(p.rules)) return
  error.value = ''
  fieldErrors.value = []
  busy.value = preview.value && executionAllowed.value ? 'execute' : 'preview'
  try {
    if (busy.value === 'execute') {
      const key = optional(fields.idempotencyKey)
      if (!key) return
      complete.value = await ledger.executePostingRule(props.rule, {
        ...data, idempotencyKey: key, bizType: optional(fields.bizType), bizRefId: optional(fields.bizRefId),
      })
    } else {
      const result = await ledger.previewPostingRule(props.rule, data)
      checked.value = { fingerprint: JSON.stringify(data), result }
    }
  } catch (failure) {
    error.value = failure instanceof Error ? failure.message : '操作失败'
    if (failure instanceof ApiError) fieldErrors.value = failure.fieldErrors
  } finally {
    busy.value = undefined
  }
}

function close() {
  if (!busy.value) emit('close')
}

function refresh() {
  emit('refresh')
  close()
}
</script>

<template>
  <Dialog :open="true" @update:open="open => { if (!open) close() }">
    <DialogContent class="max-w-3xl" :show-close="!busy">
      <DialogTitle class="pr-10 text-lg font-semibold">{{ executionAllowed ? '试算与执行' : '模板试算' }}</DialogTitle>
      <DialogDescription class="text-sm text-muted-foreground">{{ rule.name }} · {{ rule.ledgerCode }} · {{ rule.assetCode }}</DialogDescription>
      <div v-if="complete" class="space-y-4">
        <p role="status" class="rounded-lg border border-border bg-muted/35 p-3 text-sm">
          已过账，凭证 ID <span class="font-mono font-semibold">{{ complete.id }}</span>
        </p>
        <DialogFooter>
          <Button type="button" variant="outline" @click="close">关闭</Button>
          <Button v-if="can(p.transactions)" type="button" @click="emit('view-posting', complete)"><ArrowUpRight /> 查看凭证</Button>
          <Button v-else type="button" @click="refresh"><RefreshCw /> 刷新模板列表</Button>
        </DialogFooter>
      </div>
      <form v-else class="space-y-4" :aria-busy="!!busy" @submit.prevent="submit">
        <fieldset class="grid min-w-0 gap-3 sm:grid-cols-2 [&_label]:grid [&_label]:gap-1.5 [&_label]:text-sm" :disabled="!!busy">
          <label>{{ asset ? `金额（${asset.assetCode}）` : '金额（最小单位）' }}
            <Input v-model="fields.amount" inputmode="decimal" maxlength="40" :placeholder="asset?.scale ? `最多 ${asset.scale} 位小数` : '正整数'" required />
          </label>
          <label>摘要<Input v-model="fields.memo" maxlength="512" /></label>
          <label v-for="key in keys" :key="key">{{ key }} · 账户编码
            <Input v-model="accounts[key]" maxlength="128" required />
          </label>
        </fieldset>
        <p v-if="request.issue" role="status" class="text-sm text-danger">{{ request.issue }}</p>
        <section v-if="preview" class="space-y-2">
          <div class="flex flex-wrap items-center justify-between gap-2">
            <h3 class="text-sm font-semibold">试算分录 · 版本 {{ preview.ruleVersion }}</h3>
            <div class="flex flex-wrap gap-3 text-sm">
              <span>借方 <LedgerAmountText :amount="preview.totalDebit" :asset="asset" /></span>
              <span>贷方 <LedgerAmountText :amount="preview.totalCredit" :asset="asset" /></span>
            </div>
          </div>
          <div class="thin-scrollbar overflow-x-auto rounded-lg border border-border">
            <table class="w-full text-left text-sm">
              <thead class="bg-muted/50 text-muted-foreground">
                <tr><th scope="col" class="px-3 py-2">方向</th><th scope="col" class="px-3 py-2">科目</th>
                  <th scope="col" class="px-3 py-2 text-right">金额</th><th scope="col" class="px-3 py-2">计算模式</th></tr>
              </thead>
              <tbody class="divide-y divide-border">
                <tr v-for="entry in preview.entries" :key="entry.legOrder">
                  <td class="px-3 py-2">{{ label(entry.direction) }}</td>
                  <td class="px-3 py-2">{{ entry.accountName }} <AccountCode :code="entry.accountCode" />
                    <p v-if="entry.memo" class="break-words text-xs text-muted-foreground">{{ entry.memo }}</p>
                  </td>
                  <td class="px-3 py-2 text-right"><LedgerAmountText :amount="entry.amount" :asset="asset" /></td>
                  <td class="px-3 py-2">{{ modes[entry.calcMode] }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p v-if="preview.skippedZeroLegs" class="text-xs text-muted-foreground">已跳过 {{ preview.skippedZeroLegs }} 条零金额分录腿。</p>
        </section>
        <fieldset v-if="preview && executionAllowed" class="grid min-w-0 gap-3 border-t border-border pt-3 sm:grid-cols-2" :disabled="!!busy">
          <legend class="pe-2 text-sm font-semibold">确认过账</legend>
          <div class="space-y-1.5 sm:col-span-2">
            <label for="posting-rule-key" class="text-sm">幂等键</label>
            <div class="flex gap-2">
              <Input id="posting-rule-key" v-model="fields.idempotencyKey" maxlength="128" required />
              <Button type="button" variant="outline" @click="fields.idempotencyKey = idempotencyKey()"><RefreshCw /> 生成</Button>
            </div>
          </div>
          <label class="grid gap-1.5 text-sm">业务类型<Input v-model="fields.bizType" maxlength="64" /></label>
          <label class="grid gap-1.5 text-sm">业务单号<Input v-model="fields.bizRefId" maxlength="128" /></label>
        </fieldset>
        <div v-if="error" role="alert" class="rounded-lg border border-danger/25 bg-danger/10 p-3 text-sm text-danger">
          {{ error }}
          <ul v-if="fieldErrors.length" class="mt-1 list-inside list-disc">
            <li v-for="field in fieldErrors" :key="field.field">{{ field.field }} · {{ field.message }}</li>
          </ul>
        </div>
        <DialogFooter>
          <Button type="button" variant="outline" :disabled="!!busy" @click="close">关闭</Button>
          <Button v-if="!preview || executionAllowed" type="submit"
            :disabled="!!busy || !request.data || (!!preview && !fields.idempotencyKey.trim())">
            {{ busy === 'execute' ? '过账中…' : busy === 'preview' ? '试算中…' : preview ? '确认过账' : '试算预览' }}
          </Button>
        </DialogFooter>
      </form>
    </DialogContent>
  </Dialog>
</template>
