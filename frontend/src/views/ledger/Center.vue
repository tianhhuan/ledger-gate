<script setup lang="ts">
import { computed } from 'vue'
import { ledger } from '@/api/ledger'
import { usePermission } from '@/composables/usePermission'
import { useAdminData } from '@/composables/useAdminData'
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs'
import PageHeader from '@/components/shared/PageHeader.vue'
import LoadError from '@/components/shared/LoadError.vue'
import Accounts from './Accounts.vue'
import Transactions from './Transactions.vue'
import Holds from './Holds.vue'
import AssetsReconcile from './AssetsReconcile.vue'
import { permissions as p } from './shared'

const { can } = usePermission()
const tabs = computed(() => [
  { id: 'accounts', title: '账户总览', component: Accounts, allowed: can([p.accounts, p.accountWrite], 'any') },
  { id: 'transactions', title: '复式凭证流水', component: Transactions, allowed: can([p.transactions, p.post], 'any') },
  { id: 'holds', title: '预占冻结监控', component: Holds, allowed: can(p.holds) },
  { id: 'assets', title: '资产与账实对账', component: AssetsReconcile, allowed: can([p.assets, p.assetWrite, p.reconcile], 'any') },
].filter(tab => tab.allowed))

const { data: assets, error, refresh, pending } = useAdminData('ledger-assets', ledger.assets, () => can(p.assets))
</script>

<template>
  <div class="min-w-0 space-y-5">
    <PageHeader title="账本中心" />
    <LoadError :message="error" :retry="refresh" />
    <Tabs v-if="tabs.length" :key="tabs.map(tab => tab.id).join(',')" :default-value="tabs[0]?.id" class="min-w-0 space-y-4">
      <TabsList aria-label="账本中心工作台" class="h-auto max-w-full flex-wrap">
        <TabsTrigger v-for="tab in tabs" :key="tab.id" :value="tab.id">{{ tab.title }}</TabsTrigger>
      </TabsList>
      <TabsContent v-for="tab in tabs" :key="tab.id" :value="tab.id" class="min-w-0">
        <component :is="tab.component" :assets="assets ?? []" :assets-pending="pending" @refresh-assets="refresh" />
      </TabsContent>
    </Tabs>
    <p v-else class="rounded-xl border border-border bg-card p-5 text-sm text-muted-foreground">当前账号没有账本工作台访问权限。</p>
  </div>
</template>
