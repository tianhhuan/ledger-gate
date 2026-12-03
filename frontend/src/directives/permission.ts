import { shallowRef, watchEffect } from 'vue'
import type { ObjectDirective } from 'vue'
import { usePermission } from '@/composables/usePermission'
import type { PermissionMode, PermissionRequirement } from '@/composables/usePermission'

const bindings = new WeakMap<HTMLElement, {
  update(requirement: PermissionRequirement, mode: PermissionMode): void
  stop(): void
}>()

export const permissionDirective: ObjectDirective<HTMLElement, PermissionRequirement> = {
  mounted(element, binding) {
    const { can } = usePermission()
    const initial = element.hidden
    const rule = shallowRef({ requirement: binding.value, mode: binding.modifiers.any ? 'any' : 'all' } as const)
    const stop = watchEffect(() => {
      element.hidden = initial || !can(rule.value.requirement, rule.value.mode)
    }, { flush: 'sync' })
    bindings.set(element, {
      update: (requirement, mode) => { rule.value = { requirement, mode } },
      stop,
    })
  },
  updated(element, binding) {
    bindings.get(element)?.update(binding.value, binding.modifiers.any ? 'any' : 'all')
  },
  unmounted(element) {
    bindings.get(element)?.stop()
    bindings.delete(element)
  },
}
