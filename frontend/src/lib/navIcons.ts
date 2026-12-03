import { Activity, BellRing, BookOpen, Building2, ClipboardCheck, ClipboardList, Cloud, Cpu, FileText, KeyRound, LayoutDashboard, ListTree, ReceiptText, Settings, Shield, Terminal, Users, Wallet } from '@lucide/vue'
import type { Component } from 'vue'

export const navIcons: Record<string, Component> = {
  dashboard: LayoutDashboard, users: Users, building: Building2, shield: Shield, menu: ListTree,
  book: BookOpen, clipboard: ClipboardList, activity: Activity, settings: Settings, file: FileText,
  hub: Cpu, key: KeyRound, cloud: Cloud, wallet: Wallet, terminal: Terminal,
  ReceiptText, BellRing,
}
export function navIcon(key?: string | null) {
  return key && Object.hasOwn(navIcons, key) ? navIcons[key] : FileText
}

export function resolveFallbackIconByPath(path?: string) {
  return path === '/gw/approvals' ? ClipboardCheck : FileText
}
