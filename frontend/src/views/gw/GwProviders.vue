<script setup lang="ts">
import { computed, h, ref, watch } from 'vue'
import type { ColumnDef } from '@tanstack/vue-table'
import { Activity, Plus, RefreshCw, Search, Trash2 } from '@lucide/vue'
import { toast } from 'vue-sonner'
import { gwApi } from '@/api/gw'
import type { Body, Schema } from '@/api/types'
import { useAdminData } from '@/composables/useAdminData'
import { useMutation } from '@/composables/useMutation'
import { usePermission } from '@/composables/usePermission'
import {
  formatNanoUsd,
  nanoUsdPerMillionToUsdInput,
  nanoUsdToUsdInput,
  normalizePositiveMultiplier,
  parseNonNegativeUsdToNanoUsd,
  parseUsdPerMillionToNanoUsdPerMillion,
  pricingUnitLabel,
} from '@/utils/gwPricing'
import { Button } from '@/components/ui/button'
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog'
import Input from '@/components/ui/input/Input.vue'
import Switch from '@/components/ui/switch/Switch.vue'
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs'
import FilterBar from '@/components/shared/FilterBar.vue'
import FormDrawer from '@/components/shared/FormDrawer.vue'
import LoadError from '@/components/shared/LoadError.vue'
import PageHeader from '@/components/shared/PageHeader.vue'
import PagedTable from '@/components/shared/PagedTable.vue'
import StatusBadge from '@/components/shared/StatusBadge.vue'
import { confirm } from '@/components/shared/confirm'
import { gwBadge, gwColumn, gwLabel, gwPermissions, gwProtocols, gwRouteTypes } from './shared'

defineProps<{ title: string }>()

const { can } = usePermission()
const canReadProviders = computed(() => can(gwPermissions.providerRead))
const canCreateProvider = computed(() => can(gwPermissions.providerCreate))
const canUpdateProvider = computed(() => can(gwPermissions.providerUpdate))
const canDeleteProvider = computed(() => can(gwPermissions.providerDelete))
const canTestProvider = computed(() => can(gwPermissions.providerTest))

const canReadRoutes = computed(() => can(gwPermissions.routeRead))
const canCreateRoute = computed(() => can(gwPermissions.routeCreate))
const canUpdateRoute = computed(() => can(gwPermissions.routeUpdate))
const canDeleteRoute = computed(() => can(gwPermissions.routeDelete))

// ==================== TAB 1: PROVIDERS ====================
const providerKeyword = ref('')
const providerPage = ref(1)
const providerPageSize = ref(20)
const providerQuery = computed(() => ({
  page: providerPage.value,
  pageSize: providerPageSize.value,
  keyword: providerKeyword.value.trim() || undefined,
}))
const providersRes = useAdminData(
  providerQuery,
  signal => gwApi.listProviders(providerQuery.value, signal),
  () => canReadProviders.value,
)

// Full provider list for route target dropdown
const allProvidersRes = useAdminData(
  null,
  signal => gwApi.listProviders({ page: 1, pageSize: 100 }, signal),
  () => canReadProviders.value,
)
const allProviders = computed(() => allProvidersRes.data.value?.items ?? [])

const providerDrawerOpen = ref(false)
const editingProvider = ref<Schema<'GwProvider'> | null>(null)
const providerForm = ref({
  name: '',
  protocol: 'OPENAI' as Schema<'GwProtocol'>,
  vendor: 'STANDARD' as Schema<'GwProviderVendor'>,
  baseUrl: '',
  apiKey: '',
  timeoutMs: '30000',
  injectStreamUsage: true,
  chargeOnSafetyBlock: false,
  supportsResponsesApi: true,
  enabled: true,
  headers: [] as { key: string; value: string }[],
})

watch(() => providerForm.value.baseUrl, url => {
  if (!editingProvider.value && url.toLowerCase().includes('openrouter.ai') && providerForm.value.vendor === 'STANDARD') {
    providerForm.value.vendor = 'OPENROUTER'
  }
})

function openCreateProvider() {
  editingProvider.value = null
  providerForm.value = {
    name: '',
    protocol: 'OPENAI',
    vendor: 'STANDARD',
    baseUrl: '',
    apiKey: '',
    timeoutMs: '30000',
    injectStreamUsage: true,
    chargeOnSafetyBlock: false,
    supportsResponsesApi: true,
    enabled: true,
    headers: [],
  }
  providerDrawerOpen.value = true
}

function openEditProvider(row: Schema<'GwProvider'>) {
  editingProvider.value = row
  providerForm.value = {
    name: row.name,
    protocol: row.protocol,
    vendor: row.vendor ?? 'STANDARD',
    baseUrl: row.baseUrl,
    apiKey: '',
    timeoutMs: String(row.timeoutMs),
    injectStreamUsage: row.injectStreamUsage,
    chargeOnSafetyBlock: row.chargeOnSafetyBlock,
    supportsResponsesApi: row.supportsResponsesApi ?? true,
    enabled: row.enabled,
    headers: Object.entries(row.defaultHeaders ?? {}).map(([key, value]) => ({ key, value })),
  }
  providerDrawerOpen.value = true
}

async function submitProvider() {
  const f = providerForm.value
  const defaultHeaders: Record<string, string> = {}
  for (const hRow of f.headers) {
    const k = hRow.key.trim()
    if (k) defaultHeaders[k] = hRow.value.trim()
  }
  const timeoutMs = Math.max(1000, Math.floor(Number(f.timeoutMs) || 30000))

  if (editingProvider.value) {
    const body: Body<'gwUpdateProvider'> = {
      name: f.name.trim(),
      protocol: f.protocol,
      vendor: f.vendor,
      baseUrl: f.baseUrl.trim(),
      injectStreamUsage: f.injectStreamUsage,
      chargeOnSafetyBlock: f.chargeOnSafetyBlock,
      supportsResponsesApi: f.supportsResponsesApi,
      timeoutMs,
      defaultHeaders,
      enabled: f.enabled,
      ...(f.apiKey.trim() ? { apiKey: f.apiKey.trim() } : {}),
    }
    await gwApi.updateProvider({ id: editingProvider.value.id }, body)
    toast.success('上游渠道已更新')
  } else {
    const body: Body<'gwCreateProvider'> = {
      name: f.name.trim(),
      protocol: f.protocol,
      vendor: f.vendor,
      baseUrl: f.baseUrl.trim(),
      injectStreamUsage: f.injectStreamUsage,
      chargeOnSafetyBlock: f.chargeOnSafetyBlock,
      supportsResponsesApi: f.supportsResponsesApi,
      timeoutMs,
      defaultHeaders,
      enabled: f.enabled,
      apiKey: f.apiKey.trim(),
    }
    await gwApi.createProvider(body)
    toast.success('上游渠道已创建')
  }
  providersRes.refresh()
  allProvidersRes.refresh()
}

const deleteProviderMut = useMutation(
  (id: string) => gwApi.deleteProvider({ id }),
  { successMessage: '上游渠道已删除' },
)

async function handleDeleteProvider(row: Schema<'GwProvider'>) {
  const ok = await confirm({
    title: `删除渠道「${row.name}」？`,
    description: '若该渠道仍被逻辑模型路由引用，删除将被拒绝（409）。',
    confirmLabel: '确认删除',
    destructive: true,
  })
  if (!ok) return
  await deleteProviderMut.mutate(row.id)
  providersRes.refresh()
  allProvidersRes.refresh()
}

// Test Connectivity
const testingId = ref<string | null>(null)
const testResultDialogOpen = ref(false)
const testResult = ref<{ name: string; result: Schema<'GwProviderTestResult'> } | null>(null)

async function handleTestProvider(row: Schema<'GwProvider'>) {
  testingId.value = row.id
  try {
    const res = await gwApi.testProvider({ id: row.id })
    testResult.value = { name: row.name, result: res }
    testResultDialogOpen.value = true
  } catch (err) {
    toast.error(err instanceof Error ? err.message : '测试连通性失败')
  } finally {
    testingId.value = null
  }
}

// Discover Models
const discoverDialogOpen = ref(false)
const discoverProvider = ref<Schema<'GwProvider'> | null>(null)
const discoverKeyId = ref('')
const discoverKeyword = ref('')
const discoverRouteTypeFilter = ref<'' | Schema<'GwRouteType'>>('')
const discoverPending = ref(false)
const discoverError = ref('')
const discoverLatencyMs = ref<number | null>(null)
const discoveredModels = ref<Schema<'GwDiscoveredModel'>[]>([])
const addToRouteTargetSelection = ref<Record<string, string>>({})

const discoverKeyList = useAdminData(
  () => discoverProvider.value?.id,
  signal => gwApi.listProviderKeys({ providerId: discoverProvider.value!.id }, signal),
  () => discoverDialogOpen.value && discoverProvider.value !== null && canReadProviders.value,
)
const discoverKeys = computed(() => discoverKeyList.data.value ?? [])

const allRoutesRes = useAdminData(
  null,
  signal => gwApi.listRoutes({ page: 1, pageSize: 100 }, signal),
  () => canReadRoutes.value,
)
const allRoutes = computed(() => allRoutesRes.data.value?.items ?? [])

const mappedModelsForProvider = computed(() => {
  const pid = discoverProvider.value?.id
  if (!pid) return new Set<string>()
  const mapped = new Set<string>()
  for (const r of allRoutes.value) {
    for (const t of r.targets) {
      if (t.providerId === pid) mapped.add(t.upstreamModel)
    }
  }
  return mapped
})

const filteredDiscoveredModels = computed(() => {
  const kw = discoverKeyword.value.trim().toLowerCase()
  const rt = discoverRouteTypeFilter.value
  return discoveredModels.value.filter(m => {
    if (rt && (m.routeType ?? 'CHAT') !== rt) return false
    if (kw) {
      const hay = `${m.upstreamModel} ${m.displayName ?? ''}`.toLowerCase()
      if (!hay.includes(kw)) return false
    }
    return true
  })
})

function compatibleRoutesForModel(model: Schema<'GwDiscoveredModel'>) {
  const provider = discoverProvider.value
  if (!provider) return []
  const expectedType = model.routeType ?? 'CHAT'
  return allRoutes.value.filter(r => {
    if (r.routeType !== expectedType) return false
    if (provider.protocol === 'ANTHROPIC' && r.routeType !== 'CHAT') return false
    return !r.targets.some(t => t.providerId === provider.id && t.upstreamModel === model.upstreamModel)
  })
}

async function runDiscoverModels() {
  const provider = discoverProvider.value
  if (!provider || discoverPending.value) return
  discoverPending.value = true
  discoverError.value = ''
  const startedAt = performance.now()
  try {
    const res = await gwApi.discoverProviderModels(
      { providerId: provider.id },
      discoverKeyId.value ? { providerKeyId: discoverKeyId.value } : undefined,
    )
    discoverLatencyMs.value = Math.max(0, Math.round(performance.now() - startedAt))
    discoveredModels.value = res
    if (canReadRoutes.value) allRoutesRes.refresh()
  } catch (err) {
    discoverLatencyMs.value = Math.max(0, Math.round(performance.now() - startedAt))
    discoverError.value = err instanceof Error ? err.message : '模型探测失败'
    discoveredModels.value = []
  } finally {
    discoverPending.value = false
  }
}

function openDiscoverModels(row: Schema<'GwProvider'>) {
  discoverProvider.value = row
  discoverKeyId.value = ''
  discoverKeyword.value = ''
  discoverRouteTypeFilter.value = ''
  discoverError.value = ''
  discoverLatencyMs.value = null
  discoveredModels.value = []
  discoverDialogOpen.value = true
  void runDiscoverModels()
}

function defaultPricingModeForRouteType(routeType: Schema<'GwRouteType'>): Schema<'GwPricingMode'> {
  if (routeType === 'CHAT' || routeType === 'EMBEDDING') return 'TOKEN'
  if (routeType === 'IMAGE') return 'PER_IMAGE'
  if (routeType === 'AUDIO_STT') return 'PER_AUDIO_SECOND'
  if (routeType === 'AUDIO_TTS') return 'PER_1K_CHARS'
  return 'PER_VIDEO_SECOND'
}

function createRouteFromDiscoveredModel(model: Schema<'GwDiscoveredModel'>) {
  const provider = discoverProvider.value
  if (!provider) return
  const routeType = model.routeType ?? 'CHAT'
  if (provider.protocol === 'ANTHROPIC' && routeType !== 'CHAT') {
    toast.error(`${gwLabel(routeType)} 能力域不支持绑定 ANTHROPIC 渠道`)
    return
  }
  const pricingMode = defaultPricingModeForRouteType(routeType)
  editingRoute.value = null
  routeFormError.value = ''
  routeForm.value = {
    ...routeMetadata(),
    modelCode: model.upstreamModel,
    displayName: model.displayName ?? model.upstreamModel,
    routeType,
    pricingMode,
    defaultMaxTokens: routeType === 'CHAT' ? '4096' : '',
    description: model.description ?? '',
    contextWindow: model.contextWindow != null ? String(model.contextWindow) : '',
    maxOutputTokens: model.maxOutputTokens != null ? String(model.maxOutputTokens) : '',
    enabled: true,
    inputUsd: '0',
    outputUsd: '0',
    cacheReadUsd: '0',
    cacheWriteUsd: '0',
    reasoningUsd: '',
    unitPriceUsd: '0',
    specMultipliers: [],
    targets: [{
      ...emptyTarget(),
      providerId: provider.id,
      upstreamModel: model.upstreamModel,
    }],
  }
  discoverDialogOpen.value = false
  routeDrawerOpen.value = true
}

function appendDiscoveredModelToRoute(model: Schema<'GwDiscoveredModel'>) {
  const provider = discoverProvider.value
  if (!provider) return
  const routeId = addToRouteTargetSelection.value[model.upstreamModel]
  const route = allRoutes.value.find(r => r.id === routeId)
  if (!route) {
    toast.error('请先选择目标逻辑路由')
    return
  }
  openEditRoute(route)
  routeForm.value.targets.push({
    ...emptyTarget(),
    providerId: provider.id,
    upstreamModel: model.upstreamModel,
  })
  discoverDialogOpen.value = false
}

const keyPoolProvider = ref<Schema<'GwProvider'> | null>(null)
const keyPoolOpen = ref(false)
const keyList = useAdminData(
  () => keyPoolProvider.value?.id,
  signal => gwApi.listProviderKeys({ providerId: keyPoolProvider.value!.id }, signal),
  () => keyPoolOpen.value && keyPoolProvider.value !== null && canReadProviders.value,
)
const now = ref(Date.now())
const keyActionPending = ref(false)
const keyActionError = ref('')
const keyDiagnostics = ref<Record<string, Schema<'GwProviderTestResult'>>>({})
const keyEditorOpen = ref(false)
const editingKey = ref<string>()
const keyForm = ref({ label: '', apiKey: '', weight: '100', priority: '10', enabled: true, remark: '' })

watch(keyPoolOpen, (open, _, onCleanup) => {
  if (!open) {
    keyEditorOpen.value = false
    keyForm.value.apiKey = ''
    return
  }
  now.value = Date.now()
  const countdownTimer = window.setInterval(() => { now.value = Date.now() }, 1000)
  const refreshTimer = window.setInterval(() => {
    if (!keyList.pending.value) keyList.refresh()
  }, 5000)
  onCleanup(() => {
    window.clearInterval(countdownTimer)
    window.clearInterval(refreshTimer)
  })
})

function openKeyPool(provider: Schema<'GwProvider'>) {
  keyList.data.value = undefined
  keyPoolProvider.value = provider
  keyActionError.value = ''
  keyDiagnostics.value = {}
  keyPoolOpen.value = true
}

function openKeyEditor(key?: Schema<'GwProviderKey'>) {
  editingKey.value = key?.id
  keyActionError.value = ''
  keyForm.value = {
    label: key?.label ?? '',
    apiKey: '',
    weight: String(key?.weight ?? 100),
    priority: String(key?.priority ?? 10),
    enabled: key?.enabled ?? true,
    remark: key?.remark ?? '',
  }
  keyEditorOpen.value = true
}

function cooldownSeconds(key: Schema<'GwProviderKey'>) {
  return key.cooldownUntil ? Math.max(0, Math.ceil((Date.parse(key.cooldownUntil) - now.value) / 1000)) : 0
}

async function runKeyAction(action: () => Promise<void>) {
  if (keyActionPending.value) return
  keyActionError.value = ''
  keyActionPending.value = true
  try {
    await action()
  } catch (error) {
    keyActionError.value = error instanceof Error ? error.message : '密钥操作失败'
  } finally {
    keyActionPending.value = false
  }
}

function refreshKeyPool() {
  keyList.refresh()
  providersRes.refresh()
}

function saveProviderKey() {
  return runKeyAction(async () => {
    const providerId = keyPoolProvider.value!.id
    const form = keyForm.value
    const fields = {
      label: form.label.trim(),
      weight: Number(form.weight),
      priority: Number(form.priority),
      enabled: form.enabled,
      remark: form.remark.trim() || null,
    }
    const apiKey = form.apiKey.trim()
    if (!fields.label) throw new Error('请输入密钥标签')
    if (!editingKey.value && !apiKey) throw new Error('请输入上游 API Key')
    if (editingKey.value) {
      await gwApi.updateProviderKey({ providerId, keyId: editingKey.value }, {
        ...fields,
        ...(apiKey ? { apiKey } : {}),
      })
      delete keyDiagnostics.value[editingKey.value]
    } else {
      await gwApi.createProviderKey({ providerId }, { ...fields, apiKey })
    }
    keyForm.value.apiKey = ''
    keyEditorOpen.value = false
    refreshKeyPool()
  })
}

async function removeProviderKey(key: Schema<'GwProviderKey'>) {
  const providerId = keyPoolProvider.value!.id
  if (!await confirm({ title: `删除密钥「${key.label}」？`, confirmLabel: '删除', destructive: true })) return
  await runKeyAction(async () => {
    await gwApi.deleteProviderKey({ providerId, keyId: key.id })
    delete keyDiagnostics.value[key.id]
    if (editingKey.value === key.id) {
      keyEditorOpen.value = false
      keyForm.value.apiKey = ''
    }
    refreshKeyPool()
  })
}

function probeProviderKey(key: Schema<'GwProviderKey'>) {
  return runKeyAction(async () => {
    keyDiagnostics.value[key.id] = await gwApi.testProviderKey({ providerId: key.providerId, keyId: key.id })
  })
}

function resetKeyCooldown(key: Schema<'GwProviderKey'>) {
  return runKeyAction(async () => {
    await gwApi.resetProviderKeyCooldown({ providerId: key.providerId, keyId: key.id })
    keyList.refresh()
  })
}

const providerColumns = computed<ColumnDef<Schema<'GwProvider'>>[]>(() => [
  gwColumn('name', '渠道名称', row =>
    h('div', { class: 'space-y-0.5' }, [
      h('div', { class: 'flex items-center gap-2 font-medium' }, [
        h('span', row.name),
        gwBadge(row.protocol),
      ]),
      h('div', { class: 'max-w-xs truncate font-mono text-xs text-muted-foreground' }, row.baseUrl),
    ])),
  gwColumn('credential', '脱敏凭据', row =>
    h('span', { class: 'font-mono text-xs text-muted-foreground' }, row.apiKeyMasked ?? (row.hasApiKey ? '已配置' : '未配置'))),
  gwColumn('keyCount', '启用 / 全部密钥', row =>
    h(StatusBadge, { label: `${row.activeKeyCount ?? 0} / ${row.keyCount ?? 0}` })),
  gwColumn('switches', '策略开关', row =>
    h('div', { class: 'flex flex-wrap gap-1.5 text-xs' }, [
      h(StatusBadge, { label: row.supportsResponsesApi ? 'Responses API' : 'Responses API 关闭' }),
      h(StatusBadge, { label: row.injectStreamUsage ? '流式 Usage 注入' : '不注入 Usage', colorTag: row.injectStreamUsage ? 'info' : undefined }),
      h(StatusBadge, { label: row.chargeOnSafetyBlock ? '风控拦截计费' : '风控免计费', colorTag: row.chargeOnSafetyBlock ? 'warning' : undefined }),
    ])),
  gwColumn('timeout', '超时', row => h('span', { class: 'text-xs tabular-nums' }, `${row.timeoutMs} ms`)),
  gwColumn('enabled', '状态', row => h(StatusBadge, { label: row.enabled ? '启用' : '停用', colorTag: row.enabled ? 'success' : undefined })),
  gwColumn('actions', '操作', row => {
    const btns = []
    if (canReadProviders.value) {
      btns.push(h(Button, { size: 'sm', variant: 'outline', onClick: () => openKeyPool(row) }, () => '密钥池'))
    }
    if (canTestProvider.value) {
      btns.push(h(Button, {
        size: 'sm',
        variant: 'outline',
        disabled: testingId.value === row.id,
        onClick: () => handleTestProvider(row),
      }, () => [
        h(Activity, { class: 'size-3.5' }),
        testingId.value === row.id ? '探测中…' : '测试连通性',
      ]))
      btns.push(h(Button, {
        size: 'sm',
        variant: 'outline',
        onClick: () => openDiscoverModels(row),
      }, () => [
        h(Search, { class: 'size-3.5' }),
        '探测模型',
      ]))
    }
    if (canUpdateProvider.value) {
      btns.push(h(Button, { size: 'sm', variant: 'outline', onClick: () => openEditProvider(row) }, () => '编辑'))
    }
    if (canDeleteProvider.value) {
      btns.push(h(Button, { size: 'sm', variant: 'outline', class: 'text-danger', onClick: () => handleDeleteProvider(row) }, () => [
        h(Trash2, { class: 'size-3.5' }),
      ]))
    }
    return h('div', { class: 'flex flex-wrap gap-1.5' }, btns)
  }),
])

// ==================== TAB 2: ROUTES ====================
const routeKeyword = ref('')
const routeTypeFilter = ref<'' | Schema<'GwRouteType'>>('')
const routePage = ref(1)
const routePageSize = ref(20)
const routeQuery = computed(() => ({
  page: routePage.value,
  pageSize: routePageSize.value,
  keyword: routeKeyword.value.trim() || undefined,
  routeType: routeTypeFilter.value || undefined,
}))
const routesRes = useAdminData(
  routeQuery,
  signal => gwApi.listRoutes(routeQuery.value, signal),
  () => canReadRoutes.value,
)

interface TargetDraft {
  providerId: string
  upstreamModel: string
  priority: string
  weight: string
  enabled: boolean
  showOverride: boolean
  overrideInputUsd: string
  overrideOutputUsd: string
  overrideCacheReadUsd: string
  overrideCacheWriteUsd: string
  overrideReasoningUsd: string
  overrideUnitPriceUsd: string
  overrideTier: ReturnType<typeof tierDraft>
  showUpstreamParams: boolean
  orMergePolicy: 'OVERRIDE' | 'DEFAULT_IF_ABSENT'
  orOrder: string
  orOnly: string
  orIgnore: string
  orSort: '' | 'price' | 'throughput' | 'latency'
  orDataCollection: '' | 'allow' | 'deny'
  orAllowFallbacks: 'default' | 'true' | 'false'
  orRequireParameters: 'default' | 'true' | 'false'
  orZdr: 'default' | 'true' | 'false'
  orTransforms: string
  orExtraJson: string
  dropClientParams: string
}

const routeDrawerOpen = ref(false)
const editingRoute = ref<Schema<'GwRoute'> | null>(null)
const routeFormError = ref('')

const routingStrategies: readonly Schema<'GwRoutingStrategy'>[] = ['PRIORITY_WEIGHT', 'LEAST_LATENCY', 'CACHE_AFFINITY']
const modelCapabilities = {
  vision: '视觉',
  tools: '工具调用',
  thinking: '推理',
  promptCache: '提示词缓存',
  jsonSchema: 'JSON Schema',
  streaming: '流式输出',
  responsesApi: 'Responses API',
} satisfies Record<keyof Schema<'GwModelCapabilities'>, string>

const tierPriceFields = {
  inputPriceNanoUsd: '输入',
  outputPriceNanoUsd: '输出',
  reasoningPriceNanoUsd: '推理（留空沿用二档输出价）',
  cacheReadPriceNanoUsd: '缓存命中',
  cacheWritePriceNanoUsd: '缓存写入',
} satisfies Record<Exclude<keyof Schema<'GwTieredPricing'>, 'longContextThresholdTokens'>, string>

function tierDraft(tier?: Schema<'GwTieredPricing'> | null) {
  return {
    tierEnabled: !!tier,
    tierThreshold: tier?.longContextThresholdTokens.toString() ?? '',
    tierPrices: {
      inputPriceNanoUsd: nanoUsdPerMillionToUsdInput(tier?.inputPriceNanoUsd) || '0',
      outputPriceNanoUsd: nanoUsdPerMillionToUsdInput(tier?.outputPriceNanoUsd) || '0',
      reasoningPriceNanoUsd: nanoUsdPerMillionToUsdInput(tier?.reasoningPriceNanoUsd),
      cacheReadPriceNanoUsd: nanoUsdPerMillionToUsdInput(tier?.cacheReadPriceNanoUsd) || '0',
      cacheWritePriceNanoUsd: nanoUsdPerMillionToUsdInput(tier?.cacheWritePriceNanoUsd) || '0',
    },
  }
}

function tierPayload(draft: ReturnType<typeof tierDraft>): Schema<'GwTieredPricing'> | null {
  if (!draft.tierEnabled) return null
  const threshold = Number(draft.tierThreshold)
  if (!Number.isInteger(threshold) || threshold < 1 || threshold > 2147483647) {
    throw new Error('二档计价阈值必须为 1 至 2147483647 之间的整数')
  }
  const prices = draft.tierPrices
  return {
    longContextThresholdTokens: threshold,
    inputPriceNanoUsd: parseUsdPerMillionToNanoUsdPerMillion(prices.inputPriceNanoUsd),
    outputPriceNanoUsd: parseUsdPerMillionToNanoUsdPerMillion(prices.outputPriceNanoUsd),
    reasoningPriceNanoUsd: prices.reasoningPriceNanoUsd.trim()
      ? parseUsdPerMillionToNanoUsdPerMillion(prices.reasoningPriceNanoUsd)
      : null,
    cacheReadPriceNanoUsd: parseUsdPerMillionToNanoUsdPerMillion(prices.cacheReadPriceNanoUsd),
    cacheWritePriceNanoUsd: parseUsdPerMillionToNanoUsdPerMillion(prices.cacheWritePriceNanoUsd),
  }
}

function routeMetadata(row?: Schema<'GwRoute'>) {
  return {
    routingStrategy: row?.routingStrategy ?? 'PRIORITY_WEIGHT' as Schema<'GwRoutingStrategy'>,
    stickyTtlSec: String(row?.stickyTtlSec ?? 0),
    description: row?.description ?? '',
    capabilities: { ...row?.capabilities },
    contextWindow: row?.contextWindow?.toString() ?? '',
    maxOutputTokens: row?.maxOutputTokens?.toString() ?? '',
    catalogVisible: row?.catalogVisible ?? true,
    ...tierDraft(row?.tieredPricing),
  }
}

const routeForm = ref({
  ...routeMetadata(),
  modelCode: '',
  displayName: '',
  routeType: 'CHAT' as Schema<'GwRouteType'>,
  pricingMode: 'TOKEN' as Schema<'GwPricingMode'>,
  defaultMaxTokens: '4096',
  enabled: true,
  inputUsd: '0',
  outputUsd: '0',
  cacheReadUsd: '0',
  cacheWriteUsd: '0',
  reasoningUsd: '',
  unitPriceUsd: '0',
  specMultipliers: [] as { specCode: string; multiplier: string }[],
  targets: [] as TargetDraft[],
})

const pricingModesForRouteType = computed<Schema<'GwPricingMode'>[]>(() => {
  if (routeForm.value.routeType === 'CHAT' || routeForm.value.routeType === 'EMBEDDING') return ['TOKEN']
  if (routeForm.value.routeType === 'IMAGE') return ['PER_IMAGE', 'PER_JOB']
  if (routeForm.value.routeType === 'AUDIO_STT') return ['PER_AUDIO_SECOND']
  if (routeForm.value.routeType === 'AUDIO_TTS') return ['PER_1K_CHARS']
  return ['PER_VIDEO_SECOND', 'PER_JOB']
})

watch(() => routeForm.value.routeType, nextType => {
  if (!pricingModesForRouteType.value.includes(routeForm.value.pricingMode)) {
    routeForm.value.pricingMode = pricingModesForRouteType.value[0]!
  }
  if (nextType !== 'CHAT') {
    routeForm.value.defaultMaxTokens = ''
  } else if (!routeForm.value.defaultMaxTokens) {
    routeForm.value.defaultMaxTokens = '4096'
  }
})

function changeRoutingStrategy() {
  if (routeForm.value.routingStrategy === 'CACHE_AFFINITY' && Number(routeForm.value.stickyTtlSec) === 0) {
    routeForm.value.stickyTtlSec = '300'
  }
}

function isProviderAllowedForRoute(protocol: Schema<'GwProtocol'>): boolean {
  if (routeForm.value.routeType === 'CHAT') return true
  return protocol !== 'ANTHROPIC'
}

function isOpenRouterProvider(providerId: string): boolean {
  return allProviders.value.find(p => p.id === providerId)?.vendor === 'OPENROUTER'
}

function parseCsvList(raw: string): string[] {
  return raw.split(/[\n,]+/).map(s => s.trim()).filter(Boolean)
}

function boolSelectToOptional(val: 'default' | 'true' | 'false'): boolean | undefined {
  if (val === 'true') return true
  if (val === 'false') return false
  return undefined
}

function optionalToBoolSelect(val: unknown): 'default' | 'true' | 'false' {
  if (val === true) return 'true'
  if (val === false) return 'false'
  return 'default'
}

function hydrateUpstreamParams(raw?: Schema<'GwTargetUpstreamParams'> | null) {
  const or = raw?.openrouter
  const prov = (or?.provider ?? {}) as Record<string, unknown>
  const knownKeys = new Set(['order', 'only', 'ignore', 'sort', 'data_collection', 'allow_fallbacks', 'require_parameters', 'zdr'])
  const extra: Record<string, unknown> = {}
  for (const [k, v] of Object.entries(prov)) {
    if (!knownKeys.has(k)) extra[k] = v
  }
  const hasParams = !!raw && Object.keys(raw).length > 0
  return {
    showUpstreamParams: hasParams,
    orMergePolicy: (or?.mergePolicy === 'DEFAULT_IF_ABSENT' ? 'DEFAULT_IF_ABSENT' : 'OVERRIDE') as 'OVERRIDE' | 'DEFAULT_IF_ABSENT',
    orOrder: Array.isArray(prov.order) ? prov.order.join(', ') : '',
    orOnly: Array.isArray(prov.only) ? prov.only.join(', ') : '',
    orIgnore: Array.isArray(prov.ignore) ? prov.ignore.join(', ') : '',
    orSort: (prov.sort === 'price' || prov.sort === 'throughput' || prov.sort === 'latency' ? prov.sort : '') as '' | 'price' | 'throughput' | 'latency',
    orDataCollection: (prov.data_collection === 'allow' || prov.data_collection === 'deny' ? prov.data_collection : '') as '' | 'allow' | 'deny',
    orAllowFallbacks: optionalToBoolSelect(prov.allow_fallbacks),
    orRequireParameters: optionalToBoolSelect(prov.require_parameters),
    orZdr: optionalToBoolSelect(prov.zdr),
    orTransforms: Array.isArray(or?.transforms) ? or.transforms.join(', ') : '',
    orExtraJson: Object.keys(extra).length > 0 ? JSON.stringify(extra, null, 2) : '',
    dropClientParams: Array.isArray(raw?.dropClientParams) ? raw.dropClientParams.join(', ') : '',
  }
}

function buildUpstreamParams(t: TargetDraft): Schema<'GwTargetUpstreamParams'> | undefined {
  if (isOpenRouterProvider(t.providerId)) {
    const providerObj: Record<string, unknown> = {}
    if (t.orExtraJson.trim()) {
      let parsed: unknown
      try {
        parsed = JSON.parse(t.orExtraJson)
      } catch {
        throw new Error(`目标 ${t.upstreamModel || t.providerId} 的 OpenRouter 扩展 JSON 格式无效`)
      }
      if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
        throw new Error(`目标 ${t.upstreamModel || t.providerId} 的 OpenRouter 扩展 JSON 必须为对象`)
      }
      Object.assign(providerObj, parsed)
    }
    const order = parseCsvList(t.orOrder)
    const only = parseCsvList(t.orOnly)
    const ignore = parseCsvList(t.orIgnore)
    if (order.length) providerObj.order = order
    if (only.length) providerObj.only = only
    if (ignore.length) providerObj.ignore = ignore
    if (t.orSort) providerObj.sort = t.orSort
    if (t.orDataCollection) providerObj.data_collection = t.orDataCollection
    const allowFallbacks = boolSelectToOptional(t.orAllowFallbacks)
    const requireParams = boolSelectToOptional(t.orRequireParameters)
    const zdr = boolSelectToOptional(t.orZdr)
    if (allowFallbacks !== undefined) providerObj.allow_fallbacks = allowFallbacks
    if (requireParams !== undefined) providerObj.require_parameters = requireParams
    if (zdr !== undefined) providerObj.zdr = zdr
    const transforms = parseCsvList(t.orTransforms)
    if (Object.keys(providerObj).length === 0 && transforms.length === 0) return undefined
    return {
      openrouter: {
        mergePolicy: t.orMergePolicy,
        ...(Object.keys(providerObj).length > 0 ? { provider: providerObj } : {}),
        ...(transforms.length > 0 ? { transforms } : {}),
      },
    }
  }
  const dropList = parseCsvList(t.dropClientParams)
  return dropList.length > 0 ? { dropClientParams: dropList } : undefined
}

function emptyTarget(): TargetDraft {
  const firstAllowed = allProviders.value.find(p => isProviderAllowedForRoute(p.protocol))
  return {
    providerId: firstAllowed?.id ?? '',
    upstreamModel: '',
    priority: '1',
    weight: '100',
    enabled: true,
    showOverride: false,
    overrideInputUsd: '',
    overrideOutputUsd: '',
    overrideCacheReadUsd: '',
    overrideCacheWriteUsd: '',
    overrideReasoningUsd: '',
    overrideUnitPriceUsd: '',
    overrideTier: tierDraft(),
    ...hydrateUpstreamParams(null),
  }
}

function openCreateRoute() {
  editingRoute.value = null
  routeFormError.value = ''
  routeForm.value = {
    ...routeMetadata(),
    modelCode: '',
    displayName: '',
    routeType: 'CHAT',
    pricingMode: 'TOKEN',
    defaultMaxTokens: '4096',
    enabled: true,
    inputUsd: '0',
    outputUsd: '0',
    cacheReadUsd: '0',
    cacheWriteUsd: '0',
    reasoningUsd: '',
    unitPriceUsd: '0',
    specMultipliers: [],
    targets: [emptyTarget()],
  }
  routeDrawerOpen.value = true
}

function openEditRoute(row: Schema<'GwRoute'>) {
  editingRoute.value = row
  routeFormError.value = ''
  routeForm.value = {
    ...routeMetadata(row),
    modelCode: row.modelCode,
    displayName: row.displayName,
    routeType: row.routeType,
    pricingMode: row.pricingMode,
    defaultMaxTokens: row.defaultMaxTokens !== null ? String(row.defaultMaxTokens) : '',
    enabled: row.enabled,
    inputUsd: nanoUsdPerMillionToUsdInput(row.inputPriceNanoUsdPerMillionTokens) || '0',
    outputUsd: nanoUsdPerMillionToUsdInput(row.outputPriceNanoUsdPerMillionTokens) || '0',
    cacheReadUsd: nanoUsdPerMillionToUsdInput(row.cacheReadPriceNanoUsdPerMillionTokens) || '0',
    cacheWriteUsd: nanoUsdPerMillionToUsdInput(row.cacheWritePriceNanoUsdPerMillionTokens) || '0',
    reasoningUsd: nanoUsdPerMillionToUsdInput(row.reasoningPriceNanoUsdPerMillionTokens),
    unitPriceUsd: row.pricingConfigJson ? nanoUsdToUsdInput(row.pricingConfigJson.unitPriceNanoUsd) : '0',
    specMultipliers: (row.pricingConfigJson?.specMultipliers ?? []).map(s => ({
      specCode: s.specCode,
      multiplier: s.multiplier,
    })),
    targets: row.targets.map(t => {
      const ov = t.upstreamPricingOverride
      const hasOv = !!ov && Object.keys(ov).length > 0
      return {
        providerId: t.providerId,
        upstreamModel: t.upstreamModel,
        priority: String(t.priority),
        weight: String(t.weight),
        enabled: t.enabled,
        showOverride: hasOv,
        overrideInputUsd: nanoUsdPerMillionToUsdInput(ov?.inputPriceNanoUsdPerMillionTokens),
        overrideOutputUsd: nanoUsdPerMillionToUsdInput(ov?.outputPriceNanoUsdPerMillionTokens),
        overrideCacheReadUsd: nanoUsdPerMillionToUsdInput(ov?.cacheReadPriceNanoUsdPerMillionTokens),
        overrideCacheWriteUsd: nanoUsdPerMillionToUsdInput(ov?.cacheWritePriceNanoUsdPerMillionTokens),
        overrideReasoningUsd: nanoUsdPerMillionToUsdInput(ov?.reasoningPriceNanoUsdPerMillionTokens),
        overrideUnitPriceUsd: ov?.pricingConfigJson ? nanoUsdToUsdInput(ov.pricingConfigJson.unitPriceNanoUsd) : '',
        overrideTier: tierDraft(ov?.tieredPricing),
        ...hydrateUpstreamParams(t.upstreamParams),
      }
    }),
  }
  routeDrawerOpen.value = true
}

async function submitRoute() {
  const rf = routeForm.value
  routeFormError.value = ''
  if (!rf.modelCode.trim() || !rf.displayName.trim()) {
    routeFormError.value = '请填写模型编码和显示名称'
    throw new Error(routeFormError.value)
  }
  if (rf.targets.length === 0) {
    routeFormError.value = '至少需要配置一个上游目标'
    throw new Error(routeFormError.value)
  }

  for (const t of rf.targets) {
    const p = allProviders.value.find(item => item.id === t.providerId)
    if (p && !isProviderAllowedForRoute(p.protocol)) {
      routeFormError.value = `${gwLabel(rf.routeType)} 不支持绑定 ANTHROPIC 渠道 (${p.name})`
      throw new Error(routeFormError.value)
    }
    if (!t.providerId || !t.upstreamModel.trim()) {
      routeFormError.value = '每个目标必须选择渠道并填写上游模型名'
      throw new Error(routeFormError.value)
    }
  }

  const isToken = rf.pricingMode === 'TOKEN'
  const outputPrice = isToken ? parseUsdPerMillionToNanoUsdPerMillion(rf.outputUsd || '0') : undefined
  const reasoningPrice = isToken
    ? parseUsdPerMillionToNanoUsdPerMillion((rf.reasoningUsd.trim() || rf.outputUsd) || '0')
    : undefined

  const pricingConfigJson: Schema<'GwPricingConfig'> | undefined = !isToken
    ? {
        unitPriceNanoUsd: parseNonNegativeUsdToNanoUsd(rf.unitPriceUsd || '0'),
        specMultipliers: rf.specMultipliers
          .filter(s => s.specCode.trim())
          .map(s => ({
            specCode: s.specCode.trim(),
            multiplier: normalizePositiveMultiplier(s.multiplier || '1'),
          })),
      }
    : undefined

  const targets: Schema<'GwRouteTargetWrite'>[] = rf.targets.map(t => {
    let upstreamPricingOverride: Schema<'GwUpstreamPricingOverride'> | undefined
    if (isToken) {
      const ov: Schema<'GwUpstreamPricingOverride'> = {}
      if (t.showOverride) {
        if (t.overrideInputUsd.trim()) ov.inputPriceNanoUsdPerMillionTokens = parseUsdPerMillionToNanoUsdPerMillion(t.overrideInputUsd)
        if (t.overrideOutputUsd.trim()) ov.outputPriceNanoUsdPerMillionTokens = parseUsdPerMillionToNanoUsdPerMillion(t.overrideOutputUsd)
        if (t.overrideCacheReadUsd.trim()) ov.cacheReadPriceNanoUsdPerMillionTokens = parseUsdPerMillionToNanoUsdPerMillion(t.overrideCacheReadUsd)
        if (t.overrideCacheWriteUsd.trim()) ov.cacheWritePriceNanoUsdPerMillionTokens = parseUsdPerMillionToNanoUsdPerMillion(t.overrideCacheWriteUsd)
        if (t.overrideReasoningUsd.trim()) ov.reasoningPriceNanoUsdPerMillionTokens = parseUsdPerMillionToNanoUsdPerMillion(t.overrideReasoningUsd)
        const tier = tierPayload(t.overrideTier)
        if (tier) ov.tieredPricing = tier
      }
      const previous = editingRoute.value?.targets.find(target =>
        target.providerId === t.providerId && target.upstreamModel === t.upstreamModel.trim())
      if (!ov.tieredPricing && previous?.upstreamPricingOverride?.tieredPricing) ov.tieredPricing = null
      if (Object.keys(ov).length > 0) upstreamPricingOverride = ov
    } else if (t.showOverride && t.overrideUnitPriceUsd.trim()) {
      upstreamPricingOverride = {
        pricingConfigJson: {
          unitPriceNanoUsd: parseNonNegativeUsdToNanoUsd(t.overrideUnitPriceUsd),
          specMultipliers: pricingConfigJson?.specMultipliers ?? [],
        },
      }
    }
    let upstreamParams: Schema<'GwTargetUpstreamParams'> | undefined
    try {
      upstreamParams = buildUpstreamParams(t)
    } catch (err) {
      routeFormError.value = err instanceof Error ? err.message : '上游参数配置无效'
      throw err
    }
    return {
      providerId: t.providerId,
      upstreamModel: t.upstreamModel.trim(),
      priority: Math.max(0, Math.floor(Number(t.priority) || 1)),
      weight: Math.max(1, Math.floor(Number(t.weight) || 100)),
      enabled: t.enabled,
      ...(upstreamPricingOverride ? { upstreamPricingOverride } : {}),
      ...(upstreamParams ? { upstreamParams } : {}),
    }
  })

  const body: Body<'gwCreateRoute'> = {
    modelCode: rf.modelCode.trim(),
    displayName: rf.displayName.trim(),
    routeType: rf.routeType,
    pricingMode: rf.pricingMode,
    routingStrategy: rf.routingStrategy,
    stickyTtlSec: rf.routingStrategy === 'CACHE_AFFINITY' ? Number(rf.stickyTtlSec) : 0,
    tieredPricing: isToken ? tierPayload(rf) : null,
    description: rf.description.trim() || null,
    capabilities: Object.keys(rf.capabilities).length ? rf.capabilities : null,
    contextWindow: rf.contextWindow ? Number(rf.contextWindow) : null,
    maxOutputTokens: rf.maxOutputTokens ? Number(rf.maxOutputTokens) : null,
    catalogVisible: rf.catalogVisible,
    defaultMaxTokens: rf.routeType === 'CHAT' && String(rf.defaultMaxTokens).trim()
      ? Math.max(1, Math.floor(Number(rf.defaultMaxTokens)))
      : null,
    ...(isToken ? {
      inputPriceNanoUsdPerMillionTokens: parseUsdPerMillionToNanoUsdPerMillion(rf.inputUsd || '0'),
      outputPriceNanoUsdPerMillionTokens: outputPrice,
      cacheReadPriceNanoUsdPerMillionTokens: parseUsdPerMillionToNanoUsdPerMillion(rf.cacheReadUsd || '0'),
      cacheWritePriceNanoUsdPerMillionTokens: parseUsdPerMillionToNanoUsdPerMillion(rf.cacheWriteUsd || '0'),
      reasoningPriceNanoUsdPerMillionTokens: reasoningPrice,
    } : { pricingConfigJson }),
    enabled: rf.enabled,
    targets,
  }

  if (editingRoute.value) {
    await gwApi.updateRoute({ id: editingRoute.value.id }, body)
    toast.success('逻辑模型路由已更新')
  } else {
    await gwApi.createRoute(body)
    toast.success('逻辑模型路由已创建')
  }
  routesRes.refresh()
  allRoutesRes.refresh()
}

const deleteRouteMut = useMutation(
  (id: string) => gwApi.deleteRoute({ id }),
  { successMessage: '逻辑模型路由已删除' },
)

async function handleDeleteRoute(row: Schema<'GwRoute'>) {
  const ok = await confirm({
    title: `删除模型路由「${row.modelCode}」？`,
    description: '若仍被虚拟密钥或活动任务引用，删除将被拒绝（409）。',
    confirmLabel: '确认删除',
    destructive: true,
  })
  if (!ok) return
  await deleteRouteMut.mutate(row.id)
  routesRes.refresh()
  allRoutesRes.refresh()
}

const routeColumns = computed<ColumnDef<Schema<'GwRoute'>>[]>(() => [
  gwColumn('modelCode', '逻辑模型', row =>
    h('div', { class: 'space-y-0.5' }, [
      h('div', { class: 'flex items-center gap-2 font-medium' }, [
        h('span', { class: 'font-mono' }, row.modelCode),
        gwBadge(row.routeType),
      ]),
      h('div', { class: 'text-xs text-muted-foreground' }, row.displayName),
    ])),
  gwColumn('pricing', '计费与单价', row => {
    if (row.pricingMode === 'TOKEN') {
      return h('div', { class: 'text-xs tabular-nums space-y-0.5' }, [
        h('div', { class: 'font-medium' }, gwLabel(row.pricingMode)),
        h('div', { class: 'text-muted-foreground' },
          `入 ${formatNanoUsd(row.inputPriceNanoUsdPerMillionTokens)} / 出 ${formatNanoUsd(row.outputPriceNanoUsdPerMillionTokens)} · 1M`),
      ])
    }
    return h('div', { class: 'text-xs tabular-nums space-y-0.5' }, [
      h('div', { class: 'font-medium' }, gwLabel(row.pricingMode)),
      h('div', { class: 'text-muted-foreground' },
        `基准 ${formatNanoUsd(row.pricingConfigJson?.unitPriceNanoUsd)} · ${row.pricingConfigJson?.specMultipliers.length ?? 0} 个规格倍率`),
    ])
  }),
  gwColumn('routingStrategy', '路由策略', row => gwLabel(row.routingStrategy ?? 'PRIORITY_WEIGHT')),
  gwColumn('targets', '上游目标编排', row => {
    const protocols = Array.from(new Set(row.targets.map(t => t.providerProtocol)))
    return h('div', { class: 'flex flex-wrap items-center gap-1.5' }, [
      h('span', { class: 'text-xs font-medium' }, `${row.targets.length} 个目标`),
      ...protocols.map(p => gwBadge(p)),
    ])
  }),
  gwColumn('enabled', '状态', row => h(StatusBadge, { label: row.enabled ? '启用' : '停用', colorTag: row.enabled ? 'success' : undefined })),
  gwColumn('actions', '操作', row => {
    const btns = []
    if (canUpdateRoute.value) {
      btns.push(h(Button, { size: 'sm', variant: 'outline', onClick: () => openEditRoute(row) }, () => '编辑'))
    }
    if (canDeleteRoute.value) {
      btns.push(h(Button, { size: 'sm', variant: 'outline', class: 'text-danger', onClick: () => handleDeleteRoute(row) }, () => [
        h(Trash2, { class: 'size-3.5' }),
      ]))
    }
    return h('div', { class: 'flex flex-wrap gap-1.5' }, btns)
  }),
])
</script>

<template>
  <div class="space-y-5">
    <PageHeader :title="title" description="配置多协议上游渠道、逻辑模型路由、多上游权重编排与无损多模态定价" />

    <Tabs default-value="providers" class="space-y-4">
      <TabsList>
        <TabsTrigger v-if="canReadProviders" value="providers">上游渠道 (Providers)</TabsTrigger>
        <TabsTrigger v-if="canReadRoutes" value="routes">逻辑模型路由 (Routes)</TabsTrigger>
      </TabsList>

      <!-- Tab 1: Providers -->
      <TabsContent v-if="canReadProviders" value="providers" class="space-y-4">
        <div class="flex flex-wrap items-center justify-between gap-3">
          <FilterBar @apply="providerPage = 1; providersRes.refresh()" @reset="providerKeyword = ''; providerPage = 1">
            <Input v-model="providerKeyword" placeholder="搜索渠道名称…" class="w-56" />
          </FilterBar>
          <div class="flex items-center gap-2">
            <Button variant="outline" :disabled="providersRes.pending.value" @click="providersRes.refresh()">
              <RefreshCw class="size-4" :class="{ 'animate-spin': providersRes.pending.value }" />
              刷新
            </Button>
            <Button v-if="canCreateProvider" @click="openCreateProvider">
              <Plus class="size-4" />
              新增渠道
            </Button>
          </div>
        </div>

        <LoadError :message="providersRes.error.value" :retry="providersRes.refresh" />

        <PagedTable
          :data="providersRes.data.value?.items ?? []"
          :columns="providerColumns"
          :row-id="row => row.id"
          :pending="providersRes.pending.value"
          :ready="!!providersRes.data.value && !providersRes.error.value"
          :page="providerPage"
          :page-size="providerPageSize"
          :total="providersRes.data.value?.total ?? 0"
          label="上游渠道列表"
          @page="providerPage = $event"
          @size="providerPageSize = $event; providerPage = 1"
        />
      </TabsContent>

      <!-- Tab 2: Routes -->
      <TabsContent v-if="canReadRoutes" value="routes" class="space-y-4">
        <div class="flex flex-wrap items-center justify-between gap-3">
          <FilterBar @apply="routePage = 1; routesRes.refresh()" @reset="routeKeyword = ''; routeTypeFilter = ''; routePage = 1">
            <Input v-model="routeKeyword" placeholder="搜索模型编码或名称…" class="w-56" />
            <select v-model="routeTypeFilter" aria-label="能力域" class="h-9 rounded-md border border-input bg-background px-3 text-sm">
              <option value="">全部能力域</option>
              <option v-for="rt in gwRouteTypes" :key="rt" :value="rt">{{ gwLabel(rt) }}</option>
            </select>
          </FilterBar>
          <div class="flex items-center gap-2">
            <Button variant="outline" :disabled="routesRes.pending.value" @click="routesRes.refresh()">
              <RefreshCw class="size-4" :class="{ 'animate-spin': routesRes.pending.value }" />
              刷新
            </Button>
            <Button v-if="canCreateRoute" @click="openCreateRoute">
              <Plus class="size-4" />
              新增模型路由
            </Button>
          </div>
        </div>

        <LoadError :message="routesRes.error.value" :retry="routesRes.refresh" />

        <PagedTable
          :data="routesRes.data.value?.items ?? []"
          :columns="routeColumns"
          :row-id="row => row.id"
          :pending="routesRes.pending.value"
          :ready="!!routesRes.data.value && !routesRes.error.value"
          :page="routePage"
          :page-size="routePageSize"
          :total="routesRes.data.value?.total ?? 0"
          label="逻辑模型路由列表"
          @page="routePage = $event"
          @size="routePageSize = $event; routePage = 1"
        />
      </TabsContent>
    </Tabs>

    <Dialog :open="keyPoolOpen" @update:open="value => { if (!keyActionPending) keyPoolOpen = value }">
      <DialogContent class="max-w-2xl" :show-close="!keyActionPending">
        <DialogHeader>
          <DialogTitle>{{ keyPoolProvider?.name }} · 密钥池</DialogTitle>
          <DialogDescription>按优先级使用上游密钥，同一优先级按权重分配。</DialogDescription>
        </DialogHeader>
        <LoadError :message="keyList.error.value" :retry="keyList.refresh" />
        <p v-if="keyActionError" role="alert" class="text-sm text-danger">{{ keyActionError }}</p>
        <p v-if="!keyList.data.value && keyList.pending.value" class="text-sm text-muted-foreground">加载中…</p>
        <p v-else-if="keyList.data.value?.length === 0" class="text-sm text-muted-foreground">暂无密钥</p>
        <ul v-else class="space-y-2">
          <li v-for="key in keyList.data.value" :key="key.id" class="space-y-2 rounded-lg border border-border bg-muted/30 p-3">
            <div class="flex flex-wrap items-center gap-2">
              <span class="font-medium">{{ key.label }}</span>
              <code class="text-xs text-muted-foreground">{{ key.apiKeyMasked }}</code>
              <StatusBadge :label="key.enabled ? '启用' : '停用'" :color-tag="key.enabled ? 'success' : undefined" />
              <StatusBadge v-if="key.modelCooldownCount" :label="`模型冷却 ${key.modelCooldownCount} 项`" color-tag="warning" />
              <StatusBadge v-if="key.coolingDown" :label="`冷却 ${cooldownSeconds(key)} 秒`" color-tag="warning" />
              <span v-if="key.coolingDown && key.lastErrorCode != null" class="text-xs text-muted-foreground">
                HTTP {{ key.lastErrorCode }}
              </span>
            </div>
            <div class="text-xs text-muted-foreground">优先级 {{ key.priority }} · 权重 {{ key.weight }}</div>
            <p v-if="key.remark" class="text-xs text-muted-foreground">{{ key.remark }}</p>
            <p v-if="keyDiagnostics[key.id]" role="status" class="text-xs">
              {{ keyDiagnostics[key.id]?.ok ? '连接成功' : '连接失败' }}
              · {{ keyDiagnostics[key.id]?.latencyMs ?? '—' }} ms
              <span v-if="keyDiagnostics[key.id]?.httpStatus"> · HTTP {{ keyDiagnostics[key.id]?.httpStatus }}</span>
            </p>
            <div class="flex flex-wrap gap-2">
              <Button v-if="canTestProvider" size="sm" variant="outline" :disabled="keyActionPending" @click="probeProviderKey(key)">测试</Button>
              <Button v-if="canUpdateProvider && (key.coolingDown || key.modelCooldownCount)" size="sm" variant="outline" :disabled="keyActionPending" @click="resetKeyCooldown(key)">重置冷却</Button>
              <Button v-if="canUpdateProvider" size="sm" variant="outline" :disabled="keyActionPending" @click="openKeyEditor(key)">编辑</Button>
              <Button v-if="canUpdateProvider" size="sm" variant="outline" class="text-danger" :disabled="keyActionPending" @click="removeProviderKey(key)">删除</Button>
            </div>
          </li>
        </ul>
        <form v-if="keyEditorOpen" class="space-y-3 rounded-lg border border-border p-3" @submit.prevent="saveProviderKey">
          <fieldset :disabled="keyActionPending" class="grid grid-cols-2 gap-3">
            <legend class="mb-2 text-sm font-medium">{{ editingKey ? '编辑密钥' : '新增密钥' }}</legend>
            <label class="grid gap-1 text-xs">标签 <Input v-model="keyForm.label" required maxlength="128" /></label>
            <label class="grid gap-1 text-xs">API Key
              <Input v-model="keyForm.apiKey" type="password" autocomplete="new-password" maxlength="8192" :required="!editingKey" :placeholder="editingKey ? '留空保留现有凭据' : undefined" />
            </label>
            <label class="grid gap-1 text-xs">优先级 <Input v-model="keyForm.priority" type="number" min="0" max="2147483647" required /></label>
            <label class="grid gap-1 text-xs">权重 <Input v-model="keyForm.weight" type="number" min="1" max="2147483647" required /></label>
            <label class="col-span-2 grid gap-1 text-xs">备注 <Input v-model="keyForm.remark" maxlength="256" /></label>
            <label class="flex items-center gap-2 text-xs"><Switch v-model="keyForm.enabled" :disabled="keyActionPending" label="启用密钥" />启用</label>
          </fieldset>
          <div class="flex justify-end gap-2">
            <Button type="button" variant="outline" :disabled="keyActionPending" @click="() => { keyEditorOpen = false; keyForm.apiKey = '' }">取消</Button>
            <Button type="submit" :disabled="keyActionPending">保存</Button>
          </div>
        </form>
        <DialogFooter v-else-if="canUpdateProvider">
          <Button :disabled="keyActionPending" @click="openKeyEditor()">新增密钥</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>

    <!-- Provider FormDrawer -->
    <FormDrawer
      v-model:open="providerDrawerOpen"
      :title="editingProvider ? '编辑上游渠道' : '新增上游渠道'"
      description="API Key 仅写不回显；编辑时留空将保留现有密文。"
      :on-submit="submitProvider"
    >
      <div class="space-y-3">
        <div>
          <label class="mb-1 block text-xs font-medium text-muted-foreground">渠道名称</label>
          <Input v-model="providerForm.name" placeholder="例如：OpenAI 官方 / Anthropic 专线" />
        </div>
        <div class="grid grid-cols-3 gap-3">
          <div>
            <label class="mb-1 block text-xs font-medium text-muted-foreground">上游协议</label>
            <select v-model="providerForm.protocol" class="h-9 w-full rounded-md border border-input bg-background px-3 text-sm">
              <option v-for="p in gwProtocols" :key="p" :value="p">{{ gwLabel(p) }}</option>
            </select>
          </div>
          <div>
            <label class="mb-1 block text-xs font-medium text-muted-foreground">平台类型</label>
            <select v-model="providerForm.vendor" class="h-9 w-full rounded-md border border-input bg-background px-3 text-sm">
              <option value="STANDARD">标准兼容</option>
              <option value="OPENROUTER">OpenRouter</option>
            </select>
          </div>
          <div>
            <label class="mb-1 block text-xs font-medium text-muted-foreground">超时时间（ms）</label>
            <Input v-model="providerForm.timeoutMs" type="number" min="1000" />
          </div>
        </div>
        <div>
          <label class="mb-1 block text-xs font-medium text-muted-foreground">Base URL</label>
          <Input v-model="providerForm.baseUrl" placeholder="https://api.openai.com" />
        </div>
        <div>
          <label class="mb-1 block text-xs font-medium text-muted-foreground">
            API Key {{ editingProvider ? '（留空保留原凭据）' : '' }}
          </label>
          <Input v-model="providerForm.apiKey" type="password" autocomplete="new-password" placeholder="sk-..." />
        </div>

        <div class="flex flex-wrap gap-6 pt-1">
          <label class="flex items-center gap-2 text-sm">
            <Switch v-model="providerForm.injectStreamUsage" label="流式 Usage 注入" />
            <span>流式 Usage 注入</span>
          </label>
          <label class="flex items-center gap-2 text-sm">
            <Switch v-model="providerForm.chargeOnSafetyBlock" label="风控拦截计费" />
            <span>风控拦截计费</span>
          </label>
          <label class="flex items-center gap-2 text-sm">
            <Switch v-model="providerForm.enabled" label="启用渠道" />
            <span>启用渠道</span>
          </label>
          <label class="flex items-center gap-2 text-sm">
            <Switch v-model="providerForm.supportsResponsesApi" label="支持 Responses API" />
            <span>支持 Responses API</span>
          </label>
        </div>

        <div class="space-y-2 pt-2">
          <div class="flex items-center justify-between">
            <label class="text-xs font-medium text-muted-foreground">默认自定义请求头</label>
            <Button type="button" size="sm" variant="outline" @click="providerForm.headers.push({ key: '', value: '' })">
              <Plus class="size-3.5" /> 添加 Header
            </Button>
          </div>
          <p class="text-xs text-muted-foreground">
            聊天请求可将整个值设为 <code>{session.id}</code>（无会话 ID 时省略）或
            <code>{session.id!}</code>（缺失时返回 400）。例如：X-Upstream-Session-Id → {session.id!}。
          </p>
          <div v-for="(hRow, idx) in providerForm.headers" :key="idx" class="flex items-center gap-2">
            <Input v-model="hRow.key" placeholder="Header 名称" class="flex-1" />
            <Input v-model="hRow.value" placeholder="Header 值" class="flex-1" />
            <Button type="button" size="sm" variant="outline" @click="providerForm.headers.splice(idx, 1)">
              <Trash2 class="size-3.5" />
            </Button>
          </div>
        </div>
      </div>
    </FormDrawer>

    <!-- Provider Test Result Dialog -->
    <Dialog v-model:open="testResultDialogOpen">
      <DialogContent>
        <DialogHeader>
          <DialogTitle>渠道连通性测试：{{ testResult?.name }}</DialogTitle>
          <DialogDescription>实时探测上游基础端点可达性与鉴权状态（诊断文本已脱敏）</DialogDescription>
        </DialogHeader>
        <div v-if="testResult" class="space-y-3 py-2 text-sm">
          <div class="flex items-center justify-between rounded-lg border border-border p-3">
            <span>探测结果</span>
            <StatusBadge :label="testResult.result.ok ? '连通正常' : '探测失败'" :color-tag="testResult.result.ok ? 'success' : 'danger'" />
          </div>
          <div class="grid grid-cols-2 gap-3 text-xs">
            <div class="rounded-lg border border-border p-3">
              <p class="text-muted-foreground">HTTP 状态码</p>
              <p class="mt-1 font-mono text-base font-semibold">{{ testResult.result.httpStatus ?? '—' }}</p>
            </div>
            <div class="rounded-lg border border-border p-3">
              <p class="text-muted-foreground">实测延迟</p>
              <p class="mt-1 font-mono text-base font-semibold">{{ testResult.result.latencyMs }} ms</p>
            </div>
          </div>
          <div v-if="testResult.result.message" class="rounded-lg bg-muted p-3 font-mono text-xs break-all">
            {{ testResult.result.message }}
          </div>
        </div>
        <DialogFooter>
          <Button @click="testResultDialogOpen = false">关闭</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>

    <!-- Discover Models Dialog -->
    <Dialog v-model:open="discoverDialogOpen">
      <DialogContent class="max-w-3xl">
        <DialogHeader>
          <DialogTitle>模型自动探测：{{ discoverProvider?.name }}</DialogTitle>
          <DialogDescription>实时拉取上游可用模型列表并推断能力域，支持一键预填创建或绑定逻辑路由</DialogDescription>
        </DialogHeader>
        <div class="space-y-3 py-1">
          <div class="flex flex-wrap items-center gap-2">
            <select
              v-model="discoverKeyId"
              aria-label="选择探测密钥"
              class="h-9 min-w-44 rounded-md border border-input bg-background px-3 text-sm"
            >
              <option value="">自动（最高优先级可用密钥）</option>
              <option
                v-for="k in discoverKeys"
                :key="k.id"
                :value="k.id"
              >
                {{ k.label }} (P{{ k.priority }}{{ k.enabled ? '' : ' · 停用' }}{{ k.coolingDown ? ' · 冷却' : '' }})
              </option>
            </select>
            <Input v-model="discoverKeyword" placeholder="搜索模型 ID 或名称…" class="min-w-44 flex-1" />
            <select
              v-model="discoverRouteTypeFilter"
              aria-label="能力域筛选"
              class="h-9 rounded-md border border-input bg-background px-3 text-sm"
            >
              <option value="">全部能力域</option>
              <option v-for="rt in gwRouteTypes" :key="rt" :value="rt">{{ gwLabel(rt) }}</option>
            </select>
            <Button size="sm" :disabled="discoverPending" @click="runDiscoverModels">
              <RefreshCw class="size-3.5" :class="{ 'animate-spin': discoverPending }" />
              {{ discoverPending ? '探测中…' : '重新探测' }}
            </Button>
          </div>

          <div class="flex flex-wrap items-center justify-between gap-2 text-xs text-muted-foreground">
            <span>共发现 {{ discoveredModels.length }} 个模型（当前筛选 {{ filteredDiscoveredModels.length }} 个）</span>
            <span v-if="discoverLatencyMs != null" class="tabular-nums">探测耗时 {{ discoverLatencyMs }} ms</span>
          </div>

          <p v-if="discoverError" role="alert" class="rounded-lg border border-danger/40 bg-danger/10 p-3 text-xs text-danger">
            {{ discoverError }}
          </p>
          <p v-else-if="discoverPending" class="py-8 text-center text-sm text-muted-foreground">正在探测上游模型列表…</p>
          <p v-else-if="filteredDiscoveredModels.length === 0" class="py-8 text-center text-sm text-muted-foreground">
            未找到匹配的上游模型
          </p>
          <ul v-else class="max-h-96 space-y-2 overflow-y-auto pr-1">
            <li
              v-for="m in filteredDiscoveredModels"
              :key="m.upstreamModel"
              class="flex flex-col gap-2 rounded-xl border border-border bg-muted/30 p-3 sm:flex-row sm:items-center sm:justify-between"
            >
              <div class="min-w-0 space-y-1">
                <div class="flex flex-wrap items-center gap-2">
                  <code class="truncate font-mono text-xs font-semibold">{{ m.upstreamModel }}</code>
                  <StatusBadge :label="gwLabel(m.routeType ?? 'CHAT')" />
                  <StatusBadge
                    :label="mappedModelsForProvider.has(m.upstreamModel) ? '已映射' : '未映射'"
                    :color-tag="mappedModelsForProvider.has(m.upstreamModel) ? 'success' : undefined"
                  />
                </div>
                <div class="flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
                  <span v-if="m.displayName">{{ m.displayName }}</span>
                  <span v-if="m.contextWindow" class="tabular-nums">上下文 {{ m.contextWindow.toLocaleString() }}</span>
                  <span v-if="m.maxOutputTokens" class="tabular-nums">输出上限 {{ m.maxOutputTokens.toLocaleString() }}</span>
                </div>
              </div>
              <div class="flex flex-wrap items-center gap-1.5 shrink-0">
                <Button
                  v-if="canCreateRoute"
                  size="sm"
                  variant="outline"
                  @click="createRouteFromDiscoveredModel(m)"
                >
                  新建逻辑路由
                </Button>
                <template v-if="canUpdateRoute && compatibleRoutesForModel(m).length > 0">
                  <select
                    v-model="addToRouteTargetSelection[m.upstreamModel]"
                    aria-label="选择已有路由"
                    class="h-8 max-w-36 rounded-md border border-input bg-background px-2 text-xs"
                  >
                    <option value="">选择已有路由…</option>
                    <option v-for="r in compatibleRoutesForModel(m)" :key="r.id" :value="r.id">
                      {{ r.modelCode }}
                    </option>
                  </select>
                  <Button
                    size="sm"
                    variant="outline"
                    :disabled="!addToRouteTargetSelection[m.upstreamModel]"
                    @click="appendDiscoveredModelToRoute(m)"
                  >
                    添加到路由
                  </Button>
                </template>
              </div>
            </li>
          </ul>
        </div>
        <DialogFooter>
          <Button variant="outline" @click="discoverDialogOpen = false">关闭</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>

    <!-- Route FormDrawer -->
    <FormDrawer
      v-model:open="routeDrawerOpen"
      :title="editingRoute ? '编辑逻辑模型路由' : '新增逻辑模型路由'"
      description="配置能力域、无损多模态定价与多上游权重编排"
      :on-submit="submitRoute"
      @error="error => { routeFormError = error instanceof Error ? error.message : '保存路由失败' }"
    >
      <div v-if="routeFormError" class="rounded-lg border border-danger/40 bg-danger/10 p-3 text-xs text-danger">
        {{ routeFormError }}
      </div>

      <div class="space-y-4">
        <div class="grid grid-cols-2 gap-3">
          <div>
            <label class="mb-1 block text-xs font-medium text-muted-foreground">全局唯一模型编码</label>
            <Input v-model="routeForm.modelCode" placeholder="例如 gpt-4o" />
          </div>
          <div>
            <label class="mb-1 block text-xs font-medium text-muted-foreground">显示名称</label>
            <Input v-model="routeForm.displayName" placeholder="例如 GPT-4o 多模态旗舰" />
          </div>
        </div>

        <div class="grid grid-cols-3 gap-3">
          <div>
            <label class="mb-1 block text-xs font-medium text-muted-foreground">能力域</label>
            <select v-model="routeForm.routeType" class="h-9 w-full rounded-md border border-input bg-background px-3 text-sm">
              <option v-for="rt in gwRouteTypes" :key="rt" :value="rt">{{ gwLabel(rt) }}</option>
            </select>
          </div>
          <div>
            <label class="mb-1 block text-xs font-medium text-muted-foreground">计费模式</label>
            <select v-model="routeForm.pricingMode" class="h-9 w-full rounded-md border border-input bg-background px-3 text-sm">
              <option v-for="pm in pricingModesForRouteType" :key="pm" :value="pm">{{ gwLabel(pm) }}</option>
            </select>
          </div>
          <div>
            <label class="mb-1 block text-xs font-medium text-muted-foreground">默认 maxTokens</label>
            <Input v-model="routeForm.defaultMaxTokens" :disabled="routeForm.routeType !== 'CHAT'" type="number" min="1" placeholder="仅 CHAT" />
          </div>
        </div>

        <label class="flex items-center gap-2 text-sm">
          <Switch v-model="routeForm.enabled" label="启用逻辑模型路由" />
          <span>启用该逻辑模型路由</span>
        </label>

        <div class="grid grid-cols-2 gap-3 rounded-xl border border-border bg-muted/30 p-3.5">
          <label class="grid gap-1 text-xs text-muted-foreground">路由策略
            <select v-model="routeForm.routingStrategy" class="h-10 rounded-md border border-input bg-background px-3 text-sm" @change="changeRoutingStrategy">
              <option v-for="strategy in routingStrategies" :key="strategy" :value="strategy">{{ gwLabel(strategy) }}</option>
            </select>
          </label>
          <label class="grid gap-1 text-xs" :class="routeForm.routingStrategy === 'CACHE_AFFINITY' ? 'text-primary' : 'text-muted-foreground'">
            黏性有效期（秒，0 为停用）
            <Input v-model="routeForm.stickyTtlSec" :disabled="routeForm.routingStrategy !== 'CACHE_AFFINITY'" type="number" min="0" max="3600" required />
          </label>
        </div>

        <fieldset class="grid grid-cols-2 gap-3 rounded-xl border border-border bg-muted/30 p-3.5">
          <legend class="px-1 text-sm font-medium">模型广场</legend>
          <label class="col-span-2 grid gap-1 text-xs text-muted-foreground">简介
            <textarea v-model="routeForm.description" maxlength="512" rows="3" class="rounded-md border border-input bg-card px-3 py-2 text-sm" />
          </label>
          <label class="grid gap-1 text-xs text-muted-foreground">上下文窗口（Token）
            <Input v-model="routeForm.contextWindow" type="number" min="1" max="2147483647" />
          </label>
          <label class="grid gap-1 text-xs text-muted-foreground">最大输出 Token
            <Input v-model="routeForm.maxOutputTokens" type="number" min="1" max="2147483647" />
          </label>
          <div class="col-span-2 flex flex-wrap gap-3">
            <label v-for="(label, capability) in modelCapabilities" :key="capability" class="flex items-center gap-1.5 text-xs">
              <input v-model="routeForm.capabilities[capability]" type="checkbox" class="accent-primary" />{{ label }}
            </label>
          </div>
          <label class="col-span-2 flex items-center gap-2 text-sm">
            <Switch v-model="routeForm.catalogVisible" label="在模型广场可见" />在模型广场可见
          </label>
        </fieldset>

        <!-- Dynamic Pricing Section -->
        <div class="rounded-xl border border-border bg-muted/30 p-3.5 space-y-3">
          <p class="text-xs font-semibold uppercase tracking-wide text-muted-foreground">
            {{ routeForm.pricingMode === 'TOKEN' ? '五维 Token 单价（USD / 1M tokens）' : '媒体基础单价与规格倍率' }}
          </p>

          <div v-if="routeForm.pricingMode === 'TOKEN'" class="grid grid-cols-2 gap-3">
            <div>
              <label class="mb-1 block text-xs text-muted-foreground">输入单价 (Input)</label>
              <Input v-model="routeForm.inputUsd" placeholder="0.15" />
            </div>
            <div>
              <label class="mb-1 block text-xs text-muted-foreground">输出单价 (Output)</label>
              <Input v-model="routeForm.outputUsd" placeholder="0.60" />
            </div>
            <div>
              <label class="mb-1 block text-xs text-muted-foreground">缓存命中单价 (Cache Read)</label>
              <Input v-model="routeForm.cacheReadUsd" placeholder="0" />
            </div>
            <div>
              <label class="mb-1 block text-xs text-muted-foreground">缓存写入单价 (Cache Write)</label>
              <Input v-model="routeForm.cacheWriteUsd" placeholder="0" />
            </div>
            <div class="col-span-2">
              <label class="mb-1 block text-xs text-muted-foreground">推理思考单价 (Reasoning，留空同输出单价)</label>
              <Input v-model="routeForm.reasoningUsd" placeholder="留空表示同输出单价" />
            </div>
          </div>

          <div v-if="routeForm.pricingMode === 'TOKEN'" class="space-y-3 border-t border-border pt-3">
            <label class="flex items-center gap-2 text-sm">
              <Switch v-model="routeForm.tierEnabled" label="长上下文阶梯计价" />长上下文阶梯计价
            </label>
            <div v-if="routeForm.tierEnabled" class="grid grid-cols-2 gap-3">
              <label class="col-span-2 grid gap-1 text-xs text-muted-foreground">输入及缓存合计超过此阈值时，使用二档单价（Token）
                <Input v-model="routeForm.tierThreshold" type="number" min="1" max="2147483647" required />
              </label>
              <label v-for="(label, price) in tierPriceFields" :key="price" class="grid gap-1 text-xs text-muted-foreground">
                {{ label }} · USD / 1M
                <Input v-model="routeForm.tierPrices[price]" inputmode="decimal" :required="price !== 'reasoningPriceNanoUsd'" />
              </label>
            </div>
          </div>

          <div v-if="routeForm.pricingMode !== 'TOKEN'" class="space-y-3">
            <div>
              <label class="mb-1 block text-xs text-muted-foreground">基础单价（{{ pricingUnitLabel(routeForm.pricingMode) }}）</label>
              <Input v-model="routeForm.unitPriceUsd" placeholder="0.04" />
            </div>
            <div class="space-y-2">
              <div class="flex items-center justify-between">
                <span class="text-xs text-muted-foreground">规格倍率表（如 1024x1024:hd / 1080p:audio）</span>
                <Button type="button" size="sm" variant="outline" @click="routeForm.specMultipliers.push({ specCode: '', multiplier: '1' })">
                  <Plus class="size-3.5" /> 添加规格
                </Button>
              </div>
              <div v-for="(sp, idx) in routeForm.specMultipliers" :key="idx" class="flex items-center gap-2">
                <Input v-model="sp.specCode" placeholder="specCode (如 1024x1024:hd)" class="flex-1" />
                <Input v-model="sp.multiplier" placeholder="倍率 (如 1.5)" class="w-28" />
                <Button type="button" size="sm" variant="outline" @click="routeForm.specMultipliers.splice(idx, 1)">
                  <Trash2 class="size-3.5" />
                </Button>
              </div>
            </div>
          </div>
        </div>

        <!-- Upstream Targets Orchestration -->
        <div class="space-y-3">
          <div class="flex items-center justify-between">
            <p class="text-xs font-semibold uppercase tracking-wide text-muted-foreground">
              上游目标编排（{{ routeForm.routeType === 'CHAT' ? '可混用三协议' : '仅允许 OPENAI / GEMINI' }}）
            </p>
            <Button type="button" size="sm" variant="outline" @click="routeForm.targets.push(emptyTarget())">
              <Plus class="size-3.5" /> 添加目标
            </Button>
          </div>

          <div
            v-for="(target, idx) in routeForm.targets"
            :key="idx"
            class="space-y-2.5 rounded-xl border border-border bg-background/60 p-3"
          >
            <div class="flex items-center justify-between gap-2">
              <span class="text-xs font-medium">目标 #{{ idx + 1 }}</span>
              <div class="flex items-center gap-3">
                <label class="flex items-center gap-1.5 text-xs">
                  <Switch v-model="target.enabled" label="启用目标" /> 启用
                </label>
                <Button
                  v-if="routeForm.targets.length > 1"
                  type="button"
                  size="sm"
                  variant="outline"
                  @click="routeForm.targets.splice(idx, 1)"
                >
                  <Trash2 class="size-3.5" />
                </Button>
              </div>
            </div>

            <div class="grid grid-cols-2 gap-2.5">
              <div>
                <label class="mb-1 block text-[11px] text-muted-foreground">上游渠道</label>
                <select v-model="target.providerId" class="h-9 w-full rounded-md border border-input bg-background px-2 text-xs">
                  <option
                    v-for="p in allProviders"
                    :key="p.id"
                    :value="p.id"
                    :disabled="!isProviderAllowedForRoute(p.protocol)"
                  >
                    {{ p.name }} ({{ gwLabel(p.protocol) }}){{ !isProviderAllowedForRoute(p.protocol) ? ' [不支持]' : '' }}
                  </option>
                </select>
              </div>
              <div>
                <label class="mb-1 block text-[11px] text-muted-foreground">上游模型名</label>
                <Input v-model="target.upstreamModel" placeholder="如 gpt-4o-2024-11-20" />
              </div>
            </div>

            <div class="grid grid-cols-2 gap-2.5">
              <div>
                <label class="mb-1 block text-[11px] text-muted-foreground">优先级 (越小越优先)</label>
                <Input v-model="target.priority" type="number" min="0" />
              </div>
              <div>
                <label class="mb-1 block text-[11px] text-muted-foreground">权重 (Weight)</label>
                <Input v-model="target.weight" type="number" min="1" />
              </div>
            </div>

            <div class="flex flex-wrap gap-4">
              <button
                type="button"
                class="text-xs text-primary hover:underline"
                @click="target.showOverride = !target.showOverride"
              >
                {{ target.showOverride ? '收起上游采购价覆写' : '+ 配置上游采购价覆写（可选）' }}
              </button>
              <button
                type="button"
                class="text-xs text-primary hover:underline"
                @click="target.showUpstreamParams = !target.showUpstreamParams"
              >
                {{
                  target.showUpstreamParams
                    ? (isOpenRouterProvider(target.providerId) ? '收起 OpenRouter 路由参数' : '收起平台参数清洗策略')
                    : (isOpenRouterProvider(target.providerId) ? '+ 配置 OpenRouter 上游路由参数（可选）' : '+ 配置非支持平台丢弃参数（可选）')
                }}
              </button>
            </div>

            <div v-if="target.showUpstreamParams" class="space-y-2.5 rounded-lg bg-muted/50 p-2.5">
              <template v-if="isOpenRouterProvider(target.providerId)">
                <div class="grid grid-cols-2 gap-2">
                  <div>
                    <label class="mb-1 block text-[11px] text-muted-foreground">客户端传参冲突策略</label>
                    <select v-model="target.orMergePolicy" class="h-9 w-full rounded-md border border-input bg-background px-2 text-xs">
                      <option value="OVERRIDE">网关配置覆盖客户端 (OVERRIDE)</option>
                      <option value="DEFAULT_IF_ABSENT">仅作默认值 (DEFAULT_IF_ABSENT)</option>
                    </select>
                  </div>
                  <div>
                    <label class="mb-1 block text-[11px] text-muted-foreground">排序偏好 (sort)</label>
                    <select v-model="target.orSort" class="h-9 w-full rounded-md border border-input bg-background px-2 text-xs">
                      <option value="">默认</option>
                      <option value="price">价格最低 (price)</option>
                      <option value="throughput">吞吐最高 (throughput)</option>
                      <option value="latency">延迟最低 (latency)</option>
                    </select>
                  </div>
                </div>
                <div class="grid grid-cols-3 gap-2">
                  <div>
                    <label class="mb-1 block text-[11px] text-muted-foreground">优先渠道 order（逗号分隔）</label>
                    <Input v-model="target.orOrder" placeholder="Anthropic, Google" />
                  </div>
                  <div>
                    <label class="mb-1 block text-[11px] text-muted-foreground">仅允许 only（逗号分隔）</label>
                    <Input v-model="target.orOnly" placeholder="Anthropic" />
                  </div>
                  <div>
                    <label class="mb-1 block text-[11px] text-muted-foreground">排除 ignore（逗号分隔）</label>
                    <Input v-model="target.orIgnore" placeholder="Azure" />
                  </div>
                </div>
                <div class="grid grid-cols-4 gap-2">
                  <div>
                    <label class="mb-1 block text-[11px] text-muted-foreground">允许回退 (allow_fallbacks)</label>
                    <select v-model="target.orAllowFallbacks" class="h-9 w-full rounded-md border border-input bg-background px-2 text-xs">
                      <option value="default">默认</option>
                      <option value="true">允许 (true)</option>
                      <option value="false">禁止 (false)</option>
                    </select>
                  </div>
                  <div>
                    <label class="mb-1 block text-[11px] text-muted-foreground">参数匹配 (require_parameters)</label>
                    <select v-model="target.orRequireParameters" class="h-9 w-full rounded-md border border-input bg-background px-2 text-xs">
                      <option value="default">默认</option>
                      <option value="true">严格 (true)</option>
                      <option value="false">宽松 (false)</option>
                    </select>
                  </div>
                  <div>
                    <label class="mb-1 block text-[11px] text-muted-foreground">数据留存 (data_collection)</label>
                    <select v-model="target.orDataCollection" class="h-9 w-full rounded-md border border-input bg-background px-2 text-xs">
                      <option value="">默认</option>
                      <option value="allow">允许 (allow)</option>
                      <option value="deny">禁止 (deny)</option>
                    </select>
                  </div>
                  <div>
                    <label class="mb-1 block text-[11px] text-muted-foreground">零数据保留 (zdr)</label>
                    <select v-model="target.orZdr" class="h-9 w-full rounded-md border border-input bg-background px-2 text-xs">
                      <option value="default">默认</option>
                      <option value="true">强制 (true)</option>
                      <option value="false">关闭 (false)</option>
                    </select>
                  </div>
                </div>
                <div>
                  <label class="mb-1 block text-[11px] text-muted-foreground">Transforms（逗号分隔，如 middle-out）</label>
                  <Input v-model="target.orTransforms" placeholder="middle-out" />
                </div>
                <div>
                  <label class="mb-1 block text-[11px] text-muted-foreground">扩展 provider JSON（可选，如 quantizations / max_price）</label>
                  <textarea
                    v-model="target.orExtraJson"
                    rows="2"
                    class="w-full rounded-md border border-input bg-background p-2 font-mono text-xs"
                    placeholder='{"quantizations":["fp8"],"max_price":{"prompt":3}}'
                  />
                </div>
              </template>
              <template v-else>
                <p class="text-[11px] text-muted-foreground">
                  当前渠道为标准兼容平台，默认自动丢弃客户端传入的 OpenRouter 专属字段（provider、transforms、models、route）。如需自定义丢弃字段，请在下方填写（逗号分隔）。
                </p>
                <Input v-model="target.dropClientParams" placeholder="留空使用默认：provider, transforms, models, route" />
              </template>
            </div>

            <div v-if="target.showOverride" class="grid grid-cols-2 gap-2 rounded-lg bg-muted/50 p-2.5">
              <template v-if="routeForm.pricingMode === 'TOKEN'">
                <Input v-model="target.overrideInputUsd" placeholder="采购 Input USD/1M" />
                <Input v-model="target.overrideOutputUsd" placeholder="采购 Output USD/1M" />
                <Input v-model="target.overrideCacheReadUsd" placeholder="采购 Cache Read" />
                <Input v-model="target.overrideCacheWriteUsd" placeholder="采购 Cache Write" />
                <Input v-model="target.overrideReasoningUsd" placeholder="采购 Reasoning" class="col-span-2" />
                <label class="col-span-2 flex items-center gap-2 text-sm">
                  <Switch v-model="target.overrideTier.tierEnabled" label="覆盖二档采购价" />覆盖二档采购价
                </label>
                <template v-if="target.overrideTier.tierEnabled">
                  <label class="col-span-2 grid gap-1 text-xs text-muted-foreground">二档采购价阈值（Token）
                    <Input v-model="target.overrideTier.tierThreshold" type="number" min="1" max="2147483647" required />
                  </label>
                  <label v-for="(label, price) in tierPriceFields" :key="price" class="grid gap-1 text-xs text-muted-foreground">
                    {{ label }} · USD / 1M
                    <Input v-model="target.overrideTier.tierPrices[price]" inputmode="decimal" :required="price !== 'reasoningPriceNanoUsd'" />
                  </label>
                </template>
              </template>
              <template v-else>
                <Input v-model="target.overrideUnitPriceUsd" :placeholder="`采购基础单价 (${pricingUnitLabel(routeForm.pricingMode)})`" class="col-span-2" />
              </template>
            </div>
          </div>
        </div>
      </div>
    </FormDrawer>
  </div>
</template>
