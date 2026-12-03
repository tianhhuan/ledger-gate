<script setup lang="ts">
import { computed } from 'vue'
import { Badge } from '@/components/ui/badge'

const props = defineProps<{ label: string; colorTag?: string | null }>()
const variant = computed(() => {
  switch (props.colorTag) {
    case 'success':
    case 'warning':
    case 'danger':
    case 'info':
      return props.colorTag
    default:
      return 'neutral'
  }
})
</script>
<template>
  <Badge :variant="variant"><span class="size-1.5 rounded-full bg-current opacity-70" aria-hidden="true" />{{ label }}</Badge>
</template>
