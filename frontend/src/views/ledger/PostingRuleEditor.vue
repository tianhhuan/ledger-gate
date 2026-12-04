<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { ArrowDown, ArrowUp, Plus, Trash2 } from '@lucide/vue'
import { ledger } from '@/api/ledger'
import type { Body, Schema } from '@/api/types'
import { fieldClass } from '@/lib/admin'
import { checkRatioSide, formatCoverage, parseRatio } from '@/utils/postingRuleRatio'
import { Button } from '@/components/ui/button'
import Input from '@/components/ui/input/Input.vue'
import LedgerDialog from './LedgerDialog.vue'
import { label, optional, postingTypes } from './shared'
import type { Assets } from './shared'

type Leg = Schema<'LedgerPostingRuleLeg'>
type Rule = Schema<'LedgerPostingRule'>
type Mode = Schema<'LedgerPostingRuleCalcMode'>
const props = defineProps<{ rule?: Rule; assets: Assets; ledgerCode: string }>()
const emit = defineEmits<{ saved: [] }>()
const open = defineModel<boolean>({ required: true })
const rule = props.rule
const fields = reactive({
  ledgerCode: rule?.ledgerCode ?? props.ledgerCode, ruleCode: rule?.ruleCode ?? '',
  name: rule?.name ?? '', assetCode: rule?.assetCode ?? '', txType: rule?.txType ?? 'ADJUST',
  description: rule?.description ?? '', enabled: rule?.enabled ?? true,
})
const directions = ['DEBIT', 'CREDIT'] as const
const modes: Record<Mode, string> = { FULL: '全额', RATIO: '比例', REMAINDER: '余数' }
let nextKey = 0
function newLeg(direction: Leg['direction']) {
  return { key: nextKey++, direction, accountResolver: 'FIXED' as Leg['accountResolver'], accountRef: '',
    calcMode: 'FULL' as Mode, ratioNumerator: '', ratioDenominator: '', memoTemplate: '' }
}
const legs = ref(rule ? rule.legs.map(leg => ({
  ...newLeg(leg.direction), ...leg, ratioNumerator: leg.ratioNumerator ?? '', ratioDenominator: leg.ratioDenominator ?? '',
  memoTemplate: leg.memoTemplate ?? '',
})) : directions.map(newLeg))
const sides = computed(() => directions.map(direction => ({ direction, ...checkRatioSide(legs.value.filter(leg => leg.direction === direction)) })))
const paramKey = /^[a-zA-Z][a-zA-Z0-9_.-]{0,63}$/
const refValid = (leg: Pick<Leg, 'accountResolver' | 'accountRef'>) => leg.accountResolver === 'PARAM' ? paramKey.exec(leg.accountRef)?.[0] === leg.accountRef : !!leg.accountRef.trim()
const valid = computed(() => [fields.ledgerCode, fields.ruleCode, fields.name, fields.assetCode].every(value => value.trim())
  && legs.value.every(refValid) && sides.value.every(side => !side.issue))

function move(index: number, offset: number) {
  const target = index + offset
  const [leg] = legs.value.splice(index, 1)
  if (leg) legs.value.splice(target, 0, leg)
}

async function save() {
  const data: Body<'updateLedgerPostingRule'> = {
    name: fields.name.trim(), assetCode: fields.assetCode.trim(), txType: fields.txType,
    description: optional(fields.description) ?? null, enabled: fields.enabled,
    legs: legs.value.map((leg, index): Leg => {
      const common = {
        legOrder: index + 1, direction: leg.direction, accountResolver: leg.accountResolver,
        accountRef: leg.accountResolver === 'PARAM' ? leg.accountRef : leg.accountRef.trim(),
        memoTemplate: leg.memoTemplate || null,
      }
      return leg.calcMode === 'RATIO'
        ? { ...common, calcMode: leg.calcMode, ratioNumerator: leg.ratioNumerator, ratioDenominator: leg.ratioDenominator }
        : { ...common, calcMode: leg.calcMode, ratioNumerator: null, ratioDenominator: null }
    }),
  }
  if (rule) await ledger.updatePostingRule(rule, data)
  else await ledger.createPostingRule({ ...data, ledgerCode: fields.ledgerCode.trim(), ruleCode: fields.ruleCode.trim() })
  emit('saved')
}
</script>

<template>
  <LedgerDialog v-model="open" :title="rule ? '编辑记账模板' : '新建记账模板'" submit-label="保存模板" :disabled="!valid" :submit="save">
    <div class="grid gap-3 sm:grid-cols-2 [&_label]:grid [&_label]:gap-1.5 [&_label]:text-sm">
      <label>账本<Input v-model="fields.ledgerCode" maxlength="64" required :readonly="!!rule" /></label>
      <label>模板编码<Input v-model="fields.ruleCode" maxlength="64" required :readonly="!!rule" /></label>
      <label>名称<Input v-model="fields.name" maxlength="128" required /></label>
      <label>资产编码<Input v-model="fields.assetCode" maxlength="32" list="posting-rule-assets" required /></label>
      <datalist id="posting-rule-assets">
        <option v-for="asset in assets" :key="asset.assetCode" :value="asset.assetCode">{{ asset.name }}</option>
      </datalist>
      <label>交易类型<select v-model="fields.txType" :class="fieldClass">
        <option v-for="type in postingTypes" :key="type" :value="type">{{ label(type) }}</option>
      </select></label>
      <label>状态<select v-model="fields.enabled" :class="fieldClass"><option :value="true">启用</option><option :value="false">停用</option></select></label>
      <label class="sm:col-span-2">描述<Input v-model="fields.description" maxlength="512" /></label>
    </div>
    <section class="space-y-3 border-t border-border pt-4">
      <div class="flex flex-wrap items-center justify-between gap-2">
        <h3 class="text-sm font-semibold">借贷分录腿</h3>
        <Button type="button" variant="outline" size="sm" @click="legs.push(newLeg('CREDIT'))"><Plus /> 添加分录腿</Button>
      </div>
      <div class="grid gap-2 sm:grid-cols-2" aria-live="polite">
        <div v-for="side in sides" :key="side.direction" class="rounded-lg border border-border bg-muted/35 px-3 py-2 text-sm">
          <span class="font-medium">{{ label(side.direction) }}方比例覆盖 {{ formatCoverage(side.coverage) }}</span>
          <span class="ms-2 text-xs text-muted-foreground">{{ side.remainders ? `余数兜底 ${side.remainders} 条` : '未设余数兜底' }}</span>
          <p v-if="side.issue" class="text-xs text-danger">{{ side.issue }}</p>
        </div>
      </div>
      <div v-for="(leg, index) in legs" :key="leg.key" class="space-y-2 rounded-lg border border-border bg-card p-3">
        <div class="flex items-center justify-between gap-2">
          <span class="text-sm font-medium">分录腿 {{ index + 1 }}</span>
          <div class="flex gap-1">
            <Button type="button" variant="ghost" size="icon" :disabled="index === 0" :aria-label="`上移分录腿 ${index + 1}`" @click="move(index, -1)"><ArrowUp /></Button>
            <Button type="button" variant="ghost" size="icon" :disabled="index === legs.length - 1" :aria-label="`下移分录腿 ${index + 1}`" @click="move(index, 1)"><ArrowDown /></Button>
            <Button type="button" variant="ghost" size="icon" :disabled="legs.length <= 2" :aria-label="`删除分录腿 ${index + 1}`" @click="legs.splice(index, 1)"><Trash2 /></Button>
          </div>
        </div>
        <div class="grid grid-cols-2 gap-2 sm:grid-cols-4">
          <label class="grid gap-1 text-sm">方向<select v-model="leg.direction" :class="fieldClass">
            <option v-for="direction in directions" :key="direction" :value="direction">{{ label(direction) }}</option>
          </select></label>
          <label class="grid gap-1 text-sm">账户来源<select v-model="leg.accountResolver" :class="fieldClass">
            <option value="FIXED">固定账户</option><option value="PARAM">账户参数</option>
          </select></label>
          <label class="grid gap-1 text-sm">{{ leg.accountResolver === 'PARAM' ? '参数键' : '账户编码' }}
            <Input v-model="leg.accountRef" :maxlength="leg.accountResolver === 'PARAM' ? 64 : 128" required />
          </label>
          <label class="grid gap-1 text-sm">计算模式<select v-model="leg.calcMode" :class="fieldClass">
            <option v-for="(text, mode) in modes" :key="mode" :value="mode">{{ text }}</option>
          </select></label>
        </div>
        <p v-if="leg.accountRef && !refValid(leg)" class="text-xs text-danger">参数键须以英文字母起始，后续可含字母、数字、下划线、点或连字符。</p>
        <div v-if="leg.calcMode === 'RATIO'" class="grid grid-cols-2 gap-2">
          <label class="grid gap-1 text-sm">分子<Input v-model="leg.ratioNumerator" inputmode="numeric" maxlength="19" required /></label>
          <label class="grid gap-1 text-sm">分母<Input v-model="leg.ratioDenominator" inputmode="numeric" maxlength="19" required /></label>
          <p v-if="leg.ratioNumerator && leg.ratioDenominator && !parseRatio(leg.ratioNumerator, leg.ratioDenominator)" class="col-span-2 text-xs text-danger">
            比例须在有符号 64 位整数范围内，且分子不超过分母。
          </p>
        </div>
        <label class="grid gap-1 text-sm">备注模板<Input v-model="leg.memoTemplate" maxlength="255" placeholder="{amount} · {ruleCode} · {paramKey}" /></label>
      </div>
    </section>
  </LedgerDialog>
</template>
