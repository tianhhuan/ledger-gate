import { http } from './http'
import type { Result } from './types'

export const dashboardApi = {
  summary: (signal?: AbortSignal) =>
    http<Result<'getDashboardSummary'>>({ url: '/api/v1/dashboard/summary', signal }),
  activity: (tz?: string, signal?: AbortSignal) =>
    http<Result<'getDashboardActivity'>>({
      url: '/api/v1/dashboard/activity',
      params: tz ? { tz } : undefined,
      signal,
    }),
  ready: (signal?: AbortSignal) =>
    http<Result<'readiness'>>({ url: '/health/ready', signal }),
}
