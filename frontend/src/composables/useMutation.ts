import { readonly, ref, shallowRef } from 'vue'
import { toast } from 'vue-sonner'
import { ApiError } from '@/api/http'
import type { Schema } from '@/api/types'

interface MutationOptions {
  successMessage?: string | false
  errorMessage?: string | false
}

export function useMutation<Input, Output>(
  execute: (input: Input) => Promise<Output>,
  options: MutationOptions = {},
) {
  const pending = ref(false)
  const error = shallowRef<unknown>()
  const fieldErrors = shallowRef<Schema<'FieldError'>[]>([])
  let active: Promise<Output> | undefined

  function mutate(input: Input) {
    if (active) return active
    pending.value = true
    fieldErrors.value = []
    error.value = undefined
    active = Promise.resolve().then(() => execute(input)).then(result => {
      if (options.successMessage !== false) toast.success(options.successMessage ?? '操作成功')
      return result
    }).catch((failure: unknown) => {
      error.value = failure
      if (failure instanceof ApiError) fieldErrors.value = failure.fieldErrors
      if (options.errorMessage !== false) {
        toast.error(options.errorMessage ?? (failure instanceof Error ? failure.message : '操作失败'))
      }
      throw failure
    }).finally(() => {
      active = undefined
      pending.value = false
    })
    return active
  }

  return { mutate, pending: readonly(pending), error: readonly(error), fieldErrors: readonly(fieldErrors) }
}
