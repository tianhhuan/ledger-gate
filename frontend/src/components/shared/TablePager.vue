<script setup lang="ts">
import { computed, watch } from 'vue'
import { ChevronLeft, ChevronRight } from '@lucide/vue'
import { Button } from '@/components/ui/button'
import { fieldClass } from '@/lib/admin'

const props = defineProps<{ page: number; pageSize: number; total: number; pending?: boolean; ready?: boolean }>()
const emit = defineEmits<{ page: [number]; size: [number] }>()
const last = computed(() => Math.max(1, Math.ceil(props.total / props.pageSize)))
const sizes = computed(() => [...new Set([10, 20, 50, 100, props.pageSize])].sort((a, b) => a - b))
watch(() => [props.ready, props.pending, props.page, last.value], () => {
  if (props.ready && !props.pending && props.page > last.value) emit('page', last.value)
}, { immediate: true })
</script>

<template>
  <nav aria-label="表格分页" class="flex flex-wrap items-center justify-between gap-3 border-t border-border px-4 py-3 text-sm text-muted-foreground tabular-nums">
    <span>共 {{ total }} 条</span>
    <div class="flex items-center gap-2">
      <select :class="fieldClass" aria-label="每页条数" :value="pageSize" :disabled="pending"
        @change="$emit('size', Number(($event.target as HTMLSelectElement).value))">
        <option v-for="size in sizes" :key="size" :value="size">{{ size }} 条 / 页</option>
      </select>
      <Button type="button" variant="outline" size="icon" aria-label="上一页" :disabled="pending || page <= 1" @click="$emit('page', page - 1)"><ChevronLeft /></Button>
      <span class="min-w-12 text-center">{{ page }} / {{ last }}</span>
      <Button type="button" variant="outline" size="icon" aria-label="下一页" :disabled="pending || page >= last" @click="$emit('page', page + 1)"><ChevronRight /></Button>
    </div>
  </nav>
</template>
