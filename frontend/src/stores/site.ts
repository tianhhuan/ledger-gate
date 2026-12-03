import { computed, shallowRef } from 'vue'
import { defineStore } from 'pinia'
import { coreApi } from '@/api/core'

export const useSiteStore = defineStore('site', () => {
  const entries = shallowRef(new Map<string, string>())
  const title = computed(() => entries.value.get('site.name')?.trim() || 'Admin Platform')
  const captchaEnabled = computed(() => entries.value.get('auth.captcha.enabled') !== 'false')
  let pending: Promise<void> | undefined

  function load() {
    if (!pending) {
      pending = coreApi.configs().then(config => {
        entries.value = new Map(config.map(item => [item.configKey, item.configValue]))
      }).finally(() => { pending = undefined })
    }
    return pending
  }

  async function refresh() {
    await pending?.catch(() => undefined)
    await load()
  }

  return { title, captchaEnabled, load, refresh }
})
