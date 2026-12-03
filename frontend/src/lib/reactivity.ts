import { computed } from 'vue'

export function reactiveOmit<T extends object, K extends keyof T>(value: T, ...keys: K[]) {
  return computed(() => {
    const result = { ...value }
    for (const key of keys) delete result[key]
    return result as Omit<T, K>
  })
}
