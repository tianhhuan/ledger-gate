<script setup lang="ts">
import { computed, h, ref, watch } from 'vue'
import type { ColumnDef } from '@tanstack/vue-table'
import { Building2, Plus, Trash2 } from '@lucide/vue'
import { z } from 'zod'
import { deptsApi } from '@/api/depts'
import { rolesApi } from '@/api/roles'
import { usersApi } from '@/api/users'
import type { Schema } from '@/api/types'
import { useAuthStore } from '@/stores/auth'
import { collectPages, paginate, useAdminData } from '@/composables/useAdminData'
import { contactFields, password, requiredText, useEditor } from '@/composables/useEditor'
import { usePagedTable } from '@/composables/usePagedTable'
import { usePermission } from '@/composables/usePermission'
import { stringFilter, useTableQuery } from '@/composables/useTableQuery'
import { actions, dateBoundary, destructive, enabledBadge, enabledFilter, fieldClass, filterTree, flattenTree, idOf, runAction, timeColumn, treeOptions } from '@/lib/admin'
import { Button } from '@/components/ui/button'
import Checkbox from '@/components/ui/checkbox/Checkbox.vue'
import Input from '@/components/ui/input/Input.vue'
import Switch from '@/components/ui/switch/Switch.vue'
import DateRangePicker from '@/components/shared/DateRangePicker.vue'
import FieldLabel from '@/components/shared/FieldLabel.vue'
import FilterBar from '@/components/shared/FilterBar.vue'
import FormDrawer from '@/components/shared/FormDrawer.vue'
import LoadError from '@/components/shared/LoadError.vue'
import PageHeader from '@/components/shared/PageHeader.vue'
import PagedTable from '@/components/shared/PagedTable.vue'
import Permission from '@/components/shared/Permission.vue'
import TreeSelect from '@/components/shared/TreeSelect.vue'
import { confirm } from '@/components/shared/confirm'

defineProps<{ title: string }>()
type User = Schema<'User'>
const auth = useAuthStore()
const { can } = usePermission()
const read = 'sys:user:read'
const query = useTableQuery({ keyword: stringFilter, enabled: stringFilter, deptId: stringFilter, from: stringFilter, to: stringFilter })
const { props: table, sorting, error, refresh, draft } = usePagedTable(query, async ({ enabled, from, to, ...params }, signal) => {
  const filters = { ...params, enabled: enabledFilter(enabled) }
  const start = dateBoundary(from)
  const end = dateBoundary(to, true)
  if (!start && !end) return usersApi.list(filters, signal)
  const users = await collectPages(page => usersApi.list({ ...filters, page, pageSize: 100 }, signal))
  return paginate(users.filter(user => (!start || user.createdAt >= start) && (!end || user.createdAt < end)), params.page, params.pageSize)
}, () => can(read))
const depts = useAdminData(null, deptsApi.tree, () => can('sys:dept:read'))
const roles = useAdminData(null, rolesApi.options, () => can('sys:role:read'))
const deptSearch = ref('')
const deptRows = computed(() => flattenTree(filterTree(depts.data.value ?? [], node => node.name.toLowerCase().includes(deptSearch.value.trim().toLowerCase()))))
const deptNames = computed(() => new Map(flattenTree(depts.data.value ?? []).map(({ node }) => [node.id, node.name])))
const deptOptions = computed(() => treeOptions(depts.data.value ?? [], node => node.name))
const roleOptions = computed(() => roles.data.value ?? [])
const keyword = ref('')
const status = ref('')
const range = ref<{ from?: string; to?: string }>({})
draft(() => query.filters.value, value => {
  keyword.value = value.keyword ?? ''
  status.value = value.enabled ?? ''
  range.value = { from: value.from, to: value.to }
})
const selection = ref<Record<string, boolean>>({})
watch(query.params, () => { selection.value = {} })
const ownId = computed(() => auth.user?.profile.id)
const removable = (row: User) => row.id !== ownId.value && !row.isSuperAdmin
const selected = computed(() => table.value.data.filter(row => selection.value[row.id] && removable(row)).map(row => row.id))

const initial = {
  username: '', password: '', nickname: '', email: '', phone: '', gender: 'UNKNOWN' as Schema<'Gender'>,
  deptId: null as string | null, roleIds: [] as string[], enabled: true,
}
const base = z.object({ ...contactFields, deptId: z.string().nullable(), roleIds: z.array(z.string()) })
const createSchema = base.extend({ username: requiredText(64), password, enabled: z.boolean() })
const editor = useEditor(initial)
const [username] = editor.defineField('username')
const [initialPassword] = editor.defineField('password')
const [nickname] = editor.defineField('nickname')
const [email] = editor.defineField('email')
const [phone] = editor.defineField('phone')
const [gender] = editor.defineField('gender')
const [deptId] = editor.defineField('deptId')
const [roleIds] = editor.defineField('roleIds')
const [enabled] = editor.defineField('enabled')
const { errors, failure } = editor
const editing = ref<User>()
const open = ref(false)
function edit(row?: User) {
  editing.value = row
  editor.reset(row ? {
    username: row.username, password: '', nickname: row.nickname, email: row.email ?? '', phone: row.phone ?? '',
    gender: row.gender, deptId: row.deptId, roleIds: row.roleIds, enabled: row.enabled,
  } : { ...initial, deptId: query.filters.value.deptId ?? null })
  open.value = true
}
const save = () => {
  const row = editing.value
  if (row) return editor.submit(base, async values => {
    await usersApi.replace(row.id, { ...values, email: values.email || null, phone: values.phone || null })
    if (row.id === ownId.value) await auth.me()
    refresh()
  })
  return editor.submit(createSchema, async values => {
    await usersApi.create({ ...values, email: values.email || null, phone: values.phone || null })
    refresh()
  })
}

const resetTarget = ref<User>()
const resetOpen = ref(false)
const resetEditor = useEditor({ newPassword: '' })
const [newPassword] = resetEditor.defineField('newPassword')
const { errors: resetErrors, failure: resetFailure } = resetEditor
function resetPassword(row: User) {
  resetTarget.value = row
  resetEditor.reset()
  resetOpen.value = true
}
const savePassword = () => resetEditor.submit(z.object({ newPassword: password }), async values => {
  const target = resetTarget.value
  if (!target) throw new Error('请选择用户')
  await usersApi.resetPassword(target.id, values)
  refresh()
}, '密码已重置', () => confirm({ title: `重置「${resetTarget.value?.username}」的密码？`, description: '该用户的现有会话将失效。', confirmLabel: '确认重置', destructive: true }))

const switching = ref(new Set<string>())
async function toggle(row: User, next: boolean) {
  if (row.id === ownId.value || row.isSuperAdmin || switching.value.has(row.id)) return
  switching.value.add(row.id)
  try {
    if (!next && !await confirm({ title: `停用「${row.username}」？`, description: '该用户将无法登录。', confirmLabel: '确认停用', destructive: true })) return
    await runAction(() => usersApi.status(row.id, { enabled: next }), refresh)
  } finally {
    switching.value.delete(row.id)
  }
}

async function batchRemove() {
  const ids = selected.value
  if (!ids.length) return
  await destructive(`删除所选 ${ids.length} 个用户？`, '所选用户将被永久删除。', () => usersApi.batchRemove({ ids }), () => {
    selection.value = {}
    refresh()
  })
}

const columns: ColumnDef<User>[] = [
  { accessorKey: 'username', header: '用户名', cell: ({ row }) => h('span', { class: 'font-medium' }, row.original.username) },
  { accessorKey: 'nickname', header: '昵称' },
  { id: 'department', header: '部门', cell: ({ row }) => deptNames.value.get(row.original.deptId ?? '') ?? '—' },
  { id: 'contact', header: '联系方式', cell: ({ row }) => h('div', { class: 'tabular-nums text-muted-foreground' }, [
    h('div', row.original.email ?? '—'), row.original.phone ? h('div', { class: 'text-xs' }, row.original.phone) : null,
  ]) },
  { id: 'enabled', header: '状态', cell: ({ row }) => h('div', { class: 'flex items-center gap-2' }, [
    enabledBadge(row.original.enabled),
    h(Permission, { require: 'sys:user:status' }, { default: () => h(Switch, {
      label: `${row.original.username}启用状态`, modelValue: row.original.enabled,
      disabled: row.original.id === ownId.value || row.original.isSuperAdmin || switching.value.has(row.original.id),
      'onUpdate:modelValue': (value: boolean) => { void toggle(row.original, value) },
    }) }),
  ]) },
  timeColumn(),
  actions<User>(row => [
    { label: '编辑', permission: 'sys:user:update', run: () => edit(row) },
    { label: '重置密码', permission: 'sys:user:reset-password', disabled: row.id === ownId.value || row.isSuperAdmin, run: () => resetPassword(row) },
    { label: '删除', permission: 'sys:user:delete', disabled: row.id === ownId.value || row.isSuperAdmin, destructive: true,
      run: () => destructive(`删除「${row.username}」？`, '该用户将被永久删除。', () => usersApi.remove(row.id), refresh) },
  ]),
]
</script>

<template>
  <div class="mx-auto max-w-[100rem] space-y-5">
    <PageHeader :title="title" description="按组织查看用户、角色和账号状态">
      <Button v-permission="'sys:user:create'" type="button" @click="edit()"><Plus /> 新增用户</Button>
    </PageHeader>
    <Permission :require="read">
      <div class="grid items-start gap-4 xl:grid-cols-[14rem_minmax(0,1fr)]">
        <Permission require="sys:dept:read">
          <aside class="min-w-0 rounded-xl border border-border bg-card p-4 shadow-panel">
            <h2 class="mb-3 flex items-center gap-2 text-sm font-semibold"><Building2 class="size-4 text-muted-foreground" />组织部门</h2>
            <Input v-model="deptSearch" class="w-full" placeholder="搜索部门" aria-label="搜索部门" />
            <LoadError :message="depts.error.value" :retry="depts.refresh" />
            <ul class="mt-3 max-h-72 space-y-1 overflow-auto xl:max-h-[32rem]">
              <li><button type="button" class="w-full rounded-md px-2 py-2 text-left text-sm hover:bg-accent"
                :aria-pressed="!query.filters.value.deptId" :class="{ 'bg-accent text-accent-foreground': !query.filters.value.deptId }"
                @click="query.setFilters({ deptId: undefined })">全部部门</button></li>
              <li v-for="{ node, depth } in deptRows" :key="node.id">
                <button type="button" class="w-full truncate rounded-md py-2 pr-2 text-left text-sm hover:bg-accent"
                  :style="{ paddingInlineStart: `${depth + .5}rem` }" :aria-pressed="query.filters.value.deptId === node.id"
                  :class="{ 'bg-accent text-accent-foreground': query.filters.value.deptId === node.id }"
                  @click="query.setFilters({ deptId: node.id })">{{ node.name }}</button>
              </li>
            </ul>
          </aside>
        </Permission>
        <section class="min-w-0 space-y-4" :class="{ 'xl:col-span-2': !can('sys:dept:read') }">
          <FilterBar :busy="table.pending" @apply="query.setFilters({ keyword: keyword.trim(), enabled: status, from: range.from, to: range.to })" @reset="query.resetFilters()">
            <Input v-model="keyword" aria-label="用户关键字" placeholder="用户名、昵称、邮箱或手机" />
            <select v-model="status" :class="fieldClass" aria-label="启用状态"><option value="">全部状态</option><option value="true">启用</option><option value="false">停用</option></select>
            <template #more><span class="self-center text-sm text-muted-foreground">创建日期</span><DateRangePicker v-model="range" /></template>
          </FilterBar>
          <LoadError :message="error" :retry="refresh" />
          <PagedTable v-bind="table" v-model:sorting="sorting" v-model:selection="selection" :columns="columns" :row-id="idOf" :selectable="can('sys:user:delete')" :can-select="removable" label="用户列表">
            <template v-if="can('sys:user:delete')" #toolbar>
              <Button v-permission="'sys:user:delete'" type="button" variant="outline" size="sm" :disabled="!selected.length" @click="batchRemove">
                <Trash2 /> 批量删除<span v-if="selected.length">（{{ selected.length }}）</span>
              </Button>
            </template>
          </PagedTable>
        </section>
      </div>
      <template #fallback><p class="text-sm text-muted-foreground">当前角色无用户读取权限。</p></template>
    </Permission>
    <Permission :require="editing ? 'sys:user:update' : 'sys:user:create'">
      <FormDrawer v-model:open="open" :title="editing ? '编辑用户' : '新增用户'" :on-submit="save">
        <LoadError :message="failure" />
        <FieldLabel label="用户名" for-id="user-name" :error="errors.username"><Input id="user-name" v-model="username" autocomplete="off" :disabled="!!editing" /></FieldLabel>
        <FieldLabel v-if="!editing" label="初始密码" for-id="user-initial-password" :error="errors.password">
          <Input id="user-initial-password" v-model="initialPassword" type="password" autocomplete="new-password" />
        </FieldLabel>
        <FieldLabel label="昵称" for-id="user-nick" :error="errors.nickname"><Input id="user-nick" v-model="nickname" /></FieldLabel>
        <FieldLabel label="邮箱" for-id="user-email" :error="errors.email"><Input id="user-email" v-model="email" inputmode="email" /></FieldLabel>
        <FieldLabel label="手机号" for-id="user-phone" :error="errors.phone"><Input id="user-phone" v-model="phone" type="tel" /></FieldLabel>
        <FieldLabel label="性别" for-id="user-gender" :error="errors.gender">
          <select id="user-gender" v-model="gender" :class="fieldClass"><option value="UNKNOWN">未设置</option><option value="MALE">男</option><option value="FEMALE">女</option></select>
        </FieldLabel>
        <FieldLabel label="所属部门" :error="errors.deptId">
          <TreeSelect v-model="deptId" :options="deptOptions" label="所属部门" placeholder="未分配" :clearable="can('sys:dept:read')" :disabled="!can('sys:dept:read')" />
        </FieldLabel>
        <FieldLabel label="角色" :error="errors.roleIds">
          <div class="max-h-44 space-y-1 overflow-auto rounded-lg border border-border p-2">
            <p v-if="!roleOptions.length" class="px-2 text-sm text-muted-foreground">暂无可分配角色</p>
            <label v-for="role in roleOptions" :key="role.id" class="flex items-center gap-2 rounded-md px-2 py-1.5 text-sm hover:bg-muted">
              <Checkbox :label="role.name" :model-value="roleIds.includes(role.id)"
                @update:model-value="roleIds = $event === true ? [...roleIds, role.id] : roleIds.filter(id => id !== role.id)" />{{ role.name }}
            </label>
          </div>
        </FieldLabel>
        <FieldLabel v-if="!editing" label="启用账号" :error="errors.enabled"><Switch v-model="enabled" label="启用账号" /></FieldLabel>
      </FormDrawer>
    </Permission>
    <Permission require="sys:user:reset-password">
      <FormDrawer v-model:open="resetOpen" title="重置密码" :description="resetTarget?.username" :on-submit="savePassword" submit-label="继续">
        <LoadError :message="resetFailure" />
        <FieldLabel label="新密码" for-id="reset-password" :error="resetErrors.newPassword">
          <Input id="reset-password" v-model="newPassword" type="password" autocomplete="new-password" />
        </FieldLabel>
      </FormDrawer>
    </Permission>
  </div>
</template>
