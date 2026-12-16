import { createApp } from 'vue'
import { createRouter, createMemoryHistory } from 'vue-router'
import DemoStandaloneApp from './DemoStandaloneApp.vue'
import InteractiveDemo from './views/InteractiveDemo.vue'
import './style.css'
import './tokens.css'

const router = createRouter({
  history: createMemoryHistory(),
  routes: [
    { path: '/:pathMatch(.*)*', name: 'interactive-demo', component: InteractiveDemo, meta: { public: true } },
  ],
})

const app = createApp(DemoStandaloneApp).use(router)
router.isReady().then(() => app.mount('#app'))
