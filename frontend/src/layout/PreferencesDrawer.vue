<script setup lang="ts">
import { Dialog, DialogContent, DialogDescription, DialogTitle } from '@/components/ui/dialog'
import Switch from '@/components/ui/switch/Switch.vue'
import { themeColors, useSettingsStore } from '@/stores/settings'

const open = defineModel<boolean>('open', { required: true })
const { preferences } = useSettingsStore()
const swatches = {
  blue: 'bg-(--apple-blue)', violet: 'bg-(--apple-violet)', teal: 'bg-(--apple-teal)', rose: 'bg-(--apple-rose)',
}
</script>

<template>
  <Dialog v-model:open="open">
    <DialogContent side="right" class="max-w-sm">
      <header class="shrink-0 border-b border-border px-5 py-5 pr-14">
        <DialogTitle class="text-lg font-semibold">布局偏好</DialogTitle>
        <DialogDescription class="sr-only">调整外观、主色和导航布局</DialogDescription>
      </header>
      <div class="min-h-0 flex-1 space-y-5 overflow-y-auto p-5">
        <div class="flex items-center justify-between gap-3 text-sm">
          <span>深色模式</span><Switch v-model="preferences.dark" label="深色模式" />
        </div>
        <fieldset class="space-y-3 border-t border-border pt-4">
          <legend class="sr-only">主题色</legend>
          <p aria-hidden="true" class="text-sm font-medium">主题色</p>
          <div class="grid grid-cols-2 gap-2">
            <label v-for="color in themeColors" :key="color.value"
              class="flex cursor-pointer items-center gap-2 rounded-md border border-border px-3 py-2 text-sm has-checked:border-primary has-checked:bg-accent has-focus-visible:outline-2 has-focus-visible:outline-ring"
            >
              <input v-model="preferences.color" type="radio" name="theme-color" class="sr-only" :value="color.value">
              <span :class="['size-3.5 rounded-full', swatches[color.value]]" aria-hidden="true" />
              {{ color.label }}
            </label>
          </div>
        </fieldset>
        <div class="flex items-center justify-between gap-3 border-t border-border pt-4 text-sm">
          <span>折叠侧栏</span><Switch v-model="preferences.collapsed" label="折叠侧栏" />
        </div>
        <div class="flex items-center justify-between gap-3 text-sm">
          <span>显示页面标签</span><Switch v-model="preferences.showTagsView" label="显示页面标签" />
        </div>
      </div>
    </DialogContent>
  </Dialog>
</template>
