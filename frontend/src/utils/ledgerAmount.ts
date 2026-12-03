const min = -(1n << 63n)
const max = (1n << 63n) - 1n

function factorFor(scale: number): bigint {
  if (!Number.isInteger(scale) || scale < 0 || scale > 18) throw new RangeError('资产精度必须在 0 到 18 之间')
  return 10n ** BigInt(scale)
}

export function formatMinorAmount(minorStr: string, scale: number, symbol?: string): string {
  const factor = factorFor(scale)
  if (/^-?[0-9]+$/.exec(minorStr)?.[0] !== minorStr) throw new TypeError('最小单位金额必须为整数字符串')
  const value = BigInt(minorStr)
  const absolute = value < 0n ? -value : value
  const whole = (absolute / factor).toString()
  const fraction = scale ? '.' + (absolute % factor).toString().padStart(scale, '0') : ''
  return (value < 0n ? '-' : '') + (symbol ?? '') + whole + fraction
}

export function parseDisplayAmountToMinor(displayStr: string, scale: number): string {
  const factor = factorFor(scale)
  const match = /^(-?)([0-9]+)(?:\.([0-9]+))?$/.exec(displayStr.trim())
  if (!match) throw new TypeError('请输入十进制金额')
  const fraction = match[3] ?? ''
  if (fraction.length > scale) throw new RangeError(`该资产最多支持 ${scale} 位小数`)
  const amount = BigInt(match[2]!) * factor + BigInt(fraction.padEnd(scale, '0') || '0')
  const signed = match[1] === '-' ? -amount : amount
  if (signed < min || signed > max) throw new RangeError('金额超出有符号 64 位整数范围')
  return signed.toString()
}

export interface SplitMinorAmount {
  sign: '' | '-'
  symbol: string
  symbolNeedsSpace: boolean
  integerPart: string
  majorFraction: string
  minorFraction: string
  isZero: boolean
  fullText: string
}

export function splitMinorAmount(
  minorStr: string,
  scale: number,
  symbol = '',
  primaryFractionDigits = 2,
): SplitMinorAmount {
  const factor = factorFor(scale)
  if (/^-?[0-9]+$/.exec(minorStr)?.[0] !== minorStr) throw new TypeError('最小单位金额必须为整数字符串')
  if (primaryFractionDigits < 0 || primaryFractionDigits % 1 !== 0) throw new RangeError('主精度位数必须为非负整数')

  const value = BigInt(minorStr)
  const sign = value < 0n ? '-' : ''
  const absolute = value < 0n ? -value : value
  const whole = (absolute / factor).toString()
  const fraction = scale ? (absolute % factor).toString().padStart(scale, '0') : ''
  const unit = symbol.trim()
  const symbolNeedsSpace = [...unit].length > 1
  const decimal = whole + (scale ? '.' + fraction : '')
  const fullText = symbolNeedsSpace && scale === 0
    ? sign + decimal + ' ' + unit
    : sign + unit + (symbolNeedsSpace ? ' ' : '') + decimal

  return {
    sign,
    symbol: unit,
    symbolNeedsSpace,
    integerPart: whole.replace(/\B(?=([0-9]{3})+(?![0-9]))/g, ','),
    majorFraction: scale ? '.' + fraction.slice(0, primaryFractionDigits) : '',
    minorFraction: fraction.slice(primaryFractionDigits),
    isZero: value === 0n,
    fullText,
  }
}
