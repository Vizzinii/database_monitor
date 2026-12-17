import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

// 测试机无 Node：前端只在宿主机 build，产物 apps/web/dist 由 Maven 打包进 jar 的 classpath:/static
export default defineConfig({
  plugins: [react()],
  base: '/',
  build: {
    outDir: 'dist',
    emptyOutDir: true,
    sourcemap: false,
    chunkSizeWarningLimit: 1200,
  },
  server: {
    port: 5173,
    proxy: {
      '/api': { target: 'http://127.0.0.1:18080', changeOrigin: false },
    },
  },
});
