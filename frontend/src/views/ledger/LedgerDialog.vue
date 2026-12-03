<script setup lang="ts">
import { ref } from 'vue'
import { ApiError } from '@/api/http'
import { Button } from '@/components/ui/button'
import { Dialog, DialogContent, DialogFooter, DialogTitle } from '@/components/ui/dialog'

const props = defineProps<{ title: string; submitLabel: string; disabled?: boolean; submit: () => Promise<boolean | void> }>()
const open = defineModel<boolean>({ required: true })
const pending = ref(false)
const message = ref('')
const fields = ref<ApiError['fieldErrors']>([])

function update(value: boolean) {
  if (!pending.value) open.value = value
}

async function save() {
  if (pending.value || props.disabled) return
  pending.value = true
  message.value = ''
  fields.value = []
  try {
    if (await props.submit() !== false) open.value = false
  } catch (error) {
    message.value = error instanceof Error ? error.message : '提交失败'
    if (error instanceof ApiError) fields.value = error.fieldErrors
  } finally {
    pending.value = false
  }
}
</script>

<template>
  <Dialog :open="open" @update:open="update">
    <DialogContent class="max-w-3xl" :show-close="!pending" aria-describedby="">
      <DialogTitle class="pr-10 text-lg font-semibold">{{ title }}</DialogTitle>
      <form class="space-y-4" :aria-busy="pending" @submit.prevent="save">
        <fieldset class="min-w-0 space-y-4" :disabled="pending"><slot /></fieldset>
        <div v-if="message" role="alert" class="rounded-lg border border-danger/25 bg-danger/10 p-3 text-sm text-danger">
          {{ message }}
          <ul v-if="fields.length" class="mt-1 list-inside list-disc">
            <li v-for="field in fields" :key="field.field">{{ field.field }} · {{ field.message }}</li>
          </ul>
        </div>
        <DialogFooter>
          <Button type="button" variant="outline" :disabled="pending" @click="update(false)">取消</Button>
          <Button type="submit" :disabled="pending || disabled">{{ pending ? '提交中…' : submitLabel }}</Button>
        </DialogFooter>
      </form>
    </DialogContent>
  </Dialog>
</template>
