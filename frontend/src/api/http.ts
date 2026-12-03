import axios from 'axios'
import type { AxiosRequestConfig } from 'axios'
import type { Schema } from './types'

interface SessionAccess {
  accessToken: string | undefined
  sessionId: string | undefined
  refresh(): Promise<void>
  expire(): void
}

interface RequestConfig extends AxiosRequestConfig {
  sessionId?: string
  sentToken?: string
  replayed?: boolean
}

export class ApiError extends Error {
  constructor(
    message: string,
    readonly status?: number,
    readonly errorCode?: string,
    readonly fieldErrors: Schema<'FieldError'>[] = [],
    readonly requestId?: string,
    options?: ErrorOptions,
  ) {
    super(message, options)
    this.name = 'ApiError'
  }
}

const fallback: Record<number, string> = {
  401: '会话已失效，请重新登录',
  403: '权限不足，无法执行此操作',
  429: '请求过于频繁，请稍后再试',
  503: '服务暂不可用，后端可能尚未完成初始化，请稍后再试',
}
const publicEndpoints = new Set([
  '/api/v1/auth/login', '/api/v1/auth/refresh', '/api/v1/auth/captcha', '/api/v1/configs/public',
])
function isPublicEndpoint(url?: string) {
  return publicEndpoints.has(url?.split(/[?#]/, 1)[0] ?? '')
}

const client = axios.create({ timeout: 15_000 })
let sessionAccess: (() => SessionAccess) | undefined
let refreshFlight: { sessionId: string; task: Promise<void> } | undefined

export function configureHttpSession(getSession: () => SessionAccess) {
  sessionAccess = getSession
}

client.interceptors.request.use(config => {
  const session = sessionAccess?.()
  const request: RequestConfig = config
  if (request.replayed && request.sessionId !== session?.sessionId) {
    return Promise.reject(new ApiError('会话已变更，请重试', 401))
  }
  if (!isPublicEndpoint(config.url) && session?.accessToken) {
    request.sentToken = session.accessToken
    request.sessionId = session.sessionId
    config.headers.set('Authorization', `Bearer ${session.accessToken}`)
  }
  if (config.data instanceof FormData) config.headers.setContentType(false)
  return config
}, error => Promise.reject(error))

function normalizeError(error: unknown) {
  if (!axios.isAxiosError<Partial<Schema<'Error'>>>(error)) {
    return error instanceof Error ? error : new ApiError('请求失败，请稍后再试')
  }
  if (axios.isCancel(error)) return error
  const status = error.response?.status
  const body = error.response?.data
  const message = typeof body?.message === 'string' ? body.message.trim() : ''
  const defaultMessage = status
    ? fallback[status] ?? (status >= 500 ? '服务器处理请求失败，请稍后再试' : '请求失败，请检查输入后重试')
    : '无法连接服务器，请检查网络后重试'
  return new ApiError(
    status === 503 && (body?.errorCode === 'BASELINE_NOT_READY' || /schema_migrations|schema baseline/i.test(message))
      ? '后端数据库基线尚未就绪，请应用 V001 和 V002 迁移'
      : fallback[status ?? 0] && message ? `${defaultMessage}（${message}）` : message || defaultMessage,
    status, body?.errorCode, Array.isArray(body?.fieldErrors) ? body.fieldErrors : [], body?.requestId, { cause: error },
  )
}

client.interceptors.response.use(undefined, async (error: unknown) => {
  const session = sessionAccess?.()
  const request: RequestConfig | undefined = axios.isAxiosError(error) ? error.config : undefined
  const sessionId = request?.sessionId
  if (!axios.isAxiosError(error) || error.response?.status !== 401 || !request || !sessionId
      || isPublicEndpoint(request.url) || session?.sessionId !== sessionId) {
    return Promise.reject(normalizeError(error))
  }
  if (request.replayed) {
    session.expire()
    return Promise.reject(normalizeError(error))
  }
  request.replayed = true
  try {
    if (request.sentToken === session.accessToken) {
      if (refreshFlight?.sessionId !== sessionId) {
        const task = session.refresh().finally(() => {
          if (refreshFlight?.task === task) refreshFlight = undefined
        })
        refreshFlight = { sessionId, task }
      }
      await refreshFlight.task
    }
    if (session.sessionId === sessionId) return client.request(request)
  } catch (refreshError) {
    if (session.sessionId === sessionId) session.expire()
    return Promise.reject(refreshError)
  }
  return Promise.reject(normalizeError(error))
})

export async function http<T>(config: AxiosRequestConfig): Promise<T> {
  const response = await client.request<T>(config)
  return response.data
}
