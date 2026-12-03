<script setup lang="ts">
import { h, ref, watch } from 'vue'
import type { ColumnDef } from '@tanstack/vue-table'
import { z } from 'zod'
import { monitorApi } from '@/api/monitor'
import { profileApi } from '@/api/profile'
import type { Schema } from '@/api/types'
import { collectPages, paginate } from '@/composables/useAdminData'
import { usePagedTable } from '@/composables/usePagedTable'
import { stringFilter, useTableQuery } from '@/composables/useTableQuery'
import { actions, auditBadge, auditStatus, dateBoundary, fieldClass, idOf, localTime, timeColumn } from '@/lib/admin'
import { Dialog, DialogContent, DialogDescription, DialogTitle } from '@/components/ui/dialog'
import Input from '@/components/ui/input/Input.vue'
import FilterBar from '@/components/shared/FilterBar.vue'
import DateRangePicker from '@/components/shared/DateRangePicker.vue'
import JsonPreview from '@/components/shared/JsonPreview.vue'
import LoadError from '@/components/shared/LoadError.vue'
import PagedTable from '@/components/shared/PagedTable.vue'

const props = defineProps<{ personal?: boolean; revision?: number }>()
type Audit = Schema<'AuditLog'>
const query = useTableQuery({
  keyword: stringFilter, module: stringFilter, action: stringFilter, actorUserId: stringFilter, status: stringFilter, from: stringFilter, to: stringFilter,
})
const { props: table, sorting, draft, refresh, error } = usePagedTable(query, async ({ module, action, actorUserId, status, from, to, ...params }, signal) => {
  const common = { ...params, status: auditStatus(status) }
  if (props.personal) return profileApi.audit(common, signal)
  const filters = {
    ...common, module, actorUserId: z.string().regex(/^[1-9][0-9]{0,19}$/).safeParse(actorUserId).data,
    from: dateBoundary(from), to: dateBoundary(to, true),
  }
  if (!action) return monitorApi.audit(filters, signal)
  const rows = await collectPages(page => monitorApi.audit({ ...filters, page, pageSize: 100, keyword: filters.keyword ?? action }, signal))
  return paginate(rows.filter(row => row.action.toLowerCase().includes(action.toLowerCase())), params.page, params.pageSize)
})
watch(() => props.revision, refresh)
const keyword = ref('')
const module = ref('')
const action = ref('')
const actor = ref('')
const status = ref('')
const range = ref<{ from?: string; to?: string }>({})
draft(() => query.filters.value, filters => {
  keyword.value = filters.keyword ?? ''
  module.value = filters.module ?? ''
  action.value = filters.action ?? ''
  actor.value = filters.actorUserId ?? ''
  status.value = filters.status ?? ''
  range.value = { from: filters.from, to: filters.to }
})
function filter() {
  return query.setFilters({
    keyword: keyword.value.trim(), status: status.value,
    ...(!props.personal && { module: module.value.trim(), action: action.value.trim(), actorUserId: actor.value.trim(), from: range.value.from, to: range.value.to }),
  })
}
const open = ref(false)
const selected = ref<Audit>()
function details(row: Audit) {
  selected.value = row
  open.value = true
}
const columns: ColumnDef<Audit>[] = [
  timeColumn('操作时间'),
  ...(!props.personal ? [{ accessorKey: 'actorUsername', header: '操作人', enableSorting: false }] : []),
  { accessorKey: 'module', header: '模块', enableSorting: false },
  { accessorKey: 'action', header: '动作', enableSorting: false, cell: ({ row }) => h('code', { class: 'text-xs' }, row.original.action) },
  { id: 'status', header: '状态', cell: ({ row }) => auditBadge(row.original.status) },
  { accessorKey: 'durationMs', header: '耗时', cell: ({ row }) => h('span', { class: 'tabular-nums' }, `${row.original.durationMs} ms`) },
  actions<Audit>(row => [{ label: '详情', run: () => details(row) }]),
]
</script>

<template>
  <section class="space-y-4">
    <FilterBar :busy="table.pending" @apply="filter" @reset="query.resetFilters()">
      <Input v-model="keyword" :placeholder="personal ? '模块、动作或摘要' : '操作人、模块、动作或摘要'" aria-label="日志关键字" />
      <select v-model="status" :class="fieldClass" aria-label="操作状态">
        <option value="">全部状态</option><option value="SUCCESS">成功</option><option value="FAILED">失败</option>
      </select>
      <template v-if="!personal" #more>
        <Input v-model="module" placeholder="模块（如 users）" aria-label="模块" maxlength="64" />
        <Input v-model="action" placeholder="动作（如 createUser）" aria-label="动作" maxlength="64" />
        <Input v-model="actor" placeholder="操作人 ID" aria-label="操作人 ID" inputmode="numeric" pattern="[1-9][0-9]{0,19}" maxlength="20" />
        <DateRangePicker v-model="range" />
      </template>
    </FilterBar>
    <LoadError :message="error" :retry="refresh" />
    <PagedTable v-bind="table" v-model:sorting="sorting" :columns="columns" :row-id="idOf" :on-row-click="details" :label="personal ? '我的操作记录' : '审计日志'" />
    <Dialog v-model:open="open">
      <DialogContent side="right">
        <header class="border-b border-border px-5 py-5 pr-14">
          <DialogTitle class="text-lg font-semibold">审计详情</DialogTitle>
          <DialogDescription class="mt-1 break-all text-sm text-muted-foreground">{{ selected?.action }} · {{ selected?.createdAt && localTime(selected.createdAt) }}</DialogDescription>
        </header>
        <div v-if="selected" class="min-h-0 space-y-5 overflow-auto p-5">
          <dl class="grid grid-cols-[5rem_minmax(0,1fr)] gap-x-3 gap-y-3 text-sm">
            <dt class="text-muted-foreground">操作人</dt><dd>{{ selected.actorUsername ?? '—' }}</dd>
            <dt class="text-muted-foreground">请求 ID</dt><dd class="break-all font-mono text-xs">{{ selected.requestId }}</dd>
            <dt class="text-muted-foreground">IP 地址</dt><dd class="break-all tabular-nums">{{ selected.ip ?? '—' }}</dd>
            <dt class="text-muted-foreground">用户代理</dt><dd class="break-all">{{ selected.userAgent ?? '—' }}</dd>
            <dt class="text-muted-foreground">耗时</dt><dd class="tabular-nums">{{ selected.durationMs }} ms</dd>
            <dt class="text-muted-foreground">摘要</dt><dd class="break-all">{{ selected.summary }}</dd>
          </dl>
          <section class="space-y-2"><h2 class="text-sm font-semibold">JSON 详情</h2><JsonPreview :value="selected.detailJson" /></section>
        </div>
      </DialogContent>
    </Dialog>
  </section>
</template>
