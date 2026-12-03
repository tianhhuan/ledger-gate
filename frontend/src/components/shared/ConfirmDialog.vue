<script setup lang="ts">
import { onBeforeUnmount } from 'vue'
import { Button } from '@/components/ui/button'
import { Dialog, DialogContent, DialogDescription, DialogFooter, DialogHeader, DialogTitle } from '@/components/ui/dialog'
import { clearConfirmations, currentConfirmation, settleConfirmation } from './confirm'

onBeforeUnmount(clearConfirmations)
</script>

<template>
  <Dialog v-if="currentConfirmation" :key="currentConfirmation.id" :open="true" @update:open="value => { if (!value) settleConfirmation(false) }">
    <DialogContent :show-close="false" :aria-describedby="currentConfirmation.description ? undefined : ''">
      <DialogHeader>
        <DialogTitle class="text-lg font-semibold">{{ currentConfirmation.title }}</DialogTitle>
        <DialogDescription v-if="currentConfirmation.description" class="text-sm text-muted-foreground">
          {{ currentConfirmation.description }}
        </DialogDescription>
      </DialogHeader>
      <DialogFooter>
        <Button type="button" variant="outline" @click="settleConfirmation(false)">{{ currentConfirmation.cancelLabel ?? '取消' }}</Button>
        <Button type="button" :variant="currentConfirmation.destructive ? 'destructive' : 'default'" @click="settleConfirmation(true)">
          {{ currentConfirmation.confirmLabel ?? '确认' }}
        </Button>
      </DialogFooter>
    </DialogContent>
  </Dialog>
</template>
