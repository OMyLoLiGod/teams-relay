import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

// 打包结果直接放进 Spring Boot 的静态资源目录，页面地址是 /admin/
// base: './' 让资源用相对路径，放在 nginx 的路径前缀后面也能加载
export default defineConfig({
  plugins: [react()],
  base: './',
  build: {
    outDir: '../../../target/classes/static/admin',
    emptyOutDir: true,
    chunkSizeWarningLimit: 2000,
  },
  server: {
    // 本地开发：npm run dev，接口转给正在运行的 relay（server 默认 8080，agent 控制台 8090）
    proxy: { '/admin/api': process.env.RELAY_DEV_TARGET ?? 'http://127.0.0.1:8080' },
  },
})
