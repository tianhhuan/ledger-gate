<script setup lang="ts">
import { X } from '@lucide/vue'

defineProps<{
  tabs: readonly { name: string; title: string; path: string }[]
  current?: string
}>()
defineEmits<{ close: [name: string] }>()
</script>

<template>
  <nav aria-label="已打开页面" class="flex min-h-10 items-center gap-1.5 overflow-x-auto border-b border-border bg-card px-3 py-1.5 sm:px-5">
    <div v-for="tab in tabs" :key="tab.name"
      class="flex shrink-0 items-center gap-0.5 rounded-md border border-border pr-0.5 text-xs text-muted-foreground"
      :class="{ 'border-primary/30 bg-accent text-accent-foreground': current === tab.name }"
    >
      <RouterLink :to="tab.path" class="rounded-md px-2.5 py-1.5" :aria-current="current === tab.name ? 'page' : undefined">{{ tab.title }}</RouterLink>
      <button v-if="tabs.length > 1" type="button" :aria-label="`关闭 ${tab.title}`"
        class="grid size-6 place-items-center rounded-sm hover:bg-primary/12" @click="$emit('close', tab.name)"
      ><X class="size-3.5" /></button>
    </div>
  </nav>
</template>
