<script setup lang="ts">
import { computed, h, ref } from 'vue'
import type { ColumnDef } from '@tanstack/vue-table'
import { BookOpen, ChevronDown, Plus } from '@lucide/vue'
import { toast } from 'vue-sonner'
import { z } from 'zod'
import { dictsApi } from '@/api/dicts'
import type { Schema } from '@/api/types'
import { code, requiredText, useEditor } from '@/composables/useEditor'
import { usePagedTable } from '@/composables/usePagedTable'
import { usePermission } from '@/composables/usePermission'
import { stringFilter, useTableQuery } from '@/composables/useTableQuery'
import { actions, destructive, enabledBadge, enabledFilter, fieldClass, idOf } from '@/lib/admin'
import { useDictStore } from '@/stores/dict'
import { Button } from '@/components/ui/button'
import Input from '@/components/ui/input/Input.vue'
import Switch from '@/components/ui/switch/Switch.vue'
import Textarea from '@/components/ui/textarea/Textarea.vue'
import FieldLabel from '@/components/shared/FieldLabel.vue'
import FilterBar from '@/components/shared/FilterBar.vue'
import FormDrawer from '@/components/shared/FormDrawer.vue'
import LoadError from '@/components/shared/LoadError.vue'
import PageHeader from '@/components/shared/PageHeader.vue'
import PagedTable from '@/components/shared/PagedTable.vue'
import Permission from '@/components/shared/Permission.vue'
import Items from './Items.vue'

defineProps<{ title: string }>()
type Dict = Schema<'Dict'>
const read = 'sys:dict:read'
const { can } = usePermission()
const store = useDictStore()
const query = useTableQuery({ keyword: stringFilter, enabled: stringFilter })
const { props: table, sorting, draft, refresh, error } = usePagedTable(query, ({ enabled, ...params }, signal) =>
  dictsApi.list({ ...params, enabled: enabledFilter(enabled) }, signal), () => can(read))
const keyword = ref('')
const status = ref('')
draft(() => query.filters.value, filters => {
  keyword.value = filters.keyword ?? ''
  status.value = filters.enabled ?? ''
})
const selectedId = ref<string>()
const selected = computed(() => table.value.data.find(row => row.id === selectedId.value) ?? table.value.data[0])
const itemQuery = useTableQuery({ keyword: stringFilter, enabled: stringFilter }, 10, 'item')
function select(row: Dict) {
  if (selected.value?.id !== row.id) void itemQuery.resetFilters()
  selectedId.value = row.id
}
function syncCache(row: Dict) {
  store.invalidate(row.code)
  if (row.enabled) {
    void store.load(row.code).catch(() => toast.error('字典已更新，缓存刷新失败'))
  }
}

const initial = { name: '', code: '', description: '', enabled: true }
const schema = z.object({ name: requiredText(100), code, description: z.string().trim().max(255), enabled: z.boolean() })
const editor = useEditor(initial)
const { errors, failure } = editor
const [name] = editor.defineField('name')
const [dictCode] = editor.defineField('code')
const [description] = editor.defineField('description')
const [enabled] = editor.defineField('enabled')
const editing = ref<Dict>()
const open = ref(false)
function edit(row?: Dict) {
  editing.value = row
  editor.reset(row ? { name: row.name, code: row.code, description: row.description ?? '', enabled: row.enabled } : initial)
  open.value = true
}
const save = () => editor.submit(schema, async values => {
  const row = editing.value
  const payload = { ...values, description: values.description || null }
  const saved = row ? await dictsApi.replace(row.id, payload) : await dictsApi.create(payload)
  if (row && row.code !== saved.code) store.invalidate(row.code)
  select(saved)
  syncCache(saved)
  refresh()
})
function remove(row: Dict) {
  return destructive(`删除字典「${row.name}」？`, '该字典及其明细项将被删除。', () => dictsApi.remove(row.id), () => {
    store.invalidate(row.code)
    if (selectedId.value === row.id) selectedId.value = undefined
    refresh()
  })
}
const columns: ColumnDef<Dict>[] = [
  { accessorKey: 'name', header: '字典名称', cell: ({ row }) => h('button', {
    type: 'button', class: 'rounded-sm text-left font-medium hover:text-accent-foreground', 'aria-pressed': selected.value?.id === row.original.id,
    onClick: (event: MouseEvent) => { event.stopPropagation(); select(row.original) },
  }, row.original.name) },
  { accessorKey: 'code', header: '编码', cell: ({ row }) => h('code', { class: 'text-xs' }, row.original.code) },
  { id: 'enabled', header: '状态', cell: ({ row }) => enabledBadge(row.original.enabled) },
  actions<Dict>(row => [
    { label: '编辑', permission: 'sys:dict:update', run: () => edit(row) },
    { label: '删除', permission: 'sys:dict:delete', destructive: true, run: () => remove(row) },
  ]),
]
</script>

<template>
  <div class="mx-auto max-w-[100rem] space-y-5">
    <PageHeader :title="title" description="统一维护字典定义与界面选项">
      <Button v-permission="'sys:dict:create'" type="button" @click="edit()"><Plus /> 新增字典</Button>
    </PageHeader>
    <Permission :require="read">
      <div class="grid items-start gap-5 xl:grid-cols-2">
        <details open class="group min-w-0 space-y-3">
          <summary class="flex w-fit items-center gap-2 text-sm font-semibold"><BookOpen class="size-4 text-muted-foreground" />字典定义<ChevronDown class="size-3.5 text-muted-foreground group-open:rotate-180" /></summary>
          <FilterBar :busy="table.pending" @apply="query.setFilters({ keyword: keyword.trim(), enabled: status })" @reset="query.resetFilters()">
            <Input v-model="keyword" aria-label="字典关键字" placeholder="字典名称或编码" />
            <select v-model="status" :class="fieldClass" aria-label="字典状态"><option value="">全部状态</option><option value="true">启用</option><option value="false">停用</option></select>
          </FilterBar>
          <LoadError :message="error" :retry="refresh" />
          <PagedTable v-bind="table" v-model:sorting="sorting" :columns="columns" :row-id="idOf" :on-row-click="select" label="字典定义" />
        </details>
        <Items v-if="selected" :key="selected.id" :definition="selected" @changed="syncCache" />
        <div v-else class="grid min-h-36 place-items-center rounded-xl border border-border bg-card text-sm text-muted-foreground">选择一个字典查看明细</div>
      </div>
      <template #fallback><p class="text-sm text-muted-foreground">当前角色无字典读取权限。</p></template>
    </Permission>
    <Permission :require="editing ? 'sys:dict:update' : 'sys:dict:create'">
      <FormDrawer v-model:open="open" :title="editing ? '编辑字典' : '新增字典'" :on-submit="save">
        <LoadError :message="failure" />
        <FieldLabel label="字典名称" for-id="dict-name" :error="errors.name"><Input id="dict-name" v-model="name" /></FieldLabel>
        <FieldLabel label="字典编码" for-id="dict-code" :error="errors.code"><Input id="dict-code" v-model="dictCode" /></FieldLabel>
        <FieldLabel label="说明" for-id="dict-description" :error="errors.description"><Textarea id="dict-description" v-model="description" /></FieldLabel>
        <FieldLabel label="启用字典" :error="errors.enabled"><Switch v-model="enabled" label="启用字典" /></FieldLabel>
      </FormDrawer>
    </Permission>
  </div>
</template>
