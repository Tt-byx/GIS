import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import { fileURLToPath, URL } from 'node:url'

// 开发期代理仅存在于本文件（构建配置），业务代码经 Nginx 同源访问（AR-05）
export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  server: {
    // 监听 0.0.0.0，队友可用本机局域网 IP 访问（后端仍由 vite 代理到 localhost:8080，队友无需直连）
    host: true,
    port: 5173,
    proxy: {
      '/api': { target: 'http://localhost:8080', changeOrigin: true },
      '/igs': { target: 'http://localhost:6163', changeOrigin: true },
    },
  },
  build: {
    outDir: 'dist',
    emptyOutDir: true,
  },
  test: {
    environment: 'jsdom',
    include: ['src/**/__tests__/**/*.spec.js'],
    // 沙箱限制 vitest fork 进程的临时文件 IPC（EPERM），改用线程池共享内存
    pool: 'threads',
  },
})
