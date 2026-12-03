<script setup lang="ts">
import { usePermission } from '@/composables/usePermission'
import type { PermissionMode, PermissionRequirement } from '@/composables/usePermission'

const props = defineProps<{ require: PermissionRequirement; mode?: PermissionMode }>()
const { can } = usePermission()
</script>
<template>
  <slot v-if="can(props.require, mode)" />
  <slot v-else name="fallback" />
</template>
