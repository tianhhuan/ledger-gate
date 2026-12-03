<script setup lang="ts">
import { computed } from 'vue'

const props = defineProps<{ value: unknown }>()
const tokens = computed(() => {
  const json = JSON.stringify(props.value ?? null, null, 2)
  const pattern = /("(?:\\.|[^"\\])*")(\s*:)?|\b(true|false|null)\b|-?\b\d+(?:\.\d+)?(?:[eE][+-]?\d+)?/g
  const result: { text: string; color?: string }[] = []
  let cursor = 0
  for (const match of json.matchAll(pattern)) {
    const start = match.index
    if (start > cursor) result.push({ text: json.slice(cursor, start) })
    result.push({ text: match[0], color: match[2] ? 'text-info' : match[1] ? 'text-success' : 'text-warning' })
    cursor = start + match[0].length
  }
  result.push({ text: json.slice(cursor) })
  return result
})
</script>
<template>
  <pre class="max-h-96 overflow-auto whitespace-pre-wrap break-all rounded-lg border border-border bg-muted p-4 text-xs leading-relaxed tabular-nums"><span v-for="(token, index) in tokens" :key="index" :class="token.color">{{ token.text }}</span></pre>
</template>
