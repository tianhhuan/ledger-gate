import { deepEqual, equal, throws } from 'node:assert/strict'
import { test } from 'node:test'
import {
  cidrListError,
  formatGracePeriod,
  formatGraceRemaining,
  parseCidrList,
  parseConcurrentRequests,
  routeTypeLabels,
  routeTypeOptions,
} from '../src/utils/gwKeyPolicy.ts'

test('splits CIDRs on commas and whitespace and deduplicates in input order', () => {
  deepEqual(parseCidrList(' , 192.0.2.0/24, 2001:db8::/32\n192.0.2.0/24\t::1/128 '), {
    valid: ['192.0.2.0/24', '2001:db8::/32', '::1/128'],
    invalid: [],
    exceededLimit: false,
  })
  deepEqual(parseCidrList(' ,\n '), { valid: [], invalid: [], exceededLimit: false })
})

test('accepts IPv4 and IPv6 boundary prefixes, full addresses and IPv4-mapped IPv6', () => {
  const valid = ['0.0.0.0/0', '255.255.255.255/32', '::/0', '::ffff:192.0.2.1/128', '1:2:3:4:5:6:7:8/128']
  deepEqual(parseCidrList(valid.join(' ')), { valid, invalid: [], exceededLimit: false })
})

test('rejects malformed addresses and missing or out-of-range prefixes', () => {
  const invalid = [
    '192.0.2.1', '192.0.2.1/', '256.0.0.0/8', '192.0.02.1/24', '127.1/8', '192.0.2.1/33',
    '::/129', '::/01', '::/-1', '::/1/2', '2001:::1/64', '2001::1::2/64', '1:2:3:4:5:6:7::8/64',
    '1:2:3:4:5:6:7/64', 'fe80::1%eth0/64', '[::1]/128', '::ffff:300.0.0.1/128', 'example.test/24',
  ]
  deepEqual(parseCidrList([...invalid, invalid[0]].join('\n')), { valid: [], invalid, exceededLimit: false })
})

test('flags the 65th distinct valid CIDR and reports invalid input', () => {
  const entries = Array.from({ length: 65 }, (_, index) => `192.0.2.${index}/32`)
  equal(parseCidrList([...entries.slice(0, 64), entries[0]].join(',')).exceededLimit, false)
  const result = parseCidrList([...entries, 'invalid'].join(','))
  equal(result.valid.length, 65)
  equal(result.exceededLimit, true)
  equal(cidrListError(result), '最多允许 64 条 CIDR。无效 CIDR：invalid')
})

test('clears HTTP concurrency with null and validates the integer range when enabled', () => {
  equal(parseConcurrentRequests(false, 'invalid'), null)
  equal(parseConcurrentRequests(true, '1'), 1)
  equal(parseConcurrentRequests(true, 10000), 10000)
  for (const value of ['', '0', '10001', '-1', 'NaN', 'Infinity', '1.5']) {
    throws(() => parseConcurrentRequests(true, value), /1–10000/)
  }
})

test('formats rotation presets and composite durations', () => {
  equal(formatGracePeriod(0), '0 秒')
  equal(formatGracePeriod(3600), '1 小时')
  equal(formatGracePeriod(86400), '1 天')
  equal(formatGracePeriod(604800), '7 天')
  equal(formatGracePeriod(90061), '1 天 1 小时 1 分钟 1 秒')
})

test('rounds remaining grace up to the next second and handles expiry', () => {
  const expiry = '2026-01-01T00:00:00Z'
  const now = Date.parse(expiry)
  equal(formatGraceRemaining(expiry, now - 500), '剩余 1 秒')
  equal(formatGraceRemaining(expiry, now), '已到期')
  equal(formatGraceRemaining(expiry, now + 1), '已到期')
  equal(formatGraceRemaining(null, now), '—')
  equal(formatGraceRemaining('invalid', now), '—')
})

test('provides labels for all six route types', () => {
  deepEqual(routeTypeOptions, ['CHAT', 'EMBEDDING', 'IMAGE', 'VIDEO', 'AUDIO_STT', 'AUDIO_TTS'])
  equal(routeTypeLabels.AUDIO_STT, '语音转文字')
  equal(routeTypeLabels.AUDIO_TTS, '文字转语音')
})
