import { http } from './http'
import type { Result } from './types'

export const dashboardApi = {
  summary: (signal?: AbortSignal) =>
    http<Result<'getDashboardSummary'>>({ url: '/api/v1/dashboard/summary', signal }),
  ready: (signal?: AbortSignal) =>
    http<Result<'readiness'>>({ url: '/health/ready', signal }),
}
