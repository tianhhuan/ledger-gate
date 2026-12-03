import { computed, shallowRef } from 'vue'
import { defineStore } from 'pinia'
import { coreApi } from '@/api/core'
import type { Schema } from '@/api/types'
import { readStorage, writeStorage } from '@/lib/storage'

const storageKey = 'ledgergate.session'

export const useAuthStore = defineStore('auth', () => {
  const tokens = shallowRef(readStorage<Schema<'Tokens'>>(storageKey))
  const user = shallowRef<Schema<'CurrentUser'>>()
  const accessToken = computed(() => tokens.value?.accessToken)
  const sessionId = computed(() => tokens.value?.sessionId)
  const superAdmin = computed(() => user.value?.profile.isSuperAdmin === true)
  const permissions = computed(() => user.value?.permissions ?? [])
  let onExpire: (() => void) | undefined

  function setTokens(value?: Schema<'Tokens'>) {
    tokens.value = value
    writeStorage(storageKey, value)
  }

  function clear() {
    user.value = undefined
    setTokens()
  }

  async function login(data: Schema<'Login'>) {
    const next = await coreApi.login(data)
    user.value = undefined
    setTokens(next)
  }

  async function refresh() {
    const previous = tokens.value
    if (!previous?.refreshToken) throw new Error('缺少刷新令牌')
    const next = await coreApi.refresh({ refreshToken: previous.refreshToken })
    if (tokens.value === previous) setTokens(next)
  }

  async function me() {
    const id = sessionId.value
    const profile = await coreApi.me()
    if (id && id === sessionId.value) user.value = profile
  }

  function applyProfile(id: string | undefined, profile: Schema<'Profile'>) {
    if (id && id === sessionId.value && user.value) user.value = { ...user.value, profile }
  }

  async function logout() {
    const id = sessionId.value
    try {
      if (id) await coreApi.logout()
    } finally {
      if (id === sessionId.value) clear()
    }
  }

  function expire() {
    clear()
    onExpire?.()
  }

  function setExpiryHandler(handler: () => void) {
    onExpire = handler
  }

  return { user, accessToken, sessionId, superAdmin, permissions, login, refresh, logout, me, applyProfile, expire, setExpiryHandler }
})
