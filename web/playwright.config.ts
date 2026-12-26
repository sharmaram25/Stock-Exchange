import { defineConfig, devices } from '@playwright/test'

const gradle = process.platform === 'win32' ? '.\\gradlew.bat' : './gradlew'

// The tests crash the server, so each screen size gets one of its own and the two can run side by side.
const sizes = [
  { name: 'desktop', port: 8091, use: { viewport: { width: 1440, height: 900 } } },
  { name: 'phone', port: 8092, use: { viewport: { width: 390, height: 844 }, hasTouch: true } },
]

export default defineConfig({
  testDir: 'e2e',
  outputDir: 'test-results',
  timeout: 60_000,
  workers: sizes.length,
  forbidOnly: !!process.env.CI,
  use: { ...devices['Desktop Chrome'], trace: 'retain-on-failure', actionTimeout: 8_000 },
  projects: sizes.map(({ name, port, use }) => ({
    name,
    use: { ...use, baseURL: `http://localhost:${port}` },
  })),
  webServer: sizes.map(({ port }) => ({
    command: `${gradle} -q :server:demo --args="${port} 1s"`,
    cwd: '..',
    url: `http://localhost:${port}/api/system`,
    timeout: 180_000,
  })),
})
