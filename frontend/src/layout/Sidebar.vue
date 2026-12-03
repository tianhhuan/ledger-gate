<script setup lang="ts">
import { LayoutGrid } from '@lucide/vue'
import { usePermissionStore } from '@/stores/permission'
import { useSiteStore } from '@/stores/site'
import NavigationItems from './NavigationItems.vue'

defineProps<{ collapsed?: boolean }>()
const emit = defineEmits<{ navigate: [] }>()
const permissions = usePermissionStore()
const site = useSiteStore()
</script>

<template>
  <div class="flex h-full min-h-0 flex-col bg-sidebar">
    <RouterLink to="/" :title="site.title" :aria-label="site.title"
      class="flex h-16 shrink-0 items-center gap-2.5 border-b border-border px-4"
      :class="{ 'justify-center px-0': collapsed }" @click="emit('navigate')"
    >
      <span class="grid size-8 shrink-0 place-items-center rounded-lg bg-primary text-primary-foreground"><LayoutGrid class="size-4" /></span>
      <span v-if="!collapsed" class="truncate text-sm font-semibold tracking-tight">{{ site.title }}</span>
    </RouterLink>
    <nav aria-label="主菜单" class="thin-scrollbar flex-1 overflow-y-auto px-2.5 py-4">
      <NavigationItems :nodes="permissions.menu" :collapsed="collapsed" @navigate="emit('navigate')" />
    </nav>
  </div>
</template>
