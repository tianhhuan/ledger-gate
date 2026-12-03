import { formatMinorAmount, parseDisplayAmountToMinor } from './ledgerAmount.ts'

export const NANO_USD_SCALE = 9

export interface FormatNanoUsdOptions {
  symbol?: string
  minDecimals?: number
}

/**
 * Losslessly formats an integer nanoUsd string into a human-readable USD string
 * (e.g. "4200000" -> "$0.0042", "12850000000" -> "$12.85", "0" -> "$0.00").
 */
export function formatNanoUsd(
  nanoUsdStr: string | null | undefined,
  options: FormatNanoUsdOptions = {},
): string {
  if (nanoUsdStr === null || nanoUsdStr === undefined || nanoUsdStr === '') return '—'
  const { symbol = '$', minDecimals = 2 } = options
  if (!Number.isInteger(minDecimals) || minDecimals < 0 || minDecimals > NANO_USD_SCALE) {
    throw new RangeError('minDecimals 必须在 0 到 9 之间')
  }
  const raw = formatMinorAmount(nanoUsdStr, NANO_USD_SCALE)
  const negative = raw.startsWith('-')
  const unsigned = negative ? raw.slice(1) : raw
  const [whole, fraction = ''] = unsigned.split('.')
  let trimmed = fraction.replace(/0+$/, '')
  if (trimmed.length < minDecimals) {
    trimmed = trimmed.padEnd(minDecimals, '0')
  }
  const body = trimmed.length > 0 ? `${whole}.${trimmed}` : whole
  return `${negative ? '-' : ''}${symbol}${body}`
}

/**
 * Losslessly formats an integer nanoUsd string into a plain decimal string for form inputs.
 */
export function nanoUsdToUsdInput(nanoUsdStr: string | null | undefined): string {
  if (nanoUsdStr === null || nanoUsdStr === undefined || nanoUsdStr === '') return ''
  return formatNanoUsd(nanoUsdStr, { symbol: '', minDecimals: 0 })
}

/**
 * Losslessly parses a USD decimal string into an integer nanoUsd string (64-bit signed range).
 */
export function parseUsdToNanoUsd(usdDisplayStr: string): string {
  return parseDisplayAmountToMinor(usdDisplayStr, NANO_USD_SCALE)
}

/**
 * Losslessly parses a non-negative USD decimal string into an integer nanoUsd string.
 */
export function parseNonNegativeUsdToNanoUsd(usdDisplayStr: string): string {
  const minor = parseUsdToNanoUsd(usdDisplayStr)
  if (BigInt(minor) < 0n) {
    throw new RangeError('金额不能为负数')
  }
  return minor
}

/**
 * Losslessly parses a strictly positive USD decimal string into an integer nanoUsd string.
 */
export function parsePositiveUsdToNanoUsd(usdDisplayStr: string): string {
  const minor = parseUsdToNanoUsd(usdDisplayStr)
  if (BigInt(minor) <= 0n) {
    throw new RangeError('金额必须大于 0')
  }
  return minor
}

/**
 * Losslessly converts "USD / 1M tokens" input to "nanoUsd / 1M tokens" integer string.
 */
export function parseUsdPerMillionToNanoUsdPerMillion(usdDisplayStr: string): string {
  return parseNonNegativeUsdToNanoUsd(usdDisplayStr)
}

/**
 * Losslessly converts "nanoUsd / 1M tokens" integer string to "USD / 1M tokens" form input string.
 */
export function nanoUsdPerMillionToUsdInput(nanoUsdStr: string | null | undefined): string {
  return nanoUsdToUsdInput(nanoUsdStr)
}

/**
 * Validates and normalizes a strictly positive decimal multiplier string without float drift.
 */
export function normalizePositiveMultiplier(raw: string): string {
  const trimmed = raw.trim()
  const match = /^([0-9]+)(?:\.([0-9]+))?$/.exec(trimmed)
  if (!match) {
    throw new TypeError('倍率必须为正十进制数')
  }
  const whole = match[1]!.replace(/^0+(?=\d)/, '')
  const frac = (match[2] ?? '').replace(/0+$/, '')
  if (whole === '0' && frac === '') {
    throw new RangeError('倍率必须大于 0')
  }
  return frac ? `${whole}.${frac}` : whole
}

/**
 * Human-readable pricing unit label for each GwPricingMode.
 */
export function pricingUnitLabel(mode: string): string {
  switch (mode) {
    case 'PER_AUDIO_SECOND':
      return 'USD / 秒'
    case 'PER_1K_CHARS':
      return 'USD / 1K 字符'
    case 'PER_IMAGE':
      return 'USD / 张'
    case 'PER_VIDEO_SECOND':
      return 'USD / 秒'
    case 'PER_JOB':
      return 'USD / 次'
    default:
      return 'USD / 1M tokens'
  }
}

/**
 * Losslessly computes PER_AUDIO_SECOND cost in nanoUSD using integer BigInt arithmetic:
 * floor(audioDurationMs * unitPriceNanoUsd / 1000).
 */
export function calculateAudioSecondNanoUsd(
  audioDurationMs: number | bigint,
  unitPriceNanoUsd: string,
): string {
  const ms = typeof audioDurationMs === 'bigint' ? audioDurationMs : BigInt(Math.trunc(audioDurationMs))
  if (ms <= 0n) return '0'
  const unit = BigInt(unitPriceNanoUsd)
  if (unit < 0n) throw new RangeError('单价不能为负数')
  return ((ms * unit) / 1000n).toString()
}

/**
 * Losslessly computes PER_1K_CHARS cost in nanoUSD using integer BigInt arithmetic:
 * floor(inputCharCount * unitPriceNanoUsd / 1000).
 */
export function calculateChar1kNanoUsd(
  inputCharCount: number | bigint,
  unitPriceNanoUsd: string,
): string {
  const chars = typeof inputCharCount === 'bigint' ? inputCharCount : BigInt(Math.trunc(inputCharCount))
  if (chars <= 0n) return '0'
  const unit = BigInt(unitPriceNanoUsd)
  if (unit < 0n) throw new RangeError('单价不能为负数')
  return ((chars * unit) / 1000n).toString()
}

export interface TokenUsageCounts {
  inputTokens: number
  outputTokens: number
  reasoningTokens: number
  cacheReadTokens: number
  cacheWriteTokens: number
}

export interface TokenPricingSchedule {
  inputPriceNanoUsdPerMillionTokens: string
  outputPriceNanoUsdPerMillionTokens: string
  reasoningPriceNanoUsdPerMillionTokens?: string | null
  cacheReadPriceNanoUsdPerMillionTokens: string
  cacheWritePriceNanoUsdPerMillionTokens: string
  tieredPricing?: {
    longContextThresholdTokens: number
    inputPriceNanoUsd: string
    outputPriceNanoUsd: string
    reasoningPriceNanoUsd?: string | null
    cacheReadPriceNanoUsd: string
    cacheWritePriceNanoUsd: string
  } | null
}

/**
 * Losslessly computes 5D token billing in nanoUSD using integer BigInt arithmetic,
 * matching GwPricingCalculator (including long-context tiered pricing threshold).
 */
export function estimateTokenCostNanoUsd(
  usage: TokenUsageCounts,
  schedule: TokenPricingSchedule,
): { costNanoUsd: string; tieredApplied: boolean } {
  const input = BigInt(Math.max(0, Math.trunc(usage.inputTokens)))
  const output = BigInt(Math.max(0, Math.trunc(usage.outputTokens)))
  const reasoning = BigInt(Math.max(0, Math.trunc(usage.reasoningTokens)))
  const cacheRead = BigInt(Math.max(0, Math.trunc(usage.cacheReadTokens)))
  const cacheWrite = BigInt(Math.max(0, Math.trunc(usage.cacheWriteTokens)))

  const tier = schedule.tieredPricing
  const tieredApplied = !!tier && (input + cacheRead + cacheWrite > BigInt(tier.longContextThresholdTokens))

  const pIn = BigInt(tieredApplied ? tier!.inputPriceNanoUsd : schedule.inputPriceNanoUsdPerMillionTokens)
  const pOut = BigInt(tieredApplied ? tier!.outputPriceNanoUsd : schedule.outputPriceNanoUsdPerMillionTokens)
  const pReason = BigInt(
    tieredApplied
      ? (tier!.reasoningPriceNanoUsd ?? tier!.outputPriceNanoUsd)
      : (schedule.reasoningPriceNanoUsdPerMillionTokens ?? schedule.outputPriceNanoUsdPerMillionTokens),
  )
  const pCacheRead = BigInt(tieredApplied ? tier!.cacheReadPriceNanoUsd : schedule.cacheReadPriceNanoUsdPerMillionTokens)
  const pCacheWrite = BigInt(tieredApplied ? tier!.cacheWritePriceNanoUsd : schedule.cacheWritePriceNanoUsdPerMillionTokens)

  const total = (
    input * pIn +
    output * pOut +
    reasoning * pReason +
    cacheRead * pCacheRead +
    cacheWrite * pCacheWrite
  ) / 1_000_000n

  return { costNanoUsd: total.toString(), tieredApplied }
}
