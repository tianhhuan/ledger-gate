<script setup lang="ts">
import { computed, h, reactive, ref } from 'vue'
import { Plus, Search } from '@lucide/vue'
import { toast } from 'vue-sonner'
import { ledger } from '@/api/ledger'
import type { Query, Schema } from '@/api/types'
import { actions, fieldClass, idOf, runAction } from '@/lib/admin'
import { cn } from '@/lib/utils'
import { usePermission } from '@/composables/usePermission'
import { confirm } from '@/components/shared/confirm'
import { Button } from '@/components/ui/button'
import { Dialog, DialogContent, DialogDescription, DialogTitle } from '@/components/ui/dialog'
import Input from '@/components/ui/input/Input.vue'
import DataTable from '@/components/shared/DataTable.vue'
import LoadError from '@/components/shared/LoadError.vue'
import StatusBadge from '@/components/shared/StatusBadge.vue'
import TablePager from '@/components/shared/TablePager.vue'
import PostingRuleEditor from './PostingRuleEditor.vue'
import PostingRuleExecuteDialog from './PostingRuleExecuteDialog.vue'
import AccountCode from './AccountCode.vue'
import { column, label, optional, permissions as p, useLedgerPage } from './shared'
import type { Assets } from './shared'

type Rule = Schema<'LedgerPostingRule'>
type RuleQuery = Query<'listLedgerPostingRules'>
defineProps<{ assets: Assets; assetsPending?: boolean }>()
const emit = defineEmits<{ 'view-posting': [Schema<'LedgerTransactionDetail'>] }>()
const { can } = usePermission()
const filters = reactive({ ledger: '', status: '', keyword: '' })
const table = useLedgerPage<Omit<RuleQuery, 'size'>, Rule>(
  ({ page, pageSize, ...filter }, signal) => ledger.postingRules({ ...filter, page, size: pageSize }, signal),
  () => can(p.rules),
)
const { data, pending, error, pager } = table
function apply() {
  table.apply({
    ledgerCode: optional(filters.ledger), keyword: optional(filters.keyword),
    enabled: filters.status ? filters.status === 'enabled' : undefined,
  })
}

const editor = ref(false)
const editing = ref<Rule>()
const viewing = ref<Rule>()
const executing = ref<Rule>()
const busy = ref(false)
function create() {
  editing.value = undefined
  editor.value = true
}

async function openRule(row: Rule, mode: 'view' | 'edit' | 'preview') {
  if (busy.value) return
  busy.value = true
  try {
    const rule = await ledger.postingRule(row)
    if (mode === 'view') viewing.value = rule
    else if (mode === 'preview') executing.value = rule
    else {
      editing.value = rule
      editor.value = true
    }
  } catch (error) {
    toast.error(error instanceof Error ? error.message : '无法加载模板')
  } finally {
    busy.value = false
  }
}

async function changeEnabled(rule: Rule) {
  if (busy.value) return
  busy.value = true
  const action = rule.enabled ? '停用' : '启用'
  try {
    if (await confirm({ title: `确认${action}模板？`, description: rule.name, confirmLabel: action })) {
      await runAction(() => ledger.postingRuleEnabled(rule, { enabled: !rule.enabled }), table.refresh, `已${action}`)
    }
  } finally {
    busy.value = false
  }
}

const columns = computed(() => [
  column<Rule>('ruleCode', '模板编码', row => h(AccountCode, { code: row.ruleCode })),
  column<Rule>('name', '名称', row => row.name),
  column<Rule>('ledger', '账本', row => row.ledgerCode),
  column<Rule>('asset', '资产', row => row.assetCode),
  column<Rule>('type', '交易类型', row => label(row.txType)),
  column<Rule>('legs', '分录腿', row => {
    const debits = row.legs.filter(leg => leg.direction === 'DEBIT').length
    return `借 ${debits} · 贷 ${row.legs.length - debits}`
  }),
  column<Rule>('version', '版本', row => h('span', { class: 'tabular-nums' }, String(row.version))),
  column<Rule>('enabled', '状态', row => h(StatusBadge,
    { label: row.enabled ? '启用' : '停用', colorTag: row.enabled ? 'success' : undefined })),
  actions<Rule>(row => [
    { label: '查看', disabled: busy.value, run: () => openRule(row, 'view') },
    { label: '编辑', disabled: busy.value, permission: p.ruleWrite, run: () => openRule(row, 'edit') },
    { label: can(p.ruleExecute) && row.enabled ? '试算与执行' : '试算', disabled: busy.value, run: () => openRule(row, 'preview') },
    { label: row.enabled ? '停用' : '启用', disabled: busy.value, permission: p.ruleWrite, run: () => changeEnabled(row) },
  ], true),
])
</script>

<template>
  <div class="space-y-3">
    <template v-if="can(p.rules)">
      <LoadError :message="error" :retry="table.refresh" />
      <DataTable :data="data?.items ?? []" :columns="columns" :get-row-id="idOf" :loading="pending" label="记账模板">
        <template #toolbar>
          <form class="flex min-w-0 flex-wrap items-center gap-2" aria-label="筛选记账模板" @submit.prevent="apply">
            <Input v-model="filters.ledger" aria-label="账本" placeholder="账本编码" maxlength="64" class="h-8 w-28" />
            <select v-model="filters.status" :class="cn(fieldClass, 'h-8 px-2')" aria-label="状态" @change="apply">
              <option value="">全部状态</option><option value="enabled">启用</option><option value="disabled">停用</option>
            </select>
            <Input v-model="filters.keyword" aria-label="关键词" placeholder="模板编码或名称" maxlength="128" class="h-8 w-40" />
            <Button type="submit" variant="secondary" size="sm" :disabled="pending"><Search /> 查询</Button>
            <Button v-if="can(p.ruleWrite)" type="button" size="sm" class="ms-auto" @click="create"><Plus /> 新建模板</Button>
          </form>
        </template>
        <template #footer><TablePager v-bind="pager" @page="table.setPage" @size="table.setSize" /></template>
      </DataTable>
    </template>
    <div v-else class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-border bg-card p-4">
      <p class="text-sm text-muted-foreground">查看模板列表和试算需要模板读取权限。</p>
      <Button v-if="can(p.ruleWrite)" type="button" size="sm" @click="create"><Plus /> 新建模板</Button>
    </div>

    <PostingRuleEditor v-if="editor" v-model="editor" :rule="editing" :assets="assets" :ledger-code="filters.ledger" @saved="table.refresh" />
    <PostingRuleExecuteDialog v-if="executing" :rule="executing" :assets="assets" :assets-pending="assetsPending"
      @close="executing = undefined" @refresh="table.refresh"
      @view-posting="posting => { executing = undefined; emit('view-posting', posting) }" />
    <Dialog :open="!!viewing" @update:open="open => { if (!open) viewing = undefined }">
      <DialogContent v-if="viewing" class="max-w-2xl">
        <DialogTitle>{{ viewing.name }}</DialogTitle>
        <DialogDescription class="text-sm text-muted-foreground">
          {{ viewing.ledgerCode }} · {{ viewing.ruleCode }} · {{ viewing.assetCode }} · {{ label(viewing.txType) }} · 版本 {{ viewing.version }} · {{ viewing.enabled ? '启用' : '停用' }}
        </DialogDescription>
        <p v-if="viewing.description" class="whitespace-pre-wrap break-words text-sm">{{ viewing.description }}</p>
        <ol class="divide-y divide-border rounded-lg border border-border bg-card">
          <li v-for="leg in viewing.legs" :key="leg.legOrder" class="space-y-1 px-3 py-2 text-sm">
            <div class="flex flex-wrap gap-x-3 gap-y-1">
              <span class="tabular-nums">{{ leg.legOrder }} · {{ label(leg.direction) }}</span>
              <span>{{ leg.accountResolver === 'PARAM' ? '参数' : '固定' }} · <AccountCode :code="leg.accountRef" /></span>
              <span>{{ leg.calcMode === 'RATIO' ? `${leg.ratioNumerator}/${leg.ratioDenominator}` : leg.calcMode === 'FULL' ? '全额' : '余数' }}</span>
            </div>
            <p v-if="leg.memoTemplate != null" class="break-words text-xs text-muted-foreground">{{ leg.memoTemplate }}</p>
          </li>
        </ol>
      </DialogContent>
    </Dialog>
  </div>
</template>
