import { http } from './http'
import type { Path, Query, Result } from './types'

export const monitorApi = {
  audit: (params: Query<'listAuditLogs'> = {}, signal?: AbortSignal) =>
    http<Result<'listAuditLogs'>>({ url: '/api/v1/audit-logs', params, signal }),
  sessions: (params: Query<'listOnlineSessions'> = {}, signal?: AbortSignal) =>
    http<Result<'listOnlineSessions'>>({ url: '/api/v1/monitor/sessions', params, signal }),
  revoke: (sessionId: Path<'revokeOnlineSession'>['sessionId']) =>
    http<Result<'revokeOnlineSession'>>({ method: 'DELETE', url: `/api/v1/monitor/sessions/${encodeURIComponent(sessionId)}` }),
  events: (params: Query<'listMonitorEvents'> = {}, signal?: AbortSignal) =>
    http<Result<'listMonitorEvents'>>({ url: '/api/v1/monitor/events', params, signal }),
  ticket: () =>
    http<Result<'issueEventTicket'>>({ method: 'POST', url: '/api/v1/monitor/events/ticket' }),
  streamUrl: (ticket: Query<'streamMonitorEvents'>['ticket']) =>
    '/api/v1/monitor/events/stream?' + new URLSearchParams({ ticket }),
}
