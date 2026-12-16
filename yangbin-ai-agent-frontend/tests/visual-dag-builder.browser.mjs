import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { chromium } from 'playwright'

const frontend = fileURLToPath(new URL('../', import.meta.url))
const dist = path.join(frontend, 'dist')
const target = path.resolve(frontend, '../target')
const out = path.join(target, 'v110-f02-browser')
const catalog = JSON.parse(await fs.readFile(path.resolve(frontend, '../src/main/resources/work/catalog.json'), 'utf8'))
const fixture = JSON.parse(await fs.readFile(path.join(target, 'v110-f02-fixture.json'), 'utf8'))
const types = { '.html':'text/html', '.js':'text/javascript', '.css':'text/css', '.svg':'image/svg+xml', '.png':'image/png', '.ico':'image/x-icon' }
const origin = 'http://127.0.0.1:19202'
const executablePath = process.env.CHROME_EXECUTABLE_PATH
assert.ok(executablePath, 'Set CHROME_EXECUTABLE_PATH')
await fs.mkdir(out, { recursive: true })

const report = { status: 'FAIL', pageErrors: [], consoleErrors: [], externalRequests: [], viewports: [] }
const browser = await chromium.launch({ executablePath, headless: true, args: ['--no-first-run', '--disable-sync'] })

try {
  for (const width of [1440, 390]) {
    const context = await browser.newContext({ viewport: { width, height: 960 } })
    const page = await context.newPage()
    page.setDefaultTimeout(8000)
    page.on('pageerror', e => report.pageErrors.push(e.message))
    page.on('console', msg => { if (msg.type() === 'error') report.consoleErrors.push(msg.text()) })

    await context.route('**/*', async route => {
      const req = route.request()
      const url = new URL(req.url())
      const name = url.pathname
      if (url.origin !== origin) { report.externalRequests.push(url.origin); return route.abort('blockedbyclient') }
      const reply = (json, status = 200) => route.fulfill({ json, status, headers: { 'Cache-Control': 'no-store' } })
      if (name.startsWith('/api/')) {
        if (name === '/api/auth/me') return reply({ user: { id: 'c'.repeat(32), role: 'user', username: 'f02', csrf: 'csrf' } })
        if (name === '/api/ai/work/catalog') return reply(catalog)
        if (name.includes('/models')) return reply({ profiles: [], defaultModelId: 'system', systemEnabled: true, providers: [] })
        if (name === '/api/ai/work/runs' || name === '/api/ai/work/dag/runs' || name.includes('/conversations') || name === '/api/ai/coding/recent' || name === '/api/ai/work/evidence/recent-reports') return reply([])
        if (name === '/api/ai/work/dag/bundles/validate') return reply(fixture.validation)
        if (name === '/api/ai/work/dag/bundles/export') return reply(fixture.bundle)
        return reply({})
      }
      const file = path.extname(name) ? path.resolve(dist, '.' + name) : path.join(dist, 'index.html')
      return route.fulfill({ path: file, contentType: types[path.extname(file)] || 'application/octet-stream' })
    })

    await page.goto(origin + '/assistant?mode=work')
    await page.getByTestId('work-dag-entry').click()
    await page.getByTestId('dag-visual-toggle').click()
    const editor = page.getByTestId('visual-dag-editor')
    await editor.waitFor()
    await page.getByTestId('vde-validate').click()
    await editor.getByText('Kahn 校验通过').waitFor()
    await page.getByTestId('vde-add-researcher').click()
    await page.getByTestId('vde-tier-select').selectOption('pro')
    await page.screenshot({ path: path.join(out, `${width}-visual-dag.png`), animations: 'disabled' })
    await page.getByTestId('vde-apply').click()
    await page.locator('#dag-template').getByText('自定义可视化编排').waitFor({ state: 'attached' })
    const overflow = await page.evaluate(() => Math.max(0, document.documentElement.scrollWidth - innerWidth))
    assert.equal(overflow, 0)
    report.viewports.push({ width, overflow })
    await context.close()
  }
  for (const key of ['pageErrors', 'consoleErrors', 'externalRequests']) assert.deepEqual(report[key], [])
  report.status = 'PASS'
} finally {
  await browser.close()
  await fs.writeFile(path.join(out, 'report.json'), JSON.stringify(report, null, 2) + '\n')
}
