import { h } from 'vue'
import type { ColumnDef } from '@tanstack/vue-table'
import StatusBadge from '@/components/shared/StatusBadge.vue'
import RowActions from '@/components/shared/RowActions.vue'
import type { RowAction } from '@/components/shared/actionTypes'
import { confirm } from '@/components/shared/confirm'
import { toast } from 'vue-sonner'

export const localTime = (value: string) => new Date(value).toLocaleString('zh-CN', { hour12: false })
export const idOf = (item: { id: string }) => item.id
export const childrenOf = <T extends { children: T[] }>(item: T) => item.children
export const fieldClass = 'h-10 min-w-0 rounded-md border border-input bg-card px-3 text-sm disabled:opacity-50'
export const enabledFilter = (value?: string) => value === 'true' ? true : value === 'false' ? false : undefined
export const enabledBadge = (enabled: boolean) => h(StatusBadge, { label: enabled ? '启用' : '停用', colorTag: enabled ? 'success' : undefined })
export const auditStatus = (value?: string): 'SUCCESS' | 'FAILED' | undefined => value === 'SUCCESS' || value === 'FAILED' ? value : undefined
export const auditBadge = (status: string) => h(StatusBadge, {
  label: status === 'SUCCESS' ? '成功' : '失败', colorTag: status === 'SUCCESS' ? 'success' : 'danger',
})

export function actions<T>(items: (row: T) => RowAction[], collapseToMenu = false): ColumnDef<T> {
  return {
    id: 'actions', header: '操作', enableSorting: false, enableHiding: false,
    meta: collapseToMenu ? { align: 'right' } : undefined,
    cell: ({ row }) => h(RowActions, { actions: items(row.original), collapseToMenu }),
  }
}

export function timeColumn<T extends { createdAt: string }>(label = '创建时间'): ColumnDef<T> {
  return { id: 'createdAt', accessorFn: row => row.createdAt, header: label, cell: ({ row }) => h('time', { class: 'tabular-nums', datetime: row.original.createdAt }, localTime(row.original.createdAt)) }
}

export async function runAction(action: () => Promise<unknown>, onSuccess: () => void, message = '操作成功') {
  try {
    await action()
    onSuccess()
    toast.success(message)
  } catch (error) {
    toast.error(error instanceof Error ? error.message : '操作失败')
  }
}

export async function destructive(title: string, description: string, action: () => Promise<unknown>, onSuccess: () => void, confirmLabel = '确认删除') {
  if (await confirm({ title, description, destructive: true, confirmLabel })) await runAction(action, onSuccess)
}

export function dateBoundary(value?: string, nextDay = false) {
  if (!value || !/^\d{4}-\d{2}-\d{2}$/.test(value)) return undefined
  const date = new Date(`${value}T00:00:00`)
  if (!Number.isFinite(date.getTime())) return undefined
  if (nextDay) date.setDate(date.getDate() + 1)
  return date.toISOString()
}

interface Branch<T> { id: string; children: T[] }
export interface TreeOption { value: string; label: string; disabled?: boolean; children: TreeOption[] }

export function treeOptions<T extends Branch<T>>(nodes: T[], label: (node: T) => string, exclude?: string, disabled?: (node: T) => boolean): TreeOption[] {
  return nodes.filter(node => node.id !== exclude).map(node => ({
    value: node.id, label: label(node), disabled: disabled?.(node),
    children: treeOptions(node.children, label, exclude, disabled),
  }))
}

export function filterTree<T extends Branch<T>>(nodes: T[], matches: (node: T) => boolean): T[] {
  return nodes.flatMap(node => {
    if (matches(node)) return [node]
    const children = filterTree(node.children, matches)
    return children.length ? [{ ...node, children }] : []
  })
}

export function flattenTree<T extends { children: T[] }>(nodes: T[], depth = 0): { node: T; depth: number }[] {
  return nodes.flatMap(node => [{ node, depth }, ...flattenTree(node.children, depth + 1)])
}
