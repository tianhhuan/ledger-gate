<script setup lang="ts">
import { Button } from '@/components/ui/button'
defineProps<{ message: string; retry?: () => void }>()
</script>
<template>
  <div v-if="message" role="alert" class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-danger/25 bg-danger/10 px-4 py-2 text-sm text-danger">
    <span>{{ message }}</span>
    <Button v-if="retry" type="button" size="sm" variant="outline" @click="retry">重试</Button>
  </div>
</template>
