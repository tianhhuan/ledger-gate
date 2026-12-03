<script setup lang="ts">
import { Copy } from '@lucide/vue'
import { toast } from 'vue-sonner'
import { Button } from '@/components/ui/button'

const props = defineProps<{ code: string }>()

async function copyCode() {
  try {
    if (navigator.clipboard) {
      await navigator.clipboard.writeText(props.code)
    } else {
      const focused = document.activeElement
      const field = document.createElement('textarea')
      field.value = props.code
      field.readOnly = true
      field.className = 'fixed left-0 top-0 opacity-0'
      document.body.append(field)
      try {
        field.select()
        if (!document.execCommand('copy')) throw new Error('复制失败')
      } finally {
        field.remove()
        if (focused instanceof HTMLElement) focused.focus({ preventScroll: true })
      }
    }
    toast.success('已复制账户编码')
  } catch {
    toast.error('复制失败，请手动复制账户编码')
  }
}
</script>

<template>
  <span class="group/code inline-flex items-center gap-1 font-mono text-xs text-muted-foreground">
    <span>{{ code }}</span>
    <Button type="button" variant="ghost" size="icon" class="size-6 opacity-100 transition-opacity [&_svg]:size-3
      [@media(hover:hover)]:opacity-0 group-hover/code:opacity-100 focus-visible:opacity-100"
      aria-label="复制账户编码" title="复制账户编码" @mousedown.prevent @click.stop="copyCode">
      <Copy />
    </Button>
  </span>
</template>
