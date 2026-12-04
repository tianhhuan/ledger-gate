import { defineComponent, h } from 'vue'
import type { RouteRecordRaw } from 'vue-router'
import type { Schema } from '@/api/types'
import { viewRegistry } from './viewRegistry'

export type NavNode = Schema<'NavNode'>
type NavigationNode = Omit<NavNode, 'children'> & { moduleKey?: string; children: NavigationNode[] }
export type NavPage = NavNode & { type: 'PAGE'; componentKey: string }

export function listPages(nodes: readonly NavNode[]): NavPage[] {
  return nodes.flatMap(node => {
    const children = listPages(node.children)
    return node.type === 'PAGE' && node.componentKey
      ? [{ ...node, type: 'PAGE', componentKey: node.componentKey }, ...children]
      : children
  })
}

export function createNavigation(
  items: readonly NavigationNode[],
  existing: readonly { name?: string | symbol; path: string }[],
  enabledModules: ReadonlySet<string>,
) {
  const routeNames = new Set(existing.map(route => route.name))
  const paths = new Set(existing.map(route => route.path.toLowerCase()))

  function resolve(nodes: readonly NavigationNode[]): { menu: NavNode[]; routes: RouteRecordRaw[] } {
    const menu: NavNode[] = []
    const routes: RouteRecordRaw[] = []
    for (const node of [...nodes].sort((left, right) => left.sort - right.sort)) {
      if (!node.routeName || !/^\/(?:[^/?#:%*+()\\]+\/)*[^/?#:%*+()\\]+$/.test(node.path)) continue
      const path = node.path.toLowerCase()
      if (node.moduleKey !== undefined && !enabledModules.has(node.moduleKey)) continue
      if ((path === '/gw' || path.startsWith('/gw/')) && !enabledModules.has('ai-gateway')) continue
      if ((path === '/ledger' || path.startsWith('/ledger/')) && !enabledModules.has('ledger')) continue
      if (routeNames.has(node.routeName) || paths.has(path)) continue
      const loadView = node.componentKey && Object.hasOwn(viewRegistry, node.componentKey)
        ? viewRegistry[node.componentKey]
        : undefined
      if (node.type !== 'DIR' && (node.type !== 'PAGE' || !loadView)) continue

      routeNames.add(node.routeName)
      paths.add(path)
      const meta = { title: node.title, keepAlive: node.keepAlive, dynamic: true }
      if (node.type === 'DIR') {
        const children = resolve(node.children)
        const firstPage = listPages(children.menu)[0]
        if (!firstPage) {
          routeNames.delete(node.routeName)
          paths.delete(path)
          continue
        }
        menu.push({ ...node, children: children.menu })
        routes.push({ path: node.path, name: node.routeName, meta, redirect: firstPage.path, children: children.routes })
      } else if (loadView) {
        menu.push({ ...node, children: [] })
        routes.push({
          path: node.path,
          name: node.routeName,
          meta,
          component: async () => {
            const view = await loadView()
            return defineComponent({ name: node.routeName, setup: () => () => h(view, { title: node.title }) })
          },
        })
      }
    }
    return { menu, routes }
  }

  return resolve(items)
}
