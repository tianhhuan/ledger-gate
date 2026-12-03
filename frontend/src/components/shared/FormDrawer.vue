<script setup lang="ts">
import { ref } from 'vue'
import { Button } from '@/components/ui/button'
import { Dialog, DialogContent, DialogDescription, DialogTitle } from '@/components/ui/dialog'

const props = withDefaults(defineProps<{
  title: string
  description?: string
  submitLabel?: string
  inline?: boolean
  onSubmit: () => Promise<void> | void
}>(), { submitLabel: '保存' })
const open = defineModel<boolean>('open', { required: true })
const emit = defineEmits<{ error: [error: unknown] }>()
const pending = ref(false)

function changeOpen(value: boolean) {
  if (!pending.value) open.value = value
}

async function submit() {
  if (pending.value) return
  pending.value = true
  try {
    await props.onSubmit()
    open.value = false
  } catch (error) {
    emit('error', error)
  } finally {
    pending.value = false
  }
}
</script>

<template>
  <form v-if="inline && open" :aria-label="title" :aria-busy="pending"
    class="space-y-4 rounded-lg border border-border bg-background/70 p-4" @submit.prevent="submit">
    <slot :pending="pending" />
    <div class="flex flex-wrap justify-end gap-2">
      <slot name="actions" :pending="pending" :close="() => changeOpen(false)">
        <Button type="button" variant="outline" :disabled="pending" @click="changeOpen(false)">取消</Button>
        <Button type="submit" :disabled="pending">{{ pending ? '提交中…' : submitLabel }}</Button>
      </slot>
    </div>
  </form>
  <Dialog v-else-if="!inline" :open="open" @update:open="changeOpen">
    <DialogContent side="right" :show-close="!pending" :aria-describedby="description ? undefined : ''">
      <header class="shrink-0 border-b border-border px-5 py-5 pr-14">
        <DialogTitle class="text-lg font-semibold">{{ title }}</DialogTitle>
        <DialogDescription v-if="description" class="mt-1 text-sm text-muted-foreground">{{ description }}</DialogDescription>
      </header>
      <form class="flex min-h-0 flex-1 flex-col" :aria-busy="pending" @submit.prevent="submit">
        <div class="min-h-0 flex-1 space-y-4 overflow-y-auto p-5"><slot :pending="pending" /></div>
        <footer class="flex shrink-0 justify-end gap-2 border-t border-border p-4">
          <slot name="actions" :pending="pending" :close="() => changeOpen(false)">
            <Button type="button" variant="outline" :disabled="pending" @click="changeOpen(false)">取消</Button>
            <Button type="submit" :disabled="pending">{{ pending ? '提交中…' : submitLabel }}</Button>
          </slot>
        </footer>
      </form>
    </DialogContent>
  </Dialog>
</template>
