import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

// In development (npm run dev) the same /api paths as in nginx.conf are proxied to the
// services that docker compose publishes on localhost.
export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    proxy: {
      '/api/prom': { target: 'http://localhost:9090', rewrite: (p) => p.replace(/^\/api\/prom/, '/api/v1') },
      '/api/ctl': { target: 'http://localhost:8095', rewrite: (p) => p.replace(/^\/api\/ctl/, '') },
      '/api/decisions': { target: 'http://localhost:9501', rewrite: () => '/decisions' },
    },
  },
})
