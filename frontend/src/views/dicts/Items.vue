<script setup lang="ts">
import { h, ref } from 'vue'
import type { ColumnDef } from '@tanstack/vue-table'
import { Plus } from '@lucide/vue'
import { z } from 'zod'
import { dictsApi } from '@/api/dicts'
import type { Schema } from '@/api/types'
import { requiredText, sortOrder, useEditor } from '@/composables/useEditor'
import { usePagedTable } from '@/composables/usePagedTable'
import { stringFilter, useTableQuery } from '@/composables/useTableQuery'
import { usePermission } from '@/composables/usePermission'
import { actions, destructive, enabledBadge, enabledFilter, fieldClass, idOf } from '@/lib/admin'
import { Button } from '@/components/ui/button'
import Input from '@/components/ui/input/Input.vue'
import Switch from '@/components/ui/switch/Switch.vue'
import FieldLabel from '@/components/shared/FieldLabel.vue'
import FilterBar from '@/components/shared/FilterBar.vue'
import FormDrawer from '@/components/shared/FormDrawer.vue'
import LoadError from '@/components/shared/LoadError.vue'
import NumberInput from '@/components/shared/NumberInput.vue'
import PagedTable from '@/components/shared/PagedTable.vue'
import Permission from '@/components/shared/Permission.vue'
import StatusBadge from '@/components/shared/StatusBadge.vue'

const props = defineProps<{ definition: Schema<'Dict'> }>()
const emit = defineEmits<{ changed: [Schema<'Dict'>] }>()
type Item = Schema<'DictItem'>
const read = 'sys:dict-item:read'
const { can } = usePermission()
const query = useTableQuery({ keyword: stringFilter, enabled: stringFilter }, 10, 'item')
const { props: table, sorting, draft, refresh, error } = usePagedTable(query, ({ enabled, ...params }, signal) =>
  dictsApi.listItems(props.definition.id, { ...params, enabled: enabledFilter(enabled) }, signal), () => can(read), () => props.definition.id)
const keyword = ref('')
const status = ref('')
draft(() => query.filters.value, filters => {
  keyword.value = filters.keyword ?? ''
  status.value = filters.enabled ?? ''
})
const tags = { '': '中性', success: '成功', warning: '警告', danger: '危险', info: '信息' }
const initial = { label: '', value: '', colorTag: '', sort: 0, enabled: true }
const schema = z.object({ label: requiredText(100), value: requiredText(128), colorTag: z.string().max(32), sort: sortOrder, enabled: z.boolean() })
const editor = useEditor(initial)
const { errors, failure } = editor
const [label] = editor.defineField('label')
const [value] = editor.defineField('value')
const [colorTag] = editor.defineField('colorTag')
const [sort] = editor.defineField('sort')
const [enabled] = editor.defineField('enabled')
const editing = ref<Item>()
const definition = ref(props.definition)
const open = ref(false)
function edit(row?: Item) {
  definition.value = props.definition
  editing.value = row
  editor.reset(row ? { label: row.label, value: row.value, colorTag: row.colorTag ?? '', sort: row.sort, enabled: row.enabled } : initial)
  open.value = true
}
function changed(dict: Schema<'Dict'>) {
  refresh()
  emit('changed', dict)
}
const save = () => editor.submit(schema, async fields => {
  const dict = definition.value
  const payload = { ...fields, colorTag: fields.colorTag || null }
  if (editing.value) await dictsApi.replaceItem(dict.id, editing.value.id, payload)
  else await dictsApi.createItem(dict.id, payload)
  changed(dict)
})
function remove(row: Item) {
  const dict = props.definition
  return destructive(`删除字典项「${row.label}」？`, '删除后该值将从字典选项中移除。', () => dictsApi.removeItem(dict.id, row.id), () => changed(dict))
}
const columns: ColumnDef<Item>[] = [
  { accessorKey: 'label', header: '标签', cell: ({ row }) => h(StatusBadge, { label: row.original.label, colorTag: row.original.colorTag }) },
  { accessorKey: 'value', header: '值', cell: ({ row }) => h('code', { class: 'text-xs' }, row.original.value) },
  { accessorKey: 'sort', header: '排序' },
  { id: 'enabled', header: '状态', cell: ({ row }) => enabledBadge(row.original.enabled) },
  actions<Item>(row => [
    { label: '编辑', permission: 'sys:dict-item:update', run: () => edit(row) },
    { label: '删除', permission: 'sys:dict-item:delete', destructive: true, run: () => remove(row) },
  ]),
]
</script>

<template>
  <section class="min-w-0 space-y-4">
    <div class="flex flex-wrap items-start justify-between gap-3">
      <div>
        <h2 class="font-semibold">{{ definition.name }} · 明细项</h2>
        <code class="text-xs text-muted-foreground">{{ definition.code }}</code>
      </div>
      <Button v-permission="'sys:dict-item:create'" type="button" size="sm" @click="edit()"><Plus /> 新增明细项</Button>
    </div>
    <Permission :require="read">
      <FilterBar :busy="table.pending" @apply="query.setFilters({ keyword: keyword.trim(), enabled: status })" @reset="query.resetFilters()">
        <Input v-model="keyword" aria-label="明细项关键字" placeholder="标签或值" />
        <select v-model="status" :class="fieldClass" aria-label="明细状态"><option value="">全部状态</option><option value="true">启用</option><option value="false">停用</option></select>
      </FilterBar>
      <LoadError :message="error" :retry="refresh" />
      <PagedTable v-bind="table" v-model:sorting="sorting" :columns="columns" :row-id="idOf" label="字典明细项" />
      <template #fallback><p class="text-sm text-muted-foreground">当前角色无字典明细读取权限。</p></template>
    </Permission>
    <Permission :require="editing ? 'sys:dict-item:update' : 'sys:dict-item:create'">
      <FormDrawer v-model:open="open" :title="editing ? '编辑明细项' : '新增明细项'" :description="definition.name" :on-submit="save">
        <LoadError :message="failure" />
        <FieldLabel label="标签" for-id="dict-item-label" :error="errors.label"><Input id="dict-item-label" v-model="label" /></FieldLabel>
        <FieldLabel label="值" for-id="dict-item-value" :error="errors.value"><Input id="dict-item-value" v-model="value" /></FieldLabel>
        <FieldLabel label="颜色标记" for-id="dict-item-color" :error="errors.colorTag">
          <select id="dict-item-color" v-model="colorTag" :class="fieldClass">
            <option v-if="!Object.hasOwn(tags, colorTag)" :value="colorTag">{{ colorTag }}</option>
            <option v-for="(name, key) in tags" :key="key" :value="key">{{ name }}</option>
          </select>
        </FieldLabel>
        <div class="rounded-lg border border-border bg-muted p-3">
          <span class="mr-3 text-xs text-muted-foreground">实时预览</span><StatusBadge :label="label || '标签'" :color-tag="colorTag" />
        </div>
        <FieldLabel label="排序" :error="errors.sort"><NumberInput v-model="sort" label="排序" :min="0" :max="4294967295" /></FieldLabel>
        <FieldLabel label="启用明细项" :error="errors.enabled"><Switch v-model="enabled" label="启用明细项" /></FieldLabel>
      </FormDrawer>
    </Permission>
  </section>
</template>
