import { equal, throws } from 'node:assert/strict'
import { test } from 'node:test'
import { formatMinorAmount, parseDisplayAmountToMinor } from '../src/utils/ledgerAmount.ts'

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
