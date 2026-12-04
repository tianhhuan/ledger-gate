import { expect, test } from 'vitest'
import { createNavigation, listPages } from '@/router/navigation'
import type { NavNode } from '@/router/navigation'

let id = 0
function node(routeName: string, path: string, fields: Partial<NavNode> & { moduleKey?: string } = {}) {
  return {
    id: String(++id),
    title: routeName,
    routeName,
    path,
    type: 'PAGE',
    componentKey: 'dashboard/summary',
    icon: null,
    keepAlive: false,
    sort: 0,
    children: [],
    ...fields,
  } satisfies NavNode & { moduleKey?: string }
}

const gatewayPages = [
  node('GwDashboard', '/gw/dashboard', { componentKey: 'gw/dashboard' }),
  node('TaggedGateway', '/custom/gateway', { moduleKey: 'ai-gateway', componentKey: 'gw/dashboard' }),
]
const menu = [
  node('AiGateway', '/gw', { type: 'DIR', componentKey: null, children: gatewayPages }),
  node('ExtensionDirectory', '/extensions', { type: 'DIR', componentKey: null, children: gatewayPages }),
  node('Dashboard', '/dashboard'),
  node('LedgerCenter', '/ledger/center', { componentKey: 'ledger/center' }),
]

test('omits disabled gateway routes and directories with no remaining pages', () => {
  const resolved = createNavigation(menu, [], new Set(['core', 'ledger']))
  expect(resolved.routes.map(route => route.name)).toEqual(['Dashboard', 'LedgerCenter'])
  expect(listPages(resolved.menu).map(page => page.path)).toEqual(['/dashboard', '/ledger/center'])
})

test('keeps directories with an enabled page and redirects to that page', () => {
  const directory = node('Mixed', '/mixed', { type: 'DIR', componentKey: null, children: [
    node('LedgerCenter', '/Ledger/center', { componentKey: 'ledger/center' }),
    node('Dashboard', '/dashboard'),
  ] })
  const resolved = createNavigation([directory], [], new Set(['core']))
  expect(resolved.routes).toMatchObject([{ name: 'Mixed', redirect: '/dashboard', children: [{ name: 'Dashboard' }] }])
  expect(listPages(resolved.menu).map(page => page.path)).toEqual(['/dashboard'])
})

test('registers gateway pages when the gateway is enabled', () => {
  const resolved = createNavigation(menu, [], new Set(['core', 'ledger', 'ai-gateway']))
  expect(resolved.routes[0]).toMatchObject({ name: 'AiGateway', redirect: '/gw/dashboard' })
  expect(listPages(resolved.menu).map(page => page.path))
    .toEqual(['/gw/dashboard', '/custom/gateway', '/dashboard', '/ledger/center'])
})
