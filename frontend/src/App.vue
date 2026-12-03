<script setup lang="ts">
import ConfirmDialog from '@/components/shared/ConfirmDialog.vue'
import Sonner from '@/components/ui/sonner/Sonner.vue'
import { useSettingsStore } from '@/stores/settings'

useSettingsStore()
</script>

<template>
  <RouterView />
  <ConfirmDialog />
  <Sonner />
</template>
