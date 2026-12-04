<script setup lang="ts">
import { computed, ref } from 'vue'
import { ledger } from '@/api/ledger'
import type { Schema } from '@/api/types'
import { fieldClass } from '@/lib/admin'
import Input from '@/components/ui/input/Input.vue'
import LedgerDialog from './LedgerDialog.vue'

const props = defineProps<{ ledgerCode: string }>()
const emit = defineEmits<{ closed: [period: Schema<'LedgerPeriod'>] }>()
const open = defineModel<boolean>({ required: true })
const ledgerCode = ref(props.ledgerCode)
const periodType = ref<Schema<'LedgerPeriodType'>>('DAILY')
const periodKey = ref('')
const memo = ref('')
const valid = computed(() => ledgerCode.value.trim() && periodKey.value)
async function close() {
  if (!valid.value) return false
  const period = await ledger.closeLedgerPeriod({
    ledgerCode: ledgerCode.value.trim(), periodType: periodType.value,
    periodKey: periodKey.value, memo: memo.value.trim() || undefined,
  })
  emit('closed', period)
}
</script>

<template>
  <LedgerDialog v-model="open" title="期间封账" submit-label="确认封账" :disabled="!valid" :submit="close">
    <p class="text-sm text-muted-foreground">封账会生成余额快照。若期间包含当前 UTC 时间，该账本将暂停凭证写入，直至进入开放期间。</p>
    <div class="grid gap-3 sm:grid-cols-3">
      <label class="grid gap-1.5 text-sm">账本<Input v-model="ledgerCode" maxlength="64" required /></label>
      <label class="grid gap-1.5 text-sm">期间类型
        <select v-model="periodType" :class="fieldClass" @change="periodKey = ''">
          <option value="DAILY">日结</option>
          <option value="MONTHLY">月结</option>
        </select>
      </label>
      <label class="grid gap-1.5 text-sm">期间键（UTC）
        <Input :key="periodType" v-model="periodKey" :type="periodType === 'DAILY' ? 'date' : 'month'"
          :max="new Date().toISOString().slice(0, periodType === 'DAILY' ? 10 : 7)" required />
      </label>
    </div>
    <label class="grid gap-1.5 text-sm">备注<Input v-model="memo" maxlength="512" /></label>
  </LedgerDialog>
</template>
