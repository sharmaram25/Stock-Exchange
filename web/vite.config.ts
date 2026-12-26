import react from '@vitejs/plugin-react'
import { defineConfig } from 'vitest/config'

export default defineConfig({
  plugins: [react()],
  // Inlined fonts would be blocked by the Content-Security-Policy.
  build: { assetsInlineLimit: 0 },
  test: { include: ['src/**/*.test.ts'] },
  server: {
    proxy: {
      '/api': 'http://localhost:8080',
      '/ws': { target: 'ws://localhost:8080', ws: true },
    },
  },
})
