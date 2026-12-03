<script setup lang="ts">
import { computed, h, ref } from 'vue'
import type { ColumnDef } from '@tanstack/vue-table'
import { Plus } from '@lucide/vue'
import { z } from 'zod'
import { rolesApi } from '@/api/roles'
import { deptsApi } from '@/api/depts'
import { menusApi } from '@/api/menus'
import type { Schema } from '@/api/types'
import { useAdminData } from '@/composables/useAdminData'
import { code, requiredText, sortOrder, useEditor } from '@/composables/useEditor'
import { usePagedTable } from '@/composables/usePagedTable'
import { usePermission } from '@/composables/usePermission'
import { stringFilter, useTableQuery } from '@/composables/useTableQuery'
import { actions, destructive, fieldClass, idOf, timeColumn, treeOptions } from '@/lib/admin'
import { Button } from '@/components/ui/button'
import Input from '@/components/ui/input/Input.vue'
import Textarea from '@/components/ui/textarea/Textarea.vue'
import CheckTree from '@/components/shared/CheckTree.vue'
import FieldLabel from '@/components/shared/FieldLabel.vue'
import FilterBar from '@/components/shared/FilterBar.vue'
import FormDrawer from '@/components/shared/FormDrawer.vue'
import LoadError from '@/components/shared/LoadError.vue'
import NumberInput from '@/components/shared/NumberInput.vue'
import PageHeader from '@/components/shared/PageHeader.vue'
import PagedTable from '@/components/shared/PagedTable.vue'
import Permission from '@/components/shared/Permission.vue'
import StatusBadge from '@/components/shared/StatusBadge.vue'

defineProps<{ title: string }>()
type Role = Schema<'Role'>
const read = 'sys:role:read'
const assignPermission = 'sys:role:assign-menus'
const { can } = usePermission()
const scopeSchema = z.enum(['ALL', 'DEPT', 'CUSTOM', 'SELF'])
const scopes: Record<Schema<'DataScope'>, string> = { ALL: '全部数据', DEPT: '本部门', CUSTOM: '自定义部门', SELF: '仅本人' }
const query = useTableQuery({ keyword: stringFilter, dataScope: stringFilter })
const { props: table, sorting, draft, refresh, error } = usePagedTable(query, ({ dataScope, ...params }, signal) =>
  rolesApi.list({ ...params, dataScope: scopeSchema.safeParse(dataScope).data }, signal), () => can(read))
const keyword = ref('')
const scope = ref('')
draft(() => query.filters.value, filters => {
  keyword.value = filters.keyword ?? ''
  scope.value = filters.dataScope ?? ''
})

const initial = { code: '', name: '', level: 100, dataScope: 'SELF' as Schema<'DataScope'>, description: '', deptIds: [] as string[] }
const schema = z.object({ code, name: requiredText(100), level: sortOrder, dataScope: scopeSchema, description: z.string().trim().max(255), deptIds: z.array(z.string()) })
  .refine(fields => fields.dataScope !== 'CUSTOM' || fields.deptIds.length > 0, { path: ['deptIds'], message: '至少选择一个部门' })
const editor = useEditor(initial)
const { errors, failure } = editor
const [roleCode] = editor.defineField('code')
const [name] = editor.defineField('name')
const [level] = editor.defineField('level')
const [dataScope] = editor.defineField('dataScope')
const [description] = editor.defineField('description')
const [deptIds] = editor.defineField('deptIds')
const editing = ref<Role>()
const open = ref(false)
const departments = useAdminData(null, deptsApi.tree, () => open.value && dataScope.value === 'CUSTOM' && can('sys:dept:read'))
const deptOptions = computed(() => treeOptions(departments.data.value ?? [], row => row.name))

function edit(row?: Role) {
  editing.value = row
  editor.reset(row ? { code: row.code, name: row.name, level: row.level, dataScope: row.dataScope, description: row.description ?? '', deptIds: row.deptIds } : initial)
  open.value = true
}
const save = () => editor.submit(schema, async values => {
  const payload = { ...values, description: values.description || null, deptIds: values.dataScope === 'CUSTOM' ? values.deptIds : [] }
  if (editing.value) await rolesApi.replace(editing.value.id, payload)
  else await rolesApi.create(payload)
  refresh()
})

const assignOpen = ref(false)
const assignTarget = ref<Role>()
const menuData = useAdminData(null, menusApi.tree, () => assignOpen.value && can('sys:menu:read'))
const menuOptions = computed(() => treeOptions(menuData.data.value ?? [], node => node.permission ? `${node.title} · ${node.permission}` : node.title,
  undefined, node => !node.enabled || !!node.permission && !can(node.permission)))
const assignment = useEditor({ menuIds: [] as string[] })
const [menuIds] = assignment.defineField('menuIds')
const { errors: assignmentErrors, failure: assignmentFailure } = assignment
function assign(row: Role) {
  assignTarget.value = row
  assignment.reset({ menuIds: row.menuIds })
  assignOpen.value = true
}
const saveAssignment = () => assignment.submit(z.object({ menuIds: z.array(z.string()) }), async values => {
  if (!assignTarget.value || !menuData.data.value || menuData.pending.value || menuData.error.value) throw new Error('请先加载权限树')
  await rolesApi.assignMenus(assignTarget.value.id, values)
  refresh()
}, '权限已保存')

const columns: ColumnDef<Role>[] = [
  { accessorKey: 'name', header: '角色名称', cell: ({ row }) => h('span', { class: 'font-medium' }, row.original.name) },
  { accessorKey: 'code', header: '角色编码' },
  { accessorKey: 'level', header: '级别', cell: ({ row }) => h('span', { class: 'tabular-nums' }, row.original.level) },
  { id: 'scope', header: '数据范围', cell: ({ row }) => h(StatusBadge, {
    label: scopes[row.original.dataScope], colorTag: row.original.dataScope === 'CUSTOM' ? 'info' : undefined,
  }) },
  { accessorKey: 'description', header: '说明', enableSorting: false },
  { ...timeColumn<Role>(), enableSorting: false },
  actions<Role>(row => [
    { label: '编辑', permission: 'sys:role:update', disabled: row.code === 'SUPER_ADMIN', run: () => edit(row) },
    { label: '分配权限', permission: assignPermission, disabled: row.code === 'SUPER_ADMIN', run: () => assign(row) },
    { label: '删除', permission: 'sys:role:delete', disabled: row.code === 'SUPER_ADMIN', destructive: true,
      run: () => destructive(`删除「${row.name}」？`, '已有关联用户时，服务端会拒绝删除。', () => rolesApi.remove(row.id), refresh) },
  ]),
]
</script>

<template>
  <div class="mx-auto max-w-7xl space-y-5">
    <PageHeader :title="title" description="配置角色级别、数据范围与菜单权限">
      <Button v-permission="'sys:role:create'" type="button" @click="edit()"><Plus /> 新增角色</Button>
    </PageHeader>
    <Permission :require="read">
      <FilterBar :busy="table.pending" @apply="query.setFilters({ keyword: keyword.trim(), dataScope: scope })" @reset="query.resetFilters()">
        <Input v-model="keyword" aria-label="角色关键字" placeholder="角色名称或编码" />
        <select v-model="scope" :class="fieldClass" aria-label="数据范围"><option value="">全部数据范围</option><option v-for="(label, key) in scopes" :key="key" :value="key">{{ label }}</option></select>
      </FilterBar>
      <LoadError :message="error" :retry="refresh" />
      <PagedTable v-bind="table" v-model:sorting="sorting" :columns="columns" :row-id="idOf" label="角色列表" />
      <template #fallback><p class="text-sm text-muted-foreground">当前角色无角色读取权限。</p></template>
    </Permission>
    <Permission :require="editing ? 'sys:role:update' : 'sys:role:create'">
      <FormDrawer v-model:open="open" :title="editing ? '编辑角色' : '新增角色'" :on-submit="save">
        <LoadError :message="failure" />
        <FieldLabel label="角色名称" for-id="role-name" :error="errors.name"><Input id="role-name" v-model="name" /></FieldLabel>
        <FieldLabel label="角色编码" for-id="role-code" :error="errors.code"><Input id="role-code" v-model="roleCode" /></FieldLabel>
        <FieldLabel label="级别" :error="errors.level"><NumberInput v-model="level" label="级别" :min="0" :max="4294967295" /></FieldLabel>
        <FieldLabel label="数据范围" for-id="role-scope" :error="errors.dataScope">
          <select id="role-scope" v-model="dataScope" :class="fieldClass"><option v-for="(label, key) in scopes" :key="key" :value="key">{{ label }}</option></select>
        </FieldLabel>
        <FieldLabel v-if="dataScope === 'CUSTOM'" label="自定义部门" :error="errors.deptIds">
          <LoadError :message="departments.error.value" :retry="departments.refresh" />
          <Permission require="sys:dept:read">
            <CheckTree v-model="deptIds" :nodes="deptOptions" label="自定义部门" />
            <template #fallback><p class="text-sm text-muted-foreground">加载部门选项需要部门读取权限。</p></template>
          </Permission>
        </FieldLabel>
        <FieldLabel label="说明" for-id="role-description" :error="errors.description"><Textarea id="role-description" v-model="description" /></FieldLabel>
      </FormDrawer>
    </Permission>
    <Permission :require="assignPermission">
      <FormDrawer v-model:open="assignOpen" title="分配菜单与按钮权限" :description="assignTarget?.name" :on-submit="saveAssignment">
        <LoadError :message="assignmentFailure || menuData.error.value || assignmentErrors.menuIds || ''" :retry="menuData.error.value ? menuData.refresh : undefined" />
        <Permission require="sys:menu:read">
          <p v-if="menuData.pending.value" role="status" class="text-sm text-muted-foreground">正在加载权限树…</p>
          <CheckTree v-else v-model="menuIds" :nodes="menuOptions" label="菜单与按钮权限" cascade-controls />
          <template #fallback><p class="text-sm text-muted-foreground">加载权限树需要菜单读取权限。</p></template>
        </Permission>
        <template #actions="{ pending, close }">
          <Button type="button" variant="outline" :disabled="pending" @click="close">取消</Button>
          <Button type="submit" :disabled="pending || menuData.pending.value || !!menuData.error.value || !menuData.data.value || !can('sys:menu:read')">保存权限</Button>
        </template>
      </FormDrawer>
    </Permission>
  </div>
</template>
