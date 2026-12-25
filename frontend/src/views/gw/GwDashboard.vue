<script setup lang="ts">
import { computed, onBeforeUnmount, onDeactivated, onMounted, ref, shallowRef, useTemplateRef, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { Activity, ArrowUpRight, BellRing, Coins, Cpu, Gauge, Radio, RefreshCw, Repeat, Trash2, Wifi, X } from '@lucide/vue'
import { init, use } from 'echarts/core'
import type { EChartsType } from 'echarts/core'
import { BarChart, LineChart } from 'echarts/charts'
import { GridComponent, TooltipComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import { failureLocation } from './failureLocation'
import { gwApi } from '@/api/gw'
import type { Schema } from '@/api/types'
import { useAdminData } from '@/composables/useAdminData'
import { usePermission } from '@/composables/usePermission'
import { localTime } from '@/lib/admin'
import { useAuthStore } from '@/stores/auth'
import { usePermissionStore } from '@/stores/permission'
import { useSettingsStore } from '@/stores/settings'
import { formatNanoUsd } from '@/utils/gwPricing'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import SegmentedControl from '@/components/ui/segmented-control/SegmentedControl.vue'
import LoadError from '@/components/shared/LoadError.vue'
import PageHeader from '@/components/shared/PageHeader.vue'
import StatusBadge from '@/components/shared/StatusBadge.vue'
import {
  formatMs,
  formatProtocolFlow,
  formatRatePct,
  gwBreakdownDimensions,
  gwColorTag,
  gwLabel,
  gwPermissions,
} from './shared'

defineProps<{ title: string }>()
use([LineChart, BarChart, GridComponent, TooltipComponent, CanvasRenderer])

const auth = useAuthStore()
const permissionStore = usePermissionStore()
const route = useRoute()
const router = useRouter()
const routeName = route.name
const settings = useSettingsStore()
const { can } = usePermission()

const alertsPath = computed(() =>
  permissionStore.pages.find(p => p.componentKey === 'gw/alerts')?.path ?? '/gw/alerts',
)

const canReadAnalytics = computed(() => can(gwPermissions.analyticsRead))
const canStreamMonitor = computed(() => can(gwPermissions.monitorStream))

type RangePreset = '24h' | '7d' | '30d' | 'month'
const rangePreset = ref<RangePreset>('24h')
const routeTypeFilter = ref<'ALL' | Schema<'GwRouteType'>>('ALL')
const chartMetric = ref<'cost' | 'requests' | 'ttft' | 'cache'>('cost')
const breakdownDim = ref<Schema<'GwBreakdownDimension'>>('model')

const rangeOptions = [
  { value: '24h', label: '近 24 小时' },
  { value: '7d', label: '近 7 天' },
  { value: '30d', label: '近 30 天' },
  { value: 'month', label: '本月' },
] as const

const routeTypeOptions = [
  { value: 'ALL', label: '全部能力' },
  { value: 'CHAT', label: 'Chat' },
  { value: 'EMBEDDING', label: 'Embedding' },
  { value: 'IMAGE', label: 'Image' },
  { value: 'VIDEO', label: 'Video' },
] as const

const metricOptions = [
  { value: 'cost', label: '结算费用' },
  { value: 'requests', label: '请求数' },
  { value: 'ttft', label: '平均 TTFT' },
  { value: 'cache', label: '缓存命中率' },
] as const

const queryWindow = computed(() => {
  const now = new Date()
  const to = now.toISOString()
  let fromDate: Date
  let interval: Schema<'GwAnalyticsInterval'> = 'HOUR'
  if (rangePreset.value === '24h') {
    fromDate = new Date(now.getTime() - 24 * 3600 * 1000)
    interval = 'HOUR'
  } else if (rangePreset.value === '7d') {
    fromDate = new Date(now.getTime() - 7 * 24 * 3600 * 1000)
    interval = 'DAY'
  } else if (rangePreset.value === '30d') {
    fromDate = new Date(now.getTime() - 30 * 24 * 3600 * 1000)
    interval = 'DAY'
  } else {
    fromDate = new Date(Date.UTC(now.getUTCFullYear(), now.getUTCMonth(), 1, 0, 0, 0))
    interval = 'DAY'
  }
  const routeType = routeTypeFilter.value === 'ALL' ? undefined : routeTypeFilter.value
  return { from: fromDate.toISOString(), to, interval, routeType }
})

const overview = useAdminData(
  queryWindow,
  signal => gwApi.overview({ from: queryWindow.value.from, to: queryWindow.value.to, routeType: queryWindow.value.routeType }, signal),
  () => canReadAnalytics.value,
)

const timeseries = useAdminData(
  queryWindow,
  signal => gwApi.timeseries({ from: queryWindow.value.from, to: queryWindow.value.to, routeType: queryWindow.value.routeType, interval: queryWindow.value.interval }, signal),
  () => canReadAnalytics.value,
)

const breakdownQuery = computed(() => ({
  ...queryWindow.value,
  groupBy: breakdownDim.value,
  page: 1,
  pageSize: 10,
}))

const breakdown = useAdminData(
  breakdownQuery,
  signal => gwApi.breakdown({
    from: breakdownQuery.value.from,
    to: breakdownQuery.value.to,
    routeType: breakdownQuery.value.routeType,
    groupBy: breakdownQuery.value.groupBy,
    page: breakdownQuery.value.page,
    pageSize: breakdownQuery.value.pageSize,
  }, signal),
  () => canReadAnalytics.value,
)

const hasUpstreamCost = computed(() => overview.data.value?.upstreamCostNanoUsd !== undefined)
const busy = computed(() => overview.pending.value || timeseries.pending.value || breakdown.pending.value)

function refreshAll() {
  overview.refresh()
  timeseries.refresh()
  breakdown.refresh()
}

// ECharts Timeseries
const chartHost = useTemplateRef('chartHost')
let chart: EChartsType | undefined
let observer: ResizeObserver | undefined

function nanoToDisplayNumber(nanoStr: string): number {
  const len = nanoStr.length
  if (len <= 9) return Number(`0.${nanoStr.padStart(9, '0')}`)
  return Number(`${nanoStr.slice(0, len - 9)}.${nanoStr.slice(len - 9)}`)
}

function drawChart() {
  if (!chart || !chartHost.value) return
  const css = getComputedStyle(chartHost.value)
  const primary = css.color
  const text = css.getPropertyValue('--muted-foreground').trim()
  const border = css.getPropertyValue('--border').trim()
  const points = timeseries.data.value?.items ?? []
  const isHour = queryWindow.value.interval === 'HOUR'
  const labels = points.map(p => {
    const d = new Date(p.bucketStart)
    return isHour
      ? new Intl.DateTimeFormat('zh-CN', { month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit' }).format(d)
      : new Intl.DateTimeFormat('zh-CN', { month: 'numeric', day: 'numeric' }).format(d)
  })

  const seriesData = points.map(p => {
    if (chartMetric.value === 'cost') return nanoToDisplayNumber(p.billedNanoUsd)
    if (chartMetric.value === 'requests') return p.requestCount
    if (chartMetric.value === 'ttft') return p.averageTtftMs ?? 0
    return p.cacheHitRate !== null ? Number((p.cacheHitRate * 100).toFixed(1)) : 0
  })

  const seriesName = metricOptions.find(m => m.value === chartMetric.value)?.label ?? ''
  const useBar = chartMetric.value === 'requests'

  chart.setOption({
    animationDuration: settings.preferences.dark ? 180 : 250,
    textStyle: { color: text, fontFamily: css.fontFamily },
    tooltip: {
      trigger: 'axis',
      backgroundColor: css.getPropertyValue('--popover').trim(),
      borderColor: border,
      textStyle: { color: css.getPropertyValue('--foreground').trim() },
    },
    grid: { top: 16, bottom: 28, left: 52, right: 20 },
    xAxis: {
      type: 'category',
      data: labels,
      axisLabel: { color: text },
      axisTick: { show: false },
      axisLine: { lineStyle: { color: border } },
    },
    yAxis: {
      type: 'value',
      minInterval: chartMetric.value === 'requests' ? 1 : undefined,
      axisLabel: {
        color: text,
        formatter: (val: number) => {
          if (chartMetric.value === 'cost') return `$${val}`
          if (chartMetric.value === 'cache') return `${val}%`
          if (chartMetric.value === 'ttft') return `${val}ms`
          return `${val}`
        },
      },
      splitLine: { lineStyle: { color: border } },
    },
    series: [{
      name: seriesName,
      type: useBar ? 'bar' : 'line',
      data: seriesData,
      smooth: !useBar,
      symbol: 'circle',
      symbolSize: 6,
      itemStyle: { color: primary, borderRadius: useBar ? [4, 4, 0, 0] : undefined },
      lineStyle: useBar ? undefined : { color: primary, width: 2 },
      areaStyle: useBar ? undefined : { color: primary, opacity: 0.08 },
    }],
  }, true)
}

watch(
  [timeseries.data, chartMetric, () => settings.preferences.dark, () => settings.preferences.color],
  drawChart,
  { flush: 'post' },
)

onMounted(() => {
  if (chartHost.value) {
    chart = init(chartHost.value)
    observer = new ResizeObserver(() => chart?.resize())
    observer.observe(chartHost.value)
    drawChart()
  }
})

// Real-time SSE Traffic Stream
type StreamItem =
  | { kind: 'usage'; id: string; occurredAt: string; data: Schema<'GwUsageLog'> }
  | { kind: 'media'; id: string; occurredAt: string; data: Schema<'GwMediaJob'> }

const streamState = ref<'paused' | 'connecting' | 'live'>('paused')
const streamError = ref('')
const liveItems = shallowRef<StreamItem[]>([])
const liveAlert = ref<Schema<'GwAlertEvent'> | null>(null)
let source: EventSource | undefined
let streamAttempt = 0
const maxStreamItems = 60

function closeStream() {
  streamAttempt++
  if (source) {
    source.removeEventListener('gw.usage.recorded', onSseEvent)
    source.removeEventListener('gw.media-job.updated', onSseEvent)
    source.removeEventListener('gw.alert.triggered', onSseEvent)
    source.removeEventListener('message', onSseEvent)
    source.close()
  }
  source = undefined
  streamState.value = 'paused'
}

function onSseEvent(event: Event) {
  if (!(event instanceof MessageEvent) || typeof event.data !== 'string') return
  try {
    const parsed = JSON.parse(event.data) as {
      id?: string
      type?: string
      occurredAt?: string
      data?: unknown
    }
    const evType = parsed.type ?? event.type
    if (!parsed.data || typeof parsed.data !== 'object') return
    const id = parsed.id ?? `${evType}-${Date.now()}-${Math.random()}`
    const occurredAt = parsed.occurredAt ?? new Date().toISOString()

    if (evType === 'gw.usage.recorded') {
      const item: StreamItem = { kind: 'usage', id, occurredAt, data: parsed.data as Schema<'GwUsageLog'> }
      liveItems.value = [item, ...liveItems.value.filter(x => x.id !== id)].slice(0, maxStreamItems)
    } else if (evType === 'gw.media-job.updated') {
      const item: StreamItem = { kind: 'media', id, occurredAt, data: parsed.data as Schema<'GwMediaJob'> }
      liveItems.value = [item, ...liveItems.value.filter(x => x.id !== id)].slice(0, maxStreamItems)
    } else if (evType === 'gw.alert.triggered') {
      liveAlert.value = parsed.data as Schema<'GwAlertEvent'>
    }
  } catch {
    streamError.value = '收到无法解析的实时流量事件'
  }
}

async function startStream() {
  if (!canStreamMonitor.value || streamState.value === 'connecting') return
  closeStream()
  const version = ++streamAttempt
  const session = auth.sessionId
  streamState.value = 'connecting'
  streamError.value = ''
  try {
    const { ticket } = await gwApi.issueMonitorTicket()
    if (version !== streamAttempt || route.name !== routeName || auth.sessionId !== session) return
    const es = new EventSource(gwApi.monitorStreamUrl(ticket))
    source = es
    es.addEventListener('open', () => {
      if (source === es) streamState.value = 'live'
    })
    es.addEventListener('error', () => {
      if (source !== es) return
      closeStream()
      streamError.value = '实时流量连接已断开，请点击重连获取新票据。'
    })
    es.addEventListener('gw.usage.recorded', onSseEvent)
    es.addEventListener('gw.media-job.updated', onSseEvent)
    es.addEventListener('gw.alert.triggered', onSseEvent)
    es.addEventListener('message', onSseEvent)
  } catch (err) {
    if (version !== streamAttempt) return
    streamState.value = 'paused'
    streamError.value = err instanceof Error ? err.message : '无法建立实时流量连接'
  }
}

function toggleStream() {
  if (streamState.value === 'paused') {
    void startStream()
  } else {
    closeStream()
  }
}

onBeforeUnmount(() => {
  observer?.disconnect()
  chart?.dispose()
  closeStream()
})
onDeactivated(() => {
  closeStream()
})
</script>

<template>
  <div class="space-y-6">
    <PageHeader :title="title" description="多模态 AI 网关用量、成本与实时流量监控">
      <div class="flex flex-wrap items-center gap-2">
        <SegmentedControl v-model="rangePreset" label="时间范围" :options="rangeOptions" />
        <SegmentedControl v-model="routeTypeFilter" label="能力域筛选" :options="routeTypeOptions" />
        <Button variant="outline" :disabled="busy" @click="refreshAll">
          <RefreshCw class="size-4" :class="{ 'animate-spin': busy }" />
          刷新
        </Button>
      </div>
    </PageHeader>

    <LoadError :message="overview.error.value || timeseries.error.value || breakdown.error.value" :retry="refreshAll" />

    <!-- KPI Cards -->
    <section v-if="canReadAnalytics" aria-label="核心指标" class="grid gap-4 sm:grid-cols-2 lg:grid-cols-3 xl:grid-cols-6">
      <Card>
        <CardContent class="flex items-center justify-between p-4">
          <div class="min-w-0">
            <p class="text-xs text-muted-foreground">内部结算总额</p>
            <p class="mt-1 truncate text-2xl font-semibold tabular-nums">
              {{ formatNanoUsd(overview.data.value?.billedNanoUsd) }}
            </p>
          </div>
          <span class="grid size-9 shrink-0 place-items-center rounded-xl bg-accent text-accent-foreground">
            <Coins class="size-4" />
          </span>
        </CardContent>
      </Card>

      <Card v-if="hasUpstreamCost">
        <CardContent class="flex items-center justify-between p-4">
          <div class="min-w-0">
            <p class="text-xs text-muted-foreground">上游采购总额</p>
            <p class="mt-1 truncate text-2xl font-semibold tabular-nums">
              {{ formatNanoUsd(overview.data.value?.upstreamCostNanoUsd) }}
            </p>
          </div>
          <span class="grid size-9 shrink-0 place-items-center rounded-xl bg-accent text-accent-foreground">
            <Cpu class="size-4" />
          </span>
        </CardContent>
      </Card>

      <Card>
        <CardContent class="flex items-center justify-between p-4">
          <div class="min-w-0">
            <p class="text-xs text-muted-foreground">总请求数</p>
            <p class="mt-1 truncate text-2xl font-semibold tabular-nums">
              {{ overview.data.value?.requestCount?.toLocaleString() ?? '—' }}
            </p>
          </div>
          <span class="grid size-9 shrink-0 place-items-center rounded-xl bg-accent text-accent-foreground">
            <Activity class="size-4" />
          </span>
        </CardContent>
      </Card>

      <Card>
        <CardContent class="flex items-center justify-between p-4">
          <div class="min-w-0">
            <p class="text-xs text-muted-foreground">缓存命中率</p>
            <p class="mt-1 truncate text-2xl font-semibold tabular-nums">
              {{ formatRatePct(overview.data.value?.cacheHitRate) }}
            </p>
          </div>
          <span class="grid size-9 shrink-0 place-items-center rounded-xl bg-accent text-accent-foreground">
            <Gauge class="size-4" />
          </span>
        </CardContent>
      </Card>

      <Card>
        <CardContent class="flex items-center justify-between p-4">
          <div class="min-w-0">
            <p class="text-xs text-muted-foreground">平均 TTFT</p>
            <p class="mt-1 truncate text-2xl font-semibold tabular-nums">
              {{ formatMs(overview.data.value?.averageTtftMs) }}
            </p>
          </div>
          <span class="grid size-9 shrink-0 place-items-center rounded-xl bg-accent text-accent-foreground">
            <Wifi class="size-4" />
          </span>
        </CardContent>
      </Card>

      <Card>
        <CardContent class="flex items-center justify-between p-4">
          <div class="min-w-0">
            <p class="text-xs text-muted-foreground">跨协议转换占比</p>
            <p class="mt-1 truncate text-2xl font-semibold tabular-nums">
              {{ formatRatePct(overview.data.value?.transcodedRate) }}
            </p>
          </div>
          <span class="grid size-9 shrink-0 place-items-center rounded-xl bg-accent text-accent-foreground">
            <Repeat class="size-4" />
          </span>
        </CardContent>
      </Card>
    </section>

    <!-- Capability Breakdown Strip -->
    <section v-if="overview.data.value?.byRouteType?.length" class="grid gap-3 sm:grid-cols-2 lg:grid-cols-4">
      <Card v-for="cap in overview.data.value.byRouteType" :key="cap.routeType">
        <CardContent class="flex items-center justify-between p-3.5 text-sm">
          <div>
            <p class="font-medium">{{ gwLabel(cap.routeType) }}</p>
            <p class="text-xs text-muted-foreground">
              {{ cap.requestCount.toLocaleString() }} 次 · 缓存 {{ formatRatePct(cap.cacheHitRate) }}
            </p>
          </div>
          <div class="text-right tabular-nums">
            <p class="font-semibold">{{ formatNanoUsd(cap.billedNanoUsd) }}</p>
            <p v-if="cap.upstreamCostNanoUsd !== undefined" class="text-xs text-muted-foreground">
              采购 {{ formatNanoUsd(cap.upstreamCostNanoUsd) }}
            </p>
          </div>
        </CardContent>
      </Card>
    </section>

    <!-- Charts & Breakdown -->
    <div v-if="canReadAnalytics" class="grid gap-4 lg:grid-cols-3">
      <Card class="lg:col-span-2">
        <CardHeader class="flex flex-row flex-wrap items-center justify-between gap-2 pb-2">
          <CardTitle class="text-base">用量趋势</CardTitle>
          <SegmentedControl v-model="chartMetric" label="趋势指标" :options="metricOptions" />
        </CardHeader>
        <CardContent>
          <div ref="chartHost" class="h-72 w-full text-primary" />
        </CardContent>
      </Card>

      <Card>
        <CardHeader class="flex flex-row flex-wrap items-center justify-between gap-2 pb-2">
          <CardTitle class="text-base">多维排行</CardTitle>
          <select
            v-model="breakdownDim"
            aria-label="排行维度"
            class="h-8 rounded-md border border-input bg-background px-2 text-xs text-foreground"
          >
            <option v-for="d in gwBreakdownDimensions" :key="d.value" :value="d.value">
              按{{ d.label }}
            </option>
          </select>
        </CardHeader>
        <CardContent class="space-y-2.5">
          <div v-if="!breakdown.data.value?.items?.length" class="py-10 text-center text-sm text-muted-foreground">
            当前区间暂无排行数据
          </div>
          <div
            v-for="(row, idx) in breakdown.data.value?.items ?? []"
            :key="`${row.dimensionValue ?? 'null'}-${idx}`"
            class="flex items-center justify-between gap-2 rounded-lg border border-border/60 bg-background/50 px-3 py-2 text-sm"
          >
            <div class="min-w-0 flex-1">
              <div class="flex items-center gap-2">
                <span class="w-4 text-xs font-medium text-muted-foreground">{{ idx + 1 }}</span>
                <span class="truncate font-medium">{{ row.label || row.dimensionValue || '未知' }}</span>
              </div>
              <p class="mt-0.5 pl-6 text-xs text-muted-foreground">
                {{ row.requestCount.toLocaleString() }} 次 · 缓存 {{ formatRatePct(row.cacheHitRate) }} · TTFT {{ formatMs(row.averageTtftMs) }}
              </p>
            </div>
            <div class="shrink-0 text-right tabular-nums">
              <p class="font-semibold">{{ formatNanoUsd(row.billedNanoUsd) }}</p>
              <p v-if="row.upstreamCostNanoUsd !== undefined" class="text-xs text-muted-foreground">
                采购 {{ formatNanoUsd(row.upstreamCostNanoUsd) }}
              </p>
            </div>
          </div>
        </CardContent>
      </Card>
    </div>

    <!-- Real-time SSE Traffic Stream -->
    <Card v-if="canStreamMonitor">
      <CardHeader class="flex flex-row flex-wrap items-center justify-between gap-3 pb-3">
        <div class="flex items-center gap-2.5">
          <Radio class="size-4 text-primary" />
          <CardTitle class="text-base">实时流量流</CardTitle>
          <StatusBadge
            :label="streamState === 'live' ? '实时连接' : streamState === 'connecting' ? '连接中…' : '已暂停'"
            :color-tag="streamState === 'live' ? 'success' : streamState === 'connecting' ? 'warning' : undefined"
          />
        </div>
        <div class="flex items-center gap-2">
          <Button size="sm" variant="outline" :disabled="liveItems.length === 0" @click="liveItems = []">
            <Trash2 class="size-3.5" />
            清空
          </Button>
          <Button size="sm" :variant="streamState === 'paused' ? 'default' : 'outline'" @click="toggleStream">
            {{ streamState === 'paused' ? (streamError ? '重连' : '开启订阅') : '暂停订阅' }}
          </Button>
        </div>
      </CardHeader>
      <CardContent class="space-y-3">
        <div
          v-if="liveAlert"
          class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-warning/50 bg-warning/10 px-3 py-2 text-xs"
        >
          <div class="flex flex-wrap items-center gap-2">
            <BellRing class="size-3.5 shrink-0 text-warning" />
            <StatusBadge :label="gwLabel(liveAlert.severity)" :color-tag="gwColorTag(liveAlert.severity)" />
            <span class="font-medium text-foreground">{{ liveAlert.title }}</span>
            <span class="text-muted-foreground">{{ localTime(liveAlert.triggeredAt) }}</span>
          </div>
          <div class="flex items-center gap-1.5">
            <Button size="sm" variant="outline" @click="router.push(alertsPath)">
              前往告警台
              <ArrowUpRight class="size-3.5" />
            </Button>
            <Button size="sm" variant="ghost" aria-label="忽略告警提示" @click="liveAlert = null">
              <X class="size-3.5" />
            </Button>
          </div>
        </div>
        <p v-if="streamError" class="rounded-lg border border-danger/40 bg-danger/10 px-3 py-2 text-xs text-danger">
          {{ streamError }}
        </p>
        <div v-if="liveItems.length === 0" class="rounded-lg border border-dashed border-border py-8 text-center text-sm text-muted-foreground">
          {{ streamState === 'live' ? '等待网关实时请求事件…' : '点击「开启订阅」通过一次性票据连接网关实时流量流' }}
        </div>
        <div v-else class="max-h-96 space-y-2 overflow-y-auto pr-1">
          <div
            v-for="item in liveItems"
            :key="item.id"
            class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-border/70 bg-background/60 px-3 py-2 text-xs"
          >
            <template v-if="item.kind === 'usage'">
              <div class="flex flex-wrap items-center gap-2">
                <StatusBadge :label="gwLabel(item.data.routeType)" color-tag="info" />
                <StatusBadge
                  :label="formatProtocolFlow(item.data.inboundProtocol, item.data.upstreamProtocol)"
                  :color-tag="item.data.transcoded ? 'warning' : 'success'"
                />
                <span class="font-mono font-medium">{{ item.data.modelCode }}</span>
                <span
                  v-if="item.data.projectCode"
                  class="rounded-md bg-muted px-1.5 py-0.5 font-mono text-[11px] text-muted-foreground"
                >
                  {{ item.data.projectCode }}
                </span>
                <StatusBadge
                  :label="`HTTP ${item.data.statusCode}`"
                  :color-tag="!failureLocation(item.data) && item.data.statusCode >= 200 && item.data.statusCode < 300 ? 'success' : 'danger'"
                />
                <span v-if="failureLocation(item.data)" class="text-destructive" :title="item.data.errorCode ?? ''">
                  {{ failureLocation(item.data) }}
                </span>
              </div>
              <div class="flex flex-wrap items-center gap-3 text-muted-foreground tabular-nums">
                <span v-if="item.data.tokenUsage">
                  Tokens: {{
                    item.data.tokenUsage.inputTokens
                    + item.data.tokenUsage.outputTokens
                    + item.data.tokenUsage.cacheReadTokens
                    + item.data.tokenUsage.cacheWriteTokens
                    + item.data.tokenUsage.reasoningTokens
                  }}
                </span>
                <span>TTFT: {{ formatMs(item.data.ttftMs) }}</span>
                <span class="font-semibold text-foreground">{{ formatNanoUsd(item.data.billedNanoUsd) }}</span>
                <span>{{ localTime(item.occurredAt) }}</span>
              </div>
            </template>
            <template v-else>
              <div class="flex flex-wrap items-center gap-2">
                <StatusBadge :label="`媒体 ${gwLabel(item.data.routeType)}`" color-tag="info" />
                <StatusBadge :label="gwLabel(item.data.status)" :color-tag="gwColorTag(item.data.status)" />
                <span class="font-mono font-medium">{{ item.data.modelCode }}</span>
                <span v-if="item.data.progressPct !== null" class="text-muted-foreground">
                  进度 {{ item.data.progressPct }}%
                </span>
              </div>
              <div class="flex flex-wrap items-center gap-3 text-muted-foreground tabular-nums">
                <span class="font-mono">{{ item.data.jobId }}</span>
                <span class="font-semibold text-foreground">
                  {{ formatNanoUsd(item.data.billedNanoUsd ?? item.data.estimatedCostNanoUsd) }}
                </span>
                <span>{{ localTime(item.occurredAt) }}</span>
              </div>
            </template>
          </div>
        </div>
      </CardContent>
    </Card>
  </div>
</template>
