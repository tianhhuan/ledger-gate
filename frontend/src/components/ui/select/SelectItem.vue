<script setup lang="ts">
import { SelectItem, SelectItemIndicator, SelectItemText } from 'reka-ui'
import type { SelectItemProps } from 'reka-ui'
import { Check } from '@lucide/vue'

const props = defineProps<SelectItemProps>()
</script>
<template>
  <SelectItem v-bind="props" class="relative flex min-h-8 cursor-pointer items-center rounded-md py-1 pl-3 pr-8 text-sm outline-none data-highlighted:bg-accent data-highlighted:text-accent-foreground data-disabled:opacity-50">
    <SelectItemText><slot /></SelectItemText>
    <SelectItemIndicator class="absolute right-2"><Check class="size-4" /></SelectItemIndicator>
  </SelectItem>
</template>
