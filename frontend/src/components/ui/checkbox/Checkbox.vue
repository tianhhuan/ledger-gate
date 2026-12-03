<script setup lang="ts">
import { CheckboxIndicator, CheckboxRoot } from 'reka-ui'
import { Check, Minus } from '@lucide/vue'

defineProps<{ disabled?: boolean; label: string }>()
const checked = defineModel<boolean | 'indeterminate'>({ default: false })
</script>
<template>
  <CheckboxRoot
    v-model="checked" :aria-label="label" :disabled="disabled"
    class="inline-grid size-4 shrink-0 place-items-center rounded-sm border border-input bg-card align-middle disabled:opacity-50 data-[state=checked]:border-primary data-[state=checked]:bg-primary data-[state=checked]:text-primary-foreground data-[state=indeterminate]:bg-primary data-[state=indeterminate]:text-primary-foreground"
  >
    <CheckboxIndicator>
      <Minus v-if="checked === 'indeterminate'" class="size-3.5" />
      <Check v-else class="size-3.5" />
    </CheckboxIndicator>
  </CheckboxRoot>
</template>
