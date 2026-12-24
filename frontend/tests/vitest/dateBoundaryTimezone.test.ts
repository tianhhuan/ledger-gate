import { afterEach, describe, expect, it } from 'vitest'
import { dateBoundary } from '../../src/lib/admin'

const originalZone = process.env.TZ
afterEach(() => {
  if (originalZone === undefined) delete process.env.TZ
  else process.env.TZ = originalZone
})

describe('dateBoundary in explicit time zones', () => {
  it('treats UTC midnight as the UTC boundary', () => {
    process.env.TZ = 'UTC'
    expect(dateBoundary('2026-01-01')).toBe('2026-01-01T00:00:00.000Z')
    expect(dateBoundary('2026-01-01', true)).toBe('2026-01-02T00:00:00.000Z')
  })

  it('converts local midnight from Asia/Shanghai to the previous UTC day', () => {
    process.env.TZ = 'Asia/Shanghai'
    expect(dateBoundary('2026-01-01')).toBe('2025-12-31T16:00:00.000Z')
    expect(dateBoundary('2026-01-01', true)).toBe('2026-01-01T16:00:00.000Z')
  })

  it('keeps calendar-day upper bound across DST spring-forward in America/New_York', () => {
    process.env.TZ = 'America/New_York'
    expect(dateBoundary('2026-03-08')).toBe('2026-03-08T05:00:00.000Z')
    expect(dateBoundary('2026-03-08', true)).toBe('2026-03-09T04:00:00.000Z')
  })
})
