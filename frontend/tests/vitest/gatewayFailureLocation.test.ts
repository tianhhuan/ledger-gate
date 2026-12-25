import { expect, it } from 'vitest'
import { failureLocation } from '../../src/views/gw/failureLocation'

it('uses the upstream response, not the public status', () => {
  const row = { statusCode: 502, failureCategory: null }
  expect(failureLocation(row)).toBe('失败位置待确认')
  expect(failureLocation({ ...row, failureStage: 'UPSTREAM_HTTP', upstreamStatus: 503 })).toBe('上游返回 HTTP 503')
  expect(failureLocation({ ...row, failureStage: 'FIRST_BYTE_TIMEOUT' })).toContain('超时')
  expect(failureLocation({ ...row, statusCode: 429, failureStage: 'COOLDOWN' })).toBe('网关冷却拦截')
})

it('flags interrupted HTTP 200 streams and leaves successes alone', () => {
  const row = { statusCode: 200, failureCategory: null }
  expect(failureLocation(row)).toBe('')
  expect(failureLocation({ ...row, errorCode: 'UPSTREAM_STREAM_INTERRUPTED' })).toContain('中断')
  expect(failureLocation({ ...row, failureStage: 'READ_RESPONSE', upstreamStatus: 200 })).toContain('中断')
})


it('renders failed attempts before the successful fallback and omits unavailable timings', async () => {
  const { createSSRApp, h } = await import('vue')
  const { renderToString } = await import('vue/server-renderer')
  const { default: Timeline } = await import('../../src/views/gw/GwAttemptTimeline.vue')
  const details = { authMs: 0, attempts: [
    { providerId: '1', targetId: '10', durationMs: 25, action: 'CHANNEL_FAILURE',
      errorCode: 'ATTEMPT_FAILED', stage: 'CONNECT', exceptionType: 'ConnectException' },
    { providerId: '2', targetId: '20', durationMs: 120, upstreamStatus: 200, headersMs: 40, action: 'SUCCESS' },
  ] }
  const html = await renderToString(createSSRApp({ render: () => h(Timeline, { details }) }))
  expect(html).toContain('鉴权 0 ms')
  expect(html).toContain('ConnectException')
  expect(html).toContain('上游 HTTP 200')
  expect(html.indexOf('ConnectException')).toBeLessThan(html.indexOf('上游 HTTP 200'))
  expect(html).toContain('发送至响应头 40 ms')
  expect(html).not.toContain('响应头至首数据')
})
