import { createRouter, createWebHistory } from 'vue-router'
import type { Pinia } from 'pinia'
import { watch } from 'vue'
import { ApiError } from '@/api/http'
import { useAuthStore } from '@/stores/auth'
import { usePermissionStore } from '@/stores/permission'
import { useDictStore } from '@/stores/dict'
import { useModuleStore } from '@/stores/modules'

declare module 'vue-router' {
  interface RouteMeta {
    title?: string
    public?: boolean
    dynamic?: boolean
    keepAlive?: boolean
  }
}

export function safeRedirect(value: unknown) {
  return typeof value === 'string' && value.startsWith('/') && !/^\/[/\\]/.test(value)
    && !value.includes('\\') && !/^\/(?:login|unavailable)(?:[/?#]|$)/i.test(value) ? value : '/'
}

export function createAppRouter(pinia: Pinia) {
  const router = createRouter({
    history: createWebHistory(),
    routes: [
      { path: '/login', name: 'login', component: () => import('@/views/login/index.vue'), meta: { title: '登录', public: true } },
      { path: '/403', name: 'forbidden', component: () => import('@/views/errors/403.vue'), meta: { title: '无权访问', public: true } },
      { path: '/unavailable', name: 'unavailable', component: () => import('@/views/errors/Unavailable.vue'), meta: { title: '服务暂不可用', public: true } },
      { path: '/', name: 'shell', component: () => import('@/layout/AppShell.vue'), children: [
        { path: 'profile', name: 'profile', component: () => import('@/views/profile/Index.vue'), meta: { title: '个人中心' } },
      ] },
      { path: '/:pathMatch(.*)*', name: 'not-found', component: () => import('@/views/errors/404.vue'), meta: { title: '页面不存在' } },
    ],
    scrollBehavior: () => ({ top: 0 }),
  })
  const auth = useAuthStore(pinia)
  const permissions = usePermissionStore(pinia)
  const modules = useModuleStore(pinia)
  const dicts = useDictStore(pinia)
  const loginTarget = (redirect: string) => ({ name: 'login', query: { redirect: safeRedirect(redirect) }, replace: true })
  let loadingUser: Promise<void> | undefined

  watch(() => auth.sessionId, () => {
    permissions.clear()
    modules.reset()
    dicts.clear()
    loadingUser = undefined
  }, { flush: 'sync' })

  auth.setExpiryHandler(() => {
    if (router.currentRoute.value.name !== 'login') void router.replace(loginTarget(router.currentRoute.value.fullPath))
  })

  router.beforeEach(async to => {
    if (to.meta.public) return true
    if (!auth.sessionId) return loginTarget(to.fullPath)
    const sessionId = auth.sessionId
    const hadRoutes = permissions.loaded
    try {
      if (!auth.user) {
        if (!loadingUser) {
          const task = auth.me().finally(() => {
            if (loadingUser === task) loadingUser = undefined
          })
          loadingUser = task
        }
        await loadingUser
      }
      if (auth.sessionId !== sessionId) return loginTarget(to.fullPath)
      await permissions.ensure(router)
    } catch (error) {
      if (!auth.sessionId) return loginTarget(to.fullPath)
      if (error instanceof ApiError && error.status === 403) return { name: 'forbidden' }
      return { name: 'unavailable', query: { redirect: safeRedirect(to.fullPath) } }
    }

    if (auth.sessionId !== sessionId) return loginTarget(to.fullPath)
    if (to.name === 'shell') return permissions.pages[0]?.path ?? { name: 'forbidden' }
    if (!hadRoutes && router.resolve(to.fullPath).name !== to.name) return to.fullPath
    return true
  })

  return router
}
