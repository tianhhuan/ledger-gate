import { effectScope, nextTick, reactive } from 'vue'
import { afterEach, describe, expect, it, vi } from 'vitest'

type Route = { name: string; path: string; query: Record<string, string | undefined>; hash: string }

let route: Route

vi.mock('vue-router', () => ({
  useRoute: () => route,
  useRouter: () => ({
    resolve: (target: { path: string; query: Record<string, string | undefined>; hash: string }) => target,
    replace: async (target: { path: string; query: Record<string, string | undefined>; hash: string }) => {
      route.path = target.path
      route.query = target.query
      route.hash = target.hash
    },
  }),
}))

afterEach(() => vi.clearAllMocks())

async function flush() {
  await nextTick()
  await Promise.resolve()
  await nextTick()
}

function boundary(day: string, nextDay = false) {
  const date = new Date(day + 'T00:00:00')
  if (nextDay) date.setDate(date.getDate() + 1)
  return date.toISOString()
}

function page(total: number) {
  return (params: any) => {
    const remaining = Math.max(0, total - (params.page - 1) * params.pageSize)
    return {
      items: Array.from({ length: Math.min(params.pageSize, remaining) }, (_, index) => ({
        id: String((params.page - 1) * params.pageSize + index + 1),
      })),
      total, page: params.page, pageSize: params.pageSize,
    }
  }
}

describe('paged list request count', () => {
  it('user list: first load, paging and filter change each issue exactly one api call', async () => {
    route = reactive<Route>({ name: 'users', path: '/users', query: { from: '2026-01-01', to: '2026-01-31' }, hash: '' })
    const scope = effectScope()
    try {
      const { useTableQuery, stringFilter } = await import('../../src/composables/useTableQuery')
      const { usePagedTable } = await import('../../src/composables/usePagedTable')
      const { userListLoader } = await import('../../src/lib/listQuery')
      const calls: Array<Record<string, unknown>> = []
      const api = vi.fn(async (params: any) => {
        calls.push({ ...params })
        return page(250)(params)
      })

      await scope.run(async () => {
        const query = useTableQuery({ keyword: stringFilter, enabled: stringFilter, deptId: stringFilter, from: stringFilter, to: stringFilter }, 20)
        usePagedTable(query, userListLoader(api as any))

        await flush()
        expect(api).toHaveBeenCalledTimes(1)
        expect(calls[0]).toMatchObject({ page: 1, pageSize: 20, from: boundary('2026-01-01'), to: boundary('2026-01-31', true) })

        await query.setPage(2)
        await flush()
        expect(api).toHaveBeenCalledTimes(2)
        expect(calls[1]).toMatchObject({ page: 2, pageSize: 20 })

        await query.setFilters({ from: '2026-02-01', to: '2026-02-28' })
        await flush()
        expect(api).toHaveBeenCalledTimes(3)
        expect(calls[2]).toMatchObject({ page: 1, pageSize: 20, from: boundary('2026-02-01'), to: boundary('2026-02-28', true) })
      })

      expect(calls.every(call => call.pageSize === 20)).toBe(true)
    } finally {
      scope.stop()
    }
  })

  it('audit list: first load, paging and action change each issue exactly one api call', async () => {
    route = reactive<Route>({
      name: 'audit', path: '/audit',
      query: { action: 'createUser', from: '2026-01-01', to: '2026-01-31' }, hash: '',
    })
    const scope = effectScope()
    try {
      const { useTableQuery, stringFilter } = await import('../../src/composables/useTableQuery')
      const { usePagedTable } = await import('../../src/composables/usePagedTable')
      const { auditListLoader } = await import('../../src/lib/listQuery')
      const calls: Array<Record<string, unknown>> = []
      const auditApi = vi.fn(async (params: any) => {
        calls.push({ ...params })
        return page(250)(params)
      })
      const personalApi = vi.fn(async () => page(0)({ page: 1, pageSize: 20 }))

      await scope.run(async () => {
        const query = useTableQuery({
          keyword: stringFilter, module: stringFilter, action: stringFilter,
          actorUserId: stringFilter, status: stringFilter, from: stringFilter, to: stringFilter,
        }, 20)
        usePagedTable(query, (filters, signal) => auditListLoader(auditApi as any, personalApi as any)(filters, false, signal))

        await flush()
        expect(auditApi).toHaveBeenCalledTimes(1)
        expect(calls[0]).toMatchObject({ page: 1, pageSize: 20, action: 'createUser' })

        await query.setPage(3)
        await flush()
        expect(auditApi).toHaveBeenCalledTimes(2)
        expect(calls[1]).toMatchObject({ page: 3, pageSize: 20, action: 'createUser' })

        await query.setFilters({ action: 'deleteUser' })
        await flush()
        expect(auditApi).toHaveBeenCalledTimes(3)
        expect(calls[2]).toMatchObject({ page: 1, pageSize: 20, action: 'deleteUser' })
      })

      expect(personalApi).not.toHaveBeenCalled()
      expect(calls.every(call => call.pageSize === 20)).toBe(true)
    } finally {
      scope.stop()
    }
  })
})
