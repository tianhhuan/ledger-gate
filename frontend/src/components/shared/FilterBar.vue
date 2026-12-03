<script setup lang="ts">
import { ref } from 'vue'
import { ChevronDown, RotateCcw, Search } from '@lucide/vue'
import { Button } from '@/components/ui/button'

defineProps<{ busy?: boolean }>()
defineEmits<{ apply: []; reset: [] }>()
const expanded = ref(false)
</script>

<template>
  <form class="grid gap-3 rounded-xl border border-border bg-card p-3 shadow-panel" @submit.prevent="$emit('apply')">
    <div class="flex flex-wrap items-center gap-2 p-1">
      <div class="flex min-w-0 flex-wrap items-center gap-2"><slot /></div>
      <Button v-if="$slots.more" type="button" variant="ghost" :aria-expanded="expanded" @click="expanded = !expanded">
        更多筛选 <ChevronDown :class="{ 'rotate-180': expanded }" />
      </Button>
      <div class="ml-auto flex shrink-0 gap-2">
        <Button type="button" variant="ghost" :disabled="busy" @click="$emit('reset')"><RotateCcw /> 重置</Button>
        <Button type="submit" variant="secondary" :disabled="busy"><Search /> 查询</Button>
      </div>
    </div>
    <div v-if="$slots.more" v-show="expanded" class="flex flex-wrap gap-2 border-t border-border px-1 pt-3">
      <slot name="more" />
    </div>
  </form>
</template>
