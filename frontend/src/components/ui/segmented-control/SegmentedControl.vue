<script setup lang="ts">
import { ToggleGroupItem, ToggleGroupRoot } from 'reka-ui'

defineProps<{ label: string; options: readonly { value: string; label: string }[] }>()
const value = defineModel<string>({ required: true })
</script>
<template>
  <ToggleGroupRoot v-model="value" type="single" :nullable="false" :aria-label="label" class="inline-flex gap-1 rounded-lg bg-muted p-1">
    <ToggleGroupItem v-for="option in options" :key="option.value" :value="option.value" class="rounded-md px-3 py-1.5 text-sm text-muted-foreground data-[state=on]:bg-card data-[state=on]:text-accent-foreground data-[state=on]:shadow-panel">
      {{ option.label }}
    </ToggleGroupItem>
  </ToggleGroupRoot>
</template>
