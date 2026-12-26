import { defineConfig, devices } from '@playwright/test'

const gradle = process.platform === 'win32' ? '.\\gradlew.bat' : './gradlew'

const desktop = { viewport: { width: 1440, height: 900 } }
const phone = { viewport: { width: 390, height: 844 }, hasTouch: true }

// The tests crash the server, so each screen size gets one of its own and the two can run side by side.
const servers = [
  { name: 'cluster-desktop', port: 8091, use: desktop, machines: 3 },
  { name: 'phone', port: 8092, use: phone, machines: 1 },
]
// The browser edition must pass the same tests. Nothing is shared there, so one web server is enough.
const STATIC_PORT = 8093
const editions = [
  ...servers,
  { name: 'browser-desktop', port: STATIC_PORT, use: desktop },
  { name: 'browser-phone', port: STATIC_PORT, use: phone },
]

// `npm run e2e -- --project browser-desktop` should not have to wait for servers that nobody needs.
const wanted = process.argv.flatMap((arg, i, all) => (all[i - 1] === '--project' ? [arg] : arg.startsWith('--project=') ? [arg.slice(10)] : []))
const isWanted = (name: string) => wanted.length === 0 || wanted.includes(name)

export default defineConfig({
  testDir: 'e2e',
  outputDir: 'test-results',
  timeout: 60_000,
  workers: process.env.CI ? 4 : 6,
  forbidOnly: !!process.env.CI,
  use: { ...devices['Desktop Chrome'], trace: 'retain-on-failure', actionTimeout: 8_000 },
  projects: editions.map(({ name, port, use }) => ({
    name,
    fullyParallel: port === STATIC_PORT, // every page there has an exchange of its own
    use: { ...use, baseURL: `http://localhost:${port}` },
  })),
  webServer: [...servers.filter(({ name }) => isWanted(name)).map(({ port, machines }) => ({
    command: `${gradle} -q :server:demo --args="${port} 1s ${machines}"`,
    cwd: '..',
    url: `http://localhost:${port}/api/system`,
    timeout: 180_000,
  })), {
    command: `npx vite preview --mode browser --port ${STATIC_PORT} --strictPort`,
    url: `http://localhost:${STATIC_PORT}`,
  }],
})
