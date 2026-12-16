import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { chromium } from 'playwright'

const frontend = fileURLToPath(new URL('../', import.meta.url))
const dist = path.join(frontend, 'dist')
const target = path.resolve(frontend, '../target')
const out = path.join(target, 'v110-f06-browser')
const fixture = JSON.parse(await fs.readFile(path.join(target, 'v110-f06-fixture.json'), 'utf8'))
const types = { '.html':'text/html', '.js':'text/javascript', '.css':'text/css', '.svg':'image/svg+xml', '.png':'image/png', '.ico':'image/x-icon' }
const origin = 'http://127.0.0.1:19206'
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

    let jobs = [fixture.dlqJob]
    await context.route('**/*', async route => {
      const url = new URL(route.request().url()), p = url.pathname
      if (url.origin !== origin) { report.externalRequests.push(url.origin); return route.abort('blockedbyclient') }
      const reply = (json, status = 200) => route.fulfill({ json, status, headers: { 'Cache-Control': 'no-store' } })
      if (p.startsWith('/api/')) {
        if (p === '/api/auth/me') return reply({ user: { id: '3'.repeat(32), role: 'user', username: 'f06', csrf: 'csrf' } })
        if (p === '/api/ai/governance') return reply({ limits: { dailyRequests: 100, dailyTokens: 10000, accountConcurrency: 2 }, requests: 5 })
        if (p === '/api/ai/capabilities') return reply({ router: { enabled: false } })
        if (p.endsWith('/governance/traces/query')) return reply({ totalMatched: 0, items: [], availableFacets: {} })
        if (p.endsWith('/governance/events') || p.endsWith('/governance/traces')) return reply([])
        if (p === '/api/ai/scheduler/capabilities') return reply({ enabled: false, maxUsdPerRunCap: 2.0 })
        if (p === '/api/ai/scheduler/jobs' && route.request().method() === 'GET') return reply(jobs)
        if (p.endsWith('/replay') && route.request().method() === 'POST') { jobs = [fixture.replayedJob]; return reply(fixture.replayedJob) }
        return reply({})
      }
      const file = path.extname(p) ? path.resolve(dist, '.' + p) : path.join(dist, 'index.html')
      return route.fulfill({ path: file, contentType: types[path.extname(file)] || 'application/octet-stream' })
    })

    await page.goto(origin + '/governance')
    const card = page.getByTestId('autonomous-jobs-card')
    await card.waitFor()
    await card.getByTestId('sched-replay').click()
    await card.getByText('已激活死信任务').waitFor()
    await page.screenshot({ path: path.join(out, `${width}-scheduler.png`), animations: 'disabled' })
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
