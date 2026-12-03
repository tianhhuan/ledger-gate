import { fileURLToPath, URL } from 'node:url'
import tailwindcss from '@tailwindcss/vite'
import vue from '@vitejs/plugin-vue'
import { defineConfig, loadEnv } from 'vite'
import type { ProxyOptions } from 'vite'

export default defineConfig(({ mode }) => {
  const target = loadEnv(mode, process.cwd(), '').VITE_BACKEND_URL || 'http://127.0.0.1:8080'
  const backend: ProxyOptions = { target, changeOrigin: true }
  const proxy = {
    '/api/v1/monitor/events/stream': {
      ...backend,
      configure(server) {
        server.on('proxyReq', request => request.setHeader('accept-encoding', 'identity'))
        server.on('proxyRes', response => {
          response.headers['x-accel-buffering'] = 'no'
          response.headers['cache-control'] = 'no-store'
        })
      },
    } satisfies ProxyOptions,
    '/api': backend,
    '/health': backend,
    '/avatars': backend,
  }
  return {
    plugins: [vue(), tailwindcss()],
    resolve: { alias: { '@': fileURLToPath(new URL('./src', import.meta.url)) } },
    build: {
      rollupOptions: {
        output: {
          onlyExplicitManualChunks: true,
          manualChunks(id) {
            if (id.includes('/node_modules/zrender/')) return 'chart-renderer'
            if (id.includes('/node_modules/echarts/')) return 'echarts'
          },
        },
      },
    },
    server: { proxy },
    preview: { proxy },
  }
})
