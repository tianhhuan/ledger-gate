<script setup lang="ts">
import { ArrowLeft } from '@lucide/vue'
import { Button } from '@/components/ui/button'

defineProps<{ code: string; title: string; description: string; to?: string; action?: string }>()
</script>
<template>
  <main class="grid min-h-dvh place-items-center p-4">
    <section class="glass w-full max-w-md space-y-4 rounded-2xl border border-border p-8 text-center shadow-panel">
      <p class="text-4xl font-semibold tabular-nums text-accent-foreground">{{ code }}</p>
      <h1 class="text-xl font-semibold">{{ title }}</h1>
      <p class="text-sm text-muted-foreground">{{ description }}</p>
      <Button as-child variant="outline"><RouterLink :to="to ?? '/'"><ArrowLeft />{{ action ?? '返回首页' }}</RouterLink></Button>
    </section>
  </main>
</template>
