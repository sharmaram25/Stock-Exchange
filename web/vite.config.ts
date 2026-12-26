import { resolve } from 'node:path'
import react from '@vitejs/plugin-react'
import { defineConfig } from 'vitest/config'

// `--mode browser` builds the edition that runs the exchange itself in the browser, for static hosting.
export default defineConfig(({ mode }) => ({
  plugins: [react()],
  base: './',
  resolve: {
    alias: {
      '#backend': resolve(mode === 'browser' ? 'src/backend/local.ts' : 'src/backend/remote.ts'),
      '#engine': resolve('../browser/build/generated/teavm/js/engine.js'),
    },
  },
  worker: { format: 'es' },
  // Inlined fonts would be blocked by the Content-Security-Policy.
  build: { assetsInlineLimit: 0, outDir: mode === 'browser' ? 'dist-browser' : 'dist' },
  test: { include: ['src/**/*.test.ts'] },
  server: {
    proxy: {
      '/api': 'http://localhost:8080',
      '/ws': { target: 'ws://localhost:8080', ws: true },
    },
  },
}))
