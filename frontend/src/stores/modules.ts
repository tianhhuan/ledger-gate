import { computed, ref, shallowRef } from 'vue'
import { defineStore } from 'pinia'
import { coreApi } from '@/api/core'
import type { Schema } from '@/api/types'

export const useModuleStore = defineStore('modules', () => {
  const modules = shallowRef<Schema<'SystemModule'>[]>([])
  const loaded = ref(false)
  const enabledKeys = computed<ReadonlySet<string>>(() =>
    new Set(modules.value.filter(module => module.enabled).map(module => module.key)))
  let pending: Promise<void> | undefined

  function ensure() {
    if (loaded.value) return Promise.resolve()
    if (pending) return pending
    const task = coreApi.listSystemModules().then(({ items }) => {
      if (pending !== task) return
      modules.value = items
      loaded.value = true
    }).finally(() => {
      if (pending === task) pending = undefined
    })
    pending = task
    return task
  }

  function isEnabled(key: string) {
    return enabledKeys.value.has(key)
  }

  function reset() {
    pending = undefined
    modules.value = []
    loaded.value = false
  }

  return { modules, loaded, enabledKeys, ensure, isEnabled, reset }
})
