import { http } from './http'
import type { Body, Path, Query, Result } from './types'

export const dictsApi = {
  list: (params: Query<'listDicts'> = {}, signal?: AbortSignal) =>
    http<Result<'listDicts'>>({ url: '/api/v1/dicts', params, signal }),
  create: (data: Body<'createDict'>) =>
    http<Result<'createDict'>>({ method: 'POST', url: '/api/v1/dicts', data }),
  get: (dictId: Path<'getDict'>['dictId'], signal?: AbortSignal) =>
    http<Result<'getDict'>>({ url: `/api/v1/dicts/${encodeURIComponent(dictId)}`, signal }),
  replace: (dictId: Path<'replaceDict'>['dictId'], data: Body<'replaceDict'>) =>
    http<Result<'replaceDict'>>({ method: 'PUT', url: `/api/v1/dicts/${encodeURIComponent(dictId)}`, data }),
  update: (dictId: Path<'updateDict'>['dictId'], data: Body<'updateDict'>) =>
    http<Result<'updateDict'>>({ method: 'PATCH', url: `/api/v1/dicts/${encodeURIComponent(dictId)}`, data }),
  remove: (dictId: Path<'deleteDict'>['dictId']) =>
    http<Result<'deleteDict'>>({ method: 'DELETE', url: `/api/v1/dicts/${encodeURIComponent(dictId)}` }),
  listItems: (dictId: Path<'listDictItems'>['dictId'], params: Query<'listDictItems'> = {}, signal?: AbortSignal) =>
    http<Result<'listDictItems'>>({ url: `/api/v1/dicts/${encodeURIComponent(dictId)}/items`, params, signal }),
  createItem: (dictId: Path<'createDictItem'>['dictId'], data: Body<'createDictItem'>) =>
    http<Result<'createDictItem'>>({ method: 'POST', url: `/api/v1/dicts/${encodeURIComponent(dictId)}/items`, data }),
  getItem: (dictId: Path<'getDictItem'>['dictId'], itemId: Path<'getDictItem'>['itemId'], signal?: AbortSignal) =>
    http<Result<'getDictItem'>>({ url: `/api/v1/dicts/${encodeURIComponent(dictId)}/items/${encodeURIComponent(itemId)}`, signal }),
  replaceItem: (dictId: Path<'replaceDictItem'>['dictId'], itemId: Path<'replaceDictItem'>['itemId'], data: Body<'replaceDictItem'>) =>
    http<Result<'replaceDictItem'>>({ method: 'PUT', url: `/api/v1/dicts/${encodeURIComponent(dictId)}/items/${encodeURIComponent(itemId)}`, data }),
  updateItem: (dictId: Path<'updateDictItem'>['dictId'], itemId: Path<'updateDictItem'>['itemId'], data: Body<'updateDictItem'>) =>
    http<Result<'updateDictItem'>>({ method: 'PATCH', url: `/api/v1/dicts/${encodeURIComponent(dictId)}/items/${encodeURIComponent(itemId)}`, data }),
  removeItem: (dictId: Path<'deleteDictItem'>['dictId'], itemId: Path<'deleteDictItem'>['itemId']) =>
    http<Result<'deleteDictItem'>>({ method: 'DELETE', url: `/api/v1/dicts/${encodeURIComponent(dictId)}/items/${encodeURIComponent(itemId)}` }),
}
