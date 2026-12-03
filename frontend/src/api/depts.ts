import { http } from './http'
import type { Body, Path, Query, Result } from './types'

export const deptsApi = {
  tree: (signal?: AbortSignal) =>
    http<Result<'getDeptTree'>>({ url: '/api/v1/depts/tree', signal }),
  list: (params: Query<'listDepts'> = {}, signal?: AbortSignal) =>
    http<Result<'listDepts'>>({ url: '/api/v1/depts', params, signal }),
  create: (data: Body<'createDept'>) =>
    http<Result<'createDept'>>({ method: 'POST', url: '/api/v1/depts', data }),
  get: (deptId: Path<'getDept'>['deptId'], signal?: AbortSignal) =>
    http<Result<'getDept'>>({ url: `/api/v1/depts/${encodeURIComponent(deptId)}`, signal }),
  replace: (deptId: Path<'replaceDept'>['deptId'], data: Body<'replaceDept'>) =>
    http<Result<'replaceDept'>>({ method: 'PUT', url: `/api/v1/depts/${encodeURIComponent(deptId)}`, data }),
  update: (deptId: Path<'updateDept'>['deptId'], data: Body<'updateDept'>) =>
    http<Result<'updateDept'>>({ method: 'PATCH', url: `/api/v1/depts/${encodeURIComponent(deptId)}`, data }),
  remove: (deptId: Path<'deleteDept'>['deptId']) =>
    http<Result<'deleteDept'>>({ method: 'DELETE', url: `/api/v1/depts/${encodeURIComponent(deptId)}` }),
}
