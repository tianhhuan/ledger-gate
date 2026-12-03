<script setup lang="ts">
import { SelectIcon, SelectTrigger } from 'reka-ui'
import { ChevronDown } from '@lucide/vue'
</script>
<template>
  <SelectTrigger class="inline-flex h-10 min-w-0 items-center justify-between gap-2 rounded-md border border-input bg-card px-3 text-sm disabled:opacity-50">
    <slot />
    <SelectIcon><ChevronDown class="size-4 text-muted-foreground" /></SelectIcon>
  </SelectTrigger>
</template>
