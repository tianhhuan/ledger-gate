<script setup lang="ts">
import { TabsTrigger } from 'reka-ui'
import type { TabsTriggerProps } from 'reka-ui'

const props = defineProps<TabsTriggerProps>()
</script>
<template>
  <TabsTrigger v-bind="props" class="rounded-md px-3 py-1.5 text-sm text-muted-foreground data-[state=active]:bg-card data-[state=active]:text-accent-foreground data-[state=active]:shadow-panel disabled:opacity-50">
    <slot />
  </TabsTrigger>
</template>
