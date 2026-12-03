<script setup lang="ts">
import { NumberFieldDecrement, NumberFieldIncrement, NumberFieldInput, NumberFieldRoot } from 'reka-ui'
import { Minus, Plus } from '@lucide/vue'

defineProps<{ min?: number; max?: number; step?: number; disabled?: boolean; formatOptions?: Intl.NumberFormatOptions; label: string; name?: string }>()
const value = defineModel<number>({ required: true })
</script>

<template>
  <NumberFieldRoot v-model="value" :min="min" :max="max" :step="step" :disabled="disabled" :name="name" :format-options="formatOptions" locale="zh-CN"
    class="inline-flex h-10 max-w-48 items-stretch rounded-md border border-input bg-card text-sm">
    <NumberFieldDecrement type="button" aria-label="减少" class="grid w-9 shrink-0 place-items-center rounded-l-md hover:bg-muted disabled:opacity-50"><Minus class="size-4" /></NumberFieldDecrement>
    <NumberFieldInput :aria-label="label" class="min-w-0 flex-1 border-x border-input px-2 text-center tabular-nums" />
    <NumberFieldIncrement type="button" aria-label="增加" class="grid w-9 shrink-0 place-items-center rounded-r-md hover:bg-muted disabled:opacity-50"><Plus class="size-4" /></NumberFieldIncrement>
  </NumberFieldRoot>
</template>
