import AxeBuilder from '@axe-core/playwright'
import { expect, type Page, test } from '@playwright/test'

async function join(page: Page) {
  await page.goto('/')
  // The browser edition starts a whole exchange here, which takes a while when the machine is busy.
  await expect(page.getByText('Simulated market. No real money.')).toBeVisible({ timeout: 20_000 })
  await page.getByRole('button', { name: 'Start trading' }).click()
  await expect(page.getByRole('region', { name: 'Balances' })).toContainText('$100,000.00')
}

async function kill(page: Page, how = /^Kill (it|the leader)$/) {
  await expect(async () => { // a cluster refuses while another machine is still coming back
    const dialog = page.getByRole('dialog')
    if (!(await dialog.isVisible())) await page.getByRole('button', { name: 'Crash the exchange' }).click()
    await dialog.getByRole('button', { name: how }).click()
    await expect(page.getByRole('dialog')).toBeHidden({ timeout: 1_000 })
  }).toPass({ intervals: [500], timeout: 30_000 })
}

async function crash(page: Page, how?: RegExp) {
  await kill(page, how)
  await expect(page.getByRole('status').filter({ hasText: /(was|were) killed$|nothing lost$/ })).toBeVisible()
}

const report = (page: Page) => page.getByRole('region', { name: 'Crash report' })

test('join, buy, crash, recover', async ({ page }) => {
  const problems: string[] = []
  page.on('pageerror', (error) => problems.push(String(error)))
  page.on('console', (message) => {
    if (message.type() === 'error' && !/WebSocket|ERR_|Failed to load/.test(message.text())) problems.push(message.text())
  })
  await join(page)

  // Fills immediately against a bot.
  await page.getByRole('button', { name: 'Buy 10 NIMBLO' }).click()
  await expect(page.getByText(/^Bought 10 at \d+\.\d\d\.$/)).toBeVisible()
  await expect(page.getByRole('row', { name: /^NIMBLO/ }).filter({ hasText: '110' })).toBeVisible()

  // Rests in the book, well below the market.
  await page.getByRole('radio', { name: 'Limit' }).check()
  await page.getByLabel('Limit price').fill('100.00')
  await page.getByRole('button', { name: 'Buy 10 NIMBLO' }).click()
  await expect(page.getByText('10 waiting in the book at 100.00.')).toBeVisible()
  const cash = page.getByRole('region', { name: 'Balances' }).getByRole('row', { name: /^Cash/ })
  await expect(cash).toContainText('$1,000.00 held')
  const before = await cash.textContent()

  await crash(page)
  await expect(report(page)).toContainText('with nothing lost', { timeout: 40_000 })
  const hashes = await report(page).locator('code').evaluateAll((codes) => codes.map((code) => code.getAttribute('title')))
  expect(hashes).toHaveLength(2)
  expect(hashes[0]).toMatch(/^[0-9a-f]{64}$/)
  expect(hashes[1]).toBe(hashes[0])

  // Same session, same money, and the resting order can still be cancelled.
  expect(await cash.textContent()).toBe(before)
  await page.getByRole('button', { name: /^Cancel order/ }).click()
  await expect(page.getByText('No open orders.')).toBeVisible()
  expect(problems).toEqual([])
})

test('an order sent while the server is down runs exactly once', async ({ page }) => {
  await join(page)
  // Watched from before the kill, because another machine may take over within a second.
  const noticed = Promise.all(['Reconnecting', 'Retrying safely'].map((text) => page.getByText(text).waitFor({ timeout: 40_000 })))
  await kill(page)
  await page.getByRole('button', { name: 'Buy 10 NIMBLO' }).click()
  await noticed
  await expect(page.getByText(/^Bought 10 at/)).toBeVisible({ timeout: 40_000 })

  await page.getByRole('button', { name: 'History' }).click()
  const rows = page.getByRole('region', { name: 'Order list' }).getByRole('row')
  await expect(rows).toHaveCount(2) // the heading and one order
  await expect(rows.nth(1)).toContainText('Filled')
})

test('the time machine rebuilds the past', async ({ page }) => {
  await join(page)
  await page.getByRole('radio', { name: 'Limit' }).check()
  await page.getByLabel('Limit price').fill('100.00')
  await page.getByRole('button', { name: 'Buy 10 NIMBLO' }).click()
  await expect(page.getByText('10 waiting in the book at 100.00.')).toBeVisible()

  await page.getByRole('button', { name: 'Time machine' }).click()
  const dialog = page.getByRole('dialog', { name: 'Time machine' })
  const what = dialog.locator('.what')
  await expect(what).toBeVisible()
  // Our order is one of the last commands.
  await expect(async () => {
    if (!(await what.textContent())!.startsWith('You sent an order')) {
      await dialog.getByRole('button', { name: 'Back one' }).click()
    }
    await expect(what).toHaveText('You sent an order to buy 10 NIMBLO at 100.00 or better.', { timeout: 150 })
  }).toPass({ intervals: [10], timeout: 30_000 })
  await expect(dialog.getByText('10 waiting in the book.')).toBeVisible()

  // Going away and coming back must give the very same state.
  const hash = () => dialog.locator('code').getAttribute('title')
  const command = () => dialog.locator('.position b').textContent()
  const before = await hash()
  const ours = await command()
  await expect(async () => { // ours may be the newest command until a bot sends the next one
    await dialog.getByRole('button', { name: 'Forward one' }).click()
    await expect.poll(command, { timeout: 300 }).not.toBe(ours)
  }).toPass({ timeout: 15_000 })
  expect(await hash()).not.toBe(before)
  await expect(async () => { // a slow answer may have made that more than one step
    if ((await command()) !== ours) await dialog.getByRole('button', { name: 'Back one' }).click()
    await expect.poll(command, { timeout: 1_000 }).toBe(ours)
  }).toPass({ timeout: 15_000 })
  expect(await hash()).toBe(before)

  const scan = await new AxeBuilder({ page }).include('.time-machine').analyze()
  expect(scan.violations.map((violation) => violation.id)).toEqual([])
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true)
})

test('sweeping the book pauses trading until an auction', async ({ page }) => {
  await join(page)
  await page.getByRole('navigation', { name: 'Instruments' }).getByRole('button', { name: /^QUILLO/ }).click()
  await page.getByLabel('Shares').fill('2000')
  // Too many for the cash at hand is caught by the ticket, so this must be affordable as estimated.
  await page.getByRole('button', { name: 'Buy 2,000 QUILLO' }).click()
  await expect(page.getByText('Then the price moved too far and trading paused')).toBeVisible()
  await expect(page.getByText('Trading paused.')).toBeVisible()
  await expect(page.getByText('Trading paused.')).toBeHidden({ timeout: 25_000 })
})

test('trading works with the keyboard alone', async ({ page }) => {
  await page.goto('/')
  await page.getByRole('button', { name: 'Start trading' }).focus()
  await page.keyboard.press('Enter')
  await expect(page.getByRole('region', { name: 'Balances' })).toContainText('$100,000.00')

  // Copy a price from the book, choose to sell, change the quantity, send.
  await page.getByRole('group', { name: 'Prices' }).getByRole('button').nth(9).focus()
  await page.keyboard.press('ArrowDown')
  await page.keyboard.press('Enter')
  await expect(page.getByLabel('Limit price')).toBeVisible()
  await page.keyboard.press('s')
  await page.keyboard.type('5')
  await page.keyboard.press('Enter')
  await expect(page.getByText(/^(Sold 5 at|5 waiting)/)).toBeVisible()
})

test('nothing overflows and there are no accessibility violations', async ({ page }) => {
  await join(page)
  for (const scheme of ['light', 'dark'] as const) {
    await page.emulateMedia({ colorScheme: scheme })
    const result = await new AxeBuilder({ page }).analyze()
    expect(result.violations.map((violation) => [violation.id, violation.nodes.map((node) => node.html)])).toEqual([])
  }
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true)
})

const machineCards = (page: Page) => page.getByRole('region', { name: 'Cluster' }).getByRole('list').first().getByRole('listitem')

test('another machine takes over', async ({ page }, { project }) => {
  test.skip(project.name === 'phone', 'that one runs a single machine')
  await join(page)
  const cards = machineCards(page)
  await expect(cards).toHaveCount(3)
  const leaders = cards.filter({ hasText: 'Leader' })
  await expect(leaders).toHaveCount(1)
  const before = await leaders.locator('b').textContent()
  await crash(page)
  await expect(report(page)).toContainText(/✓ Machine \d took over with nothing lost/, { timeout: 40_000 })
  await expect(leaders).toHaveCount(1)
  expect(await leaders.locator('b').textContent()).not.toBe(before)
  await expect(page.getByRole('log')).toContainText(`${before}, the leader, is gone.`)
  await expect(cards.filter({ hasText: 'in sync' })).toHaveCount(2, { timeout: 40_000 }) // the killed one is back
})

test('the exchange survives what a visitor can do to it', async ({ page }, { project }) => {
  test.skip(!project.name.startsWith('browser'), 'only there every machine belongs to the visitor')
  await join(page)
  const cluster = page.getByRole('region', { name: 'Cluster' })
  const cards = machineCards(page)
  const leaders = cards.filter({ hasText: 'Leader' })
  const number = async () => (await leaders.locator('b').textContent())!.slice(-1)

  // Cut off, the leader still runs, but the others stop listening to it.
  const first = await number()
  await cluster.getByRole('button', { name: `Cut off machine ${first}` }).click()
  await expect(cluster.getByRole('button', { name: `Reconnect machine ${first}` })).toBeVisible()
  await expect(leaders).toHaveCount(1, { timeout: 15_000 })
  const second = await number()
  expect(second).not.toBe(first)
  await page.getByRole('button', { name: 'Buy 10 NIMBLO' }).click()
  await expect(page.getByText(/^Bought 10 at/)).toBeVisible({ timeout: 15_000 })

  // With one of three left nothing can be promised, so the order has to wait.
  await cluster.getByRole('button', { name: `Kill machine ${second}` }).click()
  await expect(cluster).toContainText('No majority')
  await page.getByRole('button', { name: 'Buy 10 NIMBLO' }).click()
  await expect(page.getByText('Retrying safely')).toBeVisible()
  await cluster.getByRole('button', { name: `Reconnect machine ${first}` }).click()
  await expect(page.getByText(/^Bought 10 at/)).toBeVisible({ timeout: 20_000 })
  await expect(page.getByRole('row', { name: /^NIMBLO/ }).filter({ hasText: '120' })).toBeVisible()

  await cluster.getByRole('button', { name: `Start machine ${second}` }).click()
  await expect(cards.filter({ hasText: 'in sync' })).toHaveCount(2, { timeout: 20_000 })
  await cluster.getByRole('button', { name: 'Compare their states' }).click()
  await expect(cluster).toContainText(/Machines 1, 2, 3 each worked out .* All got [0-9a-f]{16}\./, { timeout: 20_000 })

  await crash(page, /^Kill all three$/)
  await expect(report(page)).toContainText('Recovered with nothing lost', { timeout: 40_000 })
  await expect(page.getByRole('row', { name: /^NIMBLO/ }).filter({ hasText: '120' })).toBeVisible()

  // The logs are files, so the exchange is still there after leaving the page.
  await page.reload()
  await expect(page.getByRole('row', { name: /^NIMBLO/ }).filter({ hasText: '120' })).toBeVisible({ timeout: 20_000 })
})
