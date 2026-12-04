<script setup lang="ts">
import { computed, ref } from 'vue'
import { Plus } from '@lucide/vue'
import { ledger } from '@/api/ledger'
import type { Schema } from '@/api/types'
import { usePermission } from '@/composables/usePermission'
import { useAdminData } from '@/composables/useAdminData'
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs'
import { Button } from '@/components/ui/button'
import PageHeader from '@/components/shared/PageHeader.vue'
import LoadError from '@/components/shared/LoadError.vue'
import Accounts from './Accounts.vue'
import Transactions from './Transactions.vue'
import Holds from './Holds.vue'
import AssetsReconcile from './AssetsReconcile.vue'
import PostingRules from './PostingRules.vue'
import PeriodsTrialBalance from './PeriodsTrialBalance.vue'
import { permissions as p } from './shared'

const { can } = usePermission()
const accounts = ref<InstanceType<typeof Accounts>>()
const transactions = ref<InstanceType<typeof Transactions>>()
const assetPanel = ref<InstanceType<typeof AssetsReconcile>>()
const selectedTab = ref<string | number>()
const posted = ref<Schema<'LedgerTransactionDetail'>>()
function viewPosting(posting: Schema<'LedgerTransactionDetail'>) {
  posted.value = posting
  selectedTab.value = 'transactions'
}
const tabs = computed(() => [
  { id: 'accounts', title: '账户总览', allowed: can([p.accounts, p.accountWrite], 'any'),
    create: can(p.accountWrite) && { label: '新建账户', run: () => accounts.value?.openCreate() } },
  { id: 'transactions', title: '复式凭证流水', allowed: can([p.transactions, p.post], 'any'),
    create: can(p.post) && { label: '手工过账', run: () => transactions.value?.openCreate() } },
  { id: 'holds', title: '预占冻结监控', allowed: can([p.holds, p.release], 'any') },
  { id: 'assets', title: '资产与账实对账', allowed: can([p.assets, p.assetWrite, p.reconcile], 'any'),
    create: can(p.assetWrite) && { label: '新增资产', run: () => assetPanel.value?.openCreate() } },
  { id: 'rules', title: '记账模板', allowed: can([p.rules, p.ruleWrite, p.ruleExecute], 'any') },
  { id: 'periods', title: '期间与试算', allowed: can([p.periods, p.periodManage], 'any') },
].filter(tab => tab.allowed))
const activeTab = computed(() => tabs.value.find(tab => tab.id === selectedTab.value) ?? tabs.value[0])

const { data: assets, error, refresh, pending } = useAdminData('ledger-assets', ledger.assets, () => can(p.assets))
const panelProps = computed(() => ({ assets: assets.value ?? [], assetsPending: pending.value }))
</script>

<template>
  <div class="min-w-0 space-y-3">
    <PageHeader title="账本中心" description="复式总账账户、不可篡改凭证流水、预占冻结与账实核对">
      <Button v-if="activeTab?.create" type="button" @click="activeTab.create.run()"><Plus /> {{ activeTab.create.label }}</Button>
    </PageHeader>
    <Tabs v-if="activeTab" :model-value="activeTab.id" class="min-w-0 space-y-3" @update:model-value="selectedTab = $event">
      <TabsList aria-label="账本中心工作台" class="h-auto max-w-full flex-wrap">
        <TabsTrigger v-for="tab in tabs" :key="tab.id" :value="tab.id">{{ tab.title }}</TabsTrigger>
      </TabsList>
      <LoadError :message="error" :retry="refresh" />
      <TabsContent v-if="tabs.some(tab => tab.id === 'accounts')" value="accounts" class="min-w-0">
        <Accounts ref="accounts" v-bind="panelProps" />
      </TabsContent>
      <TabsContent v-if="tabs.some(tab => tab.id === 'transactions')" value="transactions" class="min-w-0">
        <Transactions ref="transactions" v-bind="panelProps" :posted="posted" @close-posted="posted = undefined" />
      </TabsContent>
      <TabsContent v-if="tabs.some(tab => tab.id === 'holds')" value="holds" class="min-w-0">
        <Holds v-bind="panelProps" />
      </TabsContent>
      <TabsContent v-if="tabs.some(tab => tab.id === 'assets')" value="assets" class="min-w-0">
        <AssetsReconcile ref="assetPanel" v-bind="panelProps" @refresh-assets="refresh" />
      </TabsContent>
      <TabsContent v-if="tabs.some(tab => tab.id === 'rules')" value="rules" class="min-w-0">
        <PostingRules v-bind="panelProps" @view-posting="viewPosting" />
      </TabsContent>
      <TabsContent v-if="tabs.some(tab => tab.id === 'periods')" value="periods" class="min-w-0">
        <PeriodsTrialBalance v-bind="panelProps" />
      </TabsContent>
    </Tabs>
    <p v-else class="rounded-xl border border-border bg-card p-5 text-sm text-muted-foreground">当前账号没有账本工作台访问权限。</p>
  </div>
</template>
