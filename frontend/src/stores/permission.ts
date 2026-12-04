import { computed, ref, shallowRef } from 'vue'
import { defineStore } from 'pinia'
import type { Router } from 'vue-router'
import { coreApi } from '@/api/core'
import type { Schema } from '@/api/types'
import { createNavigation, listPages } from '@/router/navigation'
import { useAuthStore } from './auth'
import { useModuleStore } from './modules'

export const usePermissionStore = defineStore('permission', () => {
  const auth = useAuthStore()
  const modules = useModuleStore()
  const menu = shallowRef<Schema<'NavNode'>[]>([])
  const loaded = ref(false)
  const pages = computed(() => listPages(menu.value))
  let removeRoutes: (() => void)[] = []
  let pending: Promise<void> | undefined

  function ensure(router: Router) {
    if (loaded.value) return Promise.resolve()
    if (pending) return pending
    const sessionId = auth.sessionId
    const task = Promise.all([modules.ensure(), coreApi.nav()]).then(([, navigation]) => {
      if (pending !== task || !sessionId || sessionId !== auth.sessionId) return
      const resolved = createNavigation(navigation.items, router.getRoutes(), modules.enabledKeys)
      removeRoutes = resolved.routes.map(route => router.addRoute('shell', route))
      menu.value = resolved.menu
      loaded.value = true
    }).finally(() => {
      if (pending === task) pending = undefined
    })
    pending = task
    return task
  }

  function clear() {
    for (const remove of removeRoutes) remove()
    removeRoutes = []
    pending = undefined
    menu.value = []
    loaded.value = false
  }

  return { menu, pages, loaded, ensure, clear }
})
