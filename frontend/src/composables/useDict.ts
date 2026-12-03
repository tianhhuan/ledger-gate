import { computed, ref, shallowRef, toValue, watch } from 'vue'
import type { MaybeRefOrGetter } from 'vue'
import { useAuthStore } from '@/stores/auth'
import { useDictStore } from '@/stores/dict'

export function useDict(code: MaybeRefOrGetter<string>) {
  const store = useDictStore()
  const auth = useAuthStore()
  const currentCode = computed(() => toValue(code))
  const items = computed(() => store.cache.get(currentCode.value)?.items ?? [])
  const byValue = computed(() => new Map(items.value.map(item => [item.value, item])))
  const pending = ref(false)
  const error = shallowRef<unknown>()
  let loadVersion = 0

  async function load() {
    const version = ++loadVersion
    const key = currentCode.value
    error.value = undefined
    pending.value = false
    if (!key || !auth.sessionId) return
    pending.value = !store.cache.has(key)
    try {
      await store.load(key)
    } catch (failure) {
      if (version === loadVersion) error.value = failure
    } finally {
      if (version === loadVersion) pending.value = false
    }
  }

  watch([currentCode, () => auth.sessionId], () => void load(), { immediate: true })

  return {
    items, pending, error, load,
    label: (value: string | number) => byValue.value.get(String(value))?.label ?? String(value),
    colorTag: (value: string | number) => byValue.value.get(String(value))?.colorTag ?? null,
  }
}
