import { http } from './http'
import type { Body, Path, Query, Result } from './types'

export const configsApi = {
  list: (params: Query<'listAdminConfigs'> = {}, signal?: AbortSignal) =>
    http<Result<'listAdminConfigs'>>({ url: '/api/v1/configs', params, signal }),
  update: (configKey: Path<'updateAdminConfig'>['configKey'], data: Body<'updateAdminConfig'>) =>
    http<Result<'updateAdminConfig'>>({ method: 'PUT', url: `/api/v1/configs/${encodeURIComponent(configKey)}`, data }),
}
