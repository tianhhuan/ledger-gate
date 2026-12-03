<script setup lang="ts">
import { useForm } from 'vee-validate'
import { z } from 'zod'
import { ledger } from '@/api/ledger'
import { fieldClass } from '@/lib/admin'
import Input from '@/components/ui/input/Input.vue'
import LedgerDialog from './LedgerDialog.vue'
import { accountTypes, label, optional, policies } from './shared'
import type { Assets } from './shared'

const props = defineProps<{ assets: Assets; ledgerCode: string }>()
const emit = defineEmits<{ saved: [] }>()
const open = defineModel<boolean>({ required: true })

const schema = z.object({
  ledgerCode: z.string().trim().min(1, '请输入账套').max(64),
  accountCode: z.string().trim().min(1, '请输入账户编码').max(128),
  name: z.string().trim().min(1, '请输入账户名称').max(128),
  assetCode: z.string().trim().min(1, '请选择资产').max(32),
  accountType: z.enum(accountTypes),
  normalSide: z.enum(['DEBIT', 'CREDIT']),
  overdraftPolicy: z.enum(policies),
  ownerType: z.string().trim().max(32),
  ownerId: z.string().trim().max(64),
}).refine(values => Boolean(values.ownerType) === Boolean(values.ownerId), {
  path: ['ownerId'], message: '主体类型与主体编号需要同时填写',
})
const { defineField, errors, handleSubmit, setErrors } = useForm<z.infer<typeof schema>>({
  initialValues: {
    ledgerCode: props.ledgerCode, accountCode: '', name: '', assetCode: '', accountType: 'ASSET',
    normalSide: 'DEBIT', overdraftPolicy: 'FORBID', ownerType: '', ownerId: '',
  },
})
const [ledgerCode] = defineField('ledgerCode')
const [accountCode] = defineField('accountCode')
const [name] = defineField('name')
const [assetCode] = defineField('assetCode')
const [accountType] = defineField('accountType')
const [normalSide] = defineField('normalSide')
const [policy] = defineField('overdraftPolicy')
const [ownerType] = defineField('ownerType')
const [ownerId] = defineField('ownerId')

const save = handleSubmit(async form => {
  const result = schema.safeParse(form)
  if (!result.success) {
    setErrors(Object.fromEntries(result.error.issues.map(issue => [issue.path.join('.'), issue.message])))
    return false
  }
  await ledger.createAccount({
    ...result.data, ownerType: optional(result.data.ownerType), ownerId: optional(result.data.ownerId),
  })
  emit('saved')
  return true
})
</script>

<template>
  <LedgerDialog v-model="open" title="新建账户" submit-label="开户" :submit="async () => (await save()) === true">
    <div class="grid gap-4 sm:grid-cols-2 [&_label]:grid [&_label]:gap-1.5 [&_label]:text-sm">
      <label>账套<Input v-model="ledgerCode" maxlength="64" /></label>
      <label>账户编码<Input v-model="accountCode" maxlength="128" /></label>
      <label>账户名称<Input v-model="name" maxlength="128" /></label>
      <label>资产
        <select v-if="assets.length" v-model="assetCode" :class="fieldClass">
          <option value="">请选择资产</option>
          <option v-for="asset in assets" :key="asset.assetCode" :value="asset.assetCode" :disabled="!asset.enabled">{{ asset.assetCode }} · {{ asset.name }}</option>
        </select>
        <Input v-else v-model="assetCode" maxlength="32" placeholder="资产编码" />
      </label>
      <label>账户类型
        <select v-model="accountType" :class="fieldClass" @change="normalSide = ['ASSET', 'EXPENSE'].includes(accountType) ? 'DEBIT' : 'CREDIT'">
          <option v-for="type in accountTypes" :key="type" :value="type">{{ label(type) }}</option>
        </select>
      </label>
      <label>余额方向<select v-model="normalSide" :class="fieldClass"><option value="DEBIT">借</option><option value="CREDIT">贷</option></select></label>
      <label>透支策略<select v-model="policy" :class="fieldClass"><option v-for="item in policies" :key="item" :value="item">{{ label(item) }}</option></select></label>
      <label>主体类型（选填）<Input v-model="ownerType" maxlength="32" /></label>
      <label>主体编号（选填）<Input v-model="ownerId" maxlength="64" /></label>
    </div>
    <ul v-if="Object.keys(errors).length" role="alert" class="space-y-1 text-sm text-danger">
      <li v-for="(message, field) in errors" :key="field">{{ message }}</li>
    </ul>
  </LedgerDialog>
</template>
