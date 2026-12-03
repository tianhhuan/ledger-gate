<script setup lang="ts">
import { SwitchRoot, SwitchThumb } from 'reka-ui'

defineProps<{ label: string; disabled?: boolean }>()
const checked = defineModel<boolean>({ default: false })
</script>
<template>
  <SwitchRoot v-model="checked" :aria-label="label" :disabled="disabled" class="relative inline-flex h-6 w-11 shrink-0 items-center rounded-full bg-secondary p-0.5 data-[state=checked]:bg-primary disabled:opacity-50">
    <SwitchThumb class="block size-5 rounded-full bg-card shadow-panel transition-transform data-[state=checked]:translate-x-5" />
  </SwitchRoot>
</template>
