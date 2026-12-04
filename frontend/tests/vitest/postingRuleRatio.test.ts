import { describe, expect, it } from 'vitest'
import { checkRatioSide, formatCoverage, parseRatio } from '../../src/utils/postingRuleRatio'

const ratio = (ratioNumerator: string, ratioDenominator: string) =>
  ({ calcMode: 'RATIO', ratioNumerator, ratioDenominator } as const)
const remainder = { calcMode: 'REMAINDER' } as const
const full = { calcMode: 'FULL' } as const

describe('posting rule ratio coverage', () => {
  it('reduces equivalent fractions and sums different denominators exactly', () => {
    expect(parseRatio('2', '6')).toEqual(parseRatio('1', '3'))
    const side = checkRatioSide([ratio('1', '2'), ratio('2', '6'), ratio('1', '6')])
    expect(side.issue).toBe('')
    expect(side.coverage).toEqual({ numerator: 1n, denominator: 1n })
    expect(formatCoverage(side.coverage)).toBe('100%')
  })

  it('shows exact fractional coverage and supports remainder legs at or below one', () => {
    const partial = checkRatioSide([ratio('1', '3'), remainder])
    expect(partial.remainders).toBe(1)
    expect(partial.issue).toBe('')
    expect(formatCoverage(partial.coverage)).toBe('1/3（100/3%）')
    expect(checkRatioSide([ratio('1', '3'), ratio('1', '3'), ratio('1', '3'), remainder]).issue).toBe('')
    expect(formatCoverage(checkRatioSide([ratio('70', '100'), remainder]).coverage)).toBe('70%')
  })

  it('preserves signed 64-bit integer precision', () => {
    expect(parseRatio('9223372036854775806', '9223372036854775807')).toEqual({
      numerator: 9223372036854775806n, denominator: 9223372036854775807n,
    })
    expect(checkRatioSide([ratio('9223372036854775806', '9223372036854775807'), ratio('1', '9223372036854775807')]).issue).toBe('')
  })

  it('rejects invalid ratio input and invalid side combinations', () => {
    for (const [numerator, denominator] of [['0', '1'], ['-1', '2'], ['1.5', '2'], ['1e2', '200'], ['2', '1'], ['1', '0'],
      ['1', '9223372036854775808'], ['1\n', '2'], ['01', '2'], ['', '2']]) {
      expect(parseRatio(numerator, denominator)).toBeUndefined()
    }
    for (const legs of [[], [remainder], [full, remainder], [ratio('1', '2'), remainder, remainder],
      [ratio('1', '2')], [ratio('1', '0'), remainder], [ratio('3', '4'), ratio('1', '2'), remainder]]) {
      expect(checkRatioSide(legs).issue).not.toBe('')
    }
    expect(checkRatioSide([full]).issue).toBe('')
  })
})
