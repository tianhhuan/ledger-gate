import { http } from './http'
import type { Body, Path, Query, Result } from './types'

export const rolesApi = {
  options: (signal?: AbortSignal) =>
    http<Result<'listRoleOptions'>>({ url: '/api/v1/roles/options', signal }),
  list: (params: Query<'listRoles'> = {}, signal?: AbortSignal) =>
    http<Result<'listRoles'>>({ url: '/api/v1/roles', params, signal }),
  create: (data: Body<'createRole'>) =>
    http<Result<'createRole'>>({ method: 'POST', url: '/api/v1/roles', data }),
  get: (roleId: Path<'getRole'>['roleId'], signal?: AbortSignal) =>
    http<Result<'getRole'>>({ url: `/api/v1/roles/${encodeURIComponent(roleId)}`, signal }),
  replace: (roleId: Path<'replaceRole'>['roleId'], data: Body<'replaceRole'>) =>
    http<Result<'replaceRole'>>({ method: 'PUT', url: `/api/v1/roles/${encodeURIComponent(roleId)}`, data }),
  update: (roleId: Path<'updateRole'>['roleId'], data: Body<'updateRole'>) =>
    http<Result<'updateRole'>>({ method: 'PATCH', url: `/api/v1/roles/${encodeURIComponent(roleId)}`, data }),
  remove: (roleId: Path<'deleteRole'>['roleId']) =>
    http<Result<'deleteRole'>>({ method: 'DELETE', url: `/api/v1/roles/${encodeURIComponent(roleId)}` }),
  assignMenus: (roleId: Path<'assignRoleMenus'>['roleId'], data: Body<'assignRoleMenus'>) =>
    http<Result<'assignRoleMenus'>>({ method: 'PUT', url: `/api/v1/roles/${encodeURIComponent(roleId)}/menus`, data }),
}
