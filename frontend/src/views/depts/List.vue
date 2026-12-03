<script setup lang="ts">
import { computed, h, ref, watch } from 'vue'
import type { ColumnDef, ExpandedState } from '@tanstack/vue-table'
import { Plus } from '@lucide/vue'
import { ApiError } from '@/api/http'
import { deptsApi } from '@/api/depts'
import type { Schema } from '@/api/types'
import { z } from 'zod'
import { useAdminData } from '@/composables/useAdminData'
import { requiredText, sortOrder, useEditor } from '@/composables/useEditor'
import { stringFilter, useTableQuery } from '@/composables/useTableQuery'
import { usePermission } from '@/composables/usePermission'
import { actions, childrenOf, destructive, enabledBadge, enabledFilter, fieldClass, filterTree, idOf, runAction, timeColumn, treeOptions } from '@/lib/admin'
import { Button } from '@/components/ui/button'
import Input from '@/components/ui/input/Input.vue'
import Switch from '@/components/ui/switch/Switch.vue'
import DataTable from '@/components/shared/DataTable.vue'
import FilterBar from '@/components/shared/FilterBar.vue'
import FormDrawer from '@/components/shared/FormDrawer.vue'
import FieldLabel from '@/components/shared/FieldLabel.vue'
import LoadError from '@/components/shared/LoadError.vue'
import NumberInput from '@/components/shared/NumberInput.vue'
import PageHeader from '@/components/shared/PageHeader.vue'
import Permission from '@/components/shared/Permission.vue'
import TreeSelect from '@/components/shared/TreeSelect.vue'
import { confirm } from '@/components/shared/confirm'

defineProps<{ title: string }>()
type Dept = Schema<'DeptTreeNode'>
const read = 'sys:dept:read'
const { can } = usePermission()
const query = useTableQuery({ keyword: stringFilter, enabled: stringFilter })
const { data, error, pending, refresh } = useAdminData(query.refreshKey, deptsApi.tree, () => can(read))
const keyword = ref('')
const status = ref('')
const expanded = ref<ExpandedState>(true)
watch(query.filters, filters => {
  keyword.value = filters.keyword ?? ''
  status.value = filters.enabled ?? ''
}, { immediate: true })
const rows = computed(() => {
  const term = query.filters.value.keyword?.toLowerCase()
  const enabled = enabledFilter(query.filters.value.enabled)
  return filterTree(data.value ?? [], item => (!term || item.name.toLowerCase().includes(term)) && (enabled === undefined || item.enabled === enabled))
})

const initial = { name: '', parentId: null as string | null, sort: 0, enabled: true }
const schema = z.object({ name: requiredText(100), parentId: z.string().nullable(), sort: sortOrder, enabled: z.boolean() })
const { defineField, errors, reset, submit, failure } = useEditor(initial)
const [name] = defineField('name')
const [parentId] = defineField('parentId')
const [sort] = defineField('sort')
const [enabled] = defineField('enabled')
const open = ref(false)
const editing = ref<Dept>()
const parents = computed(() => treeOptions(data.value ?? [], node => node.name, editing.value?.id))
function edit(row?: Dept, parent: string | null = null) {
  editing.value = row
  reset(row ? { name: row.name, parentId: row.parentId, sort: row.sort, enabled: row.enabled } : { ...initial, parentId: parent })
  open.value = true
}
const save = () => submit(schema, async values => {
  if (editing.value) await deptsApi.replace(editing.value.id, values)
  else await deptsApi.create(values)
  refresh()
})

const switching = ref(new Set<string>())
async function toggle(row: Dept, next: boolean) {
  if (switching.value.has(row.id)) return
  switching.value.add(row.id)
  try {
    if (!next && !await confirm({ title: `停用「${row.name}」？`, confirmLabel: '确认停用' })) return
    await runAction(() => deptsApi.update(row.id, { enabled: next }), refresh)
  } finally {
    switching.value.delete(row.id)
  }
}

function remove(row: Dept) {
  return destructive(`删除「${row.name}」？`, '存在子部门或关联用户时，服务端会拒绝删除。', async () => {
    try {
      await deptsApi.remove(row.id)
    } catch (error) {
      if (error instanceof ApiError && error.status === 409) {
        throw new Error('部门存在子部门、关联用户或并发变更，无法删除。', { cause: error })
      }
      throw error
    }
  }, refresh)
}

const columns: ColumnDef<Dept>[] = [
  { accessorKey: 'name', header: '部门名称', cell: ({ row }) => h('span', { class: 'font-medium' }, row.original.name) },
  { accessorKey: 'sort', header: '排序' },
  { id: 'enabled', header: '状态', cell: ({ row }) => h('div', { class: 'flex items-center gap-2' }, [
    enabledBadge(row.original.enabled),
    h(Permission, { require: 'sys:dept:update' }, { default: () => h(Switch, {
      label: `${row.original.name}启用状态`, modelValue: row.original.enabled, disabled: switching.value.has(row.original.id),
      'onUpdate:modelValue': (value: boolean) => { void toggle(row.original, value) },
    }) }),
  ]) },
  timeColumn(),
  actions<Dept>(row => [
    { label: '编辑', permission: 'sys:dept:update', run: () => edit(row) },
    { label: '新增同级', permission: 'sys:dept:create', run: () => edit(undefined, row.parentId) },
    { label: '新增下级', permission: 'sys:dept:create', run: () => edit(undefined, row.id) },
    { label: '删除', permission: 'sys:dept:delete', destructive: true, run: () => remove(row) },
  ]),
]
</script>

<template>
  <div class="mx-auto max-w-7xl space-y-5">
    <PageHeader :title="title" description="维护组织层级与部门状态">
      <Button v-permission="'sys:dept:create'" type="button" @click="edit()"><Plus /> 新增根部门</Button>
    </PageHeader>
    <Permission :require="read">
      <FilterBar :busy="pending" @apply="query.setFilters({ keyword: keyword.trim(), enabled: status })" @reset="query.resetFilters()">
        <Input v-model="keyword" aria-label="部门名称" placeholder="搜索部门" />
        <select v-model="status" :class="fieldClass" aria-label="启用状态"><option value="">全部状态</option><option value="true">启用</option><option value="false">停用</option></select>
      </FilterBar>
      <LoadError :message="error" :retry="refresh" />
      <DataTable v-model:expanded="expanded" :data="rows" :columns="columns" :get-row-id="idOf" :get-sub-rows="childrenOf<Dept>" :loading="pending" label="部门树">
        <template #toolbar>
          <Button type="button" variant="outline" size="sm" @click="expanded = true">展开全部</Button>
          <Button type="button" variant="outline" size="sm" @click="expanded = {}">折叠全部</Button>
        </template>
      </DataTable>
      <template #fallback><p class="text-sm text-muted-foreground">当前角色无部门读取权限。</p></template>
    </Permission>
    <Permission :require="editing ? 'sys:dept:update' : 'sys:dept:create'">
      <FormDrawer v-model:open="open" :title="editing ? '编辑部门' : '新增部门'" :on-submit="save">
        <LoadError :message="failure" />
        <FieldLabel label="部门名称" for-id="dept-name" :error="errors.name"><Input id="dept-name" v-model="name" /></FieldLabel>
        <FieldLabel label="上级部门" :error="errors.parentId"><TreeSelect v-model="parentId" :options="parents" label="上级部门" placeholder="根部门" clearable /></FieldLabel>
        <FieldLabel label="排序" :error="errors.sort"><NumberInput v-model="sort" label="排序" :min="0" :max="4294967295" /></FieldLabel>
        <FieldLabel label="启用部门" :error="errors.enabled"><Switch v-model="enabled" label="启用部门" /></FieldLabel>
      </FormDrawer>
    </Permission>
  </div>
</template>
