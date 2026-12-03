import { deepEqual, equal, throws } from 'node:assert/strict'
import { test } from 'node:test'
import { formatMinorAmount, parseDisplayAmountToMinor, splitMinorAmount } from '../src/utils/ledgerAmount.ts'

test('formats a signed amount with precision and symbol', () => {
  equal(formatMinorAmount('-12001', 3, '¥'), '-¥12.001')
  equal(parseDisplayAmountToMinor('-12.001', 3), '-12001')
})
test('normalizes zero and preserves scale at either boundary', () => {
  equal(formatMinorAmount('-0', 0), '0')
  equal(formatMinorAmount('0', 9), '0.000000000')
  equal(parseDisplayAmountToMinor('-0.000000000', 9), '0')
  equal(parseDisplayAmountToMinor('25', 0), '25')
})
test('round trips amounts above MAX_SAFE_INTEGER at scale 0 and 9', () => {
  const amount = '9007199254740993123'
  equal(formatMinorAmount(amount, 0), amount)
  equal(formatMinorAmount(amount, 9), '9007199254.740993123')
  equal(parseDisplayAmountToMinor(formatMinorAmount(amount, 9), 9), amount)
})
test('handles signed long endpoints and larger derived aggregates', () => {
  equal(parseDisplayAmountToMinor('9223372036854775807', 0), '9223372036854775807')
  equal(parseDisplayAmountToMinor('-9223372036854775808', 0), '-9223372036854775808')
  equal(formatMinorAmount('18014398509481986246', 2), '180143985094819862.46')
  throws(() => parseDisplayAmountToMinor('9223372036854775808', 0), RangeError)
  throws(() => parseDisplayAmountToMinor('-9223372036854775809', 0), RangeError)
})
test('rejects malformed amounts, excessive precision and invalid scales', () => {
  for (const value of ['1e3', '1,000', '+3', '1.', '', '--8']) {
    throws(() => parseDisplayAmountToMinor(value, 2), TypeError)
    throws(() => formatMinorAmount(value, 2), TypeError)
  }
  throws(() => parseDisplayAmountToMinor('1.1', 0), RangeError)
  throws(() => parseDisplayAmountToMinor('0.0000000001', 9), RangeError)
  throws(() => formatMinorAmount('1', 19), RangeError)
})

test('splits zero and negative zero without a sign', () => {
  deepEqual(splitMinorAmount('-0', 9, '$'), {
    sign: '', symbol: '$', symbolNeedsSpace: false,
    integerPart: '0', majorFraction: '.00', minorFraction: '0000000', isZero: true, fullText: '$0.000000000',
  })
  equal(splitMinorAmount('0', 0).fullText, '0')
})

test('groups whole digits and preserves an exact negative scale-two amount', () => {
  deepEqual(splitMinorAmount('-123470', 2, '¥'), {
    sign: '-', symbol: '¥', symbolNeedsSpace: false,
    integerPart: '1,234', majorFraction: '.70', minorFraction: '', isZero: false, fullText: '-¥1234.70',
  })
  equal(splitMinorAmount('99999', 2).integerPart, '999')
  equal(splitMinorAmount('100000', 2).integerPart, '1,000')
  equal(splitMinorAmount('1000000', 0).integerPart, '1,000,000')
})

test('keeps the full scale-nine fraction and spaces multi-character codes once', () => {
  deepEqual(splitMinorAmount('58707809551', 9, '$'), {
    sign: '', symbol: '$', symbolNeedsSpace: false,
    integerPart: '58', majorFraction: '.70', minorFraction: '7809551', isZero: false, fullText: '$58.707809551',
  })
  for (const symbol of ['$', '¥', '€', '£']) {
    equal(splitMinorAmount('2291123474', 9, symbol).fullText, symbol + '2.291123474')
  }
  const usd = splitMinorAmount('58707809551', 9, ' USD ')
  equal(usd.symbolNeedsSpace, true)
  equal(usd.fullText, 'USD 58.707809551')
  deepEqual(splitMinorAmount('100', 0, 'PTS'), {
    sign: '', symbol: 'PTS', symbolNeedsSpace: true,
    integerPart: '100', majorFraction: '', minorFraction: '', isZero: false, fullText: '100 PTS',
  })
  equal(splitMinorAmount('100', 0, '').symbolNeedsSpace, false)
  equal(splitMinorAmount('100', 0, '').fullText, '100')
})

test('preserves integers above MAX_SAFE_INTEGER, signed 64-bit endpoints and larger aggregates', () => {
  equal(splitMinorAmount('9007199254740993', 0).integerPart, '9,007,199,254,740,993')
  equal(splitMinorAmount('9223372036854775807', 9).fullText, '9223372036.854775807')
  equal(splitMinorAmount('-9223372036854775808', 9).fullText, '-9223372036.854775808')
  equal(splitMinorAmount('18446744073709551614', 2).fullText, '184467440737095516.14')
})

test('allows custom primary precision without rounding or losing the decimal point', () => {
  const amount = '58707809551'
  const custom = splitMinorAmount(amount, 9, '', 4)
  equal(custom.majorFraction, '.7078')
  equal(custom.minorFraction, '09551')
  equal(custom.fullText, '58.707809551')
  equal(splitMinorAmount(amount, 9, '', 0).majorFraction, '.')
  equal(splitMinorAmount(amount, 9, '', 0).minorFraction, '707809551')
  equal(splitMinorAmount(amount, 9, '', 12).minorFraction, '')
  equal(splitMinorAmount('1', 18).fullText, '0.000000000000000001')
})

test('rejects invalid scales, integer strings and primary precision', () => {
  for (const scale of [-1, 1.5, 19]) throws(() => splitMinorAmount('1', scale), RangeError)
  for (const amount of ['', '+1', '1.2', '1\n', '1e3']) throws(() => splitMinorAmount(amount, 2), TypeError)
  for (const digits of [-1, 1.5, Infinity, NaN]) throws(() => splitMinorAmount('1', 2, '', digits), RangeError)
})
