<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import { Camera, KeyRound, Pencil } from '@lucide/vue'
import { toast } from 'vue-sonner'
import { z } from 'zod'
import { profileApi } from '@/api/profile'
import type { Schema } from '@/api/types'
import { contactFields, password, useEditor } from '@/composables/useEditor'
import { useAuthStore } from '@/stores/auth'
import { fieldClass } from '@/lib/admin'
import { Button } from '@/components/ui/button'
import Input from '@/components/ui/input/Input.vue'
import FieldLabel from '@/components/shared/FieldLabel.vue'
import FormDrawer from '@/components/shared/FormDrawer.vue'
import LoadError from '@/components/shared/LoadError.vue'
import PageHeader from '@/components/shared/PageHeader.vue'
import AuditTable from '@/views/audit/AuditTable.vue'

const auth = useAuthStore()
const profile = computed(() => auth.user?.profile)
const names: Record<Schema<'Gender'>, string> = { UNKNOWN: '未设置', MALE: '男', FEMALE: '女' }
const infoOpen = ref(false)
const auditRevision = ref(0)
const info = useEditor({ nickname: '', email: '', phone: '', gender: 'UNKNOWN' as Schema<'Gender'> })
const { errors, failure } = info
const [nickname] = info.defineField('nickname')
const [email] = info.defineField('email')
const [phone] = info.defineField('phone')
const [gender] = info.defineField('gender')
function edit() {
  const row = profile.value
  if (!row) return
  info.reset({ nickname: row.nickname, email: row.email ?? '', phone: row.phone ?? '', gender: row.gender })
  infoOpen.value = true
}
const save = () => info.submit(z.object(contactFields), async values => {
  const session = auth.sessionId
  const updated = await profileApi.update({ ...values, email: values.email || null, phone: values.phone || null })
  auth.applyProfile(session, updated)
  auditRevision.value++
}, '个人资料已更新')

const avatarInput = ref<HTMLInputElement>()
const preview = ref('')
const uploading = ref(false)
const uploadError = ref('')
const avatar = computed(() => preview.value || (profile.value?.avatarUrl?.startsWith('/avatars/') ? profile.value.avatarUrl : undefined))
function clearPreview() {
  if (preview.value) URL.revokeObjectURL(preview.value)
  preview.value = ''
}
async function upload(event: Event) {
  const input = event.target as HTMLInputElement
  const image = input.files?.[0]
  input.value = ''
  if (!image || uploading.value) return
  uploadError.value = ''
  if (!['image/jpeg', 'image/png', 'image/webp'].includes(image.type) || image.size > 5 * 1024 * 1024) {
    uploadError.value = '请选择不超过 5 MiB 的 JPEG、PNG 或 WebP 图片'
    return
  }
  const session = auth.sessionId
  preview.value = URL.createObjectURL(image)
  uploading.value = true
  try {
    const updated = await profileApi.avatar(image)
    if (profile.value) auth.applyProfile(session, { ...profile.value, ...updated })
    auditRevision.value++
    toast.success('头像已更新')
  } catch (error) {
    uploadError.value = error instanceof Error ? error.message : '头像上传失败'
  } finally {
    clearPreview()
    uploading.value = false
  }
}
onBeforeUnmount(clearPreview)

const passwordOpen = ref(false)
const passwordEditor = useEditor({ currentPassword: '', newPassword: '', confirmPassword: '' })
const { errors: passwordErrors, failure: passwordFailure } = passwordEditor
const [currentPassword] = passwordEditor.defineField('currentPassword')
const [newPassword] = passwordEditor.defineField('newPassword')
const [confirmPassword] = passwordEditor.defineField('confirmPassword')
const passwordSchema = z.object({
  currentPassword: z.string().min(1, '请输入当前密码').refine(value => new TextEncoder().encode(value).length <= 72, '密码最多 72 个 UTF-8 字节'),
  newPassword: password,
  confirmPassword: z.string(),
}).refine(values => values.currentPassword !== values.newPassword, { path: ['newPassword'], message: '新密码应与当前密码不同' })
  .refine(values => values.newPassword === values.confirmPassword, { path: ['confirmPassword'], message: '两次输入的新密码不一致' })

function editPassword() {
  passwordEditor.reset()
  passwordOpen.value = true
}
const savePassword = () => passwordEditor.submit(passwordSchema, async ({ currentPassword, newPassword }) => {
  const session = auth.sessionId
  await profileApi.changePassword({ currentPassword, newPassword })
  if (auth.sessionId === session) auth.expire()
}, '密码已修改，请重新登录')
</script>

<template>
  <div class="mx-auto max-w-6xl space-y-6">
    <PageHeader title="个人中心" />
    <div v-if="profile" class="grid gap-4 lg:grid-cols-[minmax(0,1fr)_18rem]">
      <section class="rounded-xl border border-border bg-card p-5 shadow-panel sm:p-6">
        <div class="flex flex-wrap items-center justify-between gap-4">
          <div class="flex min-w-0 items-center gap-4">
            <img v-if="avatar" :src="avatar" alt="个人头像" class="size-16 shrink-0 rounded-full object-cover" />
            <div v-else class="grid size-16 shrink-0 place-items-center rounded-full bg-accent text-xl font-semibold text-accent-foreground">{{ Array.from(profile.nickname)[0] }}</div>
            <div class="min-w-0">
              <h2 class="truncate text-lg font-semibold">{{ profile.nickname }}</h2>
              <p class="truncate text-sm text-muted-foreground">{{ profile.username }}</p>
            </div>
          </div>
          <div class="flex flex-wrap gap-2">
            <input ref="avatarInput" type="file" hidden accept="image/jpeg,image/png,image/webp" aria-label="头像文件" @change="upload" />
            <Button type="button" variant="outline" size="sm" :disabled="uploading" @click="avatarInput?.click()"><Camera />{{ uploading ? '上传中…' : '更换头像' }}</Button>
            <Button type="button" variant="outline" size="sm" :disabled="uploading" @click="edit"><Pencil /> 编辑资料</Button>
          </div>
        </div>
        <LoadError class="mt-4" :message="uploadError" />
        <dl class="mt-5 grid grid-cols-2 gap-4 border-t border-border pt-5 sm:grid-cols-3">
          <div class="min-w-0"><dt class="text-xs text-muted-foreground">邮箱</dt><dd class="mt-1 break-all text-sm">{{ profile.email || '—' }}</dd></div>
          <div class="min-w-0"><dt class="text-xs text-muted-foreground">手机号</dt><dd class="mt-1 break-all text-sm tabular-nums">{{ profile.phone || '—' }}</dd></div>
          <div><dt class="text-xs text-muted-foreground">性别</dt><dd class="mt-1 text-sm">{{ names[profile.gender] }}</dd></div>
        </dl>
      </section>
      <section class="flex flex-col items-start gap-3 rounded-xl border border-border bg-card p-5 shadow-panel sm:p-6">
        <KeyRound class="size-5 text-accent-foreground" aria-hidden="true" />
        <div><h2 class="font-semibold">账号安全</h2><p class="mt-1 text-sm text-muted-foreground">修改密码后，已有会话将退出。</p></div>
        <Button type="button" variant="outline" size="sm" class="mt-auto" :disabled="uploading" @click="editPassword">修改密码</Button>
      </section>
    </div>
    <section class="space-y-3">
      <h2 class="font-semibold">我的操作记录</h2>
      <AuditTable personal :revision="auditRevision" />
    </section>
    <FormDrawer v-model:open="infoOpen" title="编辑个人资料" :on-submit="save">
      <LoadError :message="failure" />
      <FieldLabel label="昵称" for-id="profile-nickname" :error="errors.nickname"><Input id="profile-nickname" v-model="nickname" /></FieldLabel>
      <FieldLabel label="邮箱" for-id="profile-email" :error="errors.email"><Input id="profile-email" v-model="email" inputmode="email" /></FieldLabel>
      <FieldLabel label="手机号" for-id="profile-phone" :error="errors.phone"><Input id="profile-phone" v-model="phone" type="tel" /></FieldLabel>
      <FieldLabel label="性别" for-id="profile-gender" :error="errors.gender">
        <select id="profile-gender" v-model="gender" :class="fieldClass"><option v-for="(label, key) in names" :key="key" :value="key">{{ label }}</option></select>
      </FieldLabel>
    </FormDrawer>
    <FormDrawer v-model:open="passwordOpen" title="修改密码" :on-submit="savePassword">
      <LoadError :message="passwordFailure" />
      <FieldLabel label="当前密码" for-id="profile-current-password" :error="passwordErrors.currentPassword"><Input id="profile-current-password" v-model="currentPassword" type="password" autocomplete="current-password" /></FieldLabel>
      <FieldLabel label="新密码" for-id="profile-new-password" :error="passwordErrors.newPassword"><Input id="profile-new-password" v-model="newPassword" type="password" autocomplete="new-password" /></FieldLabel>
      <FieldLabel label="确认新密码" for-id="profile-confirm-password" :error="passwordErrors.confirmPassword"><Input id="profile-confirm-password" v-model="confirmPassword" type="password" autocomplete="new-password" /></FieldLabel>
    </FormDrawer>
  </div>
</template>
