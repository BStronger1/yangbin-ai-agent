import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { chromium } from 'playwright'

const frontend = fileURLToPath(new URL('../', import.meta.url))
const dist = path.join(frontend, 'dist')
const target = path.resolve(frontend, '../target')
const out = path.join(target, 'v110-f05-browser')
const catalog = JSON.parse(await fs.readFile(path.resolve(frontend, '../src/main/resources/work/catalog.json'), 'utf8'))
const fixture = JSON.parse(await fs.readFile(path.join(target, 'v110-f05-fixture.json'), 'utf8'))
const types = { '.html':'text/html', '.js':'text/javascript', '.css':'text/css', '.svg':'image/svg+xml', '.png':'image/png', '.ico':'image/x-icon' }
const origin = 'http://127.0.0.1:19205'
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
      const url = new URL(route.request().url()), p = url.pathname
      if (url.origin !== origin) { report.externalRequests.push(url.origin); return route.abort('blockedbyclient') }
      const reply = (json, status = 200) => route.fulfill({ json, status, headers: { 'Cache-Control': 'no-store' } })
      if (p.startsWith('/api/')) {
        if (p === '/api/auth/me') return reply({ user: { id: '1'.repeat(32), role: 'user', username: 'f05', csrf: 'csrf' } })
        if (p === '/api/ai/work/catalog') return reply(catalog)
        if (p === '/api/ai/work/runs') return reply([])
        if (p === '/api/ai/research/sessions' && route.request().method() === 'GET') return reply([])
        if (p === '/api/ai/research/sessions' && route.request().method() === 'POST') return reply(fixture.session)
        return reply({})
      }
      const file = path.extname(p) ? path.resolve(dist, '.' + p) : path.join(dist, 'index.html')
      return route.fulfill({ path: file, contentType: types[path.extname(file)] || 'application/octet-stream' })
    })

    await page.goto(origin + '/work/weekly-report')
    await page.getByTestId('work-research-entry').click()
    await page.getByTestId('deep-research-panel').waitFor()
    await page.getByTestId('dr-run-btn').click()
    await page.getByTestId('dr-matrix').waitFor()
    await page.getByTestId('dr-faithfulness').waitFor()
    await page.screenshot({ path: path.join(out, `${width}-deep-research.png`), animations: 'disabled' })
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
