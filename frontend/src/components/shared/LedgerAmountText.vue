<script setup lang="ts">
import { computed } from 'vue'
import { splitMinorAmount } from '@/utils/ledgerAmount'

const props = withDefaults(defineProps<{
  amount: string
  asset?: { scale: number; symbol?: string | null } | null
  scale?: number
  symbol?: string
  zeroAsDash?: boolean
  emphasize?: boolean
  tone?: 'default' | 'muted' | 'amber' | 'positive' | 'negative'
}>(), { zeroAsDash: false, emphasize: false, tone: 'default' })

const scale = computed(() => props.scale ?? props.asset?.scale)
const parts = computed(() => scale.value === undefined
  ? undefined
  : splitMinorAmount(props.amount, scale.value, props.symbol ?? props.asset?.symbol ?? ''))
const main = computed(() => {
  if (!parts.value) return ''
  const { sign, symbol, symbolNeedsSpace, integerPart, majorFraction } = parts.value
  return scale.value === 0 && symbolNeedsSpace
    ? sign + integerPart + ' ' + symbol
    : sign + symbol + (symbolNeedsSpace ? ' ' : '') + integerPart + majorFraction
})

const tones = {
  default: 'text-foreground',
  muted: 'text-muted-foreground',
  amber: 'text-warning',
  positive: 'text-success',
  negative: 'text-danger',
}
</script>

<template>
  <span v-if="!parts" class="whitespace-nowrap font-mono text-xs text-muted-foreground tabular-nums">{{ amount }} 最小单位</span>
  <span v-else-if="zeroAsDash && parts.isZero" class="text-muted-foreground/50" :title="parts.fullText">—</span>
  <span v-else class="inline-flex items-baseline whitespace-nowrap tabular-nums" :title="parts.fullText">
    <span :class="emphasize ? 'font-semibold text-foreground' : ['font-medium', tones[tone]]">{{ main }}</span>
    <span v-if="parts.minorFraction" class="text-[0.8em] font-normal text-muted-foreground/60 dark:text-muted-foreground/75">{{ parts.minorFraction }}</span>
  </span>
</template>
