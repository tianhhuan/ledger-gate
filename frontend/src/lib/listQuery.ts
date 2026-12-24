import { z } from 'zod'
import type { Query, Schema } from '@/api/types'
import { auditStatus, dateBoundary, enabledFilter } from './admin'

type PageParams = { page: number; pageSize: number; sort?: string }

export type UserListFilters = PageParams & {
  keyword?: string
  deptId?: string
  enabled?: string
  from?: string
  to?: string
}

export type AuditListFilters = PageParams & {
  keyword?: string
  module?: string
  action?: string
  actorUserId?: string
  status?: string
  from?: string
  to?: string
}

// Date ranges stay server-side as the half-open interval [from, to).
export function userListRequest({ enabled, from, to, ...params }: UserListFilters): Query<'listUsers'> {
  return { ...params, enabled: enabledFilter(enabled), from: dateBoundary(from), to: dateBoundary(to, true) }
}

// Personal logs only receive the fields declared by /profile/audit-logs; the
// actor scope is enforced by the server, never by client-side filtering.
export function auditListRequest(
  { module, action, actorUserId, status, from, to, ...params }: AuditListFilters,
  personal: boolean,
): Query<'listAuditLogs'> {
  const common = { ...params, status: auditStatus(status) }
  if (personal) return common
  return {
    ...common, module, action,
    actorUserId: z.string().regex(/^[1-9][0-9]{0,19}$/).safeParse(actorUserId).data,
    from: dateBoundary(from), to: dateBoundary(to, true),
  }
}

type ListPage<T> = { items: T[]; total: number; page: number; pageSize: number }
type ListFn<P, T> = (params: P, signal?: AbortSignal) => Promise<ListPage<T>>

export function userListLoader(list: ListFn<Query<'listUsers'>, Schema<'User'>>) {
  return (filters: UserListFilters, signal: AbortSignal) => list(userListRequest(filters), signal)
}

export function auditListLoader(
  list: ListFn<Query<'listAuditLogs'>, Schema<'AuditLog'>>,
  personalList: ListFn<Query<'listMyAuditLogs'>, Schema<'AuditLog'>>,
) {
  return (filters: AuditListFilters, personal: boolean, signal: AbortSignal) =>
    personal ? personalList(auditListRequest(filters, true), signal) : list(auditListRequest(filters, false), signal)
}
