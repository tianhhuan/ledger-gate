import { http } from './http'
import type { Body, Path, Query, Result } from './types'

const root = '/api/v1/gw'
const enc = (value: string) => encodeURIComponent(value)
const providerKeysUrl = (providerId: string) => `${root}/providers/${enc(providerId)}/keys`
const providerKeyUrl = (providerId: string, keyId: string) => `${providerKeysUrl(providerId)}/${enc(keyId)}`

function buildQuery(params: Record<string, unknown>): string {
  const sp = new URLSearchParams()
  for (const [k, v] of Object.entries(params)) {
    if (v !== undefined && v !== null && v !== '') sp.set(k, String(v))
  }
  const qs = sp.toString()
  return qs ? `?${qs}` : ''
}

export const gwApi = {
  // Providers
  listProviders: (params: Query<'gwListProviders'> = {}, signal?: AbortSignal) =>
    http<Result<'gwListProviders'>>({ url: `${root}/providers`, params, signal }),
  createProvider: (data: Body<'gwCreateProvider'>) =>
    http<Result<'gwCreateProvider'>>({ url: `${root}/providers`, method: 'POST', data }),
  getProvider: ({ id }: Path<'gwGetProvider'>, signal?: AbortSignal) =>
    http<Result<'gwGetProvider'>>({ url: `${root}/providers/${enc(id)}`, signal }),
  updateProvider: ({ id }: Path<'gwUpdateProvider'>, data: Body<'gwUpdateProvider'>) =>
    http<Result<'gwUpdateProvider'>>({ url: `${root}/providers/${enc(id)}`, method: 'PUT', data }),
  deleteProvider: ({ id }: Path<'gwDeleteProvider'>) =>
    http<Result<'gwDeleteProvider'>>({ url: `${root}/providers/${enc(id)}`, method: 'DELETE' }),
  testProvider: ({ id }: Path<'gwTestProvider'>) =>
    http<Result<'gwTestProvider'>>({ url: `${root}/providers/${enc(id)}/test`, method: 'POST' }),
  discoverProviderModels: (
    { providerId }: Path<'discoverGwProviderModels'>,
    params?: { providerKeyId?: string },
  ) =>
    http<Result<'discoverGwProviderModels'>>({
      url: `${root}/providers/${enc(providerId)}/discover-models`,
      method: 'POST',
      ...(params?.providerKeyId ? { params } : {}),
    }),

  listProviderKeys: ({ providerId }: Path<'listGwProviderKeys'>, signal?: AbortSignal) =>
    http<Result<'listGwProviderKeys'>>({ url: providerKeysUrl(providerId), signal }),
  createProviderKey: ({ providerId }: Path<'createGwProviderKey'>, data: Body<'createGwProviderKey'>) =>
    http<Result<'createGwProviderKey'>>({ url: providerKeysUrl(providerId), method: 'POST', data }),
  updateProviderKey: ({ providerId, keyId }: Path<'updateGwProviderKey'>, data: Body<'updateGwProviderKey'>) =>
    http<Result<'updateGwProviderKey'>>({ url: providerKeyUrl(providerId, keyId), method: 'PUT', data }),
  deleteProviderKey: ({ providerId, keyId }: Path<'deleteGwProviderKey'>) =>
    http<Result<'deleteGwProviderKey'>>({ url: providerKeyUrl(providerId, keyId), method: 'DELETE' }),
  testProviderKey: ({ providerId, keyId }: Path<'testGwProviderKey'>) =>
    http<Result<'testGwProviderKey'>>({ url: `${providerKeyUrl(providerId, keyId)}/test`, method: 'POST' }),
  resetProviderKeyCooldown: ({ providerId, keyId }: Path<'resetGwProviderKeyCooldown'>) =>
    http<Result<'resetGwProviderKeyCooldown'>>({ url: `${providerKeyUrl(providerId, keyId)}/reset-cooldown`, method: 'POST' }),

  // Routes
  listRoutes: (params: Query<'gwListRoutes'> = {}, signal?: AbortSignal) =>
    http<Result<'gwListRoutes'>>({ url: `${root}/routes`, params, signal }),
  createRoute: (data: Body<'gwCreateRoute'>) =>
    http<Result<'gwCreateRoute'>>({ url: `${root}/routes`, method: 'POST', data }),
  getRoute: ({ id }: Path<'gwGetRoute'>, signal?: AbortSignal) =>
    http<Result<'gwGetRoute'>>({ url: `${root}/routes/${enc(id)}`, signal }),
  updateRoute: ({ id }: Path<'gwUpdateRoute'>, data: Body<'gwUpdateRoute'>) =>
    http<Result<'gwUpdateRoute'>>({ url: `${root}/routes/${enc(id)}`, method: 'PUT', data }),
  deleteRoute: ({ id }: Path<'gwDeleteRoute'>) =>
    http<Result<'gwDeleteRoute'>>({ url: `${root}/routes/${enc(id)}`, method: 'DELETE' }),

  // Virtual Keys
  listKeys: (params: Query<'gwListKeys'> = {}, signal?: AbortSignal) =>
    http<Result<'gwListKeys'>>({ url: `${root}/keys`, params, signal }),
  createKey: (data: Body<'gwCreateKey'>) =>
    http<Result<'gwCreateKey'>>({ url: `${root}/keys`, method: 'POST', data }),
  getKey: ({ id }: Path<'gwGetKey'>, signal?: AbortSignal) =>
    http<Result<'gwGetKey'>>({ url: `${root}/keys/${enc(id)}`, signal }),
  updateKey: ({ id }: Path<'gwUpdateKey'>, data: Body<'gwUpdateKey'>) =>
    http<Result<'gwUpdateKey'>>({ url: `${root}/keys/${enc(id)}`, method: 'PUT', data }),
  deleteKey: ({ id }: Path<'gwDeleteKey'>) =>
    http<Result<'gwDeleteKey'>>({ url: `${root}/keys/${enc(id)}`, method: 'DELETE' }),
  rotateKey: ({ id }: Path<'gwRotateKey'>, data?: Body<'gwRotateKey'>) =>
    http<Result<'gwRotateKey'>>({ url: `${root}/keys/${enc(id)}/rotate`, method: 'POST', data }),
  revokeSecondaryKey: ({ id }: Path<'gwRevokeSecondaryVirtualKey'>) =>
    http<Result<'gwRevokeSecondaryVirtualKey'>>({ url: `${root}/keys/${enc(id)}/revoke-secondary`, method: 'POST' }),
  revokeKey: ({ id }: Path<'gwRevokeKey'>) =>
    http<Result<'gwRevokeKey'>>({ url: `${root}/keys/${enc(id)}/revoke`, method: 'POST' }),
  transferKey: ({ id }: Path<'gwTransferKey'>, data: Body<'gwTransferKey'>) =>
    http<Result<'gwTransferKey'>>({ url: `${root}/keys/${enc(id)}/transfer`, method: 'POST', data }),

  // Budgets
  listBudgets: (params: Query<'gwListBudgets'> = {}, signal?: AbortSignal) =>
    http<Result<'gwListBudgets'>>({ url: `${root}/budgets`, params, signal }),
  updateDeptBudget: ({ deptId }: Path<'gwUpdateDeptBudget'>, data: Body<'gwUpdateDeptBudget'>) =>
    http<Result<'gwUpdateDeptBudget'>>({ url: `${root}/budgets/dept/${enc(deptId)}`, method: 'PUT', data }),
  topUpDeptBudget: ({ deptId }: Path<'gwTopUpDeptBudget'>, data: Body<'gwTopUpDeptBudget'>) =>
    http<Result<'gwTopUpDeptBudget'>>({ url: `${root}/budgets/dept/${enc(deptId)}/top-up`, method: 'POST', data }),
  getSelfTemplate: (signal?: AbortSignal) =>
    http<Result<'gwGetSelfKeyTemplate'>>({ url: `${root}/budgets/self-template`, signal }),

  // Analytics
  overview: (params: Query<'gwGetAnalyticsOverview'> = {}, signal?: AbortSignal) =>
    http<Result<'gwGetAnalyticsOverview'>>({ url: `${root}/analytics/overview`, params, signal }),
  timeseries: (params: Query<'gwGetAnalyticsTimeseries'> = {}, signal?: AbortSignal) =>
    http<Result<'gwGetAnalyticsTimeseries'>>({ url: `${root}/analytics/timeseries`, params, signal }),
  breakdown: (params: Query<'gwGetAnalyticsBreakdown'>, signal?: AbortSignal) =>
    http<Result<'gwGetAnalyticsBreakdown'>>({ url: `${root}/analytics/breakdown`, params, signal }),

  // Logs & Media Jobs
  listUsageLogs: (params: Query<'gwListUsageLogs'> = {}, signal?: AbortSignal) =>
    http<Result<'gwListUsageLogs'>>({ url: `${root}/usage-logs`, params, signal }),
  listMediaJobs: (params: Query<'gwListMediaJobs'> = {}, signal?: AbortSignal) =>
    http<Result<'gwListMediaJobs'>>({ url: `${root}/media-jobs`, params, signal }),
  getMediaJob: ({ jobId }: Path<'gwGetMediaJob'>, signal?: AbortSignal) =>
    http<Result<'gwGetMediaJob'>>({ url: `${root}/media-jobs/${enc(jobId)}`, signal }),
  cancelMediaJob: ({ jobId }: Path<'gwCancelMediaJob'>) =>
    http<Result<'gwCancelMediaJob'>>({ url: `${root}/media-jobs/${enc(jobId)}/cancel`, method: 'POST' }),

  // Monitor SSE
  issueMonitorTicket: () =>
    http<Result<'gwIssueMonitorTicket'>>({ url: `${root}/monitor/ticket`, method: 'POST' }),
  monitorStreamUrl: (ticket: string) =>
    `${root}/monitor/stream?ticket=${encodeURIComponent(ticket)}`,
  mediaContentUrl: (jobId: string) =>
    `/v1/media/${enc(jobId)}/content`,

  // Model Catalog
  listCatalogModels: (params: Query<'listGwCatalogModels'> = {}, signal?: AbortSignal) =>
    http<Result<'listGwCatalogModels'>>({ url: `${root}/catalog/models`, params, signal }),

  // Approvals
  listApprovals: (params: Query<'listGwApprovals'> = {}, signal?: AbortSignal) =>
    http<Result<'listGwApprovals'>>({ url: `${root}/approvals`, params, signal }),
  createApproval: (data: Body<'createGwApproval'>) =>
    http<Result<'createGwApproval'>>({ url: `${root}/approvals`, method: 'POST', data }),
  getApproval: ({ approvalId }: Path<'getGwApproval'>, signal?: AbortSignal) =>
    http<Result<'getGwApproval'>>({ url: `${root}/approvals/${enc(approvalId)}`, signal }),
  cancelApproval: ({ approvalId }: Path<'cancelGwApproval'>) =>
    http<Result<'cancelGwApproval'>>({ url: `${root}/approvals/${enc(approvalId)}/cancel`, method: 'POST' }),
  approveApproval: ({ approvalId }: Path<'approveGwApproval'>, data: Body<'approveGwApproval'> = {}) =>
    http<Result<'approveGwApproval'>>({ url: `${root}/approvals/${enc(approvalId)}/approve`, method: 'POST', data }),
  rejectApproval: ({ approvalId }: Path<'rejectGwApproval'>, data: Body<'rejectGwApproval'>) =>
    http<Result<'rejectGwApproval'>>({ url: `${root}/approvals/${enc(approvalId)}/reject`, method: 'POST', data }),

  // FinOps Projects
  listProjects: (params: Query<'gwListProjects'> = {}, signal?: AbortSignal) =>
    http<Result<'gwListProjects'>>({ url: `${root}/projects`, params, signal }),
  createProject: (data: Body<'gwCreateProject'>) =>
    http<Result<'gwCreateProject'>>({ url: `${root}/projects`, method: 'POST', data }),
  getProject: ({ projectId }: Path<'gwGetProject'>, signal?: AbortSignal) =>
    http<Result<'gwGetProject'>>({ url: `${root}/projects/${enc(projectId)}`, signal }),
  updateProject: ({ projectId }: Path<'gwUpdateProject'>, data: Body<'gwUpdateProject'>) =>
    http<Result<'gwUpdateProject'>>({ url: `${root}/projects/${enc(projectId)}`, method: 'PUT', data }),
  deleteProject: ({ projectId }: Path<'gwDeleteProject'>) =>
    http<Result<'gwDeleteProject'>>({ url: `${root}/projects/${enc(projectId)}`, method: 'DELETE' }),

  // FinOps Billing & Export URLs
  billingAllocation: (params: Query<'gwBillingAllocation'>, signal?: AbortSignal) =>
    http<Result<'gwBillingAllocation'>>({ url: `${root}/billing/allocation`, params, signal }),
  billingSummaryCsvUrl: (params: Query<'gwExportBillingSummaryCsv'>) =>
    `${root}/billing/export/summary.csv${buildQuery(params)}`,
  billingDetailsCsvUrl: (params: Query<'gwExportBillingDetailsCsv'>) =>
    `${root}/billing/export/details.csv${buildQuery(params)}`,

  // Alert Rules & Events
  listAlertRules: (params: Query<'gwListAlertRules'> = {}, signal?: AbortSignal) =>
    http<Result<'gwListAlertRules'>>({ url: `${root}/alert-rules`, params, signal }),
  createAlertRule: (data: Body<'gwCreateAlertRule'>) =>
    http<Result<'gwCreateAlertRule'>>({ url: `${root}/alert-rules`, method: 'POST', data }),
  updateAlertRule: ({ ruleId }: Path<'gwUpdateAlertRule'>, data: Body<'gwUpdateAlertRule'>) =>
    http<Result<'gwUpdateAlertRule'>>({ url: `${root}/alert-rules/${enc(ruleId)}`, method: 'PUT', data }),
  deleteAlertRule: ({ ruleId }: Path<'gwDeleteAlertRule'>) =>
    http<Result<'gwDeleteAlertRule'>>({ url: `${root}/alert-rules/${enc(ruleId)}`, method: 'DELETE' }),
  testAlertRuleWebhook: ({ ruleId }: Path<'gwTestAlertRuleWebhook'>) =>
    http<Result<'gwTestAlertRuleWebhook'>>({ url: `${root}/alert-rules/${enc(ruleId)}/test-webhook`, method: 'POST' }),
  listAlertEvents: (params: Query<'gwListAlertEvents'> = {}, signal?: AbortSignal) =>
    http<Result<'gwListAlertEvents'>>({ url: `${root}/alert-events`, params, signal }),
  updateAlertEventStatus: ({ eventId }: Path<'gwUpdateAlertEventStatus'>, data: Body<'gwUpdateAlertEventStatus'>) =>
    http<Result<'gwUpdateAlertEventStatus'>>({ url: `${root}/alert-events/${enc(eventId)}/status`, method: 'POST', data }),
  evaluateAlerts: () =>
    http<Result<'gwEvaluateAlerts'>>({ url: `${root}/alerts/evaluate`, method: 'POST' }),

  // Reconciliation Runs
  listReconcileRuns: (params: Query<'gwListReconcileRuns'> = {}, signal?: AbortSignal) =>
    http<Result<'gwListReconcileRuns'>>({ url: `${root}/reconcile/runs`, params, signal }),
  triggerReconcileRun: () =>
    http<Result<'gwTriggerReconcileRun'>>({ url: `${root}/reconcile/runs`, method: 'POST' }),
}
