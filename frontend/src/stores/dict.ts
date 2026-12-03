import { shallowReactive } from 'vue'
import { defineStore } from 'pinia'
import { coreApi } from '@/api/core'
import type { Schema } from '@/api/types'
import { useAuthStore } from './auth'

export const useDictStore = defineStore('dict', () => {
  const auth = useAuthStore()
  const cache = shallowReactive(new Map<string, Schema<'DictLookup'>>())
  const inFlight = new Map<string, Promise<Schema<'DictLookup'>>>()

  function load(code: string): Promise<Schema<'DictLookup'>> {
    const cached = cache.get(code)
    if (cached) return Promise.resolve(cached)
    const pending = inFlight.get(code)
    if (pending) return pending
    const sessionId = auth.sessionId
    const request = coreApi.dict(code).then(value => {
      if (auth.sessionId === sessionId && inFlight.get(code) === request) cache.set(code, value)
      return value
    }).finally(() => {
      if (inFlight.get(code) === request) inFlight.delete(code)
    })
    inFlight.set(code, request)
    return request
  }

  function invalidate(code: string) {
    cache.delete(code)
    inFlight.delete(code)
  }

  function clear() {
    cache.clear()
    inFlight.clear()
  }

  return { cache, load, invalidate, clear }
})
