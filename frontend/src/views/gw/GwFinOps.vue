<script setup lang="ts">
import { computed, h, onBeforeUnmount, onMounted, reactive, ref, useTemplateRef, watch } from 'vue'
import type { ColumnDef } from '@tanstack/vue-table'
import { Activity, Archive, Coins, Cpu, Download, FolderKanban, Plus, RefreshCw, Trash2, TrendingUp } from '@lucide/vue'
import { init, use } from 'echarts/core'
import type { EChartsType } from 'echarts/core'
import { BarChart } from 'echarts/charts'
import { GridComponent, TooltipComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import { toast } from 'vue-sonner'
import { deptsApi } from '@/api/depts'
import { gwApi } from '@/api/gw'
import type { Body, Schema } from '@/api/types'
import { useAdminData } from '@/composables/useAdminData'
import { usePermission } from '@/composables/usePermission'
import { flattenTree, localTime } from '@/lib/admin'
import { useAuthStore } from '@/stores/auth'
import { useSettingsStore } from '@/stores/settings'
import { maxConcurrentRequestsLimit, parseConcurrentRequests } from '@/utils/gwKeyPolicy'
import { formatNanoUsd, nanoUsdToUsdInput, parseNonNegativeUsdToNanoUsd } from '@/utils/gwPricing'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog'
import Input from '@/components/ui/input/Input.vue'
import SegmentedControl from '@/components/ui/segmented-control/SegmentedControl.vue'
import Switch from '@/components/ui/switch/Switch.vue'
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs'
import Textarea from '@/components/ui/textarea/Textarea.vue'
import DataTable from '@/components/shared/DataTable.vue'
import FilterBar from '@/components/shared/FilterBar.vue'
import FormDrawer from '@/components/shared/FormDrawer.vue'
import LoadError from '@/components/shared/LoadError.vue'
import PageHeader from '@/components/shared/PageHeader.vue'
import PagedTable from '@/components/shared/PagedTable.vue'
import StatusBadge from '@/components/shared/StatusBadge.vue'
import { confirm } from '@/components/shared/confirm'
import {
  downloadAuthenticatedFile,
  gwBadge,
  gwBillingGroupBys,
  gwColumn,
  gwLabel,
  gwPermissions,
  gwProjectStatuses,
} from './shared'

defineProps<{ title: string }>()
use([BarChart, GridComponent, TooltipComponent, CanvasRenderer])

const auth = useAuthStore()
const settings = useSettingsStore()
const { can } = usePermission()

const canReadBilling = computed(() => can(gwPermissions.billingRead))
const canExportBilling = computed(() => can(gwPermissions.billingExport))
const canReadProjects = computed(() => can(gwPermissions.projectRead))
const canCreateProject = computed(() => can(gwPermissions.projectCreate))
const canUpdateProject = computed(() => can(gwPermissions.projectUpdate))
const canDeleteProject = computed(() => can(gwPermissions.projectDelete))
const canReadDepts = computed(() => can('sys:dept:read'))

const activeTab = ref<'billing' | 'projects'>(canReadBilling.value ? 'billing' : 'projects')

const deptsRes = useAdminData(null, deptsApi.tree, () => canReadDepts.value)
const flatDepts = computed(() => flattenTree(deptsRes.data.value ?? []).map(({ node }) => node))
const deptNameMap = computed(() => new Map(flatDepts.value.map(d => [d.id, d.name])))

function currentUtcMonth(): string {
  return new Date().toISOString().slice(0, 7)
}

function deptLabel(deptId: string | null | undefined, deptName?: string | null): string {
  if (!deptId) return '—'
  const resolved = deptName ?? deptNameMap.value.get(deptId)
  return resolved ? `${resolved} (#${deptId})` : `部门 #${deptId}`
}

// ==================== TAB 1: BILLING ALLOCATION & CSV EXPORT ====================
const billingMonth = ref(currentUtcMonth())
const billingGroupBy = ref<Schema<'GwBillingGroupBy'>>('PROJECT')
const billingDeptFilter = ref('')
const billingProjectFilter = ref('')

const billingQuery = computed(() => ({
  month: /^\d{4}-\d{2}$/.test(billingMonth.value.trim()) ? billingMonth.value.trim() : currentUtcMonth(),
  groupBy: billingGroupBy.value,
  deptId: billingDeptFilter.value.trim() || undefined,
  projectCode: billingProjectFilter.value.trim() || undefined,
}))

const allocationRes = useAdminData(
  billingQuery,
  signal => gwApi.billingAllocation(billingQuery.value, signal),
  () => canReadBilling.value,
)

const allocationTotals = computed(() => allocationRes.data.value?.totals)
const allocationItems = computed(() => allocationRes.data.value?.items ?? [])
const hasUpstreamMargin = computed(() =>
  allocationTotals.value !== undefined && allocationTotals.value.upstreamCostNanoUsd !== null,
)

// ECharts Horizontal Bar Chart
const chartHost = useTemplateRef('chartHost')
let chart: EChartsType | undefined
let observer: ResizeObserver | undefined

function nanoToChartNumber(nanoStr: string): number {
  const negative = nanoStr.startsWith('-')
  const unsigned = negative ? nanoStr.slice(1) : nanoStr
  const padded = unsigned.padStart(10, '0')
  const whole = padded.slice(0, padded.length - 9)
  const frac = padded.slice(padded.length - 9)
  const num = Number(`${whole}.${frac}`)
  return negative ? -num : num
}

function drawChart() {
  if (!chart || !chartHost.value) return
  const css = getComputedStyle(chartHost.value)
  const primary = css.color
  const text = css.getPropertyValue('--muted-foreground').trim()
  const border = css.getPropertyValue('--border').trim()
  const items = allocationItems.value.slice(0, 12).slice().reverse()

  chart.setOption({
    animationDuration: settings.preferences.dark ? 180 : 240,
    textStyle: { color: text, fontFamily: css.fontFamily },
    tooltip: {
      trigger: 'axis',
      axisPointer: { type: 'shadow' },
      backgroundColor: css.getPropertyValue('--popover').trim(),
      borderColor: border,
      textStyle: { color: css.getPropertyValue('--foreground').trim() },
      formatter: (params: unknown) => {
        const list = Array.isArray(params) ? params : [params]
        const first = list[0] as { dataIndex?: number } | undefined
        const idx = first?.dataIndex ?? -1
        const item = idx >= 0 ? items[idx] : undefined
        if (!item) return ''
        const lines = [
          `<div style="font-weight:600;margin-bottom:4px">${item.groupLabel}</div>`,
          `结算费用：${formatNanoUsd(item.costNanoUsd)}`,
          `请求 / 媒体：${item.requestCount.toLocaleString()} / ${item.mediaJobCount.toLocaleString()}`,
        ]
        if (item.upstreamCostNanoUsd !== null) {
          lines.push(`上游成本：${formatNanoUsd(item.upstreamCostNanoUsd)}`)
        }
        if (item.marginNanoUsd !== null) {
          lines.push(`账单毛利：${formatNanoUsd(item.marginNanoUsd)}`)
        }
        return lines.join('<br/>')
      },
    },
    grid: { top: 12, bottom: 24, left: 130, right: 24 },
    xAxis: {
      type: 'value',
      axisLabel: {
        color: text,
        formatter: (val: number) => `$${val}`,
      },
      splitLine: { lineStyle: { color: border } },
    },
    yAxis: {
      type: 'category',
      data: items.map(i => i.groupLabel.length > 18 ? `${i.groupLabel.slice(0, 17)}…` : i.groupLabel),
      axisLabel: { color: text },
      axisTick: { show: false },
      axisLine: { lineStyle: { color: border } },
    },
    series: [{
      name: '结算费用',
      type: 'bar',
      barMaxWidth: 22,
      data: items.map(i => nanoToChartNumber(i.costNanoUsd)),
      itemStyle: { color: primary, borderRadius: [0, 6, 6, 0] },
    }],
  }, true)
}

watch(
  [allocationItems, () => settings.preferences.dark, () => settings.preferences.color, activeTab],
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

onBeforeUnmount(() => {
  observer?.disconnect()
  chart?.dispose()
})

function budgetPercent(costStr: string, budgetStr: string | null): number | null {
  if (!budgetStr) return null
  const budget = BigInt(budgetStr)
  if (budget <= 0n) return null
  const cost = BigInt(costStr)
  if (cost <= 0n) return 0
  return Math.min(100, Number((cost * 100n) / budget))
}

function formatTotalTokens(row: Schema<'GwBillingAllocationItem'>): string {
  const sum = row.inputTokens + row.outputTokens + row.cacheReadTokens + row.cacheWriteTokens + row.reasoningTokens
  return sum.toLocaleString()
}

const allocationColumns = computed<ColumnDef<Schema<'GwBillingAllocationItem'>>[]>(() => {
  const cols: ColumnDef<Schema<'GwBillingAllocationItem'>>[] = [
    gwColumn('group', '分摊主体', row =>
      h('div', { class: 'space-y-0.5' }, [
        h('div', { class: 'font-medium text-foreground' }, row.groupLabel),
        h('div', { class: 'font-mono text-[11px] text-muted-foreground' }, row.groupKey || '—'),
      ])),
    gwColumn('scope', '部门 / 项目', row =>
      h('div', { class: 'text-xs space-y-0.5 text-muted-foreground' }, [
        h('div', row.deptId ? deptLabel(row.deptId, row.deptName) : '—'),
        h('div', { class: 'font-mono' }, row.projectCode ? `${row.projectName ?? row.projectCode} (${row.projectCode})` : '—'),
      ])),
    gwColumn('budget', '月度预算进度', row => {
      if (!row.budgetNanoUsd) {
        return h('span', { class: 'text-xs text-muted-foreground' }, '未设预算')
      }
      const pct = budgetPercent(row.costNanoUsd, row.budgetNanoUsd)
      return h('div', { class: 'min-w-36 space-y-1' }, [
        h('div', { class: 'flex justify-between text-xs tabular-nums' }, [
          h('span', `${formatNanoUsd(row.costNanoUsd)} / ${formatNanoUsd(row.budgetNanoUsd)}`),
          pct !== null ? h('span', { class: 'text-muted-foreground' }, `${pct}%`) : null,
        ]),
        pct !== null
          ? h('div', { class: 'h-1.5 w-full overflow-hidden rounded-full bg-muted' }, [
              h('div', {
                class: `h-full rounded-full transition-all ${pct >= 90 ? 'bg-danger' : pct >= 75 ? 'bg-warning' : 'bg-primary'}`,
                style: { width: `${pct}%` },
              }),
            ])
          : null,
      ])
    }),
    gwColumn('counts', '请求 / 媒体任务', row =>
      h('div', { class: 'text-xs tabular-nums space-y-0.5' }, [
        h('div', `同步 ${row.requestCount.toLocaleString()} 次`),
        h('div', { class: 'text-muted-foreground' }, `媒体 ${row.mediaJobCount.toLocaleString()} 次`),
      ])),
    gwColumn('usage', '五维 Token / 音频 / 字符', row =>
      h('div', { class: 'text-xs tabular-nums space-y-0.5 text-muted-foreground' }, [
        h('div', { class: 'text-foreground' }, `Tokens ${formatTotalTokens(row)} (入 ${row.inputTokens.toLocaleString()} / 出 ${row.outputTokens.toLocaleString()})`),
        h('div', `缓存读 ${row.cacheReadTokens.toLocaleString()} · 写 ${row.cacheWriteTokens.toLocaleString()} · 推理 ${row.reasoningTokens.toLocaleString()}`),
        (row.audioDurationMs > 0 || row.inputCharCount > 0)
          ? h('div', `音频 ${(row.audioDurationMs / 1000).toFixed(1)}s · 字符 ${row.inputCharCount.toLocaleString()}`)
          : null,
      ])),
    gwColumn('cost', '结算消耗 (USD)', row =>
      h('span', { class: 'font-semibold tabular-nums' }, formatNanoUsd(row.costNanoUsd, { minDecimals: 4 }))),
  ]

  if (hasUpstreamMargin.value) {
    cols.push(
      gwColumn('upstreamCost', '上游成本', row =>
        h('span', { class: 'text-xs tabular-nums text-muted-foreground' }, formatNanoUsd(row.upstreamCostNanoUsd, { minDecimals: 4 }))),
      gwColumn('margin', '账单毛利', row => {
        const neg = (row.marginNanoUsd ?? '').startsWith('-')
        return h('span', {
          class: `text-xs font-medium tabular-nums ${neg ? 'text-danger' : 'text-success'}`,
        }, formatNanoUsd(row.marginNanoUsd, { minDecimals: 4 }))
      }),
    )
  }
  return cols
})

// CSV Export Actions
const exportingSummary = ref(false)
async function handleExportSummaryCsv() {
  if (exportingSummary.value) return
  exportingSummary.value = true
  try {
    const q = billingQuery.value
    const url = gwApi.billingSummaryCsvUrl({
      month: q.month,
      groupBy: q.groupBy,
      deptId: q.deptId,
      projectCode: q.projectCode,
      bom: true,
    })
    const fallback = `gw-billing-summary-${q.month}-${q.groupBy.toLowerCase()}.csv`
    const file = await downloadAuthenticatedFile(url, fallback)
    toast.success(`汇总账单已导出：${file}`)
  } catch (err) {
    toast.error(err instanceof Error ? err.message : '导出汇总 CSV 失败')
  } finally {
    exportingSummary.value = false
  }
}

const detailsExportOpen = ref(false)
const exportingDetails = ref(false)
const detailsForm = reactive({
  mode: 'month' as 'month' | 'range',
  month: currentUtcMonth(),
  fromLocal: '',
  toLocal: '',
  deptId: '',
  projectCode: '',
  virtualKeyId: '',
  bom: true,
})

function openDetailsExportDialog() {
  const now = new Date()
  const sevenDaysAgo = new Date(now.getTime() - 7 * 24 * 3600 * 1000)
  detailsForm.mode = 'month'
  detailsForm.month = billingQuery.value.month
  detailsForm.fromLocal = sevenDaysAgo.toISOString().slice(0, 16)
  detailsForm.toLocal = now.toISOString().slice(0, 16)
  detailsForm.deptId = billingDeptFilter.value.trim()
  detailsForm.projectCode = billingProjectFilter.value.trim()
  detailsForm.virtualKeyId = ''
  detailsForm.bom = true
  detailsExportOpen.value = true
}

async function handleExportDetailsCsv() {
  if (exportingDetails.value) return
  let url: string
  let fallback: string
  const deptId = detailsForm.deptId.trim() || undefined
  const projectCode = detailsForm.projectCode.trim() || undefined
  const virtualKeyId = detailsForm.virtualKeyId.trim() || undefined

  if (detailsForm.mode === 'month') {
    const m = detailsForm.month.trim()
    if (!/^\d{4}-\d{2}$/.test(m)) {
      toast.error('请输入 YYYY-MM 格式的账期月')
      return
    }
    url = gwApi.billingDetailsCsvUrl({ month: m, deptId, projectCode, virtualKeyId, bom: detailsForm.bom })
    fallback = `gw-billing-details-${m}.csv`
  } else {
    const fromDate = new Date(`${detailsForm.fromLocal.trim()}Z`)
    const toDate = new Date(`${detailsForm.toLocal.trim()}Z`)
    if (Number.isNaN(fromDate.getTime()) || Number.isNaN(toDate.getTime())) {
      toast.error('请选择有效的 UTC 起止时间')
      return
    }
    if (fromDate >= toDate) {
      toast.error('开始时间必须早于结束时间')
      return
    }
    if (toDate.getTime() - fromDate.getTime() > 31 * 24 * 3600 * 1000) {
      toast.error('自定义明细导出时间跨度不能超过 31 天')
      return
    }
    url = gwApi.billingDetailsCsvUrl({
      from: fromDate.toISOString(),
      to: toDate.toISOString(),
      deptId,
      projectCode,
      virtualKeyId,
      bom: detailsForm.bom,
    })
    fallback = 'gw-billing-details.csv'
  }

  exportingDetails.value = true
  try {
    const file = await downloadAuthenticatedFile(url, fallback)
    toast.success(`明细流水已导出：${file}`)
    detailsExportOpen.value = false
  } catch (err) {
    toast.error(err instanceof Error ? err.message : '导出明细 CSV 失败')
  } finally {
    exportingDetails.value = false
  }
}

// ==================== TAB 2: PROJECT COST CENTERS ====================
const projFilters = reactive({
  deptId: '',
  status: '' as '' | Schema<'GwProjectStatus'>,
  keyword: '',
})
const projPage = ref(1)
const projSize = ref(20)

const projectsQuery = computed(() => ({
  page: projPage.value,
  size: projSize.value,
  deptId: projFilters.deptId.trim() || undefined,
  status: projFilters.status || undefined,
  keyword: projFilters.keyword.trim() || undefined,
}))

const projectsRes = useAdminData(
  projectsQuery,
  signal => gwApi.listProjects(projectsQuery.value, signal),
  () => canReadProjects.value,
)

function resetProjectFilters() {
  projFilters.deptId = ''
  projFilters.status = ''
  projFilters.keyword = ''
  projPage.value = 1
}

const projectDrawerOpen = ref(false)
const editingProject = ref<Schema<'GwProject'> | null>(null)
const projectFormError = ref('')
const projectForm = reactive({
  projectCode: '',
  name: '',
  deptId: '',
  monthlyBudgetUsd: '0',
  httpLimitEnabled: false,
  httpLimit: '1',
  description: '',
  status: 'ACTIVE' as Schema<'GwProjectStatus'>,
})

function openCreateProject() {
  editingProject.value = null
  projectFormError.value = ''
  projectForm.projectCode = ''
  projectForm.name = ''
  projectForm.deptId = auth.user?.profile.deptId ?? flatDepts.value[0]?.id ?? ''
  projectForm.monthlyBudgetUsd = '100'
  projectForm.httpLimitEnabled = false
  projectForm.httpLimit = '1'
  projectForm.description = ''
  projectForm.status = 'ACTIVE'
  projectDrawerOpen.value = true
}

function openEditProject(row: Schema<'GwProject'>) {
  editingProject.value = row
  projectFormError.value = ''
  projectForm.projectCode = row.projectCode
  projectForm.name = row.name
  projectForm.deptId = row.deptId
  projectForm.monthlyBudgetUsd = nanoUsdToUsdInput(row.monthlyBudgetNanoUsd)
  projectForm.httpLimitEnabled = row.maxConcurrentRequests != null
  projectForm.httpLimit = String(row.maxConcurrentRequests ?? 1)
  projectForm.description = row.description ?? ''
  projectForm.status = row.status
  projectDrawerOpen.value = true
}

const projectCodeRegex = /^[a-z0-9][a-z0-9_-]{1,63}$/

async function submitProjectForm() {
  projectFormError.value = ''
  const name = projectForm.name.trim()
  if (!name || name.length > 128) {
    throw new Error('请输入 1–128 字符的项目名称')
  }
  const monthlyBudgetNanoUsd = parseNonNegativeUsdToNanoUsd(projectForm.monthlyBudgetUsd || '0')
  const maxConcurrentRequests = parseConcurrentRequests(projectForm.httpLimitEnabled, projectForm.httpLimit)
  const description = projectForm.description.trim() || null

  if (editingProject.value) {
    const body: Body<'gwUpdateProject'> = {
      name,
      description,
      monthlyBudgetNanoUsd,
      maxConcurrentRequests,
      status: projectForm.status,
    }
    await gwApi.updateProject({ projectId: editingProject.value.id }, body)
    toast.success('项目配置已更新')
  } else {
    const code = projectForm.projectCode.trim()
    if (!projectCodeRegex.test(code)) {
      throw new Error('项目编码须匹配 ^[a-z0-9][a-z0-9_-]{1,63}$')
    }
    const deptId = projectForm.deptId.trim()
    if (!/^[1-9][0-9]*$/.test(deptId)) {
      throw new Error('请选择或输入有效的所属部门 ID')
    }
    const body: Body<'gwCreateProject'> = {
      projectCode: code,
      name,
      deptId,
      description,
      monthlyBudgetNanoUsd,
      maxConcurrentRequests,
    }
    await gwApi.createProject(body)
    toast.success('项目创建成功')
  }
  projectsRes.refresh()
}

async function toggleArchiveProject(row: Schema<'GwProject'>) {
  const nextStatus: Schema<'GwProjectStatus'> = row.status === 'ACTIVE' ? 'ARCHIVED' : 'ACTIVE'
  try {
    await gwApi.updateProject({ projectId: row.id }, { status: nextStatus })
    toast.success(nextStatus === 'ARCHIVED' ? '项目已归档' : '项目已重新启用')
    projectsRes.refresh()
  } catch (err) {
    toast.error(err instanceof Error ? err.message : '更新项目状态失败')
  }
}

async function handleDeleteProject(row: Schema<'GwProject'>) {
  const ok = await confirm({
    title: `删除项目「${row.name}」(${row.projectCode})？`,
    description: '若项目已被虚拟密钥、用量流水或告警规则引用，系统将拒绝删除并提示改用归档。',
    confirmLabel: '确认删除',
    destructive: true,
  })
  if (!ok) return
  try {
    await gwApi.deleteProject({ projectId: row.id })
    toast.success('项目已删除')
    projectsRes.refresh()
  } catch (err) {
    toast.error(err instanceof Error ? err.message : '删除项目失败')
  }
}

const projectColumns = computed<ColumnDef<Schema<'GwProject'>>[]>(() => [
  gwColumn('code', '项目编码 / 名称', row =>
    h('div', { class: 'space-y-0.5' }, [
      h('div', { class: 'font-medium text-foreground' }, row.name),
      h('div', { class: 'font-mono text-xs text-muted-foreground' }, row.projectCode),
    ])),
  gwColumn('dept', '所属部门', row =>
    h('span', { class: 'text-xs' }, deptLabel(row.deptId, row.deptName))),
  gwColumn('budget', '月度软预算', row =>
    h('span', { class: 'font-medium tabular-nums' },
      row.monthlyBudgetNanoUsd === '0' ? '未设限 ($0)' : formatNanoUsd(row.monthlyBudgetNanoUsd))),
  gwColumn('maxConcurrentRequests', 'HTTP 并发上限', row =>
    h('span', { class: 'text-xs tabular-nums' }, row.maxConcurrentRequests ?? '不限')),
  gwColumn('status', '状态', row => gwBadge(row.status)),
  gwColumn('updatedAt', '更新时间', row =>
    h('span', { class: 'text-xs tabular-nums text-muted-foreground' }, localTime(row.updatedAt))),
  gwColumn('actions', '操作', row => {
    const btns = []
    if (canUpdateProject.value) {
      btns.push(h(Button, { size: 'sm', variant: 'outline', onClick: () => openEditProject(row) }, () => '编辑'))
      btns.push(h(Button, { size: 'sm', variant: 'outline', onClick: () => toggleArchiveProject(row) }, () => [
        h(Archive, { class: 'size-3.5' }),
        row.status === 'ACTIVE' ? '归档' : '启用',
      ]))
    }
    if (canDeleteProject.value) {
      btns.push(h(Button, {
        size: 'sm',
        variant: 'outline',
        class: 'text-danger',
        onClick: () => handleDeleteProject(row),
      }, () => [h(Trash2, { class: 'size-3.5' })]))
    }
    return h('div', { class: 'flex flex-wrap gap-1.5' }, btns)
  }),
])
</script>

<template>
  <div class="space-y-5">
    <PageHeader :title="title" description="FinOps 多维成本分摊、合规 CSV 账单导出与项目成本中心管理" />

    <Tabs v-model="activeTab" class="space-y-4">
      <TabsList>
        <TabsTrigger v-if="canReadBilling" value="billing">成本分摊与账单导出</TabsTrigger>
        <TabsTrigger v-if="canReadProjects" value="projects">项目成本中心</TabsTrigger>
      </TabsList>

      <!-- Tab 1: Billing Allocation & CSV Export -->
      <TabsContent v-if="canReadBilling" value="billing" class="space-y-5">
        <div class="flex flex-wrap items-center justify-between gap-3">
          <FilterBar @apply="allocationRes.refresh()" @reset="billingMonth = currentUtcMonth(); billingDeptFilter = ''; billingProjectFilter = ''">
            <Input v-model="billingMonth" type="month" aria-label="账期月" class="w-40" />
            <SegmentedControl v-model="billingGroupBy" label="分摊维度" :options="gwBillingGroupBys" />
            <select
              v-if="flatDepts.length"
              v-model="billingDeptFilter"
              aria-label="部门筛选"
              class="h-9 rounded-md border border-input bg-background px-2.5 text-xs"
            >
              <option value="">全部部门</option>
              <option v-for="d in flatDepts" :key="d.id" :value="d.id">{{ d.name }} (#{{ d.id }})</option>
            </select>
            <Input v-else v-model="billingDeptFilter" placeholder="部门 ID（可选）" class="w-36" />
            <Input v-model="billingProjectFilter" placeholder="项目编码（可选）" class="w-40 font-mono text-xs" />
          </FilterBar>

          <div class="flex flex-wrap items-center gap-2">
            <Button variant="outline" :disabled="allocationRes.pending.value" @click="allocationRes.refresh()">
              <RefreshCw class="size-4" :class="{ 'animate-spin': allocationRes.pending.value }" />
              刷新
            </Button>
            <Button v-if="canExportBilling" variant="outline" :disabled="exportingSummary" @click="handleExportSummaryCsv">
              <Download class="size-4" />
              {{ exportingSummary ? '导出中…' : '导出汇总 CSV' }}
            </Button>
            <Button v-if="canExportBilling" @click="openDetailsExportDialog">
              <Download class="size-4" />
              导出明细 CSV
            </Button>
          </div>
        </div>

        <LoadError :message="allocationRes.error.value" :retry="allocationRes.refresh" />

        <!-- Top KPI Cards -->
        <section aria-label="月度汇总指标" class="grid gap-4 sm:grid-cols-2 lg:grid-cols-4">
          <Card>
            <CardContent class="flex items-center justify-between p-4">
              <div class="min-w-0">
                <p class="text-xs text-muted-foreground">总请求 / 媒体任务</p>
                <p class="mt-1 truncate text-2xl font-semibold tabular-nums">
                  {{ allocationTotals ? allocationTotals.requestCount.toLocaleString() : '—' }}
                  <span class="text-sm font-normal text-muted-foreground">
                    / {{ allocationTotals ? allocationTotals.mediaJobCount.toLocaleString() : '—' }}
                  </span>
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
                <p class="text-xs text-muted-foreground">月度总消耗</p>
                <p class="mt-1 truncate text-2xl font-semibold tabular-nums">
                  {{ formatNanoUsd(allocationTotals?.costNanoUsd, { minDecimals: 4 }) }}
                </p>
              </div>
              <span class="grid size-9 shrink-0 place-items-center rounded-xl bg-accent text-accent-foreground">
                <Coins class="size-4" />
              </span>
            </CardContent>
          </Card>

          <Card v-if="hasUpstreamMargin">
            <CardContent class="flex items-center justify-between p-4">
              <div class="min-w-0">
                <p class="text-xs text-muted-foreground">上游采购成本</p>
                <p class="mt-1 truncate text-2xl font-semibold tabular-nums">
                  {{ formatNanoUsd(allocationTotals?.upstreamCostNanoUsd, { minDecimals: 4 }) }}
                </p>
              </div>
              <span class="grid size-9 shrink-0 place-items-center rounded-xl bg-accent text-accent-foreground">
                <Cpu class="size-4" />
              </span>
            </CardContent>
          </Card>

          <Card v-if="hasUpstreamMargin">
            <CardContent class="flex items-center justify-between p-4">
              <div class="min-w-0">
                <p class="text-xs text-muted-foreground">月度毛利</p>
                <p
                  class="mt-1 truncate text-2xl font-semibold tabular-nums"
                  :class="(allocationTotals?.marginNanoUsd ?? '').startsWith('-') ? 'text-danger' : 'text-success'"
                >
                  {{ formatNanoUsd(allocationTotals?.marginNanoUsd, { minDecimals: 4 }) }}
                </p>
              </div>
              <span class="grid size-9 shrink-0 place-items-center rounded-xl bg-accent text-accent-foreground">
                <TrendingUp class="size-4" />
              </span>
            </CardContent>
          </Card>
        </section>

        <!-- Horizontal Bar Chart -->
        <Card>
          <CardHeader class="flex flex-row items-center justify-between pb-2">
            <CardTitle class="text-base">
              {{ billingQuery.month }} 成本分摊排行（按{{ gwBillingGroupBys.find(g => g.value === billingGroupBy)?.label }}）
            </CardTitle>
            <StatusBadge :label="`共 ${allocationItems.length} 项`" color-tag="info" />
          </CardHeader>
          <CardContent>
            <div v-if="!allocationItems.length && !allocationRes.pending.value" class="py-10 text-center text-sm text-muted-foreground">
              所选账期与筛选条件下暂无计费流水
            </div>
            <div ref="chartHost" class="h-72 w-full text-primary" :class="{ hidden: !allocationItems.length }" />
          </CardContent>
        </Card>

        <!-- Allocation Breakdown Table -->
        <DataTable
          :data="allocationItems"
          :columns="allocationColumns"
          :get-row-id="row => `${row.groupKey}-${row.deptId ?? ''}`"
          :loading="allocationRes.pending.value"
          label="成本分摊明细表"
        />
      </TabsContent>

      <!-- Tab 2: Project Cost Centers -->
      <TabsContent v-if="canReadProjects" value="projects" class="space-y-4">
        <div class="flex flex-wrap items-center justify-between gap-2">
          <FilterBar @apply="projPage = 1; projectsRes.refresh()" @reset="resetProjectFilters">
            <select
              v-if="flatDepts.length"
              v-model="projFilters.deptId"
              aria-label="部门筛选"
              class="h-9 rounded-md border border-input bg-background px-2.5 text-xs"
            >
              <option value="">全部部门</option>
              <option v-for="d in flatDepts" :key="d.id" :value="d.id">{{ d.name }} (#{{ d.id }})</option>
            </select>
            <Input v-else v-model="projFilters.deptId" placeholder="部门 ID" class="w-32" />
            <select v-model="projFilters.status" aria-label="状态筛选" class="h-9 rounded-md border border-input bg-background px-2.5 text-xs">
              <option value="">全部状态</option>
              <option v-for="st in gwProjectStatuses" :key="st" :value="st">{{ gwLabel(st) }}</option>
            </select>
            <Input v-model="projFilters.keyword" placeholder="搜索项目编码或名称…" class="w-52" />
          </FilterBar>

          <div class="flex items-center gap-2">
            <Button variant="outline" :disabled="projectsRes.pending.value" @click="projectsRes.refresh()">
              <RefreshCw class="size-4" :class="{ 'animate-spin': projectsRes.pending.value }" />
              刷新
            </Button>
            <Button v-if="canCreateProject" @click="openCreateProject">
              <Plus class="size-4" />
              新建项目
            </Button>
          </div>
        </div>

        <LoadError :message="projectsRes.error.value" :retry="projectsRes.refresh" />

        <PagedTable
          :data="projectsRes.data.value?.items ?? []"
          :columns="projectColumns"
          :row-id="row => row.id"
          :pending="projectsRes.pending.value"
          :ready="!!projectsRes.data.value && !projectsRes.error.value"
          :page="projPage"
          :page-size="projSize"
          :total="projectsRes.data.value?.total ?? 0"
          label="项目成本中心列表"
          @page="projPage = $event"
          @size="projSize = $event; projPage = 1"
        />
      </TabsContent>
    </Tabs>

    <!-- Details CSV Export Dialog -->
    <Dialog v-model:open="detailsExportOpen">
      <DialogContent class="sm:max-w-lg">
        <DialogHeader>
          <DialogTitle class="flex items-center gap-2">
            <Download class="size-4 text-primary" />
            导出账单明细流水 CSV
          </DialogTitle>
          <DialogDescription>
            支持按月或自定义 UTC 时间窗（不超过 31 天，上限 50,000 行）流式导出同步流水与已结算媒体任务，绝不含原文与明文密钥。
          </DialogDescription>
        </DialogHeader>
        <div class="space-y-4 py-2">
          <SegmentedControl
            v-model="detailsForm.mode"
            label="时间窗模式"
            :options="[
              { value: 'month', label: '按所选账期月' },
              { value: 'range', label: '自定义 UTC 时间窗' },
            ]"
          />

          <div v-if="detailsForm.mode === 'month'">
            <label class="mb-1 block text-xs font-medium text-muted-foreground">UTC 账期月 (YYYY-MM)</label>
            <Input v-model="detailsForm.month" type="month" />
          </div>

          <div v-else class="grid gap-3 sm:grid-cols-2">
            <div>
              <label class="mb-1 block text-xs font-medium text-muted-foreground">UTC 起始时间（包含）</label>
              <Input v-model="detailsForm.fromLocal" type="datetime-local" />
            </div>
            <div>
              <label class="mb-1 block text-xs font-medium text-muted-foreground">UTC 结束时间（排除）</label>
              <Input v-model="detailsForm.toLocal" type="datetime-local" />
            </div>
          </div>

          <div class="grid gap-3 sm:grid-cols-3">
            <div>
              <label class="mb-1 block text-xs font-medium text-muted-foreground">部门 ID（可选）</label>
              <Input v-model="detailsForm.deptId" placeholder="全部部门" />
            </div>
            <div>
              <label class="mb-1 block text-xs font-medium text-muted-foreground">项目编码（可选）</label>
              <Input v-model="detailsForm.projectCode" placeholder="全部项目" class="font-mono text-xs" />
            </div>
            <div>
              <label class="mb-1 block text-xs font-medium text-muted-foreground">虚拟密钥 ID（可选）</label>
              <Input v-model="detailsForm.virtualKeyId" placeholder="全部密钥" />
            </div>
          </div>

          <label class="flex items-center gap-2 text-xs text-muted-foreground">
            <Switch v-model="detailsForm.bom" label="附加 UTF-8 BOM" />
            <span>附加 UTF-8 BOM（推荐开启，确保 Excel 直接打开中文不乱码）</span>
          </label>
        </div>
        <DialogFooter>
          <Button variant="outline" :disabled="exportingDetails" @click="detailsExportOpen = false">取消</Button>
          <Button :disabled="exportingDetails" @click="handleExportDetailsCsv">
            <Download class="size-4" />
            {{ exportingDetails ? '导出中…' : '开始下载 CSV' }}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>

    <!-- Create / Edit Project Drawer -->
    <FormDrawer
      v-model:open="projectDrawerOpen"
      :title="editingProject ? '编辑项目成本中心' : '新建项目成本中心'"
      description="项目编码与所属部门创建后不可变更；月度预算用于成本水位监控与告警评估。"
      :on-submit="submitProjectForm"
      @error="projectFormError = $event instanceof Error ? $event.message : '保存项目失败'"
    >
      <div class="space-y-3.5">
        <p v-if="projectFormError" class="rounded-lg border border-danger/40 bg-danger/10 p-3 text-xs text-danger">
          {{ projectFormError }}
        </p>

        <div class="grid gap-3 sm:grid-cols-2">
          <div>
            <label class="mb-1 flex items-center gap-1.5 text-xs font-medium text-muted-foreground">
              <FolderKanban class="size-3.5" />
              项目编码
            </label>
            <Input
              v-model="projectForm.projectCode"
              :disabled="!!editingProject"
              placeholder="例如 search-copilot"
              class="font-mono text-xs"
            />
            <p class="mt-1 text-[11px] text-muted-foreground">仅允许小写字母、数字、-_，2~64 位</p>
          </div>
          <div>
            <label class="mb-1 block text-xs font-medium text-muted-foreground">所属部门</label>
            <select
              v-if="flatDepts.length"
              v-model="projectForm.deptId"
              :disabled="!!editingProject"
              class="h-9 w-full rounded-md border border-input bg-background px-2.5 text-sm disabled:opacity-60"
            >
              <option v-for="d in flatDepts" :key="d.id" :value="d.id">{{ d.name }} (#{{ d.id }})</option>
            </select>
            <Input v-else v-model="projectForm.deptId" :disabled="!!editingProject" placeholder="部门 ID" />
          </div>
        </div>

        <div>
          <label class="mb-1 block text-xs font-medium text-muted-foreground">项目名称</label>
          <Input v-model="projectForm.name" placeholder="例如：智能搜索助手项目" />
        </div>

        <div class="grid gap-3 sm:grid-cols-2">
          <div>
            <label class="mb-1 block text-xs font-medium text-muted-foreground">月度预算（USD，0 表示不限）</label>
            <Input v-model="projectForm.monthlyBudgetUsd" placeholder="100.00" />
          </div>
          <div v-if="editingProject">
            <label class="mb-1 block text-xs font-medium text-muted-foreground">状态</label>
            <select v-model="projectForm.status" class="h-9 w-full rounded-md border border-input bg-background px-2.5 text-sm">
              <option v-for="st in gwProjectStatuses" :key="st" :value="st">{{ gwLabel(st) }}</option>
            </select>
          </div>
        </div>

        <div class="space-y-1">
          <div class="flex items-center justify-between gap-2 text-xs">
            <span class="font-medium text-muted-foreground">HTTP 并发请求上限</span>
            <label class="flex items-center gap-2">
              <Switch v-model="projectForm.httpLimitEnabled" label="启用 HTTP 并发请求上限" />
              {{ projectForm.httpLimitEnabled ? '已启用' : '不限' }}
            </label>
          </div>
          <Input
            v-if="projectForm.httpLimitEnabled"
            v-model="projectForm.httpLimit"
            aria-label="HTTP 并发请求上限"
            type="number"
            min="1"
            :max="maxConcurrentRequestsLimit"
            step="1"
            required
            class="w-full"
          />
        </div>

        <div>
          <label class="mb-1 block text-xs font-medium text-muted-foreground">备注说明（可选）</label>
          <Textarea v-model="projectForm.description" rows="3" placeholder="说明该项目成本中心归属的业务线或应用…" />
        </div>
      </div>
    </FormDrawer>
  </div>
</template>
