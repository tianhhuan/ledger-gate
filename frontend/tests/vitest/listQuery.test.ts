import { describe, expect, it } from 'vitest'
import { auditListRequest, userListRequest } from '../../src/lib/listQuery'

const start = (day: string) => new Date(day + 'T00:00:00').toISOString()
const nextDay = (day: string) => {
  const date = new Date(day + 'T00:00:00')
  date.setDate(date.getDate() + 1)
  return date.toISOString()
}

describe('server-side list query parameters', () => {
  it('pushes the user date range to the server with the requested page untouched', () => {
    const params = userListRequest({
      page: 3, pageSize: 20, sort: '-createdAt', keyword: 'ali', deptId: '7',
      enabled: 'true', from: '2026-01-01', to: '2026-01-31',
    })
    expect(params).toEqual({
      page: 3, pageSize: 20, sort: '-createdAt', keyword: 'ali', deptId: '7',
      enabled: true, from: start('2026-01-01'), to: nextDay('2026-01-31'),
    })
  })

  it('does not add date or status conditions for empty user filters', () => {
    expect(userListRequest({ page: 2, pageSize: 10 })).toStrictEqual({
      page: 2, pageSize: 10, enabled: undefined, from: undefined, to: undefined,
    })
    expect(userListRequest({ page: 1, pageSize: 20, enabled: 'anything', from: 'bad', to: '2026/02/30' })).toStrictEqual({
      page: 1, pageSize: 20, enabled: undefined, from: undefined, to: undefined,
    })
  })

  it('sends audit action together with keyword and all other filters', () => {
    const params = auditListRequest({
      page: 4, pageSize: 20, sort: '-createdAt', keyword: 'admin', module: 'users',
      action: 'Cre%ate_User!', actorUserId: '9', status: 'SUCCESS',
      from: '2026-01-01', to: '2026-01-31',
    }, false)
    expect(params).toEqual({
      page: 4, pageSize: 20, sort: '-createdAt', keyword: 'admin', module: 'users',
      action: 'Cre%ate_User!', actorUserId: '9', status: 'SUCCESS',
      from: start('2026-01-01'), to: nextDay('2026-01-31'),
    })
  })

  it('keeps personal audit requests limited to personal endpoint fields', () => {
    const params = auditListRequest({
      page: 2, pageSize: 20, keyword: 'create', action: 'createUser', module: 'users',
      actorUserId: '999', status: 'FAILED', from: '2026-01-01', to: '2026-01-31',
    }, true)
    expect(params).toStrictEqual({ page: 2, pageSize: 20, keyword: 'create', status: 'FAILED' })
  })

  it('drops invalid audit actor ids and ignores invalid status', () => {
    const params = auditListRequest({ page: 1, pageSize: 20, actorUserId: 'abc', status: 'OTHER' }, false)
    expect(params).toStrictEqual({
      page: 1, pageSize: 20, module: undefined, action: undefined,
      actorUserId: undefined, status: undefined, from: undefined, to: undefined,
    })
  })
})
