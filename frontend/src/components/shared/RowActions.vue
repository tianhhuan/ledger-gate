<script setup lang="ts">
import { computed } from 'vue'
import { MoreHorizontal } from '@lucide/vue'
import { DropdownMenuContent, DropdownMenuItem, DropdownMenuPortal, DropdownMenuRoot, DropdownMenuTrigger } from 'reka-ui'
import { Button } from '@/components/ui/button'
import Permission from './Permission.vue'
import { usePermission } from '@/composables/usePermission'
import type { RowAction } from './actionTypes'

const props = withDefaults(defineProps<{ actions: RowAction[]; collapseToMenu?: boolean }>(), { collapseToMenu: false })
const { can } = usePermission()
const allowed = computed(() => props.actions.filter(action => !action.permission || can(action.permission)))
const inlineCount = computed(() => props.collapseToMenu ? 0 : allowed.value.length > 2 ? 1 : 2)
</script>

<template>
  <div class="flex min-w-max items-center gap-1" :class="{ 'justify-end': collapseToMenu }">
    <template v-for="action in allowed.slice(0, inlineCount)" :key="action.label">
      <Permission :require="action.permission ?? []">
        <Button type="button" variant="ghost" size="sm" :class="{ 'text-danger': action.destructive }" :disabled="action.disabled" @click.stop="action.run">{{ action.label }}</Button>
      </Permission>
    </template>
    <DropdownMenuRoot v-if="allowed.length > inlineCount">
      <DropdownMenuTrigger as-child>
        <Button type="button" variant="ghost" size="icon" aria-label="更多操作" @click.stop><MoreHorizontal /></Button>
      </DropdownMenuTrigger>
      <DropdownMenuPortal>
        <DropdownMenuContent align="end" :side-offset="5" class="z-60 min-w-32 rounded-lg border border-border bg-popover p-1 shadow-floating">
          <template v-for="action in allowed.slice(inlineCount)" :key="action.label">
            <Permission :require="action.permission ?? []">
              <DropdownMenuItem :disabled="action.disabled" :class="{ 'text-danger': action.destructive }"
                class="cursor-pointer rounded-md px-3 py-2 text-sm outline-none data-disabled:opacity-50 data-highlighted:bg-muted"
                @click.stop @select="action.run">{{ action.label }}</DropdownMenuItem>
            </Permission>
          </template>
        </DropdownMenuContent>
      </DropdownMenuPortal>
    </DropdownMenuRoot>
  </div>
</template>
