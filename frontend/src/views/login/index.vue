<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useForm } from 'vee-validate'
import type { TypedSchema } from 'vee-validate'
import { z } from 'zod'
import { ArrowRight, Eye, EyeOff, LayoutGrid, Moon, RefreshCw, Sun } from '@lucide/vue'
import { coreApi } from '@/api/core'
import type { Schema } from '@/api/types'
import { ApiError } from '@/api/http'
import { Button } from '@/components/ui/button'
import Input from '@/components/ui/input/Input.vue'
import { safeRedirect } from '@/router'
import { useAuthStore } from '@/stores/auth'
import { useSettingsStore } from '@/stores/settings'
import { useSiteStore } from '@/stores/site'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const settings = useSettingsStore()
const site = useSiteStore()
const captcha = shallowRef<Schema<'Captcha'>>()
const captchaBusy = ref(false)
const captchaError = ref('')
const configError = ref('')
const formError = ref('')
const showPassword = ref(false)
const expired = ref(false)
let expiry: number | undefined

const captchaEnabled = computed(() => captcha.value?.enabled ?? site.captchaEnabled)
const ready = computed(() => Boolean(captcha.value) && !captchaBusy.value && !expired.value
  && (!captchaEnabled.value || Boolean(captcha.value?.captchaId)))

interface LoginFields {
  username: string
  password: string
  captchaCode: string
}

const validationSchema = computed<TypedSchema<LoginFields>>(() => {
  const code = z.string().trim().max(16, '验证码最多 16 个字符')
  const schema = z.object({
    username: z.string().trim().min(1, '请输入用户名').max(64, '用户名最多 64 个字符'),
    password: z.string().min(1, '请输入密码').max(72, '密码最多 72 个字符'),
    captchaCode: captchaEnabled.value ? code.min(1, '请输入验证码') : code,
  })
  return {
    __type: 'VVTypedSchema',
    async parse(values) {
      const result = schema.safeParse(values)
      if (result.success) return { value: result.data, errors: [] }
      return { errors: result.error.issues.map(issue => ({ path: issue.path.join('.'), errors: [issue.message] })) }
    },
  }
})

const { defineField, errors, handleSubmit, isSubmitting, setFieldError, setFieldValue } = useForm({
  validationSchema,
  initialValues: { username: '', password: '', captchaCode: '' },
})
const [username, usernameAttrs] = defineField('username')
const [password, passwordAttrs] = defineField('password')
const [captchaCode, captchaAttrs] = defineField('captchaCode')

async function loadConfig() {
  configError.value = ''
  try {
    await site.load()
  } catch (error) {
    configError.value = error instanceof Error ? error.message : '公开配置加载失败'
  }
}

async function loadCaptcha(clearCode = true) {
  if (captchaBusy.value) return
  clearTimeout(expiry)
  if (clearCode) setFieldValue('captchaCode', '', false)
  captchaBusy.value = true
  captchaError.value = ''
  expired.value = false
  captcha.value = undefined
  try {
    captcha.value = await coreApi.captcha()
    if (captcha.value.enabled) {
      expiry = window.setTimeout(() => { expired.value = true }, captcha.value.expiresIn * 1000)
    }
  } catch (error) {
    captchaError.value = error instanceof Error ? error.message : '验证码加载失败'
  } finally {
    captchaBusy.value = false
  }
}

const submit = handleSubmit(async values => {
  if (!ready.value) return
  formError.value = ''
  const payload: Schema<'Login'> = { username: values.username, password: values.password }
  if (captcha.value?.enabled && captcha.value.captchaId && values.captchaCode) {
    payload.captchaId = captcha.value.captchaId
    payload.captchaCode = values.captchaCode
  }
  try {
    await auth.login(payload)
    await router.replace(safeRedirect(route.query.redirect))
  } catch (failure) {
    formError.value = failure instanceof Error ? failure.message : '登录失败，请重试'
    if (captchaEnabled.value) await loadCaptcha(false)
    if (failure instanceof ApiError) {
      for (const item of failure.fieldErrors) {
        const field = item.field.replace(/^\//, '')
        if (field === 'username' || field === 'password' || field === 'captchaCode') setFieldError(field, item.message)
      }
    }
  }
})

watch(() => site.title, title => { document.title = `登录 · ${title}` }, { immediate: true })
onMounted(() => {
  void loadConfig()
  void loadCaptcha()
})
onBeforeUnmount(() => clearTimeout(expiry))
</script>

<template>
  <main class="relative grid min-h-dvh place-items-center overflow-hidden px-4 py-16">
    <div aria-hidden="true" class="pointer-events-none absolute inset-x-0 top-0 h-2/3 bg-[radial-gradient(ellipse_at_top,var(--accent),transparent_72%)]" />
    <Button
      type="button" variant="outline" size="icon" class="absolute right-5 top-5"
      :aria-label="settings.preferences.dark ? '切换到浅色模式' : '切换到深色模式'"
      @click="settings.preferences.dark = !settings.preferences.dark"
    >
      <Sun v-if="settings.preferences.dark" /><Moon v-else />
    </Button>
    <section class="glass relative w-full max-w-[27rem] rounded-2xl border border-border p-6 shadow-floating sm:p-9">
      <div class="mb-7">
        <span class="mb-5 grid size-11 place-items-center rounded-xl bg-primary text-primary-foreground"><LayoutGrid class="size-5" /></span>
        <p class="mb-1 text-sm font-medium text-muted-foreground">{{ site.title }}</p>
        <h1 class="text-2xl font-semibold tracking-tight">登录管理后台</h1>
      </div>
      <div v-if="configError" class="mb-4 flex items-center justify-between gap-2 rounded-md bg-warning/12 px-3 py-2 text-sm text-warning" role="status">
        <span>{{ configError }}</span>
        <Button type="button" size="sm" variant="ghost" @click="loadConfig">重试</Button>
      </div>
      <form class="space-y-4" novalidate @submit="submit">
        <div class="grid gap-1.5">
          <label for="username" class="text-sm font-medium">用户名</label>
          <Input id="username" v-model="username" v-bind="usernameAttrs" autocomplete="username" :aria-invalid="Boolean(errors.username)" :aria-describedby="errors.username ? 'username-error' : undefined" />
          <p v-if="errors.username" id="username-error" class="text-xs text-danger">{{ errors.username }}</p>
        </div>
        <div class="grid gap-1.5">
          <label for="password" class="text-sm font-medium">密码</label>
          <div class="relative">
            <Input id="password" v-model="password" v-bind="passwordAttrs" :type="showPassword ? 'text' : 'password'" class="w-full pr-11" autocomplete="current-password" :aria-invalid="Boolean(errors.password)" :aria-describedby="errors.password ? 'password-error' : undefined" />
            <Button type="button" variant="ghost" size="icon" class="absolute right-0.5 top-0.5" :aria-label="showPassword ? '隐藏密码' : '显示密码'" @click="showPassword = !showPassword">
              <EyeOff v-if="showPassword" /><Eye v-else />
            </Button>
          </div>
          <p v-if="errors.password" id="password-error" class="text-xs text-danger">{{ errors.password }}</p>
        </div>
        <div v-if="captchaEnabled || captchaError" class="grid gap-1.5">
          <label v-if="captchaEnabled" for="captcha" class="text-sm font-medium">验证码</label>
          <div class="flex gap-2">
            <Input v-if="captchaEnabled" id="captcha" v-model="captchaCode" v-bind="captchaAttrs" class="flex-1" maxlength="16" autocomplete="off" :aria-invalid="Boolean(errors.captchaCode)" :aria-describedby="errors.captchaCode ? 'captcha-error' : undefined" />
            <Button type="button" variant="outline" class="min-w-27 overflow-hidden px-1" aria-label="刷新验证码" :disabled="captchaBusy || isSubmitting" @click="loadCaptcha()">
              <img v-if="captcha?.imageDataUrl && !expired" :src="captcha.imageDataUrl" alt="登录验证码" class="h-8 object-contain">
              <RefreshCw v-else :class="{ 'motion-safe:animate-spin': captchaBusy }" />
            </Button>
          </div>
          <p v-if="captchaError || expired || errors.captchaCode" id="captcha-error" class="text-xs text-danger">
            {{ captchaError || (expired ? '验证码已过期，请刷新' : errors.captchaCode) }}
          </p>
        </div>
        <p v-if="formError" role="alert" class="rounded-md bg-danger/10 px-3 py-2 text-sm text-danger">{{ formError }}</p>
        <Button type="submit" class="mt-2 w-full" :disabled="isSubmitting || !ready">
          {{ isSubmitting ? '登录中…' : '登录' }} <ArrowRight />
        </Button>
      </form>
    </section>
  </main>
</template>
