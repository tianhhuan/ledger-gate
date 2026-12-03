import { http } from './http'
import type { Body, Multipart, Query, Result } from './types'

export const profileApi = {
  update: (data: Body<'updateProfile'>) =>
    http<Result<'updateProfile'>>({ method: 'PATCH', url: '/api/v1/profile', data }),
  changePassword: (data: Body<'changePassword'>) =>
    http<Result<'changePassword'>>({ method: 'PUT', url: '/api/v1/profile/password', data }),
  avatar: (file: File) => {
    const data = new FormData()
    const field: keyof Multipart<'uploadAvatar'> = 'file'
    data.append(field, file)
    return http<Result<'uploadAvatar'>>({ method: 'POST', url: '/api/v1/profile/avatar', data })
  },
  audit: (params: Query<'listMyAuditLogs'> = {}, signal?: AbortSignal) =>
    http<Result<'listMyAuditLogs'>>({ url: '/api/v1/profile/audit-logs', params, signal }),
}
