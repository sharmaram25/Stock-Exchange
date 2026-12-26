import AxeBuilder from '@axe-core/playwright'
import { expect, type Page, test } from '@playwright/test'

async function join(page: Page) {
  await page.goto('/')
  // The browser edition starts a whole exchange here, which takes a while when the machine is busy.
  await expect(page.getByText('Simulated market. No real money.')).toBeVisible({ timeout: 20_000 })
  await page.getByRole('button', { name: 'Start trading' }).click()
  await expect(page.getByRole('region', { name: 'Balances' })).toContainText('$100,000.00')
}

async function crash(page: Page) {
  await page.getByRole('button', { name: 'Crash the exchange' }).click()
  await page.getByRole('button', { name: 'Kill it' }).click()
  await expect(page.getByRole('status').filter({ hasText: /^The (server process|engine) was killed$/ })).toBeVisible()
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
  await expect(report(page)).toContainText('Recovered with nothing lost', { timeout: 40_000 })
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
  await crash(page)
  await expect(page.getByText('Reconnecting')).toBeVisible()
  await page.getByRole('button', { name: 'Buy 10 NIMBLO' }).click()
  await expect(page.getByText('Retrying safely')).toBeVisible()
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
  const before = await hash()
  await expect(async () => { // ours may be the newest command until a bot sends the next one
    await dialog.getByRole('button', { name: 'Forward one' }).click()
    await expect.poll(hash, { timeout: 300 }).not.toBe(before)
  }).toPass({ timeout: 15_000 })
  await dialog.getByRole('button', { name: 'Back one' }).click()
  await expect.poll(hash).toBe(before)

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
