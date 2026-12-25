<script setup lang="ts">
import type { Schema } from '@/api/types'
import { failureLocation } from './failureLocation'

type Details = NonNullable<Schema<'GwUsageLog'>['diagnostics']>
defineProps<{ details: Details }>()
const actions: Record<string, string> = {
  SUCCESS: '成功', FAILED: '失败', COOLDOWN: '触发冷却',
  CHANNEL_FAILURE: '计入渠道失败', SKIP_TARGET: '跳过目标，未计入熔断',
}
const phases = [
  ['prepareMs', '组装请求'], ['connectMs', '获取连接'], ['headersMs', '发送至响应头'],
  ['firstDataMs', '响应头至首数据'], ['transferMs', '接收与转发'],
] as const
function reason(a: Details['attempts'][number]) {
  return failureLocation({ statusCode: a.upstreamStatus ?? 0, failureCategory: null,
    upstreamStatus: a.upstreamStatus, failureStage: a.stage, errorCode: a.errorCode })
}
</script>

<template>
  <section class="space-y-3 border-t pt-3 tabular-nums" aria-label="请求链路">
    <div class="flex flex-wrap items-center gap-3">
      <strong>请求链路 · {{ details.attempts.length }} 次尝试</strong>
      <span v-if="details.beforeAttemptMs != null">首次尝试前 {{ details.beforeAttemptMs }} ms</span>
      <span v-if="details.authMs != null">鉴权 {{ details.authMs }} ms</span>
      <span v-if="details.preflightMs != null">额度及限流检查 {{ details.preflightMs }} ms</span>
    </div>
    <ol class="space-y-2">
      <li v-for="(a, index) in details.attempts" :key="index" class="space-y-1.5 rounded border-l-2 bg-background p-3"
          :class="a.errorCode ? 'border-destructive' : 'border-primary'">
        <div class="flex flex-wrap items-center gap-3">
          <strong>第 {{ index + 1 }} 次 · 渠道 #{{ a.providerId }}</strong>
          <span>目标 #{{ a.targetId }}</span><span v-if="a.providerKeyId">Key #{{ a.providerKeyId }}</span>
          <span>{{ a.durationMs }} ms</span>
          <span v-if="a.upstreamStatus != null">上游 HTTP {{ a.upstreamStatus }}</span>
          <span :class="{ 'text-destructive': a.errorCode }">{{ actions[a.action] ?? a.action }}</span>
          <span v-if="a.errorCode" class="text-destructive">{{ reason(a) }} · {{ a.exceptionType ?? a.errorCode }}</span>
        </div>
        <div class="flex flex-wrap gap-x-4 gap-y-1 text-muted-foreground">
          <template v-for="[key, label] in phases" :key="key">
            <span v-if="a[key] != null">{{ label }} {{ a[key] }} ms</span>
          </template>
        </div>
      </li>
    </ol>
  </section>
</template>
