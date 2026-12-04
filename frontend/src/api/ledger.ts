import { http } from './http'
import type { Body, Path, Query, Result } from './types'

const root = '/api/v1/ledger'
const rules = `${root}/posting-rules`
const path = (value: string) => encodeURIComponent(value)

export type TrialBalanceQuery = Omit<Query<'getLedgerTrialBalance'>, 'periodId'> & { periodId?: string | number }

export function buildLedgerTrialBalanceCsvUrl(params: TrialBalanceQuery & { bom?: boolean }) {
  const query = new URLSearchParams()
  for (const [key, value] of Object.entries(params)) {
    if (value !== undefined) query.set(key, String(value))
  }
  return `${root}/trial-balance/export.csv?${query}`
}

export const ledger = {
  listLedgerPeriods: (params: Query<'listLedgerPeriods'>, signal?: AbortSignal) =>
    http<Result<'listLedgerPeriods'>>({ url: `${root}/periods`, params, signal }),
  closeLedgerPeriod: (data: Body<'closeLedgerPeriod'>) =>
    http<Result<'closeLedgerPeriod'>>({ url: `${root}/periods/close`, method: 'POST', data }),
  getLedgerTrialBalance: (params: TrialBalanceQuery, signal?: AbortSignal) =>
    http<Result<'getLedgerTrialBalance'>>({ url: `${root}/trial-balance`, params, signal }),
  buildLedgerTrialBalanceCsvUrl,
  expireOverdueLedgerHolds: (data?: Body<'expireOverdueLedgerHolds'>) =>
    http<Result<'expireOverdueLedgerHolds'>>({ url: `${root}/holds/expire-overdue`, method: 'POST', data }),
  assets: (signal?: AbortSignal) =>
    http<Result<'listLedgerAssets'>>({ url: `${root}/assets`, signal }),
  createAsset: (data: Body<'createLedgerAsset'>) =>
    http<Result<'createLedgerAsset'>>({ url: `${root}/assets`, method: 'POST', data }),
  updateAsset: ({ assetCode }: Path<'updateLedgerAsset'>, data: Body<'updateLedgerAsset'>) =>
    http<Result<'updateLedgerAsset'>>({ url: `${root}/assets/${path(assetCode)}`, method: 'PATCH', data }),
  accounts: (params: Query<'listLedgerAccounts'>, signal?: AbortSignal) =>
    http<Result<'listLedgerAccounts'>>({ url: `${root}/accounts`, params, signal }),
  createAccount: (data: Body<'createLedgerAccount'>) =>
    http<Result<'createLedgerAccount'>>({ url: `${root}/accounts`, method: 'POST', data }),
  accountStatus: ({ id }: Path<'updateLedgerAccountStatus'>, data: Body<'updateLedgerAccountStatus'>) =>
    http<Result<'updateLedgerAccountStatus'>>({ url: `${root}/accounts/${path(id)}/status`, method: 'PATCH', data }),
  statement: ({ id }: Path<'listLedgerAccountEntries'>, params: Query<'listLedgerAccountEntries'>, signal?: AbortSignal) =>
    http<Result<'listLedgerAccountEntries'>>({ url: `${root}/accounts/${path(id)}/entries`, params, signal }),
  transactions: (params: Query<'listLedgerTransactions'>, signal?: AbortSignal) =>
    http<Result<'listLedgerTransactions'>>({ url: `${root}/transactions`, params, signal }),
  post: (data: Body<'postLedgerTransaction'>) =>
    http<Result<'postLedgerTransaction'>>({ url: `${root}/transactions`, method: 'POST', data }),
  transaction: ({ id }: Path<'getLedgerTransaction'>, signal?: AbortSignal) =>
    http<Result<'getLedgerTransaction'>>({ url: `${root}/transactions/${path(id)}`, signal }),
  reverse: ({ id }: Path<'reverseLedgerTransaction'>, data: Body<'reverseLedgerTransaction'>) =>
    http<Result<'reverseLedgerTransaction'>>({ url: `${root}/transactions/${path(id)}/reverse`, method: 'POST', data }),
  holds: (params: Query<'listLedgerHolds'>, signal?: AbortSignal) =>
    http<Result<'listLedgerHolds'>>({ url: `${root}/holds`, params, signal }),
  release: ({ id }: Path<'voidLedgerHold'>, data: Body<'voidLedgerHold'>) =>
    http<Result<'voidLedgerHold'>>({ url: `${root}/holds/${path(id)}/void`, method: 'POST', data }),
  reconcile: (data: Body<'reconcileLedger'>) =>
    http<Result<'reconcileLedger'>>({ url: `${root}/reconcile`, method: 'POST', data }),
  postingRules: (params: Query<'listLedgerPostingRules'>, signal?: AbortSignal) =>
    http<Result<'listLedgerPostingRules'>>({ url: rules, params, signal }),
  createPostingRule: (data: Body<'createLedgerPostingRule'>) =>
    http<Result<'createLedgerPostingRule'>>({ url: rules, method: 'POST', data }),
  postingRule: ({ id }: Path<'getLedgerPostingRule'>, signal?: AbortSignal) =>
    http<Result<'getLedgerPostingRule'>>({ url: `${rules}/${path(id)}`, signal }),
  updatePostingRule: ({ id }: Path<'updateLedgerPostingRule'>, data: Body<'updateLedgerPostingRule'>) =>
    http<Result<'updateLedgerPostingRule'>>({ url: `${rules}/${path(id)}`, method: 'PUT', data }),
  postingRuleEnabled: ({ id }: Path<'updateLedgerPostingRuleEnabled'>, data: Body<'updateLedgerPostingRuleEnabled'>) =>
    http<Result<'updateLedgerPostingRuleEnabled'>>({ url: `${rules}/${path(id)}/enabled`, method: 'PATCH', data }),
  previewPostingRule: ({ ruleCode }: Path<'previewLedgerPostingRule'>, data: Body<'previewLedgerPostingRule'>) =>
    http<Result<'previewLedgerPostingRule'>>({ url: `${rules}/${path(ruleCode)}/preview`, method: 'POST', data }),
  executePostingRule: ({ ruleCode }: Path<'executeLedgerPostingRule'>, data: Body<'executeLedgerPostingRule'>) =>
    http<Result<'executeLedgerPostingRule'>>({ url: `${rules}/${path(ruleCode)}/execute`, method: 'POST', data }),
}
