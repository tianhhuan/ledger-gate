<script setup lang="ts">
import { DialogClose, DialogContent, DialogOverlay, DialogPortal, useForwardPropsEmits } from 'reka-ui'
import type { DialogContentEmits, DialogContentProps } from 'reka-ui'
import { X } from '@lucide/vue'
import { reactiveOmit } from '@/lib/reactivity'
import { cn } from '@/lib/utils'

defineOptions({ inheritAttrs: false })
const props = withDefaults(defineProps<DialogContentProps & {
  class?: string
  side?: 'center' | 'left' | 'right'
  showClose?: boolean
}>(), { side: 'center', showClose: true })
const emits = defineEmits<DialogContentEmits>()
const forwarded = useForwardPropsEmits(reactiveOmit(props, 'class', 'side', 'showClose'), emits)
</script>

<template>
  <DialogPortal>
    <DialogOverlay class="fixed inset-0 z-40 bg-overlay backdrop-blur-sm" />
    <DialogContent
      v-bind="{ ...$attrs, ...forwarded }"
      :class="cn(
        'glass fixed z-50 border border-border shadow-floating outline-none',
        side === 'center' && 'left-1/2 top-1/2 grid max-h-[calc(100dvh-2rem)] w-[calc(100%-2rem)] max-w-lg -translate-x-1/2 -translate-y-1/2 gap-4 overflow-auto rounded-2xl p-6',
        side === 'left' && 'inset-y-0 left-0 flex w-full max-w-xs flex-col',
        side === 'right' && 'inset-y-0 right-0 flex w-full max-w-lg flex-col',
        props.class,
      )"
    >
      <slot />
      <DialogClose v-if="showClose" aria-label="关闭" class="absolute right-4 top-4 grid size-8 place-items-center rounded-md text-muted-foreground hover:bg-muted hover:text-foreground">
        <X class="size-4" />
      </DialogClose>
    </DialogContent>
  </DialogPortal>
</template>
