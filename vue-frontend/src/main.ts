import { createApp } from 'vue'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import 'element-plus/dist/index.css'

import App from './App.vue'
import router from './router'
import '@/styles/index.scss'

/**
 * 应用入口：注册 Pinia、Vue Router、Element Plus 中文语言包。
 *
 * 后台为「深海科技」浅色主题（深海侧栏 + 冷灰工作区），EP 用默认浅色，
 * 配色在 styles/index.scss 的 :root 里整体映射。
 * 数字大屏 /screen 是独立全屏路由，自带深色背景且不使用任何 el- 组件，不受影响。
 */
const app = createApp(App)

app.use(createPinia())
app.use(router)
app.use(ElementPlus, { locale: zhCn })

// v-count-up 数字滚动动画指令（各页面 KPI 胶囊复用）
import { countUp } from '@/directives/countUp'
app.directive('count-up', countUp)

app.mount('#app')
