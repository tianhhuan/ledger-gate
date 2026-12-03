<script setup lang="ts">
import { computed, ref } from 'vue'
import Checkbox from '@/components/ui/checkbox/Checkbox.vue'
import Switch from '@/components/ui/switch/Switch.vue'
import { Button } from '@/components/ui/button'
import { flattenTree } from '@/lib/admin'
import type { TreeOption } from '@/lib/admin'

const props = defineProps<{ nodes: TreeOption[]; cascadeControls?: boolean; label: string }>()
const model = defineModel<string[]>({ required: true })
const cascade = ref(true)
const rows = computed(() => flattenTree(props.nodes))
const selected = computed(() => new Set(model.value))
const selectable = computed(() => rows.value.filter(({ node }) => !node.disabled).map(({ node }) => node.value))
const all = computed(() => selectable.value.length > 0 && selectable.value.every(id => selected.value.has(id)))

function state(node: TreeOption) {
  if (!props.cascadeControls || !cascade.value || !node.children.length) return selected.value.has(node.value)
  const ids = flattenTree([node]).filter(row => !row.node.disabled).map(row => row.node.value)
  return ids.every(id => selected.value.has(id)) || (ids.some(id => selected.value.has(id)) ? 'indeterminate' : false)
}

function toggle(node: TreeOption, checked: boolean) {
  const next = new Set(model.value)
  const affected = props.cascadeControls && cascade.value ? flattenTree([node]).map(row => row.node) : [node]
  for (const item of affected) {
    if (item.disabled) continue
    if (checked) next.add(item.value)
    else next.delete(item.value)
  }
  if (props.cascadeControls && cascade.value) {
    const index = rows.value.findIndex(row => row.node.value === node.value)
    let depth = rows.value[index]?.depth ?? 0
    for (let i = index - 1; i >= 0 && depth > 0; i--) {
      const parent = rows.value[i]
      if (parent.depth >= depth) continue
      depth = parent.depth
      if (parent.node.disabled) continue
      if (parent.node.children.some(child => next.has(child.value))) next.add(parent.node.value)
      else next.delete(parent.node.value)
    }
  }
  model.value = [...next]
}

function toggleAll() {
  const available = new Set(selectable.value)
  const retained = model.value.filter(id => !available.has(id))
  model.value = all.value ? retained : [...retained, ...selectable.value]
}
</script>
<template>
  <div class="space-y-2 rounded-lg border border-border p-3" role="group" :aria-label="label">
    <div v-if="cascadeControls" class="flex flex-wrap items-center justify-between gap-3 border-b border-border pb-2">
      <label class="flex items-center gap-2 text-sm"><Switch v-model="cascade" label="父子联动" />父子联动</label>
      <Button type="button" size="sm" variant="outline" :disabled="!selectable.length" @click="toggleAll">{{ all ? '取消全选' : '全选' }}</Button>
    </div>
    <div class="max-h-72 space-y-0.5 overflow-auto">
      <p v-if="!rows.length" class="text-sm text-muted-foreground">暂无可选项</p>
      <label v-for="{ node, depth } in rows" :key="node.value" :style="{ paddingInlineStart: `${depth * 1.1 + .25}rem` }"
        class="flex min-h-8 items-center gap-2 rounded-md pr-2 text-sm hover:bg-muted">
        <Checkbox :label="node.label" :model-value="state(node)" :disabled="node.disabled" @update:model-value="toggle(node, $event === true)" />
        <span>{{ node.label }}</span>
      </label>
    </div>
  </div>
</template>
