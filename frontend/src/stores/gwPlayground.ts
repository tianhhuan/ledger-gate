import { ref } from 'vue'
import { defineStore } from 'pinia'

export interface SessionVirtualKey {
  id: string
  name: string
  keyPrefix: string
  plaintextKey: string
  allowedModels: string[]
}

/**
 * Purely in-memory session cache for plaintext virtual keys created/rotated
 * during the current browser tab lifecycle. Never persisted to storage.
 */
export const useGwPlaygroundStore = defineStore('gwPlayground', () => {
  const sessionKeys = ref<SessionVirtualKey[]>([])
  const activePlaintextKey = ref('')

  function cacheKey(entry: SessionVirtualKey, select = true) {
    const next = sessionKeys.value.filter(item => item.id !== entry.id)
    sessionKeys.value = [entry, ...next]
    if (select) {
      activePlaintextKey.value = entry.plaintextKey
    }
  }

  function removeKey(id: string) {
    const removed = sessionKeys.value.find(item => item.id === id)
    sessionKeys.value = sessionKeys.value.filter(item => item.id !== id)
    if (removed && activePlaintextKey.value === removed.plaintextKey) {
      activePlaintextKey.value = sessionKeys.value[0]?.plaintextKey ?? ''
    }
  }

  function clearAll() {
    sessionKeys.value = []
    activePlaintextKey.value = ''
  }

  return {
    sessionKeys,
    activePlaintextKey,
    cacheKey,
    removeKey,
    clearAll,
  }
})
