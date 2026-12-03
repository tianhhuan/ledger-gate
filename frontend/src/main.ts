import { createApp } from 'vue'
import { createPinia } from 'pinia'
import { configureHttpSession } from '@/api/http'
import { permissionDirective } from '@/directives/permission'
import { createAppRouter } from '@/router'
import { useAuthStore } from '@/stores/auth'
import '@/styles/tokens.css'
import App from './App.vue'

const app = createApp(App)
const pinia = createPinia()
app.use(pinia)
configureHttpSession(() => useAuthStore(pinia))
app.directive('permission', permissionDirective)
app.use(createAppRouter(pinia))
app.mount('#app')
