import type { Schema } from '../api/types'

type RouteType = Schema<'GwRouteType'>

export const routeTypeLabels = {
  CHAT: '对话 Chat',
  EMBEDDING: '向量 Embedding',
  IMAGE: '图像 Image',
  VIDEO: '视频 Video',
  AUDIO_STT: '语音转文字',
  AUDIO_TTS: '文字转语音',
} satisfies Record<RouteType, string>

export const routeTypeOptions = Object.keys(routeTypeLabels) as RouteType[]
export const maxCidrEntries = 64
export const maxConcurrentRequestsLimit = 10000
export const maxGracePeriodSeconds = 604800

function isIpv4(value: string) {
  const octets = value.split('.')
  return octets.length === 4 && octets.every(octet => /^(0|[1-9]\d{0,2})$/.test(octet) && Number(octet) <= 255)
}

function isIpv6(value: string) {
  if (value.includes('.')) {
    const lastColon = value.lastIndexOf(':')
    if (!isIpv4(value.slice(lastColon + 1))) return false
    value = value.slice(0, lastColon + 1) + '0:0'
  }

  const parts = value.split('::')
  if (parts.length > 2) return false
  const groups = parts.flatMap(part => part ? part.split(':') : [])
  if (!groups.every(group => /^[0-9a-f]{1,4}$/i.test(group))) return false
  return parts.length === 1 ? groups.length === 8 : groups.length < 8
}

export function parseCidrList(input: string) {
  const valid: string[] = []
  const invalid: string[] = []
  for (const entry of new Set(input.split(/[\s,]+/).filter(Boolean))) {
    const match = /^([^/]+)\/(0|[1-9]\d{0,2})$/.exec(entry)
    if (!match) {
      invalid.push(entry)
      continue
    }

    const [, address, prefix] = match
    const ipv6 = address.includes(':')
    const validAddress = ipv6 ? isIpv6(address) : isIpv4(address)
    const group = validAddress && Number(prefix) <= (ipv6 ? 128 : 32) ? valid : invalid
    group.push(entry)
  }
  return { valid, invalid, exceededLimit: valid.length > maxCidrEntries }
}

export function cidrListError({ invalid, exceededLimit }: ReturnType<typeof parseCidrList>) {
  return [
    exceededLimit ? `最多允许 ${maxCidrEntries} 条 CIDR` : '',
    invalid.length ? `无效 CIDR：${invalid.join('、')}` : '',
  ].filter(Boolean).join('。')
}

export function parseConcurrentRequests(enabled: boolean, input: string | number): number | null {
  if (!enabled) return null
  const value = Number(input)
  if (!Number.isInteger(value) || value < 1 || value > maxConcurrentRequestsLimit) {
    throw new Error(`HTTP 并发请求上限须为 1–${maxConcurrentRequestsLimit} 的整数`)
  }
  return value
}

export function formatGracePeriod(seconds: number) {
  return [
    [Math.floor(seconds / 86400), '天'],
    [Math.floor(seconds % 86400 / 3600), '小时'],
    [Math.floor(seconds % 3600 / 60), '分钟'],
    [seconds % 60, '秒'],
  ].filter(([value]) => value).map(([value, unit]) => `${value} ${unit}`).join(' ') || '0 秒'
}

export function formatGraceRemaining(expiresAt: string | null | undefined, now: number) {
  if (!expiresAt) return '—'
  const remaining = Date.parse(expiresAt) - now
  if (!Number.isFinite(remaining)) return '—'
  return remaining > 0 ? `剩余 ${formatGracePeriod(Math.ceil(remaining / 1000))}` : '已到期'
}
