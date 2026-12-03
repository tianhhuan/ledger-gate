import { ref } from 'vue'
import { useForm } from 'vee-validate'
import type { GenericObject } from 'vee-validate'
import { toast } from 'vue-sonner'
import { z } from 'zod'
import { ApiError } from '@/api/http'

export const requiredText = (max: number) => z.string().trim().min(1, '此项必填').max(max, `最多 ${max} 个字符`)
export const code = requiredText(64).regex(/^[A-Za-z][A-Za-z0-9_-]*$/, '以字母开头，仅使用字母、数字、下划线或短横线')
export const sortOrder = z.number().int().min(0).max(4294967295)
export const password = z.string().min(8, '密码至少 8 个字符')
  .refine(value => new TextEncoder().encode(value).length <= 72, '密码最多 72 个 UTF-8 字节')
export const gender = z.enum(['UNKNOWN', 'MALE', 'FEMALE'])
export const contactFields = {
  nickname: requiredText(100),
  email: z.union([z.literal(''), z.email('请输入有效的电子邮箱').max(254)]),
  phone: z.string().trim().max(32),
  gender,
}

class InvalidForm extends Error {}

export function useEditor<Fields extends GenericObject>(initial: Fields) {
  type Options = NonNullable<Parameters<typeof useForm<Fields>>[0]>
  const { values, errors, defineField, resetForm, setFieldError } = useForm<Fields>({ initialValues: initial as Options['initialValues'] })
  const fieldError = (key: string, message?: string) => setFieldError(key as Parameters<typeof setFieldError>[0], message)
  const pending = ref(false)
  const failure = ref('')

  function reset(fields: Fields = initial) {
    resetForm({ values: fields as Options['initialValues'] ?? undefined }, { force: true })
    failure.value = ''
  }

  async function submit<Output>(schema: z.ZodType<Output>, save: (value: Output) => Promise<void>, success = '已保存', beforeSave?: () => Promise<boolean>) {
    if (pending.value) return
    for (const key of Object.keys(errors.value)) fieldError(key)
    failure.value = ''
    const parsed = schema.safeParse(values)
    if (!parsed.success) {
      for (const issue of parsed.error.issues) {
        const key = issue.path[0]
        if (typeof key === 'string') fieldError(key, issue.message)
        else failure.value = issue.message
      }
      throw new InvalidForm()
    }
    pending.value = true
    try {
      if (beforeSave && !await beforeSave()) throw new InvalidForm()
      await save(parsed.data)
      toast.success(success)
    } catch (error) {
      if (error instanceof InvalidForm) throw error
      failure.value = error instanceof Error ? error.message : '保存失败'
      if (error instanceof ApiError && error.fieldErrors.length) {
        let mapped = 0
        for (const item of error.fieldErrors) {
          const field = item.field.replace(/^\//, '').split(/[./\[]/, 1)[0]
          if (!field || !Object.hasOwn(values, field)) continue
          fieldError(field, item.message)
          mapped++
        }
        if (mapped === error.fieldErrors.length) failure.value = ''
      }
      throw error
    } finally {
      pending.value = false
    }
  }

  return { errors, defineField, reset, submit, failure }
}
