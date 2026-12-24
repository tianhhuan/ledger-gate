import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { browserTimeZone, formatActivityDay, toActivityViewModel } from '@/lib/dashboardActivity'

const originalZone = process.env.TZ

afterEach(() => {
  vi.restoreAllMocks()
  if (originalZone === undefined) delete process.env.TZ
  else process.env.TZ = originalZone
})

describe('dashboard activity helpers and API', () => {
  it('formats calendar day strings without shifting dates in negative UTC offsets', () => {
    process.env.TZ = 'America/New_York'
    expect(formatActivityDay('2026-03-08')).toBe('3/8')
    expect(formatActivityDay('2026-12-01')).toBe('12/1')
    expect(formatActivityDay('2026-02-29')).toBe('2/29')
  })

  it('maps 7-day buckets and recent audit records into chart points', () => {
    const viewModel = toActivityViewModel({
      timeZone: 'Asia/Shanghai',
      buckets: [
        { date: '2026-02-26', count: 0 },
        { date: '2026-02-27', count: 2 },
        { date: '2026-02-28', count: 0 },
        { date: '2026-03-01', count: 5 },
        { date: '2026-03-02', count: 0 },
        { date: '2026-03-03', count: 1 },
        { date: '2026-03-04', count: 3 },
      ],
      recent: [
        {
          id: '10',
          actorUserId: '1',
          actorUsername: 'admin',
          module: 'users',
          action: 'createUser',
          targetType: 'user',
          targetId: '2',
          summary: '创建用户 alice',
          requestId: 'req-10',
          ip: '127.0.0.1',
          userAgent: 'vitest',
          status: 'SUCCESS',
          durationMs: 12,
          detailJson: null,
          createdAt: '2026-03-04T08:00:00.000Z',
        },
      ],
      generatedAt: '2026-03-04T08:01:00.000Z',
    })

    expect(viewModel.points).toEqual([
      { label: '2/26', value: 0 },
      { label: '2/27', value: 2 },
      { label: '2/28', value: 0 },
      { label: '3/1', value: 5 },
      { label: '3/2', value: 0 },
      { label: '3/3', value: 1 },
      { label: '3/4', value: 3 },
    ])
    expect(viewModel.recent).toHaveLength(1)
    expect(viewModel.recent[0].id).toBe('10')
  })

  it('calls the single dashboard activity endpoint with optional tz parameter', async () => {
    const httpMock = vi.fn(async () => ({
      timeZone: 'UTC',
      buckets: [],
      recent: [],
      generatedAt: '2026-03-04T08:01:00.000Z',
    }))
    vi.doMock('@/api/http', () => ({ http: httpMock }))
    const { dashboardApi } = await import('@/api/dashboard')

    const controller = new AbortController()
    await dashboardApi.activity('Asia/Shanghai', controller.signal)
    expect(httpMock).toHaveBeenNthCalledWith(1, {
      url: '/api/v1/dashboard/activity',
      params: { tz: 'Asia/Shanghai' },
      signal: controller.signal,
    })

    await dashboardApi.activity(undefined, controller.signal)
    expect(httpMock).toHaveBeenNthCalledWith(2, {
      url: '/api/v1/dashboard/activity',
      params: undefined,
      signal: controller.signal,
    })
  })

  it('resolves browser time zone and Summary.vue no longer uses collectPages', () => {
    expect(typeof browserTimeZone()).toBe('string')
    const summaryVue = readFileSync(resolve(import.meta.dirname, '../../src/views/dashboard/Summary.vue'), 'utf8')
    expect(summaryVue).not.toContain('collectPages')
    expect(summaryVue).toContain('dashboardApi.activity')
  })
})
