<script setup lang="ts">
import { computed, ref } from 'vue'
import { TreeItem, TreeRoot } from 'reka-ui'
import { Check, ChevronDown, ChevronRight, X } from '@lucide/vue'
import { Button } from '@/components/ui/button'
import { Popover, PopoverContent, PopoverTrigger } from '@/components/ui/popover'

interface TreeOption {
  value: string
  label: string
  disabled?: boolean
  children?: TreeOption[]
}

const props = withDefaults(defineProps<{
  options: TreeOption[]
  label?: string
  placeholder?: string
  disabled?: boolean
  clearable?: boolean
}>(), { label: '树形选项', placeholder: '请选择' })
const value = defineModel<string | null>({ required: true })
const open = ref(false)
const expanded = ref<string[]>([])
const byValue = computed(() => {
  const options = new Map<string, TreeOption>()
  function collect(nodes: TreeOption[]) {
    for (const node of nodes) {
      options.set(node.value, node)
      if (node.children) collect(node.children)
    }
  }
  collect(props.options)
  return options
})
const selected = computed(() => value.value === null ? undefined : byValue.value.get(value.value))

function select(option: TreeOption) {
  value.value = option.value
  open.value = false
}
</script>

<template>
  <div class="inline-flex min-w-0 items-center gap-1">
    <Popover v-model:open="open">
      <PopoverTrigger as-child>
        <Button type="button" variant="outline" class="min-w-40 justify-between" :disabled="disabled" :aria-label="label">
          <span class="truncate">{{ selected?.label ?? placeholder }}</span><ChevronDown class="text-muted-foreground" />
        </Button>
      </PopoverTrigger>
      <PopoverContent align="start" class="w-64">
        <p v-if="!options.length" class="px-3 py-2 text-sm text-muted-foreground">暂无选项</p>
        <TreeRoot
          v-else v-slot="{ flattenItems }" v-model:expanded="expanded"
          :items="options" :get-key="item => item.value" :model-value="selected"
          :aria-label="label" @update:model-value="select"
        >
          <TreeItem
            v-for="item in flattenItems" :key="item._id" v-slot="{ isExpanded, isSelected, handleToggle }"
            v-bind="item.bind" :disabled="item.value.disabled"
            :style="{ paddingInlineStart: `${(item.level - 1) * 1.1 + .4}rem` }"
            class="flex min-h-9 cursor-pointer items-center gap-1 rounded-md pr-2 text-sm hover:bg-muted data-selected:bg-accent data-selected:text-accent-foreground data-disabled:opacity-50"
          >
            <span
              v-if="item.hasChildren" aria-hidden="true"
              class="grid size-6 shrink-0 place-items-center rounded-sm hover:bg-secondary"
              @click.stop="handleToggle"
            >
              <ChevronDown v-if="isExpanded" class="size-4" /><ChevronRight v-else class="size-4" />
            </span>
            <span v-else class="size-6 shrink-0" />
            <span class="min-w-0 flex-1 truncate">{{ item.value.label }}</span>
            <Check v-if="isSelected" class="size-4 shrink-0" />
          </TreeItem>
        </TreeRoot>
      </PopoverContent>
    </Popover>
    <Button v-if="clearable && value !== null" type="button" size="icon" variant="ghost" aria-label="清除选择" :disabled="disabled" @click="value = null">
      <X />
    </Button>
  </div>
</template>
