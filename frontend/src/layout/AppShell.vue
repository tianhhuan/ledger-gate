<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { RouterView, useRoute, useRouter } from 'vue-router'
import { DropdownMenuContent, DropdownMenuItem, DropdownMenuPortal, DropdownMenuRoot, DropdownMenuTrigger } from 'reka-ui'
import { ChevronDown, ChevronRight, LogOut, Menu, Moon, PanelLeftClose, PanelLeftOpen, Search, SlidersHorizontal, Sun, UserRound } from '@lucide/vue'
import { toast } from 'vue-sonner'
import { Button } from '@/components/ui/button'
import { Dialog, DialogContent, DialogDescription, DialogTitle } from '@/components/ui/dialog'
import CommandPalette from '@/components/shared/CommandPalette.vue'
import { cn } from '@/lib/utils'
import { useAuthStore } from '@/stores/auth'
import { usePermissionStore } from '@/stores/permission'
import { useSettingsStore } from '@/stores/settings'
import { useSiteStore } from '@/stores/site'
import Sidebar from './Sidebar.vue'
import PreferencesDrawer from './PreferencesDrawer.vue'
import TagsView from './TagsView.vue'

interface Tab {
  name: string
  title: string
  path: string
  keepAlive: boolean
}

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const permission = usePermissionStore()
const settings = useSettingsStore()
const site = useSiteStore()
const { preferences } = settings
const mobile = ref(false)
const search = ref(false)
const layout = ref(false)
const loggingOut = ref(false)
const tabs = ref<Tab[]>([])
const currentName = computed(() => typeof route.name === 'string' ? route.name : undefined)
const profile = computed(() => auth.user?.profile)
const avatar = computed(() => {
  const value = profile.value?.avatarUrl
  return value?.startsWith('/avatars/') ? value : undefined
})
const initials = computed(() => Array.from(profile.value?.nickname ?? profile.value?.username ?? '?').slice(0, 1).join(''))
const shortcut = /Mac|iPhone|iPad/.test(navigator.platform) ? '⌘K' : 'Ctrl K'
const breadcrumbs = computed(() => route.matched.flatMap(item => item.meta.title ? [item.meta.title] : []))
const cachedNames = computed(() => tabs.value.filter(tab => tab.keepAlive).map(tab => tab.name))
const commands = computed(() => [
  ...permission.pages.map(page => ({
    id: `page:${page.id}`, label: page.title, keywords: `${page.path} ${page.routeName}`, group: '菜单',
    run: async () => { await router.push(page.path) },
  })),
  { id: 'theme', label: preferences.dark ? '切换到浅色模式' : '切换到深色模式', keywords: 'theme dark light', group: '快捷操作', run: changeTheme },
  { id: 'layout', label: '打开布局偏好', keywords: 'layout settings', group: '快捷操作', run: () => { layout.value = true } },
  { id: 'logout', label: '退出登录', keywords: 'logout', group: '快捷操作', run: logout },
])

function changeTheme() {
  preferences.dark = !preferences.dark
}

async function logout() {
  if (loggingOut.value) return
  loggingOut.value = true
  try {
    await auth.logout()
  } catch (error) {
    toast.error(error instanceof Error ? error.message : '会话注销请求失败')
  } finally {
    loggingOut.value = false
    await router.replace({ name: 'login' })
  }
}

async function closeTab(name: string) {
  const index = tabs.value.findIndex(tab => tab.name === name)
  if (index === -1 || tabs.value.length < 2) return
  if (currentName.value === name) {
    const next = tabs.value[index - 1] ?? tabs.value[index + 1]
    if (await router.push(next.path)) return
  }
  tabs.value = tabs.value.filter(tab => tab.name !== name)
}

watch([() => route.fullPath, () => preferences.showTagsView], () => {
  if (!preferences.showTagsView) {
    tabs.value = []
    return
  }
  if (!currentName.value || !route.meta.dynamic || !route.meta.title) return
  const name = currentName.value
  const tab: Tab = { name, title: route.meta.title, path: route.fullPath, keepAlive: route.meta.keepAlive === true }
  const index = tabs.value.findIndex(item => item.name === name)
  if (index === -1) tabs.value.push(tab)
  else tabs.value[index] = tab
}, { immediate: true })

watch([() => route.meta.title, () => site.title], ([title, siteTitle]) => {
  document.title = title ? `${title} · ${siteTitle}` : siteTitle
}, { immediate: true })
watch(() => route.path, () => { mobile.value = false })
onMounted(() => { void site.load().catch(() => undefined) })
</script>

<template>
  <div class="flex min-h-dvh">
    <aside :class="cn('sticky top-0 hidden h-dvh shrink-0 border-r border-border md:block', preferences.collapsed ? 'w-16' : 'w-56 xl:w-60')">
      <Sidebar :collapsed="preferences.collapsed" />
    </aside>

    <div class="min-w-0 flex-1">
      <header class="glass sticky top-0 z-30 flex h-16 items-center gap-2 border-b border-border px-3 sm:gap-3 sm:px-5">
        <Button type="button" variant="ghost" size="icon" class="md:hidden" aria-label="打开侧栏" @click="mobile = true"><Menu /></Button>
        <Button
          type="button" variant="ghost" size="icon" class="hidden md:inline-flex"
          :aria-label="preferences.collapsed ? '展开侧栏' : '折叠侧栏'"
          @click="preferences.collapsed = !preferences.collapsed"
        ><PanelLeftOpen v-if="preferences.collapsed" /><PanelLeftClose v-else /></Button>
        <span class="hidden h-5 w-px bg-border sm:block" aria-hidden="true" />
        <nav aria-label="面包屑" class="min-w-0 flex-1">
          <ol class="flex items-center gap-1.5 text-sm">
            <li v-for="(crumb, index) in breadcrumbs" :key="index" class="flex min-w-0 items-center gap-1.5"
              :class="index === breadcrumbs.length - 1 ? 'font-medium' : 'hidden text-muted-foreground sm:flex'"
              :aria-current="index === breadcrumbs.length - 1 ? 'page' : undefined"
            >
              <ChevronRight v-if="index" class="hidden size-3.5 shrink-0 text-muted-foreground sm:block" aria-hidden="true" />
              <span class="truncate">{{ crumb }}</span>
            </li>
          </ol>
        </nav>

        <Button type="button" variant="outline" size="sm" class="gap-2 px-2 text-muted-foreground sm:px-2.5"
          aria-label="打开全局搜索" aria-keyshortcuts="Meta+K Control+K" @click="search = true"
        >
          <Search /><span class="hidden lg:inline">搜索</span>
          <kbd class="hidden rounded-sm bg-muted px-1 py-0.5 text-[0.68rem] sm:inline">{{ shortcut }}</kbd>
        </Button>
        <Button type="button" variant="ghost" size="icon" :aria-label="preferences.dark ? '切换到浅色模式' : '切换到深色模式'" @click="changeTheme">
          <Sun v-if="preferences.dark" /><Moon v-else />
        </Button>
        <Button type="button" variant="ghost" size="icon" aria-label="布局偏好" @click="layout = true"><SlidersHorizontal /></Button>

        <DropdownMenuRoot>
          <DropdownMenuTrigger as-child>
            <Button type="button" variant="ghost" class="h-9 gap-1.5 px-1.5" aria-label="个人菜单">
              <img v-if="avatar" :src="avatar" alt="" class="size-7 rounded-full object-cover">
              <span v-else class="grid size-7 place-items-center rounded-full bg-accent text-xs font-semibold text-accent-foreground">{{ initials }}</span>
              <ChevronDown class="hidden size-3.5 text-muted-foreground sm:block" />
            </Button>
          </DropdownMenuTrigger>
          <DropdownMenuPortal>
            <DropdownMenuContent align="end" :side-offset="8" class="z-60 w-48 rounded-lg border border-border bg-popover p-1 shadow-floating">
              <div v-if="profile" class="border-b border-border px-3 py-2">
                <p class="truncate text-sm font-medium">{{ profile.nickname }}</p>
                <p class="truncate text-xs text-muted-foreground">{{ profile.username }}</p>
              </div>
              <DropdownMenuItem
                class="mt-1 flex cursor-pointer items-center gap-2 rounded-md px-3 py-2 text-sm outline-none data-highlighted:bg-muted"
                @select="router.push({ name: 'profile' })"
              ><UserRound class="size-4" />个人中心</DropdownMenuItem>
              <DropdownMenuItem
                class="mt-1 flex cursor-pointer items-center gap-2 rounded-md px-3 py-2 text-sm text-danger outline-none data-highlighted:bg-danger/10"
                :disabled="loggingOut" @select="logout"
              ><LogOut class="size-4" />退出登录</DropdownMenuItem>
            </DropdownMenuContent>
          </DropdownMenuPortal>
        </DropdownMenuRoot>
      </header>

      <TagsView v-if="preferences.showTagsView" :tabs="tabs" :current="currentName" @close="closeTab" />
      <main id="main-content" class="p-4 sm:p-6 lg:p-8">
        <RouterView v-slot="{ Component, route: childRoute }">
          <KeepAlive v-if="preferences.showTagsView" :include="cachedNames" :max="15">
            <component :is="Component" v-if="childRoute.meta.keepAlive" :key="childRoute.name" />
          </KeepAlive>
          <component :is="Component" v-if="!preferences.showTagsView || !childRoute.meta.keepAlive" :key="childRoute.name" />
        </RouterView>
      </main>
    </div>

    <Dialog v-model:open="mobile">
      <DialogContent side="left" :show-close="false">
        <DialogTitle class="sr-only">主菜单</DialogTitle>
        <DialogDescription class="sr-only">浏览可访问的应用页面</DialogDescription>
        <Sidebar @navigate="mobile = false" />
      </DialogContent>
    </Dialog>
    <CommandPalette v-model:open="search" :items="commands" />
    <PreferencesDrawer v-model:open="layout" />
  </div>
</template>
