import type { Schema } from '@/api/types'

export function browserTimeZone(): string | undefined {
  const tz = Intl.DateTimeFormat().resolvedOptions().timeZone
  return tz || undefined
}

export function formatActivityDay(date: string): string {
  const match = /^\d{4}-(\d{2})-(\d{2})$/.exec(date)
  if (!match) return date
  return `${Number(match[1])}/${Number(match[2])}`
}

export function toActivityViewModel(activity: Schema<'DashboardActivity'>) {
  return {
    points: activity.buckets.map(bucket => ({
      label: formatActivityDay(bucket.date),
      value: bucket.count,
    })),
    recent: activity.recent,
  }
}
