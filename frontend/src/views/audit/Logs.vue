<script setup lang="ts">
import PageHeader from '@/components/shared/PageHeader.vue'
import Permission from '@/components/shared/Permission.vue'
import AuditTable from './AuditTable.vue'
defineProps<{ title: string }>()
</script>
<template>
  <div class="mx-auto max-w-7xl space-y-5">
    <PageHeader :title="title" description="检索系统操作记录及请求详情" />
    <Permission require="sys:audit:read">
      <AuditTable />
      <template #fallback><p class="text-sm text-muted-foreground">当前角色无审计读取权限。</p></template>
    </Permission>
  </div>
</template>
