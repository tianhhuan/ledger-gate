import { deepEqual, equal, throws } from 'node:assert/strict'
import { test } from 'node:test'
import {
  calculateAudioSecondNanoUsd,
  calculateChar1kNanoUsd,
  estimateTokenCostNanoUsd,
  formatNanoUsd,
  nanoUsdPerMillionToUsdInput,
  nanoUsdToUsdInput,
  normalizePositiveMultiplier,
  parseNonNegativeUsdToNanoUsd,
  parsePositiveUsdToNanoUsd,
  parseUsdPerMillionToNanoUsdPerMillion,
  parseUsdToNanoUsd,
  pricingUnitLabel,
} from '../src/utils/gwPricing.ts'

test('formats nanoUsd values with adaptive precision and zero handling', () => {
  equal(formatNanoUsd('0'), '$0.00')
  equal(formatNanoUsd('-0'), '$0.00')
  equal(formatNanoUsd('4200000'), '$0.0042')
  equal(formatNanoUsd('12850000000'), '$12.85')
  equal(formatNanoUsd('1'), '$0.000000001')
  equal(formatNanoUsd('-1500000000'), '-$1.50')
  equal(formatNanoUsd(null), '—')
})

test('converts USD and USD/1M tokens to nanoUsd losslessly without float drift', () => {
  equal(parseUsdToNanoUsd('0.0042'), '4200000')
  equal(parseUsdToNanoUsd('12.85'), '12850000000')
  equal(parseUsdToNanoUsd('0.000000001'), '1')
  equal(parseUsdPerMillionToNanoUsdPerMillion('0.15'), '150000000')
  equal(parseUsdPerMillionToNanoUsdPerMillion('2.5'), '2500000000')
  equal(parseUsdPerMillionToNanoUsdPerMillion('0'), '0')
  equal(nanoUsdPerMillionToUsdInput('150000000'), '0.15')
  equal(nanoUsdToUsdInput('0'), '0')
  equal(nanoUsdToUsdInput('1'), '0.000000001')
})

test('handles arbitrary-precision aggregates and 64-bit signed boundaries', () => {
  const maxLong = '9223372036854775807'
  equal(formatNanoUsd(maxLong), '$9223372036.854775807')
  equal(parseUsdToNanoUsd('9223372036.854775807'), maxLong)
  throws(() => parseUsdToNanoUsd('9223372036.854775808'), RangeError)

  const hugeAggregate = '18014398509481986246'
  equal(formatNanoUsd(hugeAggregate), '$18014398509.481986246')
})

test('validates non-negative, positive, and multiplier constraints', () => {
  equal(parseNonNegativeUsdToNanoUsd('0'), '0')
  throws(() => parseNonNegativeUsdToNanoUsd('-0.01'), RangeError)
  throws(() => parsePositiveUsdToNanoUsd('0'), RangeError)
  equal(parsePositiveUsdToNanoUsd('0.000000001'), '1')
  throws(() => parseUsdToNanoUsd('0.0000000001'), RangeError)

  equal(normalizePositiveMultiplier('01.500'), '1.5')
  equal(normalizePositiveMultiplier('2.00'), '2')
  throws(() => normalizePositiveMultiplier('0'), RangeError)
  throws(() => normalizePositiveMultiplier('-1.5'), TypeError)
})

test('computes audio second and 1k-char pricing losslessly via BigInt', () => {
  equal(pricingUnitLabel('PER_AUDIO_SECOND'), 'USD / 秒')
  equal(pricingUnitLabel('PER_1K_CHARS'), 'USD / 1K 字符')
  // $0.006 / min = $0.0001 / sec = 100,000 nanoUSD / sec; 1500 ms -> 150,000 nanoUSD
  equal(calculateAudioSecondNanoUsd(1500, parseNonNegativeUsdToNanoUsd('0.0001')), '150000')
  equal(calculateAudioSecondNanoUsd(0, '100000'), '0')
  // $0.015 / 1K chars = 15,000,000 nanoUSD / 1K chars; 128 chars -> 1,920,000 nanoUSD
  equal(calculateChar1kNanoUsd(128, parseNonNegativeUsdToNanoUsd('0.015')), '1920000')
  equal(calculateChar1kNanoUsd(0, '15000000'), '0')
  throws(() => calculateChar1kNanoUsd(10, '-1'), RangeError)
})

test('estimates 5D token cost with long-context tiered pricing via BigInt', () => {
  const schedule = {
    inputPriceNanoUsdPerMillionTokens: '1000000000',
    outputPriceNanoUsdPerMillionTokens: '2000000000',
    reasoningPriceNanoUsdPerMillionTokens: '3000000000',
    cacheReadPriceNanoUsdPerMillionTokens: '100000000',
    cacheWritePriceNanoUsdPerMillionTokens: '500000000',
    tieredPricing: {
      longContextThresholdTokens: 1000,
      inputPriceNanoUsd: '2000000000',
      outputPriceNanoUsd: '4000000000',
      reasoningPriceNanoUsd: null,
      cacheReadPriceNanoUsd: '200000000',
      cacheWritePriceNanoUsd: '1000000000',
    },
  }
  deepEqual(
    estimateTokenCostNanoUsd({ inputTokens: 800, outputTokens: 100, reasoningTokens: 50, cacheReadTokens: 200, cacheWriteTokens: 0 }, schedule),
    { costNanoUsd: '1170000', tieredApplied: false },
  )
  deepEqual(
    estimateTokenCostNanoUsd({ inputTokens: 900, outputTokens: 100, reasoningTokens: 50, cacheReadTokens: 200, cacheWriteTokens: 0 }, schedule),
    { costNanoUsd: '2440000', tieredApplied: true },
  )
})
