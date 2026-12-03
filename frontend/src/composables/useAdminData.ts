import { computed, ref, shallowRef, watch } from 'vue'
import { useRoute } from 'vue-router'
import type { MaybeRefOrGetter } from 'vue'
import { toValue } from 'vue'

export function useAdminData<T>(
  source: MaybeRefOrGetter<unknown>,
  load: (signal: AbortSignal) => Promise<T>,
  enabled: () => boolean = () => true,
) {
  const route = useRoute()
  const routeName = route.name
  const active = computed(() => route.name === routeName && enabled())
  const data = shallowRef<T>()
  const pending = ref(false)
  const error = ref('')
  const revision = ref(0)

  watch([active, () => toValue(source), revision], async ([allowed], _, onCleanup) => {
    if (!allowed) return
    const controller = new AbortController()
    onCleanup(() => controller.abort())
    pending.value = true
    error.value = ''
    try {
      const result = await load(controller.signal)
      if (!controller.signal.aborted) data.value = result
    } catch (failure) {
      if (!controller.signal.aborted) error.value = failure instanceof Error ? failure.message : '加载失败'
    } finally {
      if (!controller.signal.aborted) pending.value = false
    }
  }, { immediate: true })

  return { data, pending, error, refresh: () => { revision.value++ } }
}

interface Page<T> { items: T[]; total: number; page: number; pageSize: number }

export async function collectPages<T>(load: (page: number) => Promise<Page<T>>) {
  const first = await load(1)
  const items = [...first.items]
  for (let page = 2; (page - 1) * first.pageSize < first.total; page++) {
    const result = await load(page)
    if (!result.items.length) break
    items.push(...result.items)
  }
  return items
}

export function paginate<T>(items: T[], page: number, pageSize: number): Page<T> {
  return { items: items.slice((page - 1) * pageSize, page * pageSize), total: items.length, page, pageSize }
}
