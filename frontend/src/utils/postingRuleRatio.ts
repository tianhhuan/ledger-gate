import type { Schema } from '@/api/types'

type Mode = Schema<'LedgerPostingRuleCalcMode'>
type Fraction = { numerator: bigint; denominator: bigint }
type RatioLeg = { calcMode: Mode; ratioNumerator?: string | null; ratioDenominator?: string | null }
const max = (1n << 63n) - 1n

function gcd(a: bigint, b: bigint) {
  while (b !== 0n) [a, b] = [b, a % b]
  return a
}

function reduce(numerator: bigint, denominator: bigint): Fraction {
  const divisor = gcd(numerator, denominator)
  return { numerator: numerator / divisor, denominator: denominator / divisor }
}

export function parseRatio(numerator?: string | null, denominator?: string | null): Fraction | undefined {
  if (!numerator || !denominator || numerator.length > 19 || denominator.length > 19
    || /^[1-9][0-9]*$/.exec(numerator)?.[0] !== numerator || /^[1-9][0-9]*$/.exec(denominator)?.[0] !== denominator) return
  const top = BigInt(numerator)
  const bottom = BigInt(denominator)
  if (top <= bottom && bottom <= max) return reduce(top, bottom)
}

export function formatCoverage({ numerator, denominator }: Fraction): string {
  const percent = reduce(numerator * 100n, denominator)
  return percent.denominator === 1n
    ? `${percent.numerator}%`
    : `${numerator}/${denominator}（${percent.numerator}/${percent.denominator}%）`
}

export function checkRatioSide(legs: readonly RatioLeg[]) {
  const remainders = legs.filter(leg => leg.calcMode === 'REMAINDER').length
  let coverage = { numerator: 0n, denominator: 1n }
  let issue = ''
  if (!legs.length) issue = '至少需要一条分录腿'
  else if (legs.some(leg => leg.calcMode === 'FULL')) {
    coverage = { numerator: 1n, denominator: 1n }
    if (legs.length !== 1) issue = '全额腿必须独占该侧'
  } else {
    for (const leg of legs) {
      if (leg.calcMode !== 'RATIO') continue
      const ratio = parseRatio(leg.ratioNumerator, leg.ratioDenominator)
      if (!ratio) {
        issue = '分子和分母须为正整数，分子不能超过分母'
        continue
      }
      const divisor = gcd(coverage.denominator, ratio.denominator)
      coverage = reduce(
        coverage.numerator * (ratio.denominator / divisor) + ratio.numerator * (coverage.denominator / divisor),
        coverage.denominator * (ratio.denominator / divisor),
      )
    }
    if (remainders > 1) issue = '该侧最多配置一条余数腿'
    else if (remainders === legs.length) issue = '单腿全额分配请选择全额模式'
    else if (!issue && coverage.numerator > coverage.denominator) issue = '比例和超过 100%'
    else if (!issue && !remainders && coverage.numerator !== coverage.denominator) issue = '无余数兜底时比例和必须等于 100%'
  }
  return { coverage, remainders, issue }
}
