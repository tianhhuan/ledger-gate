<script lang="ts">
import type { RowData } from '@tanstack/vue-table'

declare module '@tanstack/vue-table' {
  interface ColumnMeta<TData extends RowData, TValue> {
    align?: 'left' | 'right' | 'center'
    headerClass?: string
    cellClass?: string
  }
}
</script>

<script setup lang="ts" generic="TData extends object">
import { computed } from 'vue'
import {
  FlexRender, getCoreRowModel, getExpandedRowModel, getSortedRowModel, useVueTable,
} from '@tanstack/vue-table'
import type {
  ExpandedState, Row, RowSelectionState, SortingState, TableOptions, Updater, VisibilityState,
} from '@tanstack/vue-table'
import { ArrowDown, ArrowDownUp, ArrowUp, ChevronDown, ChevronRight, Columns3, Inbox } from '@lucide/vue'
import Checkbox from '@/components/ui/checkbox/Checkbox.vue'
import { Button } from '@/components/ui/button'
import { Popover, PopoverContent, PopoverTrigger } from '@/components/ui/popover'
import { Table, TableCell, TableHead } from '@/components/ui/table'
import { cn } from '@/lib/utils'

const props = withDefaults(defineProps<{
  data: TData[]
  columns: TableOptions<TData>['columns']
  getRowId?: TableOptions<TData>['getRowId']
  getSubRows?: TableOptions<TData>['getSubRows']
  selectable?: boolean
  canSelect?: (row: TData) => boolean
  onRowClick?: (row: TData) => void
  manualSorting?: boolean
  loading?: boolean
  skeletonRows?: number
  emptyText?: string
  label?: string
}>(), { skeletonRows: 5, emptyText: '暂无数据', label: '数据表格' })

const sorting = defineModel<SortingState>('sorting', { default: () => [] })
const rowSelection = defineModel<RowSelectionState>('rowSelection', { default: () => ({}) })
const expanded = defineModel<ExpandedState>('expanded', { default: () => ({}) })
const columnVisibility = defineModel<VisibilityState>('columnVisibility', { default: () => ({}) })

function resolve<T>(value: Updater<T>, previous: T): T {
  return typeof value === 'function' ? (value as (value: T) => T)(previous) : value
}

const table = useVueTable<TData>({
  get data() { return props.data },
  get columns() { return props.columns },
  get manualSorting() { return props.manualSorting },
  get getRowId() { return props.getRowId },
  get getSubRows() { return props.getSubRows },
  get enableRowSelection() {
    const canSelect = props.canSelect
    return props.selectable && canSelect ? (row: Row<TData>) => canSelect(row.original) : props.selectable
  },
  getCoreRowModel: getCoreRowModel(),
  getExpandedRowModel: getExpandedRowModel(),
  getSortedRowModel: getSortedRowModel(),
  state: {
    get sorting() { return sorting.value },
    get rowSelection() { return rowSelection.value },
    get expanded() { return expanded.value },
    get columnVisibility() { return columnVisibility.value },
  },
  onSortingChange: updater => { sorting.value = resolve(updater, sorting.value) },
  onRowSelectionChange: updater => { rowSelection.value = resolve(updater, rowSelection.value) },
  onExpandedChange: updater => { expanded.value = resolve(updater, expanded.value) },
  onColumnVisibilityChange: updater => { columnVisibility.value = resolve(updater, columnVisibility.value) },
})

const visibleColumns = computed(() => table.getVisibleLeafColumns())
const rows = computed(() => table.getRowModel().rows)
const columnCount = computed(() => Math.max(1, visibleColumns.value.length + (props.selectable ? 1 : 0)))
const showColumnMenu = computed(() => table.getAllLeafColumns().some(column => column.getCanHide()))
const alignClass = { left: 'text-left', right: 'text-right', center: 'text-center' }
</script>

<template>
  <section class="min-w-0 rounded-xl border border-border bg-card shadow-panel">
    <div v-if="$slots.toolbar || showColumnMenu" class="flex flex-wrap items-center justify-between gap-2 border-b border-border/60 p-3">
      <slot name="toolbar" :table="table" />
      <Popover v-if="showColumnMenu">
        <PopoverTrigger as-child>
          <Button type="button" variant="outline" size="sm" class="ml-auto"><Columns3 /> 显示列</Button>
        </PopoverTrigger>
        <PopoverContent align="end">
          <template v-for="column in table.getAllLeafColumns()" :key="column.id">
            <label v-if="column.getCanHide()" class="flex min-h-8 items-center gap-2 rounded-md px-2 text-sm hover:bg-muted">
              <Checkbox
                :label="typeof column.columnDef.header === 'string' ? column.columnDef.header : column.id"
                :model-value="column.getIsVisible()"
                :disabled="column.getIsVisible() && visibleColumns.length === 1"
                @update:model-value="column.toggleVisibility($event === true)"
              />
              {{ typeof column.columnDef.header === 'string' ? column.columnDef.header : column.id }}
            </label>
          </template>
        </PopoverContent>
      </Popover>
    </div>
    <div class="thin-scrollbar overflow-x-auto">
      <Table :aria-label="label" :aria-busy="loading">
        <thead class="border-b border-border/60 bg-muted/35 text-xs font-medium text-muted-foreground">
          <tr v-for="(group, index) in table.getHeaderGroups()" :key="group.id">
            <TableHead v-if="selectable && index === 0" scope="col" :rowspan="table.getHeaderGroups().length" class="w-10">
              <Checkbox
                label="选择全部" :disabled="loading || !rows.length"
                :model-value="table.getIsAllRowsSelected() || (table.getIsSomeRowsSelected() ? 'indeterminate' : false)"
                @update:model-value="table.toggleAllRowsSelected($event === true)"
              />
            </TableHead>
            <TableHead
              v-for="header in group.headers" :key="header.id" :colspan="header.colSpan" scope="col"
              :class="cn(alignClass[header.column.columnDef.meta?.align ?? 'left'], header.column.columnDef.meta?.headerClass)"
              :aria-sort="header.column.getIsSorted() === 'asc' ? 'ascending' : header.column.getIsSorted() === 'desc' ? 'descending' : undefined"
            >
              <template v-if="!header.isPlaceholder">
                <button
                  v-if="header.column.getCanSort()" type="button"
                  class="inline-flex items-center gap-2 rounded-sm hover:text-foreground"
                  @click="header.column.getToggleSortingHandler()?.($event)"
                >
                  <FlexRender :render="header.column.columnDef.header" :props="header.getContext()" />
                  <ArrowUp v-if="header.column.getIsSorted() === 'asc'" class="size-3.5" />
                  <ArrowDown v-else-if="header.column.getIsSorted() === 'desc'" class="size-3.5" />
                  <ArrowDownUp v-else class="size-3.5" />
                </button>
                <FlexRender v-else :render="header.column.columnDef.header" :props="header.getContext()" />
              </template>
            </TableHead>
          </tr>
        </thead>
        <tbody class="divide-y divide-border/50">
          <template v-if="loading">
            <tr v-for="index in skeletonRows" :key="index" aria-hidden="true">
              <TableCell v-for="column in columnCount" :key="column">
                <div class="h-4 w-3/4 min-w-4 rounded-sm bg-muted motion-safe:animate-pulse" />
              </TableCell>
            </tr>
          </template>
          <template v-else-if="rows.length">
            <template v-for="row in rows" :key="row.id">
              <tr class="transition-colors hover:bg-muted/35" :class="{ 'bg-accent': row.getIsSelected(), 'cursor-pointer': onRowClick }" @click="onRowClick?.(row.original)">
                <TableCell v-if="selectable">
                  <Checkbox
                    :label="`选择行 ${row.id}`" :disabled="!row.getCanSelect()"
                    :model-value="row.getIsSelected() || (row.getIsSomeSelected() ? 'indeterminate' : false)"
                    @update:model-value="row.toggleSelected($event === true)"
                  />
                </TableCell>
                <TableCell v-for="(cell, index) in row.getVisibleCells()" :key="cell.id"
                  :class="cn(alignClass[cell.column.columnDef.meta?.align ?? 'left'], cell.column.columnDef.meta?.cellClass)">
                  <div v-if="index === 0 && getSubRows" class="flex items-center gap-2" :style="{ paddingInlineStart: `${row.depth * 1.25}rem` }"
                    :class="{ 'justify-end': cell.column.columnDef.meta?.align === 'right', 'justify-center': cell.column.columnDef.meta?.align === 'center' }">
                    <button
                      v-if="row.getCanExpand()" type="button" :aria-expanded="row.getIsExpanded()"
                      :aria-label="row.getIsExpanded() ? '折叠子行' : '展开子行'"
                      class="grid size-6 shrink-0 place-items-center rounded-md hover:bg-secondary" @click="row.toggleExpanded()"
                    >
                      <ChevronDown v-if="row.getIsExpanded()" class="size-4" /><ChevronRight v-else class="size-4" />
                    </button>
                    <span v-else class="w-6 shrink-0" />
                    <FlexRender :render="cell.column.columnDef.cell" :props="cell.getContext()" />
                  </div>
                  <FlexRender v-else :render="cell.column.columnDef.cell" :props="cell.getContext()" />
                </TableCell>
              </tr>
              <tr v-if="$slots.details && row.getIsExpanded()">
                <TableCell :colspan="columnCount"><slot name="details" :item="row.original" /></TableCell>
              </tr>
            </template>
          </template>
          <tr v-else>
            <TableCell :colspan="columnCount">
              <slot name="empty">
                <div class="flex min-h-36 flex-col items-center justify-center gap-2 text-muted-foreground"><Inbox class="size-5" />{{ emptyText }}</div>
              </slot>
            </TableCell>
          </tr>
        </tbody>
      </Table>
      <span v-if="loading" role="status" class="sr-only">正在加载</span>
    </div>
    <slot name="footer" :table="table" />
  </section>
</template>
