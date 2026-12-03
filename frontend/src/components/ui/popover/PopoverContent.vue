<script setup lang="ts">
import { PopoverContent, PopoverPortal, useForwardPropsEmits } from 'reka-ui'
import type { PopoverContentProps, PopoverContentEmits } from 'reka-ui'

defineOptions({ inheritAttrs: false })
const props = withDefaults(defineProps<PopoverContentProps>(), { sideOffset: 6 })
const emits = defineEmits<PopoverContentEmits>()
const forwarded = useForwardPropsEmits(props, emits)
</script>
<template>
  <PopoverPortal>
    <PopoverContent v-bind="{ ...$attrs, ...forwarded }" class="z-60 max-h-(--reka-popover-content-available-height) overflow-auto rounded-lg border border-border bg-popover p-2 shadow-floating">
      <slot />
    </PopoverContent>
  </PopoverPortal>
</template>
