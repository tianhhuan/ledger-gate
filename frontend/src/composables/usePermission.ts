import { computed } from 'vue'
import { useAuthStore } from '@/stores/auth'

export type PermissionRequirement = string | readonly string[]
export type PermissionMode = 'all' | 'any'

export function usePermission() {
  const auth = useAuthStore()
  const granted = computed(() => new Set(auth.permissions))

  function can(requirement: PermissionRequirement, mode: PermissionMode = 'all') {
    if (auth.superAdmin) return true
    if (typeof requirement === 'string') return granted.value.has(requirement)
    return mode === 'any'
      ? requirement.some(permission => granted.value.has(permission))
      : requirement.every(permission => granted.value.has(permission))
  }

  return { can }
}
