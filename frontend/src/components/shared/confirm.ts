import { computed, shallowRef } from 'vue'

interface ConfirmOptions {
  title: string
  description?: string
  confirmLabel?: string
  cancelLabel?: string
  destructive?: boolean
}
interface ConfirmRequest extends ConfirmOptions {
  resolve(value: boolean): void
  id: number
}

const queue = shallowRef<ConfirmRequest[]>([])
let id = 0

export const currentConfirmation = computed(() => queue.value[0])

export function confirm(options: ConfirmOptions | string): Promise<boolean> {
  return new Promise(resolve => {
    const request = typeof options === 'string' ? { title: options } : options
    queue.value = [...queue.value, { ...request, resolve, id: ++id }]
  })
}

export function settleConfirmation(value: boolean) {
  const first = currentConfirmation.value
  if (!first) return
  queue.value = queue.value.slice(1)
  first.resolve(value)
}

export function clearConfirmations() {
  const pending = queue.value
  queue.value = []
  for (const request of pending) request.resolve(false)
}
