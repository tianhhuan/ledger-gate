<script setup lang="ts">
import { h, ref } from 'vue'
import type { ColumnDef } from '@tanstack/vue-table'
import { RefreshCw } from '@lucide/vue'
import { monitorApi } from '@/api/monitor'
import type { Schema } from '@/api/types'
import { usePagedTable } from '@/composables/usePagedTable'
import { usePermission } from '@/composables/usePermission'
import { stringFilter, useTableQuery } from '@/composables/useTableQuery'
import { actions, destructive, localTime, timeColumn } from '@/lib/admin'
import { useAuthStore } from '@/stores/auth'
import { Button } from '@/components/ui/button'
import Input from '@/components/ui/input/Input.vue'
import FilterBar from '@/components/shared/FilterBar.vue'
import LoadError from '@/components/shared/LoadError.vue'
import PageHeader from '@/components/shared/PageHeader.vue'
import PagedTable from '@/components/shared/PagedTable.vue'
import Permission from '@/components/shared/Permission.vue'
import StatusBadge from '@/components/shared/StatusBadge.vue'

defineProps<{ title: string }>()
type Session = Schema<'OnlineSession'>
const auth = useAuthStore()
const { can } = usePermission()
const read = 'sys:session:read'
const query = useTableQuery({ keyword: stringFilter })
const { props: table, sorting, draft, refresh, error } = usePagedTable(query, monitorApi.sessions, () => can(read))
const keyword = ref('')
draft(() => query.filters.value.keyword, value => { keyword.value = value ?? '' })
const sessionKey = (row: Session) => row.sessionId
const current = (row: Session) => row.current || row.sessionId === auth.sessionId

function revoke(row: Session) {
  if (current(row)) return
  return destructive(`强制退出「${row.username}」？`, '该设备的会话将立即失效，用户需要重新登录。', () => monitorApi.revoke(row.sessionId), refresh, '确认退出')
}
const columns: ColumnDef<Session>[] = [
  { accessorKey: 'username', header: '用户名', enableSorting: false, cell: ({ row }) => h('span', { class: 'font-medium' }, row.original.username) },
  { id: 'current', header: '会话', cell: ({ row }) => h(StatusBadge, {
    label: current(row.original) ? '当前会话' : '在线', colorTag: current(row.original) ? 'info' : 'success',
  }) },
  { accessorKey: 'ip', header: 'IP 地址', enableSorting: false, cell: ({ row }) => h('span', { class: 'tabular-nums' }, row.original.ip ?? '—') },
  { accessorKey: 'userAgent', header: '用户代理', enableSorting: false, cell: ({ row }) => h('div', { class: 'max-w-64 truncate text-muted-foreground', title: row.original.userAgent ?? undefined }, row.original.userAgent ?? '—') },
  timeColumn('登录时间'),
  { accessorKey: 'lastSeenAt', header: '最近活跃', cell: ({ row }) => h('time', { class: 'tabular-nums', datetime: row.original.lastSeenAt }, localTime(row.original.lastSeenAt)) },
  actions<Session>(row => [{ label: '强制退出', permission: 'sys:session:revoke', disabled: current(row), destructive: true, run: () => revoke(row) }]),
]
</script>
<template>
  <div class="mx-auto max-w-7xl space-y-5">
    <PageHeader :title="title" description="查看活跃设备与登录会话">
      <Button v-permission="read" type="button" variant="outline" :disabled="table.pending" @click="refresh"><RefreshCw /> 刷新</Button>
    </PageHeader>
    <Permission :require="read">
      <FilterBar :busy="table.pending" @apply="query.setFilters({ keyword: keyword.trim() })" @reset="query.resetFilters()">
        <Input v-model="keyword" aria-label="会话关键字" placeholder="用户名、IP 或用户代理" />
      </FilterBar>
      <LoadError :message="error" :retry="refresh" />
      <PagedTable v-bind="table" v-model:sorting="sorting" :columns="columns" :row-id="sessionKey" label="在线会话" />
      <template #fallback><p class="text-sm text-muted-foreground">当前角色无会话读取权限。</p></template>
    </Permission>
  </div>
</template>
