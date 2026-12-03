<script setup lang="ts">
const value = defineModel<string>({ default: '' })
</script>
<template>
  <textarea v-model="value" class="min-h-24 rounded-md border border-input bg-card px-3 py-2 text-sm placeholder:text-muted-foreground disabled:opacity-50" />
</template>
