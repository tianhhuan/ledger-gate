<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ChevronRight, Settings2 } from '@lucide/vue'
import { toast } from 'vue-sonner'
import { z } from 'zod'
import { configsApi } from '@/api/configs'
import type { Schema } from '@/api/types'
import { collectPages, useAdminData } from '@/composables/useAdminData'
import { useEditor } from '@/composables/useEditor'
import { usePagedTable } from '@/composables/usePagedTable'
import { usePermission } from '@/composables/usePermission'
import { stringFilter, useTableQuery } from '@/composables/useTableQuery'
import { localTime } from '@/lib/admin'
import { useSiteStore } from '@/stores/site'
import { Button } from '@/components/ui/button'
import Input from '@/components/ui/input/Input.vue'
import Switch from '@/components/ui/switch/Switch.vue'
import Textarea from '@/components/ui/textarea/Textarea.vue'
import FieldLabel from '@/components/shared/FieldLabel.vue'
import FilterBar from '@/components/shared/FilterBar.vue'
import FormDrawer from '@/components/shared/FormDrawer.vue'
import LoadError from '@/components/shared/LoadError.vue'
import NumberInput from '@/components/shared/NumberInput.vue'
import PageHeader from '@/components/shared/PageHeader.vue'
import Permission from '@/components/shared/Permission.vue'
import StatusBadge from '@/components/shared/StatusBadge.vue'
import TablePager from '@/components/shared/TablePager.vue'

defineProps<{ title: string }>()
type Config = Schema<'Config'>
const read = 'sys:config:read'
const { can } = usePermission()
const site = useSiteStore()
const query = useTableQuery({ keyword: stringFilter, groupName: stringFilter })
const groupNames: Record<string, string> = { site: '站点', auth: '认证与会话' }
const inventory = useAdminData(null, signal => collectPages(page => configsApi.list({ page, pageSize: 100 }, signal)), () => can(read))
const groups = computed(() => [...new Set(inventory.data.value?.map(item => item.groupName))].sort())
const { props: table, draft, refresh, error } = usePagedTable(query, ({ sort, ...params }, signal) => configsApi.list(params, signal), () => can(read))
const grouped = computed(() => {
  const result = new Map<string, Config[]>()
  for (const row of table.value.data) {
    const group = result.get(row.groupName) ?? []
    group.push(row)
    result.set(row.groupName, group)
  }
  return [...result.entries()]
})
const keyword = ref('')
draft(() => query.filters.value.keyword, value => { keyword.value = value ?? '' })

function prettyJson(value: string) {
  try { JSON.parse(value) } catch { return value }
  // Preserve number lexemes and repeated keys when laying out existing JSON.
  const tokens = value.match(/"(?:\\.|[^"\\])*"|[^\s{}[\],:"]+|[{}[\],:]/g) ?? []
  let depth = 0
  const newline = () => '\n' + '  '.repeat(depth)
  return tokens.map((token, index) => {
    switch (token) {
      case '{': case '[': {
        depth++
        return token + (tokens[index + 1] === '}' || tokens[index + 1] === ']' ? '' : newline())
      }
      case '}': case ']': {
        depth--
        return (tokens[index - 1] === '{' || tokens[index - 1] === '[' ? '' : newline()) + token
      }
      case ',': return ',' + newline()
      case ':': return ': '
      default: return token
    }
  }).join('')
}

const editing = ref<Config>()
const open = ref(false)
const wide = ref(false)
const layout = window.matchMedia('(min-width: 1024px)')
function updateLayout() { wide.value = layout.matches }
onMounted(() => {
  updateLayout()
  layout.addEventListener('change', updateLayout)
})
onBeforeUnmount(() => layout.removeEventListener('change', updateLayout))
const editor = useEditor({ configValue: '' })
const { errors, failure } = editor
const [configValue] = editor.defineField('configValue')
const boolValue = computed({ get: () => configValue.value === 'true', set: value => { configValue.value = String(value) } })
const numberValue = computed({ get: () => Number(configValue.value), set: value => { configValue.value = Number.isFinite(value) ? String(value) : '' } })
const schema = z.object({ configValue: z.string().superRefine((value, context) => {
  const invalid = (message: string) => context.addIssue({ code: 'custom', message })
  if (new TextEncoder().encode(value).length > 65535) invalid('最多 65535 个 UTF-8 字节')
  if (editing.value?.valueType === 'NUMBER' && (!/^-?(0|[1-9][0-9]*)(\.\d+)?([eE][+-]?\d+)?$/.test(value) || !Number.isFinite(Number(value)))) invalid('请输入有效数值')
  if (editing.value?.valueType === 'JSON') {
    try { JSON.parse(value) } catch { invalid('请输入合法 JSON') }
  }
}) })
function edit(row: Config) {
  editing.value = row
  editor.reset({ configValue: row.valueType === 'JSON' ? prettyJson(row.configValue) : row.configValue })
  open.value = true
}
const save = () => editor.submit(schema, async values => {
  const row = editing.value
  if (!row) return
  await configsApi.update(row.configKey, values)
  refresh()
  if (row.isPublic) {
    try { await site.refresh() } catch { toast.error('配置已保存，公开配置刷新失败') }
  }
})
</script>

<template>
  <div class="mx-auto max-w-6xl space-y-5">
    <PageHeader :title="title" description="按分组管理站点与运行参数" />
    <Permission :require="read">
      <div class="grid items-start gap-4 lg:grid-cols-[13rem_minmax(0,1fr)]">
        <nav class="space-y-1 rounded-xl border border-border bg-card p-3 shadow-panel" aria-label="配置分组">
          <h2 class="mb-2 flex items-center gap-2 px-2 text-sm font-semibold"><Settings2 class="size-4 text-muted-foreground" />配置分组</h2>
          <LoadError :message="inventory.error.value" :retry="inventory.refresh" />
          <button type="button" class="w-full rounded-md px-2 py-2 text-left text-sm hover:bg-accent" :class="{ 'bg-accent text-accent-foreground': !query.filters.value.groupName }"
            :aria-pressed="!query.filters.value.groupName" @click="query.setFilters({ groupName: undefined })">全部分组</button>
          <button v-for="group in groups" :key="group" type="button" class="w-full rounded-md px-2 py-2 text-left text-sm hover:bg-accent"
            :class="{ 'bg-accent text-accent-foreground': query.filters.value.groupName === group }" :aria-pressed="query.filters.value.groupName === group"
            @click="query.setFilters({ groupName: group })">{{ groupNames[group] ?? group }}</button>
        </nav>
        <div class="min-w-0 space-y-4">
          <FilterBar :busy="table.pending" @apply="query.setFilters({ keyword: keyword.trim() })" @reset="query.setFilters({ keyword: undefined })">
            <Input v-model="keyword" aria-label="配置关键字" placeholder="配置键、分组或说明" />
          </FilterBar>
          <LoadError :message="error" :retry="refresh" />
          <p v-if="table.pending && !grouped.length" role="status" class="rounded-xl border border-border bg-card p-5 text-sm text-muted-foreground">加载配置中…</p>
          <section v-for="[group, rows] in grouped" v-else :key="group" class="rounded-xl border border-border bg-card shadow-panel">
            <h2 class="border-b border-border px-5 py-4 font-semibold">{{ groupNames[group] ?? group }}</h2>
            <ul class="divide-y divide-border">
              <li v-for="row in rows" :key="row.configKey" class="space-y-4 px-5 py-4">
                <div class="flex flex-wrap items-center justify-between gap-4">
                  <div class="min-w-0">
                    <h3 class="text-sm font-medium">{{ row.description || row.configKey }}</h3>
                    <code class="break-all text-xs text-muted-foreground">{{ row.configKey }}</code>
                    <p class="mt-1 text-xs text-muted-foreground tabular-nums">更新于 {{ localTime(row.updatedAt) }}</p>
                  </div>
                  <div class="flex min-w-0 items-center gap-2">
                    <StatusBadge v-if="row.valueType === 'BOOL'" :label="row.configValue === 'true' ? '开启' : '关闭'" :color-tag="row.configValue === 'true' ? 'success' : undefined" />
                    <code v-else class="max-w-40 truncate rounded-md bg-muted px-2 py-1 text-xs tabular-nums" :title="row.configValue">{{ row.configValue || '空值' }}</code>
                    <Button v-permission="'sys:config:update'" type="button" size="sm" variant="ghost" :aria-label="`编辑 ${row.configKey}`" @click="edit(row)">编辑<ChevronRight /></Button>
                  </div>
                </div>
                <Permission v-if="editing?.configKey === row.configKey" require="sys:config:update">
                  <FormDrawer v-model:open="open" :inline="wide" title="编辑系统配置" :description="editing?.configKey" :on-submit="save">
                    <LoadError :message="failure" />
                    <FieldLabel :label="editing?.description || '配置值'" :for-id="editing?.valueType === 'STRING' || editing?.valueType === 'JSON' ? 'config-value' : undefined" :error="errors.configValue">
                      <Switch v-if="editing?.valueType === 'BOOL'" v-model="boolValue" label="配置值" />
                      <NumberInput v-else-if="editing?.valueType === 'NUMBER'" v-model="numberValue" label="配置值" :step="0.001" :format-options="{ maximumSignificantDigits: 17 }" />
                      <template v-else-if="editing?.valueType === 'JSON'">
                        <Textarea id="config-value" v-model="configValue" class="min-h-56 font-mono" spellcheck="false" />
                        <Button type="button" variant="outline" size="sm" class="justify-self-start" @click="configValue = prettyJson(configValue)">格式化 JSON</Button>
                      </template>
                      <Input v-else id="config-value" v-model="configValue" />
                    </FieldLabel>
                  </FormDrawer>
                </Permission>
              </li>
            </ul>
          </section>
          <p v-if="!table.pending && !error && !grouped.length" class="rounded-xl border border-border bg-card p-5 text-sm text-muted-foreground">暂无配置</p>
          <TablePager v-bind="table" class="rounded-xl border border-border bg-card" />
        </div>
      </div>
      <template #fallback><p class="text-sm text-muted-foreground">当前角色无配置读取权限。</p></template>
    </Permission>
  </div>
</template>
