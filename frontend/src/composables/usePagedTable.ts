import { computed, watch } from 'vue'
import type { ComputedRef } from 'vue'
import type { SortingState } from '@tanstack/vue-table'
import { useAdminData } from './useAdminData'

interface PageQuery<T> {
  params: ComputedRef<T>
  page: ComputedRef<number>
  pageSize: ComputedRef<number>
  sort: ComputedRef<string | undefined>
  refreshKey: ComputedRef<number>
  setSort(value?: string): Promise<void>
  setPage(value: number): Promise<void>
  setPageSize(value: number): Promise<void>
}

export function usePagedTable<Params, Item>(
  query: PageQuery<Params>,
  load: (params: Params, signal: AbortSignal) => Promise<{ items: Item[]; total: number }>,
  enabled?: () => boolean,
  scope: () => string | undefined = () => undefined,
) {
  const source = computed(() => JSON.stringify([query.params.value, query.refreshKey.value, scope()]))
  const result = useAdminData(source, signal => load(query.params.value, signal), enabled)
  const sorting = computed<SortingState>({
    get: () => (query.sort.value ?? '').split(',').filter(Boolean).map(item => ({
      id: item.startsWith('-') ? item.slice(1) : item, desc: item.startsWith('-'),
    })),
    set: value => { void query.setSort(value.map(item => `${item.desc ? '-' : ''}${item.id}`).join(',')) },
  })
  const props = computed(() => ({
    data: result.data.value?.items ?? [], total: result.data.value?.total ?? 0,
    ready: !!result.data.value && !result.error.value, pending: result.pending.value,
    page: query.page.value, pageSize: query.pageSize.value,
    onPage: query.setPage, onSize: query.setPageSize,
  }))
  const draft = <T>(read: () => T, write: (value: T) => void) => watch(read, write, { immediate: true })
  return { ...result, props, sorting, draft }
}
