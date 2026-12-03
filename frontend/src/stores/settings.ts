import { reactive, watch } from 'vue'
import { defineStore } from 'pinia'
import { readStorage, writeStorage } from '@/lib/storage'

export const themeColors = [
  { value: 'blue', label: 'Apple 蓝' },
  { value: 'violet', label: '紫色' },
  { value: 'teal', label: '青色' },
  { value: 'rose', label: '玫红' },
] as const

type Settings = {
  dark: boolean
  color: typeof themeColors[number]['value']
  collapsed: boolean
  showTagsView: boolean
}

const storageKey = 'ledgergate.settings'

export const useSettingsStore = defineStore('settings', () => {
  const saved = readStorage<Partial<Settings>>(storageKey)
  const preferences = reactive<Settings>({
    dark: saved?.dark === true,
    color: themeColors.find(color => color.value === saved?.color)?.value ?? 'blue',
    collapsed: saved?.collapsed === true,
    showTagsView: saved?.showTagsView === true,
  })

  watch(preferences, value => {
    const root = document.documentElement
    root.classList.toggle('dark', value.dark)
    root.dataset.themeColor = value.color
    writeStorage(storageKey, value)
  }, { immediate: true, flush: 'sync' })

  return { preferences }
})
