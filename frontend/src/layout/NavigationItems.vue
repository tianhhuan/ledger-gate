<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ChevronDown } from '@lucide/vue'
import { navIcon, resolveFallbackIconByPath } from '@/lib/navIcons'
import type { NavNode } from '@/router/navigation'
import { cn } from '@/lib/utils'

const props = defineProps<{ nodes: readonly NavNode[]; collapsed?: boolean; inheritedIcon?: string | null }>()
const emit = defineEmits<{ navigate: [] }>()
const route = useRoute()
const closed = ref(new Set<string>())
const matched = computed(() => new Set(route.matched.map(record => record.name)))
const items = computed(() => props.nodes.map(node => {
  const child = node.children?.[0]
  if (node.type === 'DIR' && node.children?.length === 1 && child?.type === 'PAGE' && !child.children?.length) {
    return { node: child, icon: leafIcon(child, node.icon) }
  }
  return { node, icon: node.type === 'DIR' ? navIcon(node.icon) : leafIcon(node, props.inheritedIcon) }
}))

function leafIcon(node: NavNode, inheritedIcon?: string | null) {
  const key = node.icon || inheritedIcon
  return key ? navIcon(key) : resolveFallbackIconByPath(node.path)
}

function toggle(id: string) {
  if (closed.value.has(id)) closed.value.delete(id)
  else closed.value.add(id)
}
watch(() => route.path, () => {
  for (const node of props.nodes) {
    if (matched.value.has(node.routeName)) closed.value.delete(node.id)
  }
})
</script>

<template>
  <ul class="space-y-1">
    <li v-for="{ node, icon } in items" :key="node.id">
      <template v-if="node.type === 'DIR'">
        <button v-if="!collapsed" type="button" :aria-expanded="!closed.has(node.id)"
          class="flex min-h-9 w-full items-center gap-2.5 rounded-md px-3 text-left text-xs font-semibold text-muted-foreground hover:bg-muted hover:text-foreground"
          @click="toggle(node.id)"
        >
          <component :is="icon" class="size-4 shrink-0" aria-hidden="true" />
          <span class="flex-1 truncate">{{ node.title }}</span>
          <ChevronDown class="size-3.5 shrink-0 transition-transform" :class="{ '-rotate-90': closed.has(node.id) }" aria-hidden="true" />
        </button>
        <NavigationItems
          v-show="collapsed || !closed.has(node.id)" :nodes="node.children" :collapsed="collapsed" :inherited-icon="node.icon"
          :class="{ 'ml-5 border-l border-border pl-2': !collapsed }" @navigate="emit('navigate')"
        />
      </template>
      <RouterLink v-else v-slot="{ href, navigate, isExactActive }" :to="node.path" custom>
        <a :href="href" :title="collapsed ? node.title : undefined" :aria-current="isExactActive ? 'page' : undefined"
          :aria-label="collapsed ? node.title : undefined"
          :class="cn(
            'flex min-h-9 items-center gap-2.5 rounded-md px-3 text-sm transition-colors',
            collapsed && 'justify-center px-2',
            isExactActive ? 'bg-accent font-semibold text-accent-foreground' : 'text-muted-foreground hover:bg-muted hover:text-foreground',
          )"
          @click="event => { void navigate(event); emit('navigate') }"
        >
          <component :is="icon" class="size-4 shrink-0" aria-hidden="true" />
          <span v-if="!collapsed" class="truncate">{{ node.title }}</span>
        </a>
      </RouterLink>
    </li>
  </ul>
</template>
