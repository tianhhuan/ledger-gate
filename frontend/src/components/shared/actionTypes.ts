export interface RowAction {
  label: string
  permission?: string
  run: () => void | Promise<void>
  destructive?: boolean
  disabled?: boolean
}
