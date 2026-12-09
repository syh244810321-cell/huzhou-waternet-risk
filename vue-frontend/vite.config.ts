import { fileURLToPath, URL } from 'node:url'
import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import cesium from 'vite-plugin-cesium'

/**
 * Vite 构建配置。
 * 开发环境通过 proxy 将 /api 与 /ws 转发至 Spring Boot 8081，无需 Nginx。
 * cesium 插件负责把 Cesium 的静态资源（Workers / Assets / Widgets）拷进产物，
 * 数字孪生大屏（/screen）依赖它。
 */
export default defineConfig({
  plugins: [vue(), cesium()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  server: {
    port: 5173,
    // 绑所有网卡：Vite 默认只监听 IPv6 的 [::1]，用 127.0.0.1:5173 会连不上（很常见的坑）。
    // 打开后 localhost / 127.0.0.1 / 本机局域网 IP 都能访问，数字大屏可以投到另一块屏幕。
    host: true,
    proxy: {
      '/api': {
        target: process.env.WATER_BACKEND_URL || 'http://localhost:8081',
        changeOrigin: true,
      },
      '/ws': {
        target: (process.env.WATER_BACKEND_URL || 'http://localhost:8081').replace('http','ws'),
        ws: true,
      },
    },
  },
})
