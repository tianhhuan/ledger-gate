<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRouter } from 'vue-router'
import { Activity, Code2, Copy, Play, RefreshCw, Search, Sparkles } from '@lucide/vue'
import { toast } from 'vue-sonner'
import { gwApi } from '@/api/gw'
import type { Schema } from '@/api/types'
import { useAdminData } from '@/composables/useAdminData'
import { usePermission } from '@/composables/usePermission'
import { useGwPlaygroundStore } from '@/stores/gwPlayground'
import { usePermissionStore } from '@/stores/permission'
import { formatNanoUsd, pricingUnitLabel } from '@/utils/gwPricing'
import { Badge } from '@/components/ui/badge'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from '@/components/ui/dialog'
import Input from '@/components/ui/input/Input.vue'
import SegmentedControl from '@/components/ui/segmented-control/SegmentedControl.vue'
import LoadError from '@/components/shared/LoadError.vue'
import PageHeader from '@/components/shared/PageHeader.vue'
import StatusBadge from '@/components/shared/StatusBadge.vue'
import {
  formatMs,
  gwBadge,
  gwCatalogCapabilities,
  gwLabel,
  gwPermissions,
} from './shared'

defineProps<{ title: string }>()

const router = useRouter()
const permissionStore = usePermissionStore()
const playground = useGwPlaygroundStore()
const { can } = usePermission()

const canReadCatalog = computed(() => can(gwPermissions.catalogRead))

type CapabilityKey = (typeof gwCatalogCapabilities)[number]['key']

const routeTypeFilter = ref<'' | Schema<'GwRouteType'>>('')
const keywordInput = ref('')
const appliedKeyword = ref('')
const capabilityFilter = ref<'' | CapabilityKey>('')

const routeTypeTabs = [
  { value: '', label: '全部模型' },
  { value: 'CHAT', label: '对话 Chat' },
  { value: 'EMBEDDING', label: '向量 Embedding' },
  { value: 'IMAGE', label: '图像 Image' },
  { value: 'VIDEO', label: '视频 Video' },
  { value: 'AUDIO_STT', label: '语音转写' },
  { value: 'AUDIO_TTS', label: '语音合成' },
] as const

const catalogQuery = computed(() => ({
  routeType: routeTypeFilter.value || undefined,
  keyword: appliedKeyword.value.trim() || undefined,
  capability: capabilityFilter.value || undefined,
}))

const catalogRes = useAdminData(
  catalogQuery,
  signal => gwApi.listCatalogModels(catalogQuery.value, signal),
  () => canReadCatalog.value,
)

function refreshAll() {
  catalogRes.refresh()
}

function applySearch() {
  appliedKeyword.value = keywordInput.value
}

function resetFilters() {
  routeTypeFilter.value = ''
  keywordInput.value = ''
  appliedKeyword.value = ''
  capabilityFilter.value = ''
}

function toggleCapability(key: CapabilityKey) {
  capabilityFilter.value = capabilityFilter.value === key ? '' : key
}

function enabledCapabilities(caps: Schema<'GwModelCapabilities'> | null | undefined) {
  if (!caps) return []
  return gwCatalogCapabilities.filter(item => caps[item.key] === true)
}

function formatWindow(tokens: number | null | undefined): string {
  if (!tokens) return '—'
  if (tokens >= 1000) return `${Math.round(tokens / 1000)}K`
  return String(tokens)
}

async function copyText(text: string, label: string) {
  try {
    await navigator.clipboard.writeText(text)
    toast.success(`已复制${label}`)
  } catch {
    toast.error('剪贴板写入失败，请手动复制')
  }
}

function openPlayground(model: Schema<'GwCatalogModel'>) {
  const target = permissionStore.pages.find(p => p.componentKey === 'gw/logs-playground')?.path ?? '/gw/logs-playground'
  void router.push({
    path: target,
    query: { model: model.modelCode, routeType: model.routeType },
  })
}

// ==================== Snippet Drawer ====================
const snippetOpen = ref(false)
const snippetModel = ref<Schema<'GwCatalogModel'> | null>(null)
const selectedKeyId = ref('')
const activeSnippetTab = ref('openai-python')

interface SnippetItem {
  id: string
  label: string
  code: string
}

const originUrl = computed(() => (typeof window !== 'undefined' ? window.location.origin : 'https://gateway.example.com'))

const keyPlaceholder = computed(() => {
  if (!selectedKeyId.value) return 'sk-hub-YOUR_VIRTUAL_KEY'
  const found = playground.sessionKeys.find(k => k.id === selectedKeyId.value)
  return found ? `sk-hub-<请使用已暂存密钥 ${found.keyPrefix}>` : 'sk-hub-YOUR_VIRTUAL_KEY'
})

const snippets = computed<SnippetItem[]>(() => {
  const model = snippetModel.value
  if (!model) return []
  const base = originUrl.value
  const key = keyPlaceholder.value
  const code = model.modelCode

  if (model.routeType === 'CHAT') {
    const list: SnippetItem[] = [
      {
        id: 'openai-python',
        label: 'OpenAI Python',
        code: `from openai import OpenAI

client = OpenAI(
    base_url="${base}/v1",
    api_key="${key}",
)

resp = client.chat.completions.create(
    model="${code}",
    messages=[{"role": "user", "content": "Hello!"}],
    stream=True,
)
for chunk in resp:
    if chunk.choices and chunk.choices[0].delta.content:
        print(chunk.choices[0].delta.content, end="", flush=True)`,
      },
      {
        id: 'openai-js',
        label: 'OpenAI JS/TS',
        code: `import OpenAI from 'openai'

const client = new OpenAI({
  baseURL: '${base}/v1',
  apiKey: '${key}',
})

const stream = await client.chat.completions.create({
  model: '${code}',
  messages: [{ role: 'user', content: 'Hello!' }],
  stream: true,
})
for await (const chunk of stream) {
  process.stdout.write(chunk.choices[0]?.delta?.content ?? '')
}`,
      },
      {
        id: 'responses-curl',
        label: 'Responses API',
        code: `curl -X POST "${base}/v1/responses" \\
  -H "Authorization: Bearer ${key}" \\
  -H "Content-Type: application/json" \\
  -d '{
    "model": "${code}",
    "input": "请用三句话介绍 AI 网关的跨协议路由。",
    "stream": true
  }'`,
      },
      {
        id: 'anthropic-python',
        label: 'Anthropic SDK',
        code: `import anthropic

client = anthropic.Anthropic(
    base_url="${base}",
    api_key="${key}",
)

msg = client.messages.create(
    model="${code}",
    max_tokens=1024,
    messages=[{"role": "user", "content": "Hello!"}],
)
print(msg.content)`,
      },
      {
        id: 'gemini-curl',
        label: 'Gemini API',
        code: `curl -X POST "${base}/v1beta/models/${code}:generateContent" \\
  -H "x-goog-api-key: ${key}" \\
  -H "Content-Type: application/json" \\
  -d '{
    "contents": [{"role": "user", "parts": [{"text": "Hello!"}]}]
  }'`,
      },
    ]
    return list
  }

  if (model.routeType === 'EMBEDDING') {
    return [
      {
        id: 'openai-embed',
        label: 'OpenAI Embeddings',
        code: `curl -X POST "${base}/v1/embeddings" \\
  -H "Authorization: Bearer ${key}" \\
  -H "Content-Type: application/json" \\
  -d '{
    "model": "${code}",
    "input": ["AI Gateway 统一向量接口"]
  }'`,
      },
      {
        id: 'gemini-embed',
        label: 'Gemini embedContent',
        code: `curl -X POST "${base}/v1beta/models/${code}:embedContent" \\
  -H "x-goog-api-key: ${key}" \\
  -H "Content-Type: application/json" \\
  -d '{
    "content": {"parts": [{"text": "AI Gateway 统一向量接口"}]}
  }'`,
      },
    ]
  }

  if (model.routeType === 'IMAGE') {
    return [
      {
        id: 'openai-image',
        label: 'OpenAI Images',
        code: `curl -X POST "${base}/v1/images/generations" \\
  -H "Authorization: Bearer ${key}" \\
  -H "Content-Type: application/json" \\
  -d '{
    "model": "${code}",
    "prompt": "Minimalist glassmorphic sculpture in soft morning light",
    "size": "1024x1024",
    "n": 1
  }'`,
      },
      {
        id: 'gemini-image',
        label: 'Gemini Predict',
        code: `curl -X POST "${base}/v1beta/models/${code}:predict" \\
  -H "x-goog-api-key: ${key}" \\
  -H "Content-Type: application/json" \\
  -d '{
    "instances": [{"prompt": "Minimalist glassmorphic sculpture"}],
    "parameters": {"sampleCount": 1}
  }'`,
      },
    ]
  }

  if (model.routeType === 'VIDEO') {
    return [
      {
        id: 'openai-video',
        label: 'OpenAI Videos',
        code: `curl -X POST "${base}/v1/videos" \\
  -H "Authorization: Bearer ${key}" \\
  -H "Content-Type: application/json" \\
  -d '{
    "model": "${code}",
    "prompt": "Slow camera dolly across an alpine lake at sunrise",
    "seconds": 5,
    "size": "720p"
  }'`,
      },
      {
        id: 'gemini-video',
        label: 'Gemini Video LRO',
        code: `curl -X POST "${base}/v1beta/models/${code}:predictLongRunning" \\
  -H "x-goog-api-key: ${key}" \\
  -H "Content-Type: application/json" \\
  -d '{
    "instances": [{"prompt": "Slow camera dolly across an alpine lake"}],
    "parameters": {"durationSeconds": 5, "resolution": "720p"}
  }'`,
      },
    ]
  }

  if (model.routeType === 'AUDIO_STT') {
    return [
      {
        id: 'openai-stt',
        label: 'OpenAI STT (cURL)',
        code: `curl -X POST "${base}/v1/audio/transcriptions" \\
  -H "Authorization: Bearer ${key}" \\
  -F "model=${code}" \\
  -F "file=@./sample.wav"`,
      },
    ]
  }

  return [
    {
      id: 'openai-tts',
      label: 'OpenAI TTS (cURL)',
      code: `curl -X POST "${base}/v1/audio/speech" \\
  -H "Authorization: Bearer ${key}" \\
  -H "Content-Type: application/json" \\
  -d '{
    "model": "${code}",
    "voice": "alloy",
    "input": "欢迎使用统一 AI 网关语音合成服务。"
  }' --output speech.mp3`,
    },
  ]
})

const currentSnippet = computed(() =>
  snippets.value.find(item => item.id === activeSnippetTab.value) ?? snippets.value[0],
)

function openSnippetDrawer(model: Schema<'GwCatalogModel'>) {
  snippetModel.value = model
  activeSnippetTab.value = snippets.value[0]?.id ?? 'openai-python'
  snippetOpen.value = true
}
</script>

<template>
  <div class="space-y-5">
    <PageHeader :title="title" description="浏览当前已开放的脱敏逻辑模型目录、能力窗口、费率卡与接入示例">
      <Button variant="outline" :disabled="catalogRes.pending.value" @click="refreshAll">
        <RefreshCw class="size-4" :class="{ 'animate-spin': catalogRes.pending.value }" />
        刷新目录
      </Button>
    </PageHeader>

    <!-- Route Type Tabs + Search & Capability Chips -->
    <Card>
      <CardContent class="space-y-4 p-4">
        <div class="flex flex-wrap items-center justify-between gap-3">
          <SegmentedControl v-model="routeTypeFilter" label="模型能力域" :options="routeTypeTabs" />
          <form class="flex items-center gap-2" @submit.prevent="applySearch">
            <div class="relative">
              <Search class="pointer-events-none absolute left-2.5 top-2.5 size-4 text-muted-foreground" />
              <Input
                v-model="keywordInput"
                placeholder="搜索模型编码、名称或简介…"
                class="w-60 pl-8"
              />
            </div>
            <Button type="submit" variant="outline" size="sm">搜索</Button>
            <Button
              v-if="routeTypeFilter || appliedKeyword || capabilityFilter"
              type="button"
              variant="ghost"
              size="sm"
              @click="resetFilters"
            >
              重置
            </Button>
          </form>
        </div>

        <div class="flex flex-wrap items-center gap-2">
          <span class="text-xs font-medium text-muted-foreground">能力标签筛选：</span>
          <button
            v-for="cap in gwCatalogCapabilities"
            :key="cap.key"
            type="button"
            class="inline-flex items-center gap-1 rounded-full border px-2.5 py-1 text-xs transition-colors"
            :class="capabilityFilter === cap.key
              ? 'border-primary bg-primary/15 text-primary font-medium'
              : 'border-border bg-background/60 text-muted-foreground hover:text-foreground'"
            @click="toggleCapability(cap.key)"
          >
            <Sparkles class="size-3" />
            {{ cap.label }}
          </button>
        </div>
      </CardContent>
    </Card>

    <LoadError :message="catalogRes.error.value" :retry="refreshAll" />

    <!-- Empty / Loading State -->
    <div
      v-if="catalogRes.pending.value && !(catalogRes.data.value?.length)"
      class="grid gap-4 md:grid-cols-2 xl:grid-cols-3"
    >
      <Card v-for="idx in 6" :key="idx" class="h-56 animate-pulse bg-muted/40" />
    </div>

    <Card v-else-if="!(catalogRes.data.value?.length)">
      <CardContent class="py-14 text-center text-sm text-muted-foreground">
        当前筛选条件下暂无可用模型
      </CardContent>
    </Card>

    <!-- Model Cards Grid -->
    <div v-else class="grid gap-4 md:grid-cols-2 xl:grid-cols-3">
      <Card
        v-for="model in catalogRes.data.value"
        :key="model.modelCode"
        class="flex flex-col justify-between transition-shadow hover:shadow-panel"
      >
        <CardHeader class="space-y-2 pb-3">
          <div class="flex items-start justify-between gap-2">
            <div class="min-w-0 space-y-1">
              <CardTitle class="truncate text-base">{{ model.displayName }}</CardTitle>
              <div class="flex items-center gap-1.5">
                <code class="truncate rounded bg-muted px-1.5 py-0.5 font-mono text-xs text-foreground">
                  {{ model.modelCode }}
                </code>
                <button
                  type="button"
                  aria-label="复制模型编码"
                  class="rounded p-1 text-muted-foreground hover:bg-muted hover:text-foreground"
                  @click="copyText(model.modelCode, '模型编码')"
                >
                  <Copy class="size-3.5" />
                </button>
              </div>
            </div>
            <div class="flex shrink-0 flex-col items-end gap-1">
              <div class="flex items-center gap-1">
                <StatusBadge
                  :label="model.available ? '可用' : '不可用'"
                  :color-tag="model.available ? 'success' : 'warning'"
                />
                <component :is="gwBadge(model.routeType)" />
              </div>
              <Badge variant="outline" class="text-[11px]">{{ gwLabel(model.pricingMode) }}</Badge>
            </div>
          </div>
          <p class="line-clamp-2 min-h-8 text-xs text-muted-foreground">
            {{ model.description || '标准化跨协议统一路由模型' }}
          </p>
        </CardHeader>

        <CardContent class="space-y-3 pt-0">
          <!-- Context / Output Window & 1h Health -->
          <div class="grid grid-cols-2 gap-2 rounded-lg bg-muted/40 p-2.5 text-xs sm:grid-cols-4">
            <div>
              <span class="block text-[11px] text-muted-foreground">上下文窗口</span>
              <span class="font-semibold tabular-nums">{{ formatWindow(model.contextWindow) }}</span>
            </div>
            <div>
              <span class="block text-[11px] text-muted-foreground">最大输出</span>
              <span class="font-semibold tabular-nums">{{ formatWindow(model.maxOutputTokens) }}</span>
            </div>
            <div>
              <span class="flex items-center gap-1 text-[11px] text-muted-foreground">
                <Activity class="size-3" /> 近1h TTFT
              </span>
              <span class="font-semibold tabular-nums">
                {{ model.recentAvgTtftMs1h !== null ? formatMs(model.recentAvgTtftMs1h) : '暂无样本' }}
              </span>
            </div>
            <div>
              <span class="block text-[11px] text-muted-foreground">近1h 成功率</span>
              <span class="font-semibold tabular-nums">
                <template v-if="model.recentRequestCount1h > 0">
                  {{ model.recentSuccessRatePct1h !== null ? `${model.recentSuccessRatePct1h.toFixed(1)}%` : '—' }}
                  <span class="text-[10px] font-normal text-muted-foreground">({{ model.recentRequestCount1h }})</span>
                </template>
                <template v-else>暂无样本</template>
              </span>
            </div>
          </div>

          <!-- Supported Protocols & Capabilities -->
          <div v-if="model.supportedProtocols.length || enabledCapabilities(model.capabilities).length" class="flex flex-wrap gap-1.5">
            <Badge
              v-for="proto in model.supportedProtocols"
              :key="proto"
              variant="neutral"
              class="text-[11px]"
            >
              {{ gwLabel(proto) }}
            </Badge>
            <StatusBadge
              v-for="cap in enabledCapabilities(model.capabilities)"
              :key="cap.key"
              :label="cap.label"
              color-tag="info"
            />
          </div>

          <!-- Transparent Pricing Card (directly from GwCatalogModel) -->
          <div class="space-y-1.5 rounded-lg border border-border/70 bg-background/50 p-2.5 text-xs tabular-nums">
            <template v-if="model.pricingMode === 'TOKEN'">
              <div class="flex justify-between">
                <span class="text-muted-foreground">输入 / 输出 (每百万 Token)</span>
                <span class="font-medium">
                  {{ formatNanoUsd(model.inputPriceNanoUsd) }} /
                  {{ formatNanoUsd(model.outputPriceNanoUsd) }}
                </span>
              </div>
              <div class="flex justify-between text-[11px] text-muted-foreground">
                <span>缓存读 / 写 · 推理</span>
                <span>
                  {{ formatNanoUsd(model.cacheReadPriceNanoUsd) }} /
                  {{ formatNanoUsd(model.cacheWritePriceNanoUsd) }} ·
                  {{ model.reasoningPriceNanoUsd !== null ? formatNanoUsd(model.reasoningPriceNanoUsd) : '同输出' }}
                </span>
              </div>
              <div
                v-if="model.tieredPricing"
                class="flex justify-between border-t border-border/60 pt-1 text-[11px] text-primary"
              >
                <span>长上下文 (&gt; {{ model.tieredPricing.longContextThresholdTokens }} tokens)</span>
                <span>
                  {{ formatNanoUsd(model.tieredPricing.inputPriceNanoUsd) }} /
                  {{ formatNanoUsd(model.tieredPricing.outputPriceNanoUsd) }}
                </span>
              </div>
            </template>
            <template v-else>
              <div class="flex justify-between">
                <span class="text-muted-foreground">基准单价 ({{ pricingUnitLabel(model.pricingMode) }})</span>
                <span class="font-medium">
                  {{ formatNanoUsd(model.unitPriceNanoUsd) }}
                </span>
              </div>
            </template>
          </div>

          <!-- Actions -->
          <div class="flex items-center gap-2 pt-1">
            <Button size="sm" variant="outline" class="flex-1" @click="openSnippetDrawer(model)">
              <Code2 class="size-3.5" /> 一键接入片段
            </Button>
            <Button size="sm" class="flex-1" @click="openPlayground(model)">
              <Play class="size-3.5" /> Playground 体验
            </Button>
          </div>
        </CardContent>
      </Card>
    </div>

    <!-- Integration Snippet Drawer -->
    <Dialog v-model:open="snippetOpen">
      <DialogContent side="right" class="max-w-xl">
        <header class="shrink-0 border-b border-border px-5 py-5 pr-14">
          <DialogHeader>
            <DialogTitle>一键接入片段：{{ snippetModel?.displayName }}</DialogTitle>
            <DialogDescription>
              模型编码 <code class="font-mono">{{ snippetModel?.modelCode }}</code> · 端点自动匹配当前网关域名，代码片段不包含明文密钥。
            </DialogDescription>
          </DialogHeader>
        </header>
        <div class="min-h-0 flex-1 space-y-4 overflow-y-auto p-5">
          <div v-if="playground.sessionKeys.length" class="space-y-1.5">
            <label class="text-xs font-medium text-muted-foreground">可选关联会话密钥前缀提示（不写入明文）</label>
            <select
              v-model="selectedKeyId"
              class="h-9 w-full rounded-md border border-input bg-background px-2.5 text-xs"
            >
              <option value="">使用通用占位符 sk-hub-YOUR_VIRTUAL_KEY</option>
              <option v-for="k in playground.sessionKeys" :key="k.id" :value="k.id">
                {{ k.name }} ({{ k.keyPrefix }})
              </option>
            </select>
          </div>

          <div class="flex flex-wrap gap-1.5">
            <button
              v-for="tab in snippets"
              :key="tab.id"
              type="button"
              class="rounded-md px-3 py-1.5 text-xs font-medium transition-colors"
              :class="currentSnippet?.id === tab.id
                ? 'bg-primary text-primary-foreground'
                : 'bg-muted text-muted-foreground hover:text-foreground'"
              @click="activeSnippetTab = tab.id"
            >
              {{ tab.label }}
            </button>
          </div>

          <div v-if="currentSnippet" class="relative rounded-xl border border-border bg-muted/40 p-4">
            <Button
              size="sm"
              variant="outline"
              class="absolute right-3 top-3 h-7 text-xs"
              @click="copyText(currentSnippet.code, '接入代码')"
            >
              <Copy class="size-3" /> 复制代码
            </Button>
            <pre class="overflow-x-auto pt-6 font-mono text-xs leading-relaxed text-foreground">{{ currentSnippet.code }}</pre>
          </div>
        </div>
      </DialogContent>
    </Dialog>
  </div>
</template>
