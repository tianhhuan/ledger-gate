<script setup lang="ts">
import { useRoute } from 'vue-router'
import { safeRedirect } from '@/router'
import ErrorPage from './ErrorPage.vue'

const route = useRoute()
</script>
<template>
  <ErrorPage code="503" title="服务暂不可用" description="无法加载当前会话或菜单，请稍后重试。" :to="safeRedirect(route.query.redirect)" action="重试" />
</template>
