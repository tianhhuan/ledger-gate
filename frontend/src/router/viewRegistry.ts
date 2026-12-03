import type { Component } from 'vue'

export const viewRegistry: Record<string, () => Promise<Component>> = {
  'dashboard/summary': () => import('@/views/dashboard/Summary.vue').then(module => module.default),
  'ledger/center': () => import('@/views/ledger/Center.vue').then(module => module.default),
  'users/list': () => import('@/views/users/List.vue').then(module => module.default),
  'depts/list': () => import('@/views/depts/List.vue').then(module => module.default),
  'roles/list': () => import('@/views/roles/List.vue').then(module => module.default),
  'menus/list': () => import('@/views/menus/List.vue').then(module => module.default),
  'dicts/list': () => import('@/views/dicts/List.vue').then(module => module.default),
  'audit/logs': () => import('@/views/audit/Logs.vue').then(module => module.default),
  'monitor/sessions': () => import('@/views/monitor/Sessions.vue').then(module => module.default),
  'monitor/events': () => import('@/views/monitor/Events.vue').then(module => module.default),
  'configs/list': () => import('@/views/configs/List.vue').then(module => module.default),
  'gw/dashboard': () => import('@/views/gw/GwDashboard.vue').then(module => module.default),
  'gw/catalog': () => import('@/views/gw/GwCatalog.vue').then(module => module.default),
  'gw/my-keys': () => import('@/views/gw/GwMyKeys.vue').then(module => module.default),
  'gw/providers': () => import('@/views/gw/GwProviders.vue').then(module => module.default),
  'gw/budgets': () => import('@/views/gw/GwBudgets.vue').then(module => module.default),
  'gw/approvals': () => import('@/views/gw/GwApprovals.vue').then(module => module.default),
  'gw/logs-playground': () => import('@/views/gw/GwLogsPlayground.vue').then(module => module.default),
  'gw/finops': () => import('@/views/gw/GwFinOps.vue').then(module => module.default),
  'gw/alerts': () => import('@/views/gw/GwAlerts.vue').then(module => module.default),
}
