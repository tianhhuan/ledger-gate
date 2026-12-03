<script setup lang="ts" generic="T extends object">
import type { ColumnDef, SortingState } from '@tanstack/vue-table'
import DataTable from './DataTable.vue'
import TablePager from './TablePager.vue'

defineProps<{
  data: T[]
  columns: ColumnDef<T>[]
  rowId?: (row: T) => string
  onRowClick?: (row: T) => void
  selectable?: boolean
  canSelect?: (row: T) => boolean
  pending: boolean
  ready: boolean
  page: number
  pageSize: number
  total: number
  label: string
}>()
defineEmits<{ page: [number]; size: [number] }>()
const sorting = defineModel<SortingState>('sorting', { default: () => [] })
const selection = defineModel<Record<string, boolean>>('selection', { default: () => ({}) })
</script>
<template>
  <DataTable v-model:sorting="sorting" v-model:row-selection="selection"
    :data="data" :columns="columns" :get-row-id="rowId" :selectable="selectable" :can-select="canSelect" :on-row-click="onRowClick"
    :loading="pending" :label="label" manual-sorting>
    <template v-if="$slots.toolbar" #toolbar><slot name="toolbar" /></template>
    <template #footer>
      <TablePager :page="page" :page-size="pageSize" :total="total" :pending="pending" :ready="ready"
        @page="$emit('page', $event)" @size="$emit('size', $event)" />
    </template>
  </DataTable>
</template>
