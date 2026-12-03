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
