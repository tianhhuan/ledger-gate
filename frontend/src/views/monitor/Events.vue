<script setup lang="ts">
import { computed, h, onBeforeUnmount, onDeactivated, ref, shallowRef, watch } from 'vue'
import { useRoute } from 'vue-router'
import type { ColumnDef } from '@tanstack/vue-table'
import { Radio, RefreshCw } from '@lucide/vue'
import { z } from 'zod'
import { monitorApi } from '@/api/monitor'
import { monitorEventTypes } from '@/api/monitorEventTypes'
import type { Schema } from '@/api/types'
import { usePagedTable } from '@/composables/usePagedTable'
import { usePermission } from '@/composables/usePermission'
import { stringFilter, useTableQuery } from '@/composables/useTableQuery'
import { idOf, localTime } from '@/lib/admin'
import { useAuthStore } from '@/stores/auth'
import { Button } from '@/components/ui/button'
import Input from '@/components/ui/input/Input.vue'
import Switch from '@/components/ui/switch/Switch.vue'
import DataTable from '@/components/shared/DataTable.vue'
import FilterBar from '@/components/shared/FilterBar.vue'
import JsonPreview from '@/components/shared/JsonPreview.vue'
import LoadError from '@/components/shared/LoadError.vue'
import PageHeader from '@/components/shared/PageHeader.vue'
import PagedTable from '@/components/shared/PagedTable.vue'
import Permission from '@/components/shared/Permission.vue'
import StatusBadge from '@/components/shared/StatusBadge.vue'

defineProps<{ title: string }>()
type MonitorEvent = Schema<'MonitorEvent'>
const auth = useAuthStore()
const route = useRoute()
const routeName = route.name
const { can } = usePermission()
const read = 'sys:event:read'
const streamPermission = 'sys:event:stream'
const query = useTableQuery({ keyword: stringFilter, type: stringFilter })
const { props: table, sorting, draft, refresh, error } = usePagedTable(query, monitorApi.events, () => can(read))
const keyword = ref('')
const type = ref('')
draft(() => query.filters.value, filters => {
  keyword.value = filters.keyword ?? ''
  type.value = filters.type ?? ''
})

const limit = 100
const live = shallowRef<MonitorEvent[]>([])
const state = ref<'paused' | 'connecting' | 'live'>('paused')
const status = computed(() => ({ paused: '已暂停', connecting: '连接中', live: '实时连接' })[state.value])
const streamError = ref('')
const eventSchema = z.object({ id: z.string(), type: z.string(), occurredAt: z.iso.datetime(), data: z.record(z.string(), z.unknown()) })
let connection: EventSource | undefined
let attempt = 0

function close() {
  attempt++
  if (connection) {
    connection.close()
    for (const type of [...monitorEventTypes, 'message']) connection.removeEventListener(type, receive)
  }
  connection = undefined
  state.value = 'paused'
}
function receive(event: Event) {
  if (!(event instanceof MessageEvent) || typeof event.data !== 'string') return
  try {
    const data: unknown = JSON.parse(event.data)
    const parsed = eventSchema.safeParse(data)
    if (!parsed.success || live.value.some(item => item.id === parsed.data.id)) return
    live.value = [parsed.data, ...live.value].slice(0, limit)
  } catch {
    streamError.value = '收到无法解析的事件载荷'
  }
}
async function toggle(enabled: boolean) {
  if (!enabled) {
    close()
    if (can(read)) refresh()
    return
  }
  if (state.value !== 'paused' || !can(streamPermission)) return
  const version = ++attempt
  const session = auth.sessionId
  state.value = 'connecting'
  streamError.value = ''
  try {
    const { ticket } = await monitorApi.ticket()
    if (version !== attempt || route.name !== routeName || auth.sessionId !== session || !can(streamPermission)) return
    const source = new EventSource(monitorApi.streamUrl(ticket))
    connection = source
    source.addEventListener('open', () => {
      if (connection === source) state.value = 'live'
    })
    source.addEventListener('error', () => {
      if (connection !== source) return
      close()
      streamError.value = '实时流已断开。重新开启以获取新票据。'
    })
    for (const eventType of monitorEventTypes) source.addEventListener(eventType, receive)
    source.addEventListener('message', receive)
  } catch (failure) {
    if (version !== attempt) return
    close()
    streamError.value = failure instanceof Error ? failure.message : '实时流连接失败'
  }
}
watch([() => route.name, () => auth.sessionId, () => can(streamPermission)], ([name, session, allowed], [, previous]) => {
  if (name !== routeName || session !== previous || !allowed) close()
}, { flush: 'sync' })
onDeactivated(close)
onBeforeUnmount(close)

const columns: ColumnDef<MonitorEvent>[] = [
  { accessorKey: 'occurredAt', header: '发生时间', cell: ({ row }) => h('time', { class: 'tabular-nums', datetime: row.original.occurredAt }, localTime(row.original.occurredAt)) },
  { accessorKey: 'type', header: '事件类型', enableSorting: false, cell: ({ row }) => h(StatusBadge, {
    label: row.original.type, colorTag: row.original.type.endsWith('.failed') ? 'danger' : 'info',
  }) },
  { id: 'data', header: '载荷', enableSorting: false, cell: ({ row }) => h('details', { class: 'min-w-32 max-w-md' }, [
    h('summary', { class: 'text-sm text-muted-foreground hover:text-foreground' }, '查看 JSON'),
    h(JsonPreview, { value: row.original.data, class: 'mt-2' }),
  ]) },
]
</script>
<template>
  <div class="mx-auto max-w-7xl space-y-5">
    <PageHeader :title="title" description="检索历史事件并订阅实时活动">
      <Permission :require="streamPermission">
        <div class="flex items-center gap-3 rounded-xl border border-border bg-card px-3 py-2 shadow-panel">
          <Radio class="size-4 text-muted-foreground" aria-hidden="true" />
          <span class="text-sm font-medium">实时流</span>
          <StatusBadge :label="status" :color-tag="state === 'live' ? 'success' : state === 'connecting' ? 'warning' : undefined" />
          <Switch :model-value="state !== 'paused'" label="开启或暂停实时流" @update:model-value="toggle" />
        </div>
      </Permission>
    </PageHeader>
    <Permission :require="streamPermission">
      <LoadError :message="streamError" />
      <section v-if="state !== 'paused' || live.length" class="space-y-2">
        <div class="flex items-center justify-between gap-3">
          <h2 class="text-sm font-semibold">实时事件</h2>
          <span class="text-xs text-muted-foreground tabular-nums" role="status">{{ live.length }} / {{ limit }} 条</span>
        </div>
        <DataTable :data="live" :columns="columns" :get-row-id="idOf" :loading="state === 'connecting'" label="实时事件列表" empty-text="等待新事件" />
      </section>
    </Permission>
    <Permission :require="read">
      <section class="space-y-3">
        <div class="flex items-center justify-between gap-2"><h2 class="text-sm font-semibold">历史事件</h2>
          <Button type="button" size="sm" variant="outline" :disabled="table.pending" @click="refresh"><RefreshCw /> 刷新历史</Button>
        </div>
        <FilterBar :busy="table.pending" @apply="query.setFilters({ keyword: keyword.trim(), type: type.trim() })" @reset="query.resetFilters()">
          <Input v-model="keyword" aria-label="事件关键字" placeholder="搜索事件类型" />
          <Input v-model="type" aria-label="事件类型" placeholder="精确类型（如 auth.login）" maxlength="64" />
        </FilterBar>
        <LoadError :message="error" :retry="refresh" />
        <PagedTable v-bind="table" v-model:sorting="sorting" :columns="columns" :row-id="idOf" label="历史事件列表" />
      </section>
      <template #fallback><p class="text-sm text-muted-foreground">当前角色无历史事件读取权限。</p></template>
    </Permission>
  </div>
</template>
