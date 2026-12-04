<script setup lang="ts">
import { computed, h, ref, watch } from 'vue'
import type { ColumnDef, ExpandedState } from '@tanstack/vue-table'
import { Plus } from '@lucide/vue'
import { z } from 'zod'
import { menusApi } from '@/api/menus'
import type { Body, Schema } from '@/api/types'
import { useAdminData } from '@/composables/useAdminData'
import { requiredText, sortOrder, useEditor } from '@/composables/useEditor'
import { usePermission } from '@/composables/usePermission'
import { stringFilter, useTableQuery } from '@/composables/useTableQuery'
import { actions, childrenOf, destructive, enabledBadge, fieldClass, filterTree, flattenTree, idOf, treeOptions } from '@/lib/admin'
import { navIcon, navIcons } from '@/lib/navIcons'
import { viewRegistry } from '@/router/viewRegistry'
import { Button } from '@/components/ui/button'
import Input from '@/components/ui/input/Input.vue'
import Switch from '@/components/ui/switch/Switch.vue'
import DataTable from '@/components/shared/DataTable.vue'
import FieldLabel from '@/components/shared/FieldLabel.vue'
import FilterBar from '@/components/shared/FilterBar.vue'
import FormDrawer from '@/components/shared/FormDrawer.vue'
import LoadError from '@/components/shared/LoadError.vue'
import NumberInput from '@/components/shared/NumberInput.vue'
import PageHeader from '@/components/shared/PageHeader.vue'
import Permission from '@/components/shared/Permission.vue'
import StatusBadge from '@/components/shared/StatusBadge.vue'
import TreeSelect from '@/components/shared/TreeSelect.vue'

defineProps<{ title: string }>()
type Menu = Schema<'MenuTreeNode'>
const read = 'sys:menu:read'
const { can } = usePermission()
const types: Record<Schema<'MenuType'>, string> = { DIR: '目录', PAGE: '页面', BUTTON: '按钮' }
const query = useTableQuery({ keyword: stringFilter, type: stringFilter })
const { data, pending, error, refresh } = useAdminData(query.refreshKey, menusApi.tree, () => can(read))
const keyword = ref('')
const kind = ref('')
const expanded = ref<ExpandedState>(true)
watch(query.filters, filters => {
  keyword.value = filters.keyword ?? ''
  kind.value = filters.type ?? ''
}, { immediate: true })
const rows = computed(() => {
  const filters = query.filters.value
  const term = filters.keyword?.toLowerCase()
  return filterTree(data.value ?? [], row => (!filters.type || row.type === filters.type) &&
    (!term || [row.title, row.path, row.permission, row.routeName].some(value => value?.toLowerCase().includes(term))))
})
const keys = Object.keys(viewRegistry).sort()
const initial = {
  title: '', type: 'DIR' as Schema<'MenuType'>, parentId: null as string | null,
  routeName: '', path: '', componentKey: '', icon: '', permission: '', sort: 0, visible: true, enabled: true, keepAlive: false,
}
const schema = z.object({
  title: requiredText(100), type: z.enum(['DIR', 'PAGE', 'BUTTON']), parentId: z.string().nullable(),
  routeName: z.string().trim().max(100), path: z.string().trim().max(255), componentKey: z.string().max(160),
  icon: z.string().max(64), permission: z.string().trim().max(128), sort: sortOrder,
  visible: z.boolean(), enabled: z.boolean(), keepAlive: z.boolean(),
}).superRefine((fields, context) => {
  const invalid = (key: keyof typeof fields, message: string) => context.addIssue({ code: 'custom', path: [key], message })
  if (fields.type === 'BUTTON') {
    if (!fields.parentId) invalid('parentId', '按钮必须属于一个页面')
    if (!/^[a-z][a-z0-9-]*:[a-z][a-z0-9-]*:[a-z][a-z0-9-]*$/.test(fields.permission)) invalid('permission', '使用三段式权限格式（module:resource:action），例如 sys:user:read')
    return
  }
  if (!/^[A-Za-z][A-Za-z0-9_-]*$/.test(fields.routeName)) invalid('routeName', '以字母开头，仅使用字母、数字、下划线或短横线')
  if (!/^\/(?:[A-Za-z0-9_.-]+\/)*[A-Za-z0-9_.-]+$/.test(fields.path)) invalid('path', '请输入有效路由路径，例如 /system/users')
  if (fields.type === 'PAGE' && !keys.includes(fields.componentKey)) invalid('componentKey', '请选择已注册的页面组件')
})
const editor = useEditor(initial)
const { errors, failure } = editor
const [menuTitle] = editor.defineField('title')
const [type] = editor.defineField('type')
const [parentId] = editor.defineField('parentId')
const [routeName] = editor.defineField('routeName')
const [path] = editor.defineField('path')
const [componentKey] = editor.defineField('componentKey')
const [icon] = editor.defineField('icon')
const [permission] = editor.defineField('permission')
const [sort] = editor.defineField('sort')
const [visible] = editor.defineField('visible')
const [enabled] = editor.defineField('enabled')
const [keepAlive] = editor.defineField('keepAlive')
const open = ref(false)
const editing = ref<Menu>()
const parents = computed(() => treeOptions(data.value ?? [], node => node.title, editing.value?.id,
  node => type.value === 'BUTTON' ? node.type !== 'PAGE' : node.type !== 'DIR'))
function edit(row?: Menu, parent?: Menu) {
  editing.value = row
  editor.reset(row ? {
    title: row.title, type: row.type, parentId: row.parentId, routeName: row.routeName ?? '', path: row.path ?? '',
    componentKey: row.componentKey ?? '', icon: row.icon ?? '', permission: row.permission ?? '', sort: row.sort,
    visible: row.visible, enabled: row.enabled, keepAlive: row.keepAlive,
  } : { ...initial, parentId: parent?.id ?? null, type: parent?.type === 'PAGE' ? 'BUTTON' : 'DIR' })
  open.value = true
}
function changeType() {
  if (parentId.value && !flattenTree(parents.value).some(({ node }) => node.value === parentId.value && !node.disabled)) parentId.value = null
}
const save = () => editor.submit(schema, async fields => {
  const button = fields.type === 'BUTTON'
  const payload = {
    parentId: fields.parentId, title: fields.title, sort: fields.sort, enabled: fields.enabled,
    icon: button ? null : fields.icon || null, keepAlive: fields.type === 'PAGE' && fields.keepAlive,
    visible: !button && fields.visible,
    ...(fields.type === 'BUTTON'
      ? { type: fields.type, permission: fields.permission, routeName: null, path: null, componentKey: null }
      : fields.type === 'PAGE'
        ? { type: fields.type, permission: null, routeName: fields.routeName, path: fields.path, componentKey: fields.componentKey }
        : { type: fields.type, permission: null, routeName: fields.routeName, path: fields.path, componentKey: null }),
  } satisfies Body<'replaceMenu'>
  if (editing.value) await menusApi.replace(editing.value.id, payload)
  else await menusApi.create(payload)
  refresh()
})
const columns: ColumnDef<Menu>[] = [
  { accessorKey: 'title', header: '标题', cell: ({ row }) => h('span', { class: 'inline-flex items-center gap-2 font-medium' }, [
    row.original.icon ? h(navIcon(row.original.icon), { class: 'size-4 text-muted-foreground' }) : null, row.original.title,
  ]) },
  { id: 'type', header: '类型', cell: ({ row }) => h(StatusBadge, { label: types[row.original.type], colorTag: row.original.type === 'PAGE' ? 'info' : row.original.type === 'BUTTON' ? 'warning' : undefined }) },
  { id: 'moduleKey', header: '模组', cell: ({ row }) => h(StatusBadge, { label: row.original.moduleKey ?? '—' }) },
  { id: 'target', header: '路径 / 权限码', cell: ({ row }) => h('code', { class: 'text-xs' }, row.original.path ?? row.original.permission ?? '—') },
  { accessorKey: 'sort', header: '排序' },
  { id: 'state', header: '状态', cell: ({ row }) => enabledBadge(row.original.enabled) },
  actions<Menu>(row => [
    { label: '编辑', permission: 'sys:menu:update', run: () => edit(row) },
    ...(row.type !== 'BUTTON' ? [{ label: '新增下级', permission: 'sys:menu:create', run: () => edit(undefined, row) }] : []),
    { label: '删除', permission: 'sys:menu:delete', destructive: true,
      run: () => destructive(`删除「${row.title}」？`, '已配置的导航及角色授权可能受此变更影响。', () => menusApi.remove(row.id), refresh) },
  ]),
]
</script>

<template>
  <div class="mx-auto max-w-7xl space-y-5">
    <PageHeader :title="title" description="管理导航目录、页面路由与按钮权限">
      <Button v-permission="'sys:menu:create'" type="button" @click="edit()"><Plus /> 新增菜单</Button>
    </PageHeader>
    <Permission :require="read">
      <FilterBar :busy="pending" @apply="query.setFilters({ keyword: keyword.trim(), type: kind })" @reset="query.resetFilters()">
        <Input v-model="keyword" aria-label="菜单关键字" placeholder="菜单名称、路径或权限码" />
        <select v-model="kind" :class="fieldClass" aria-label="菜单类型"><option value="">全部类型</option><option v-for="(label, key) in types" :key="key" :value="key">{{ label }}</option></select>
      </FilterBar>
      <LoadError :message="error" :retry="refresh" />
      <DataTable v-model:expanded="expanded" :data="rows" :columns="columns" :get-row-id="idOf" :get-sub-rows="childrenOf<Menu>" :loading="pending" label="菜单树">
        <template #toolbar>
          <Button type="button" variant="outline" size="sm" @click="expanded = true">展开全部</Button>
          <Button type="button" variant="outline" size="sm" @click="expanded = {}">折叠全部</Button>
        </template>
      </DataTable>
      <template #fallback><p class="text-sm text-muted-foreground">当前角色无菜单读取权限。</p></template>
    </Permission>
    <Permission :require="editing ? 'sys:menu:update' : 'sys:menu:create'">
      <FormDrawer v-model:open="open" :title="editing ? '编辑菜单' : '新增菜单'" :on-submit="save">
        <LoadError :message="failure" />
        <FieldLabel label="模组"><StatusBadge :label="editing ? editing.moduleKey ?? '—' : 'core'" /></FieldLabel>
        <FieldLabel label="标题" for-id="menu-title" :error="errors.title"><Input id="menu-title" v-model="menuTitle" /></FieldLabel>
        <FieldLabel label="类型" for-id="menu-type" :error="errors.type">
          <select id="menu-type" v-model="type" :class="fieldClass" @change="changeType"><option v-for="(label, key) in types" :key="key" :value="key">{{ label }} · {{ key }}</option></select>
        </FieldLabel>
        <FieldLabel label="上级菜单" :error="errors.parentId"><TreeSelect v-model="parentId" :options="parents" label="上级菜单" :placeholder="type === 'BUTTON' ? '选择页面' : '根菜单'" :clearable="type !== 'BUTTON'" /></FieldLabel>
        <template v-if="type !== 'BUTTON'">
          <FieldLabel label="路由名称" for-id="menu-route" :error="errors.routeName"><Input id="menu-route" v-model="routeName" /></FieldLabel>
          <FieldLabel label="路由路径" for-id="menu-path" :error="errors.path"><Input id="menu-path" v-model="path" placeholder="/module/page" /></FieldLabel>
          <FieldLabel v-if="type === 'PAGE'" label="页面组件" for-id="menu-component" :error="errors.componentKey">
            <select id="menu-component" v-model="componentKey" :class="fieldClass"><option value="">选择组件</option><option v-for="key in keys" :key="key">{{ key }}</option></select>
          </FieldLabel>
          <FieldLabel label="Lucide 图标" for-id="menu-icon" :error="errors.icon">
            <div class="flex items-center gap-2"><component :is="navIcon(icon)" class="size-5 text-accent-foreground" />
              <select id="menu-icon" v-model="icon" :class="[fieldClass, 'flex-1']">
                <option value="">默认图标</option>
                <option v-if="icon && !Object.hasOwn(navIcons, icon)" :value="icon">{{ icon }}</option>
                <option v-for="key in Object.keys(navIcons)" :key="key">{{ key }}</option>
              </select>
            </div>
          </FieldLabel>
          <FieldLabel label="在导航中显示" :error="errors.visible"><Switch v-model="visible" label="在导航中显示" /></FieldLabel>
          <FieldLabel v-if="type === 'PAGE'" label="缓存页面" :error="errors.keepAlive"><Switch v-model="keepAlive" label="缓存页面" /></FieldLabel>
        </template>
        <FieldLabel v-else label="权限码" for-id="menu-permission" :error="errors.permission"><Input id="menu-permission" v-model="permission" placeholder="sys:资源:操作" /></FieldLabel>
        <FieldLabel label="排序" :error="errors.sort"><NumberInput v-model="sort" label="排序" :min="0" :max="4294967295" /></FieldLabel>
        <FieldLabel label="启用菜单" :error="errors.enabled"><Switch v-model="enabled" label="启用菜单" /></FieldLabel>
      </FormDrawer>
    </Permission>
  </div>
</template>
