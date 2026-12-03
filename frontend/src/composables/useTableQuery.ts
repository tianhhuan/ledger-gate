import { computed, ref, shallowRef } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { LocationQuery, LocationQueryRaw, LocationQueryValue } from 'vue-router'

type Scalar = string | number | boolean
type FilterValue = Scalar | readonly Scalar[] | undefined
type Filters = Record<string, FilterValue>
type QueryValue = LocationQueryValue | LocationQueryValue[] | undefined

export interface FilterCodec<Value extends FilterValue> {
  parse(value: QueryValue): Value
  serialize(value: Value): string | string[] | undefined
}
type FilterCodecs<Values extends Filters> = { [Key in keyof Values]: FilterCodec<Values[Key]> }

function first(value: QueryValue) {
  return (Array.isArray(value) ? value[0] : value) ?? ''
}

function integer(value: QueryValue, fallback: number, max = Number.MAX_SAFE_INTEGER) {
  const number = Number(first(value))
  return Number.isSafeInteger(number) && number > 0 && number <= max ? number : fallback
}

function sortValue(value?: string) {
  return value && value.length <= 256 && /^-?[A-Za-z][A-Za-z0-9]*(,-?[A-Za-z][A-Za-z0-9]*)*$/.test(value)
    ? value
    : undefined
}

export const stringFilter: FilterCodec<string | undefined> = {
  parse: value => first(value) || undefined,
  serialize: value => value || undefined,
}

export function useTableQuery<Values extends Filters>(codecs: FilterCodecs<Values>, defaultPageSize = 20, prefix = '') {
  const route = useRoute()
  const router = useRouter()
  const refreshing = ref(0)
  const pending = shallowRef<{ path: string; query: LocationQuery }>()
  const query = computed(() => pending.value?.path === route.path ? pending.value.query : route.query)
  const initialSize = integer(String(defaultPageSize), 20, 100)
  const keys = Object.keys(codecs) as (keyof Values & string)[]
  const keyFor = (key: string) => prefix ? `${prefix}${key[0]?.toUpperCase()}${key.slice(1)}` : key
  const page = computed(() => integer(query.value[keyFor('page')], 1))
  const pageSize = computed(() => integer(query.value[keyFor('pageSize')], initialSize, 100))
  const sort = computed(() => sortValue(first(query.value[keyFor('sort')])))
  const filters = computed(() => {
    const result = {} as Values
    for (const key of keys) result[key] = codecs[key].parse(query.value[keyFor(key)])
    return result
  })
  const params = computed(() => ({ ...filters.value, page: page.value, pageSize: pageSize.value, sort: sort.value }))

  async function update(change: LocationQueryRaw) {
    const next = { ...query.value, ...change }
    const hash = route.hash
    const resolved = router.resolve({ path: route.path, query: next, hash })
    const update = { path: resolved.path, query: resolved.query }
    pending.value = update
    try {
      await router.replace({ path: update.path, query: update.query, hash })
    } finally {
      if (pending.value === update) pending.value = undefined
    }
  }

  function setFilters(values: Partial<Values>) {
    const change: LocationQueryRaw = { [keyFor('page')]: undefined }
    for (const key of keys) {
      if (key in values) change[keyFor(key)] = codecs[key].serialize(values[key] as Values[typeof key])
    }
    return update(change)
  }

  function resetFilters() {
    const change: LocationQueryRaw = { [keyFor('page')]: undefined }
    for (const key of keys) change[keyFor(key)] = undefined
    return update(change)
  }

  return {
    page, pageSize, sort, filters, params,
    refreshKey: computed(() => refreshing.value),
    refresh: () => { refreshing.value++ },
    setPage: (value: number) => update({ [keyFor('page')]: integer(String(value), 1) === 1 ? undefined : String(value) }),
    setPageSize: (value: number) => update({ [keyFor('page')]: undefined, [keyFor('pageSize')]: String(integer(String(value), initialSize, 100)) }),
    setSort: (value?: string) => update({ [keyFor('page')]: undefined, [keyFor('sort')]: sortValue(value) }),
    setFilters, resetFilters,
  }
}
