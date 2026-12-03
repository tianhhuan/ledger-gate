<script setup lang="ts">
import { Toaster } from 'vue-sonner'
import 'vue-sonner/style.css'
import { useSettingsStore } from '@/stores/settings'

const { preferences } = useSettingsStore()
</script>
<template>
  <Toaster
    position="top-right"
    :theme="preferences.dark ? 'dark' : 'light'"
    :toast-options="{
      style: {
        '--normal-bg': 'var(--popover)',
        '--normal-text': 'var(--foreground)',
        '--normal-border': 'var(--border)',
      },
    }"
  />
</template>
