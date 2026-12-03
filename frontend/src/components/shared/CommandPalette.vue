<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, useId, watch } from 'vue'
import { ArrowUpRight, Command, Search } from '@lucide/vue'
import { Dialog, DialogContent, DialogDescription, DialogTitle } from '@/components/ui/dialog'
import { cn } from '@/lib/utils'

interface CommandItem {
  id: string
  label: string
  keywords?: string
  group: string
  run: () => void | Promise<void>
}

const props = defineProps<{ items: readonly CommandItem[] }>()
const open = defineModel<boolean>('open', { required: true })
const query = ref('')
const active = ref(0)
const listId = useId()
const results = computed(() => {
  const words = query.value.trim().toLowerCase().split(/\s+/)
  return props.items.filter(item => {
    const haystack = `${item.label} ${item.keywords ?? ''} ${item.group}`.toLowerCase()
    return words.every(word => haystack.includes(word))
  })
})
const activeId = computed(() => results.value[active.value] ? `${listId}-${active.value}` : undefined)

function toggle(event: KeyboardEvent) {
  if ((event.metaKey || event.ctrlKey) && !event.altKey && !event.shiftKey && event.key.toLowerCase() === 'k') {
    event.preventDefault()
    if (!event.repeat) open.value = !open.value
  }
}

function move(offset: number) {
  const count = results.value.length
  if (!count) return
  active.value = (active.value + offset + count) % count
  void nextTick(() => {
    if (activeId.value) document.getElementById(activeId.value)?.scrollIntoView({ block: 'nearest' })
  })
}

function run(item?: CommandItem) {
  if (!item) return
  open.value = false
  void item.run()
}

watch(open, value => {
  if (value) query.value = ''
  active.value = 0
})
watch(results, () => { active.value = 0 })
onMounted(() => window.addEventListener('keydown', toggle))
onUnmounted(() => window.removeEventListener('keydown', toggle))
</script>

<template>
  <Dialog v-model:open="open">
    <DialogContent class="max-w-xl gap-0 overflow-hidden p-0" :show-close="false">
      <DialogTitle class="sr-only">全局搜索</DialogTitle>
      <DialogDescription class="sr-only">搜索菜单或快捷操作。使用上下方向键选择，按回车执行。</DialogDescription>
      <div class="flex items-center gap-3 border-b border-border px-4">
        <Search class="size-5 shrink-0 text-muted-foreground" />
        <input
          v-model="query" role="combobox" type="text" aria-label="搜索菜单或快捷操作" aria-autocomplete="list"
          :aria-expanded="open" :aria-controls="listId" :aria-activedescendant="activeId"
          placeholder="搜索菜单或快捷操作…" class="h-14 min-w-0 flex-1 bg-transparent text-sm outline-none placeholder:text-muted-foreground focus-visible:outline-none"
          @keydown.down.prevent="move(1)" @keydown.up.prevent="move(-1)" @keydown.enter.prevent="run(results[active])"
        >
        <kbd class="rounded-sm border border-border px-1.5 py-0.5 text-xs text-muted-foreground">Esc</kbd>
      </div>
      <ul :id="listId" role="listbox" aria-label="搜索结果" class="max-h-[min(24rem,58dvh)] overflow-auto p-2">
        <li v-for="(item, index) in results" :id="`${listId}-${index}`" :key="item.id" role="option" :aria-selected="index === active"
          :class="cn('flex min-h-10 cursor-pointer items-center gap-3 rounded-md px-3 text-sm', index === active && 'bg-accent text-accent-foreground')"
          @mousemove="active = index" @mousedown.prevent @click="run(item)"
        >
          <Command class="size-4 shrink-0" aria-hidden="true" />
          <span class="flex-1 truncate">{{ item.label }}</span>
          <span class="text-xs text-muted-foreground">{{ item.group }}</span>
          <ArrowUpRight v-if="index === active" class="size-4 shrink-0" aria-hidden="true" />
        </li>
      </ul>
      <p v-if="!results.length" role="status" class="p-5 text-center text-sm text-muted-foreground">没有匹配的菜单或操作</p>
    </DialogContent>
  </Dialog>
</template>
