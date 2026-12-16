import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { chromium } from 'playwright'

const dist = fileURLToPath(new URL('../dist/', import.meta.url))
const out = fileURLToPath(new URL('../../target/v100-iter14-browser/', import.meta.url))
const origin = 'http://127.0.0.1:19114'
const executablePath = process.env.CHROME_EXECUTABLE_PATH
assert.ok(executablePath, 'Set CHROME_EXECUTABLE_PATH to installed Chrome')
await fs.mkdir(out, { recursive: true })
const report = { status: 'FAIL', startedAt: new Date().toISOString(), source: 'Chrome / production dist / static assets only',
  pageErrors: [], consoleErrors: [], externalRequests: [], apiRequests: [], writes: [], overflow: [], viewports: [] }
const browser = await chromium.launch({ executablePath, headless: true, args: [
  '--disable-background-networking', '--disable-component-update', '--disable-sync', '--no-first-run', '--metrics-recording-only',
] })
report.chrome = browser.version()
const scenes = [
  ['repair', '83', 'router', 'arm-3'], ['memory', 'CONTRADICTED', 'grounding', '48 / 48'], ['security', 'PROMOTE', 'security', '44 / 48'],
]
async function check(width, height) {
  const context = await browser.newContext({ viewport: { width, height }, serviceWorkers: 'block', locale: 'zh-CN' })
  const result = { width, height, scenes: [], tabs: 0, layoutChecks: 0, screenshots: [], staticRequests: 0 }
  report.viewports.push(result)
  // Fail on attempted traffic, not just successful requests. Never contact a backend.
  await context.route('**/*', async route => {
    const req = route.request(), url = new URL(req.url()), method = req.method()
    if (url.origin !== origin) report.externalRequests.push(url.origin)
    if (url.pathname.startsWith('/api/')) report.apiRequests.push(method + ' ' + url.pathname)
    if (!['GET','HEAD'].includes(method)) report.writes.push(method + ' ' + url.pathname)
    if (url.origin !== origin || method !== 'GET' || !/^\/(demo|favicon\.(svg|ico)|assets\/[\w.-]+)$/.test(url.pathname)) return route.abort()
    result.staticRequests++
    await route.fulfill({ path: path.join(dist, url.pathname === '/demo' ? 'index.html' : url.pathname) })
  })
  await context.routeWebSocket(/.*/, socket => { report.externalRequests.push('websocket'); socket.close() })
  const page = await context.newPage()
  page.setDefaultTimeout(5000)
  page.on('pageerror', error => report.pageErrors.push(error.message))
  page.on('console', msg => { if (msg.type() === 'error') report.consoleErrors.push(msg.text()) })
  const keyboard = page.keyboard
  const drawer = page.getByRole('dialog', { name: 'Workspace Inspector' })
  const palette = page.getByRole('dialog', { name: '命令面板' })
  const input = palette.getByRole('combobox')
  const focused = async locator => assert.ok(await locator.evaluate(el => el === document.activeElement), `Expected focus: ${locator}`)
  async function layout(stage) {
    const issues = await page.evaluate(() => {
      const root = document.documentElement
      // Check components as well: the app baseline clips body overflow.
      return [root, ...document.querySelectorAll('.replay, .replay *, dialog, dialog *')].filter(el => {
        const box = el.getBoundingClientRect()
        return box.width && (box.right > innerWidth + 1 || box.left < -1 || (el.clientWidth && el.scrollWidth > el.clientWidth + 1))
      }).map(el => [el.tagName, el.className?.toString(), el.clientWidth, el.scrollWidth])
    })
    result.layoutChecks++
    if (issues.length) report.overflow.push({ width, stage, issues })
    assert.deepEqual(issues, [], `${width} ${stage}: ${JSON.stringify(issues)}`)
  }
  async function capture(stage) {
    const name = `${width}-${stage}.png`
    await page.screenshot({ path: path.join(out, name), fullPage: !stage.includes('drawer') && stage !== 'commands', animations: 'disabled' })
    result.screenshots.push(name)
  }
  try {
    await page.goto(origin + '/demo')
    await page.getByText('免登录交互演示模式（离线精选数据 · 零外部调用）', { exact: true }).waitFor()
    assert.equal(page.url(), origin + '/demo')
    const selectors = page.getByRole('navigation', { name: '演示场景' }).getByRole('button')
    assert.equal(await selectors.count(), 3)
    for (const [i, [id, expected, tab, evidence]] of scenes.entries()) {
      await selectors.nth(i).click()
      const article = page.locator(`[data-scene="${id}"]`)
      assert.ok((await article.innerText()).includes(expected))
      assert.equal(await selectors.nth(i).getAttribute('aria-pressed'), 'true')
      await layout(id); await capture(id)
      const trigger = article.getByRole('button', { name: '打开 Inspector' })
      await trigger.click(); await drawer.waitFor()
      assert.equal(await drawer.locator('[aria-selected=true]').getAttribute('id'), 'inspect-' + tab)
      assert.ok((await drawer.getByRole('tabpanel').innerText()).includes(evidence))
      if (width === 390) assert.equal((await drawer.boundingBox()).width, width)
      await capture(`${id}-drawer`)
      for (const key of ['router', 'grounding', 'security', 'sla']) {
        const button = drawer.locator(`#inspect-${key}`)
        await button.click()
        assert.equal(await button.getAttribute('aria-selected'), 'true')
        assert.ok(await drawer.locator('dd').count() >= 2)
        await layout(id + '-' + key); result.tabs++
      }
      await keyboard.press('ArrowRight'); await focused(drawer.locator('#inspect-router'))
      await keyboard.press('Escape'); await drawer.waitFor({ state: 'detached' }); await focused(trigger)
      result.scenes.push(id)
    }
    await page.evaluate(() => scrollTo(0,0))
    await keyboard.press('Control+k'); await input.waitFor(); await focused(input)
    await layout('commands'); await capture('commands')
    await keyboard.press('Shift+Tab'); await focused(palette.getByRole('button', { name: '关闭命令面板' }))
    await keyboard.press('Tab'); await focused(input)
    await input.fill('no-such-command'); await keyboard.press('Enter')
    await focused(input); assert.equal(await palette.getByRole('option').count(), 0)
    await input.fill('')
    await keyboard.press('ArrowUp'); assert.equal(await input.getAttribute('aria-activedescendant'), 'cmd-8')
    await keyboard.press('ArrowDown'); assert.equal(await input.getAttribute('aria-activedescendant'), 'cmd-0')
    await input.fill('cdng'); assert.equal(await palette.getByRole('option').count(), 1)
    assert.match(await palette.getByRole('option').innerText(), /Coding Agent/)
    await keyboard.press('Escape'); await palette.waitFor({ state: 'detached' })
    const shortcut = page.getByRole('button', { name: '打开命令面板' })
    await shortcut.click(); await input.fill('insp'); await keyboard.press('Enter')
    await drawer.waitFor(); await keyboard.press('Escape'); await drawer.waitFor({ state: 'detached' })
    await focused(shortcut)
    // Exercise actual route navigation without leaving the static, public route.
    await page.goto(origin + '/demo?from=keyboard')
    await shortcut.waitFor()
    await keyboard.press('Meta+k'); await input.fill('demo'); await keyboard.press('Enter')
    await palette.waitFor({ state: 'detached' }); await page.waitForURL(origin + '/demo')
    result.commands = 'PASS'
  } finally { await context.close() }
}
try {
  for (const [width,height] of [[1440,900],[1280,800],[390,844]]) await check(width,height)
  for (const key of ['pageErrors','consoleErrors','externalRequests','apiRequests','writes','overflow']) assert.deepEqual(report[key], [], key)
  report.status = 'PASS'
} catch (error) {
  report.failure = error.message
  throw error
} finally {
  await browser.close()
  report.finishedAt = new Date().toISOString()
  await fs.writeFile(path.join(out, 'report.json'), JSON.stringify(report, null, 2) + '\n')
  console.log(JSON.stringify(report))
}