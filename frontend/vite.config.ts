import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

// Dev: the console runs on :5173 and proxies the gateway (:8080) and both mock providers,
// so the browser sees one origin (no CORS) and the failover drills can reach the mocks.
// `npm run build:spring` writes the app into the Spring Boot static folder, served at /app/.
export default defineConfig(({ mode }) => ({
  plugins: [react()],
  base: mode === 'spring' ? '/app/' : '/',
  build: {
    outDir: mode === 'spring' ? '../src/main/resources/static/app' : 'dist',
    emptyOutDir: true,
    chunkSizeWarningLimit: 900, // one internal console bundle; recharts is most of it
  },
  server: {
    port: 5173,
    proxy: {
      '/v1': { target: 'http://localhost:8080', changeOrigin: true },
      '/admin': { target: 'http://localhost:8080', changeOrigin: true },
      '/mock/alpha': { target: 'http://localhost:9001', changeOrigin: true, rewrite: (p) => p.replace(/^\/mock\/alpha/, '') },
      '/mock/beta': { target: 'http://localhost:9002', changeOrigin: true, rewrite: (p) => p.replace(/^\/mock\/beta/, '') },
    },
  },
}))
