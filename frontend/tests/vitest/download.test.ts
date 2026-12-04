import { describe, expect, it } from 'vitest'
import { parseContentDispositionFilename } from '@/utils/download'

describe('parseContentDispositionFilename', () => {
  it('prefers a UTF-8 extended filename', () => {
    expect(parseContentDispositionFilename("attachment; filename=\"report.csv\"; filename*=UTF-8''%E8%AF%95%E7%AE%97.csv", 'fallback.csv'))
      .toBe('试算.csv')
  })

  it('reads quoted and unquoted filenames', () => {
    expect(parseContentDispositionFilename('attachment; filename="trial balance.csv"', 'fallback.csv')).toBe('trial balance.csv')
    expect(parseContentDispositionFilename('attachment; filename=report.csv; size=2', 'fallback.csv')).toBe('report.csv')
  })

  it('falls back when the header contains no filename', () => {
    expect(parseContentDispositionFilename(null, 'fallback.csv')).toBe('fallback.csv')
    expect(parseContentDispositionFilename('attachment', 'fallback.csv')).toBe('fallback.csv')
  })
})
