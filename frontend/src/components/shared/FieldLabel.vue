<script setup lang="ts">
defineProps<{ label: string; error?: string; forId?: string }>()
</script>
<template>
  <div class="grid gap-1.5">
    <label :for="forId" class="text-sm font-medium">{{ label }}</label>
    <slot />
    <p v-if="error" class="text-sm text-danger" role="alert">{{ error }}</p>
  </div>
</template>
