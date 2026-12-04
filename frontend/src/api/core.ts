import { http } from './http'
import type { paths } from './schema'
import type { Schema } from './types'

type GetResult<Path extends keyof paths> = paths[Path]['get'] extends {
  responses: { 200: { content: { 'application/json': infer Result } } }
} ? Result : never

export const coreApi = {
  configs: () => http<GetResult<'/api/v1/configs/public'>>({ url: '/api/v1/configs/public' }),
  captcha: () => http<GetResult<'/api/v1/auth/captcha'>>({ url: '/api/v1/auth/captcha' }),
  login: (data: Schema<'Login'>) => http<Schema<'Tokens'>>({ method: 'POST', url: '/api/v1/auth/login', data }),
  refresh: (data: Schema<'Refresh'>) => http<Schema<'Tokens'>>({ method: 'POST', url: '/api/v1/auth/refresh', data }),
  logout: () => http<Schema<'LogoutResult'>>({ method: 'POST', url: '/api/v1/auth/logout' }),
  me: () => http<GetResult<'/api/v1/auth/me'>>({ url: '/api/v1/auth/me' }),
  listSystemModules: () => http<GetResult<'/api/v1/system/modules'>>({ url: '/api/v1/system/modules' }),
  nav: () => http<GetResult<'/api/v1/menus/nav'>>({ url: '/api/v1/menus/nav' }),
  dict: (code: string) => http<GetResult<'/api/v1/dicts/by-code/{dictCode}'>>({
    url: `/api/v1/dicts/by-code/${encodeURIComponent(code)}`,
  }),
}
