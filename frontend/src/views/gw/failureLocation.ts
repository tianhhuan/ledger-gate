import type { Schema } from '@/api/types'

type Log = Pick<Schema<'GwUsageLog'>, 'statusCode' | 'failureStage' | 'errorCode' | 'upstreamStatus' | 'failureCategory'>

const stages: Record<string, string> = {
  GATEWAY: '网关处理',
  PREFLIGHT: '网关额度或限流检查',
  ROUTING: '网关路由选择',
  NO_CONFIGURED_TARGET: '网关未配置可用目标',
  NO_KEY: '网关无可用上游密钥',
  KEY_AUTH_COOLDOWN: '网关密钥鉴权冷却',
  KEY_RATE_LIMIT_COOLDOWN: '网关密钥限流冷却',
  MODEL_PERMISSION_COOLDOWN: '网关模型权限冷却',
  MODEL_RATE_LIMIT_COOLDOWN: '网关模型限流冷却',
  TARGET_CIRCUIT_OPEN: '网关渠道熔断',
  RETRY_EXHAUSTED: '网关无可选目标',
  COOLDOWN: '网关冷却拦截',
  PREPARE: '网关请求组装',
  REQUEST_TRANSCODE: '网关请求转换',
  RESPONSE_TRANSCODE: '网关响应解析或转换',
  CONNECT: '建立上游连接失败',
  CONNECT_TIMEOUT: '建立上游连接超时',
  WAIT_RESPONSE: '发送请求或等待上游响应',
  FIRST_BYTE_TIMEOUT: '等待上游首个响应数据超时',
  READ_RESPONSE: '读取上游响应中断',
  STREAM_END: '上游流未正常结束',
  DOWNSTREAM: '客户端或代理连接中断',
}

// 历史记录缺少阶段，只有含义明确的错误码可以直接定位。
const legacy: Record<string, string> = {
  CLIENT_DISCONNECTED: 'DOWNSTREAM',
  NO_UPSTREAM: 'ROUTING',
  UPSTREAM_HTTP_ERROR: 'UPSTREAM_HTTP',
  UPSTREAM_AUTHORIZATION_FAILED: 'UPSTREAM_HTTP',
  MODEL_NOT_ALLOWED: 'GATEWAY',
  PREFLIGHT_UNAVAILABLE: 'PREFLIGHT',
}

export function failureLocation(row: Log): string {
  const code = row.errorCode
  const stage = row.failureStage || (code && legacy[code])
  if (code === 'STREAM_ERROR') return '上游流返回错误事件'
  if (stage === 'UPSTREAM_HTTP') return `上游返回 HTTP ${row.upstreamStatus ?? row.statusCode}`
  if (stage && stages[stage]) return stages[stage]
  if (code === 'UPSTREAM_STREAM_INTERRUPTED') return '响应中断，位置待确认'
  if (code === 'UPSTREAM_RATE_LIMITED') return '上游限流或网关冷却'
  if (code || row.failureCategory || stage || row.statusCode >= 400) return '失败位置待确认'
  return ''
}
