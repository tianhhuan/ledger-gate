import { http } from './http'
import type { Body, Path, Query, Result } from './types'

export const menusApi = {
  tree: (signal?: AbortSignal) =>
    http<Result<'getMenuTree'>>({ url: '/api/v1/menus/tree', signal }),
  list: (params: Query<'listMenus'> = {}, signal?: AbortSignal) =>
    http<Result<'listMenus'>>({ url: '/api/v1/menus', params, signal }),
  create: (data: Body<'createMenu'>) =>
    http<Result<'createMenu'>>({ method: 'POST', url: '/api/v1/menus', data }),
  get: (menuId: Path<'getMenu'>['menuId'], signal?: AbortSignal) =>
    http<Result<'getMenu'>>({ url: `/api/v1/menus/${encodeURIComponent(menuId)}`, signal }),
  replace: (menuId: Path<'replaceMenu'>['menuId'], data: Body<'replaceMenu'>) =>
    http<Result<'replaceMenu'>>({ method: 'PUT', url: `/api/v1/menus/${encodeURIComponent(menuId)}`, data }),
  update: (menuId: Path<'updateMenu'>['menuId'], data: Body<'updateMenu'>) =>
    http<Result<'updateMenu'>>({ method: 'PATCH', url: `/api/v1/menus/${encodeURIComponent(menuId)}`, data }),
  remove: (menuId: Path<'deleteMenu'>['menuId']) =>
    http<Result<'deleteMenu'>>({ method: 'DELETE', url: `/api/v1/menus/${encodeURIComponent(menuId)}` }),
}
