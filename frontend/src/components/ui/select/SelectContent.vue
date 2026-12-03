<script setup lang="ts">
import { SelectContent, SelectPortal, SelectViewport } from 'reka-ui'
</script>
<template>
  <SelectPortal>
    <SelectContent position="popper" :side-offset="6" class="z-60 min-w-(--reka-select-trigger-width) rounded-lg border border-border bg-popover shadow-floating">
      <SelectViewport class="max-h-(--reka-select-content-available-height) p-1"><slot /></SelectViewport>
    </SelectContent>
  </SelectPortal>
</template>
