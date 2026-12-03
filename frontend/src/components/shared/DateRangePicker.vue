<script setup lang="ts">
import { computed } from 'vue'
import { X } from '@lucide/vue'
import { Button } from '@/components/ui/button'
import Input from '@/components/ui/input/Input.vue'

interface DateRange { from?: string; to?: string }

defineProps<{ disabled?: boolean; min?: string; max?: string }>()
const range = defineModel<DateRange>({ required: true })
const from = computed({
  get: () => range.value.from ?? '',
  set: value => { range.value = { ...range.value, from: value || undefined } },
})
const to = computed({
  get: () => range.value.to ?? '',
  set: value => { range.value = { ...range.value, to: value || undefined } },
})
</script>

<template>
  <div role="group" aria-label="日期范围" class="flex flex-wrap items-center gap-2">
    <Input v-model="from" type="date" aria-label="开始日期" :disabled="disabled" :min="min" :max="to || max" />
    <span class="text-sm text-muted-foreground">至</span>
    <Input v-model="to" type="date" aria-label="结束日期" :disabled="disabled" :min="from || min" :max="max" />
    <Button v-if="from || to" type="button" variant="ghost" size="icon" aria-label="清除日期范围" :disabled="disabled" @click="range = {}"><X /></Button>
  </div>
</template>
