<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, useTemplateRef, watch } from 'vue'
import { Activity, ArrowUpRight, Building2, RefreshCw, Shield, UserCheck, Users, Wifi } from '@lucide/vue'
import { init, use } from 'echarts/core'
import type { EChartsType } from 'echarts/core'
import { LineChart } from 'echarts/charts'
import { GridComponent, TooltipComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import { dashboardApi } from '@/api/dashboard'
import { monitorApi } from '@/api/monitor'
import { profileApi } from '@/api/profile'
import type { Schema } from '@/api/types'
import { collectPages, useAdminData } from '@/composables/useAdminData'
import { usePermission } from '@/composables/usePermission'
import { localTime } from '@/lib/admin'
import { navIcon } from '@/lib/navIcons'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import LoadError from '@/components/shared/LoadError.vue'
import PageHeader from '@/components/shared/PageHeader.vue'
import Permission from '@/components/shared/Permission.vue'
import StatusBadge from '@/components/shared/StatusBadge.vue'
import { usePermissionStore } from '@/stores/permission'
import { useSettingsStore } from '@/stores/settings'

defineProps<{ title: string }>()
use([LineChart, GridComponent, TooltipComponent, CanvasRenderer])

const settings = useSettingsStore()
const permissions = usePermissionStore()
const { can } = usePermission()
const read = 'sys:dashboard:read'
const summary = useAdminData(null, dashboardApi.summary, () => can(read))
const health = useAdminData(null, dashboardApi.ready)
const chartHost = useTemplateRef('chartHost')
let chart: EChartsType | undefined
let observer: ResizeObserver | undefined

const metrics = computed(() => [
  { label: '用户总数', value: summary.data.value?.userCount, icon: Users },
  { label: '启用用户', value: summary.data.value?.enabledUserCount, icon: UserCheck },
  { label: '部门数量', value: summary.data.value?.deptCount, icon: Building2 },
  { label: '角色数量', value: summary.data.value?.roleCount, icon: Shield },
])
const allAudit = computed(() => can('sys:audit:read'))
const activity = useAdminData(allAudit, async signal => {
  const days = Array.from({ length: 7 }, (_, index) => {
    const day = new Date()
    day.setHours(0, 0, 0, 0)
    day.setDate(day.getDate() - (6 - index))
    return day
  })
  const from = days[0].toISOString()
  const rows = await collectPages<Schema<'AuditLog'>>(async page => {
    if (allAudit.value) return monitorApi.audit({ page, pageSize: 100, from }, signal)
    const result = await profileApi.audit({ page, pageSize: 100 }, signal)
    if (result.items.some(row => row.createdAt < from)) return { ...result, total: (page - 1) * result.pageSize + result.items.length }
    return result
  })
  const points = days.map((day, index) => ({
    label: new Intl.DateTimeFormat('zh-CN', { month: 'numeric', day: 'numeric' }).format(day),
    value: rows.filter(row => row.createdAt >= day.toISOString() &&
      (index === days.length - 1 || row.createdAt < days[index + 1].toISOString())).length,
  }))
  const recent = rows.slice(0, 5)
  return { points, recent }
})
const shortcutIcons: Record<string, string> = {
  'users/list': 'users', 'depts/list': 'building', 'roles/list': 'shield', 'dicts/list': 'book',
  'audit/logs': 'clipboard', 'monitor/sessions': 'activity', 'monitor/events': 'activity', 'configs/list': 'settings', 'menus/list': 'menu',
}
const shortcuts = computed(() => {
  const ordered = ['users/list', 'depts/list', 'roles/list', 'dicts/list', 'audit/logs', 'monitor/sessions', 'monitor/events', 'configs/list', 'menus/list']
  return ordered.flatMap(key => permissions.pages.filter(page => page.componentKey === key).slice(0, 1)).slice(0, 6)
})
const auditPath = computed(() => permissions.pages.find(page => page.componentKey === 'audit/logs')?.path)
const busy = computed(() => summary.pending.value || health.pending.value || activity.pending.value)
function refresh() {
  summary.refresh()
  health.refresh()
  activity.refresh()
}

function draw() {
  if (!chart || !chartHost.value) return
  const css = getComputedStyle(chartHost.value)
  const primary = css.color
  const text = css.getPropertyValue('--muted-foreground').trim()
  const border = css.getPropertyValue('--border').trim()
  const points = activity.data.value?.points ?? []
  chart.setOption({
    animationDuration: settings.preferences.dark ? 180 : 250,
    textStyle: { color: text, fontFamily: css.fontFamily },
    tooltip: {
      trigger: 'axis',
      backgroundColor: css.getPropertyValue('--popover').trim(),
      borderColor: border,
      textStyle: { color: css.getPropertyValue('--foreground').trim() },
    },
    grid: { top: 14, bottom: 26, left: 40, right: 24 },
    xAxis: { type: 'category', data: points.map(point => point.label), axisLabel: { color: text }, axisTick: { show: false }, axisLine: { lineStyle: { color: border } } },
    yAxis: { type: 'value', minInterval: 1, axisLabel: { color: text }, splitLine: { lineStyle: { color: border } } },
    series: [{
      name: '操作数', type: 'line', data: points.map(point => point.value), smooth: true,
      symbol: 'circle', symbolSize: 7, itemStyle: { color: primary }, lineStyle: { color: primary, width: 2 },
      areaStyle: { color: primary, opacity: 0.07 },
    }],
  })
}
watch([activity.data, () => settings.preferences.dark, () => settings.preferences.color], draw, { flush: 'post' })
onMounted(() => {
  if (!chartHost.value) return
  chart = init(chartHost.value)
  observer = new ResizeObserver(() => chart?.resize())
  observer.observe(chartHost.value)
  draw()
})
onBeforeUnmount(() => {
  observer?.disconnect()
  chart?.dispose()
})
</script>

<template>
  <div class="mx-auto max-w-7xl space-y-6">
    <PageHeader :title="title" :description="summary.data.value ? `更新于 ${localTime(summary.data.value.generatedAt)}` : '查看平台指标、服务状态与近期活动'">
      <Button type="button" variant="outline" :disabled="busy" @click="refresh"><RefreshCw :class="{ 'motion-safe:animate-spin': busy }" />刷新</Button>
    </PageHeader>

    <Permission :require="read">
      <LoadError :message="summary.error.value" :retry="summary.refresh" />
      <div class="grid grid-cols-2 gap-3 lg:grid-cols-4" :aria-busy="summary.pending.value">
        <Card v-for="metric in metrics" :key="metric.label">
          <CardContent class="space-y-4">
            <div class="flex items-center justify-between gap-2">
              <span class="text-sm text-muted-foreground">{{ metric.label }}</span>
              <div class="grid size-9 shrink-0 place-items-center rounded-lg bg-accent text-accent-foreground"><component :is="metric.icon" class="size-4" aria-hidden="true" /></div>
            </div>
            <div v-if="summary.pending.value && metric.value === undefined" class="h-9 w-16 rounded-md bg-muted motion-safe:animate-pulse" />
            <p v-else class="text-3xl font-semibold tracking-tight tabular-nums">{{ metric.value?.toLocaleString('zh-CN') ?? '—' }}</p>
          </CardContent>
        </Card>
      </div>
    </Permission>

    <div class="grid items-stretch gap-4 lg:grid-cols-[minmax(0,2.3fr)_minmax(0,1fr)]">
      <Card>
        <CardHeader>
          <CardTitle>操作趋势</CardTitle>
          <p class="text-sm text-muted-foreground">{{ allAudit ? '过去 7 天的系统操作' : '过去 7 天的个人操作' }}</p>
        </CardHeader>
        <CardContent>
          <LoadError :message="activity.error.value" :retry="activity.refresh" />
          <div ref="chartHost" class="h-60 w-full text-primary" role="img" aria-label="近七天操作趋势图" />
        </CardContent>
      </Card>
      <Card class="flex flex-col">
        <CardHeader><CardTitle>服务健康</CardTitle></CardHeader>
        <CardContent class="flex flex-1 flex-col gap-4">
          <div class="flex items-center gap-3 rounded-xl border border-border bg-muted/45 p-4">
            <div class="grid size-9 shrink-0 place-items-center rounded-lg bg-card text-accent-foreground"><Activity class="size-4" /></div>
            <div class="min-w-0 flex-1"><p class="text-sm font-medium">后端就绪探针</p><code class="text-xs text-muted-foreground">/health/ready</code></div>
            <StatusBadge :label="health.pending.value ? '检查中' : health.error.value ? '异常' : health.data.value?.status === 'UP' ? '正常' : '未知'"
              :color-tag="health.error.value ? 'danger' : health.data.value?.status === 'UP' && !health.pending.value ? 'success' : undefined" />
          </div>
          <LoadError :message="health.error.value" :retry="health.refresh" />
          <Permission :require="read">
            <div class="mt-auto flex items-center justify-between gap-3 border-t border-border pt-4 text-sm">
              <span class="flex items-center gap-2 text-muted-foreground"><Wifi class="size-4" />在线会话</span>
              <strong class="text-lg tabular-nums">{{ summary.data.value?.onlineSessionCount ?? '—' }}</strong>
            </div>
          </Permission>
        </CardContent>
      </Card>
    </div>

    <div class="grid items-start gap-4 lg:grid-cols-2">
      <Card>
        <CardHeader>
          <div class="flex items-center justify-between gap-2">
            <CardTitle>{{ allAudit ? '近期审计' : '近期个人操作' }}</CardTitle>
            <RouterLink v-if="auditPath && allAudit" :to="auditPath" class="flex items-center gap-1 text-xs text-accent-foreground hover:underline">查看全部<ArrowUpRight class="size-3.5" /></RouterLink>
          </div>
        </CardHeader>
        <CardContent>
          <p v-if="!activity.data.value?.recent.length" class="py-2 text-sm text-muted-foreground">{{ activity.pending.value ? '正在加载…' : '暂无操作记录' }}</p>
          <ul v-else class="divide-y divide-border">
            <li v-for="record in activity.data.value.recent" :key="record.id" class="flex flex-wrap items-center gap-2 py-2.5">
              <StatusBadge :label="record.status === 'SUCCESS' ? '成功' : '失败'" :color-tag="record.status === 'SUCCESS' ? 'success' : 'danger'" />
              <div class="min-w-0 flex-1"><p class="truncate text-sm font-medium">{{ record.summary }}</p><p class="text-xs text-muted-foreground">{{ record.actorUsername ?? '—' }}</p></div>
              <time :datetime="record.createdAt" class="text-xs text-muted-foreground tabular-nums">{{ localTime(record.createdAt) }}</time>
            </li>
          </ul>
        </CardContent>
      </Card>
      <Card v-if="shortcuts.length">
        <CardHeader><CardTitle>常用模块</CardTitle></CardHeader>
        <CardContent class="grid grid-cols-2 gap-2">
          <RouterLink v-for="page in shortcuts" :key="page.id" :to="page.path" class="group flex min-w-0 items-center gap-2 rounded-lg border border-border p-3 text-sm hover:bg-accent">
            <component :is="navIcon(page.icon ?? shortcutIcons[page.componentKey])" class="size-4 shrink-0 text-accent-foreground" /><span class="truncate">{{ page.title }}</span><ArrowUpRight class="ml-auto size-3.5 shrink-0 text-muted-foreground" />
          </RouterLink>
        </CardContent>
      </Card>
    </div>
  </div>
</template>
