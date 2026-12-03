<script setup lang="ts">
import { Primitive } from 'reka-ui'
import type { PrimitiveProps } from 'reka-ui'
import type { VariantProps } from 'class-variance-authority'
import type { HTMLAttributes } from 'vue'
import { cn } from '@/lib/utils'
import { buttonVariants } from '.'

type Variants = VariantProps<typeof buttonVariants>
const props = withDefaults(defineProps<PrimitiveProps & {
  variant?: Variants['variant']
  size?: Variants['size']
  class?: HTMLAttributes['class']
}>(), { as: 'button' })
</script>

<template>
  <Primitive :as="as" :as-child="asChild" :class="cn(buttonVariants({ variant, size }), props.class)">
    <slot />
  </Primitive>
</template>
