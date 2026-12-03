import { http } from './http'
import type { Body, Path, Query, Result } from './types'

export const usersApi = {
  list: (params: Query<'listUsers'> = {}, signal?: AbortSignal) =>
    http<Result<'listUsers'>>({ url: '/api/v1/users', params, signal }),
  create: (data: Body<'createUser'>) =>
    http<Result<'createUser'>>({ method: 'POST', url: '/api/v1/users', data }),
  get: (userId: Path<'getUser'>['userId'], signal?: AbortSignal) =>
    http<Result<'getUser'>>({ url: `/api/v1/users/${encodeURIComponent(userId)}`, signal }),
  replace: (userId: Path<'replaceUser'>['userId'], data: Body<'replaceUser'>) =>
    http<Result<'replaceUser'>>({ method: 'PUT', url: `/api/v1/users/${encodeURIComponent(userId)}`, data }),
  update: (userId: Path<'updateUser'>['userId'], data: Body<'updateUser'>) =>
    http<Result<'updateUser'>>({ method: 'PATCH', url: `/api/v1/users/${encodeURIComponent(userId)}`, data }),
  remove: (userId: Path<'deleteUser'>['userId']) =>
    http<Result<'deleteUser'>>({ method: 'DELETE', url: `/api/v1/users/${encodeURIComponent(userId)}` }),
  batchRemove: (data: Body<'batchDeleteUsers'>) =>
    http<Result<'batchDeleteUsers'>>({ method: 'POST', url: '/api/v1/users/batch-delete', data }),
  status: (userId: Path<'setUserStatus'>['userId'], data: Body<'setUserStatus'>) =>
    http<Result<'setUserStatus'>>({ method: 'PUT', url: `/api/v1/users/${encodeURIComponent(userId)}/status`, data }),
  resetPassword: (userId: Path<'resetUserPassword'>['userId'], data: Body<'resetUserPassword'>) =>
    http<Result<'resetUserPassword'>>({ method: 'POST', url: `/api/v1/users/${encodeURIComponent(userId)}/reset-password`, data }),
}
