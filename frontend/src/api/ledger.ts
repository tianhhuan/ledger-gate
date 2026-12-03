import { http } from './http'
import type { Body, Path, Query, Result } from './types'

const root = '/api/v1/ledger'
const path = (value: string) => encodeURIComponent(value)

export const ledger = {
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
}
