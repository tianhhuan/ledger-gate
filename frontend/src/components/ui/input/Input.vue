<script setup lang="ts">
import type { HTMLAttributes, InputTypeHTMLAttribute } from 'vue'
import { cn } from '@/lib/utils'

const props = defineProps<{ class?: HTMLAttributes['class']; type?: InputTypeHTMLAttribute }>()
const value = defineModel<string>({ default: '' })
</script>

<template>
  <input v-model="value" :type="type ?? 'text'" :class="cn('h-10 min-w-0 rounded-md border border-input bg-card px-3 text-sm placeholder:text-muted-foreground disabled:opacity-50', props.class)">
</template>
