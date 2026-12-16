import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { chromium } from 'playwright'

// Real Chrome + production dist, with requests intercepted using the MockMvc fixture.
const frontend = fileURLToPath(new URL('../', import.meta.url))
const dist = path.join(frontend, 'dist')
const target = path.resolve(frontend, '../target')
const out = path.join(target, 'v100-iter11-browser')
const fixture = JSON.parse(await fs.readFile(path.join(target, 'v100-iter11-fixture.json'), 'utf8'))
const origin = 'http://127.0.0.1:19111'
const executablePath = process.env.CHROME_EXECUTABLE_PATH
assert.ok(executablePath, 'Set CHROME_EXECUTABLE_PATH to installed Chrome')
await fs.mkdir(out, { recursive: true })
const report = { status: 'FAIL', startedAt: new Date().toISOString(), source: 'production dist + EvalStudioServiceTest MockMvc fixture',
  pageErrors: [], consoleErrors: [], externalRequests: [], contractErrors: [], viewports: [] }
const browser = await chromium.launch({ executablePath, headless: true,
  args: ['--disable-background-networking', '--disable-component-update', '--disable-sync', '--no-first-run', '--metrics-recording-only'] })
report.chrome = browser.version()
try {
  for (const width of [1440, 390]) {
    const context = await browser.newContext({ viewport: { width, height: 1000 }, serviceWorkers: 'block' })
    const page = await context.newPage()
    page.setDefaultTimeout(8000)
    page.on('pageerror', e => report.pageErrors.push(e.message))
    page.on('console', msg => { if (msg.type() === 'error') report.consoleErrors.push(msg.text()) })
    const view = { width, requests: [], states: [] }
    report.viewports.push(view)
    const sets = [], runs = []
    await context.route('**/*', async route => {
      const req = route.request(), url = new URL(req.url()), name = url.pathname
      if (url.origin !== origin) { report.externalRequests.push(url.origin); return route.abort('blockedbyclient') }
      const reply = json => route.fulfill({ json, headers: { 'Cache-Control': 'no-store' } })
      try {
        if (name.startsWith('/api/ai/eval/')) {
          assert.equal(url.search, '')
          const key = `${req.method()} ${name.slice('/api/ai/eval/'.length)}`
          view.requests.push(key)
          if (key === 'GET datasets') return reply(sets)
          if (key === 'GET runs') return reply(runs)
          assert.equal(req.headers()['x-csrf-token'], 'fixture')
          const input = req.postDataJSON()
          if (key === 'POST datasets/freeze') {
            assert.deepEqual(input, {})
            sets.push(fixture.dataset)
            return reply(fixture.dataset)
          }
          assert.equal(key, 'POST runs/ab')
          assert.equal(sets.length, 1)
          const run = fixture[input.candidateConfig]
          assert.deepEqual(input, { datasetId: sets[0].datasetId, baselineConfig: 'STANDARD', candidateConfig: run.info.candidateConfig })
          runs.unshift(run.info)
          return reply(run)
        }
        if (name === '/api/auth/me') return reply({ user: { id: 'a'.repeat(32), role: 'user', username: '离线验收', csrf: 'fixture' } })
        if (name === '/api/ai/governance') return reply({ limits: { dailyRequests: 100, dailyTokens: 10000, accountConcurrency: 2 }, requests: 24 })
        if (name.endsWith('/governance/traces/query')) return reply({ totalMatched: 0, items: [], availableFacets: {} })
        if (name.endsWith('/governance/events') || name.endsWith('/governance/traces')) return reply([])
        if (name === '/api/ai/capabilities') return reply({ router: { enabled: false } })
        if (name.startsWith('/api/')) return reply({})
        const file = name === '/governance' ? path.join(dist, 'index.html') : path.resolve(dist, '.' + name)
        assert.ok(file.startsWith(dist + path.sep))
        return route.fulfill({ path: file })
      } catch (err) {
        report.contractErrors.push(`${name}: ${err.message}`)
        return route.abort()
      }
    })
    await page.goto(origin + '/governance')
    const card = page.getByTestId('eval-studio')
    await card.waitFor()
    assert.equal(await card.evaluate(el => el.open), false)
    assert.deepEqual(view.requests, [])
    await card.locator('summary').click()
    await card.getByText('暂无评测集', { exact: false }).waitFor()
    await card.getByRole('button', { name: '冻结当前 Trace 为评测集' }).click()
    await card.getByText(`${fixture.dataset.datasetSha256.slice(0, 12)} · n=24`).waitFor()
    assert.ok(await card.getByRole('radio').isChecked())
    for (const [candidate, verdict] of [['ECONOMY', 'PROMOTE'], ['AUDIT_ONLY', 'REJECT_REGRESSION'], ['STANDARD', 'INCONCLUSIVE']]) {
      await card.getByLabel('Candidate', { exact: true }).selectOption(candidate)
      await card.getByRole('button', { name: '启动离线 A/B 评测' }).click()
      const badge = card.getByTestId('eval-verdict').filter({ hasText: verdict })
      await badge.waitFor()
      assert.ok(await badge.evaluate((el, v) => el.classList.contains(v), verdict))
      assert.equal(await card.locator('tbody tr').count(), 5)
      assert.equal(await card.locator('.axis i').count(), 2)
      assert.equal(await card.locator('.test b').innerText(), candidate === 'AUDIT_ONLY' ? '0.03125' : '1')
      if (candidate === 'ECONOMY') assert.match(await card.innerText(), /-25.00%/)
      if (candidate === 'AUDIT_ONLY') assert.deepEqual(await card.locator('tr').filter({ hasText: '安全命中' }).locator('td').allTextContents(), ['6', '0'])
      await page.evaluate(() => document.fonts.ready)
      const screenshot = `${width}-${verdict}.png`
      await card.screenshot({ path: path.join(out, screenshot), animations: 'disabled' })
      const geometry = await card.evaluate(el => {
        const bounds = el.getBoundingClientRect()
        const issues = []
        for (const item of el.querySelectorAll('button,select,td,th,small,strong,summary,.interval,.controls,.heading,.config,.sets')) {
          const r = item.getBoundingClientRect()
          if (r.left < bounds.left - 1 || r.right > bounds.right + 1 || item.scrollWidth > item.clientWidth + 1 || item.scrollHeight > item.clientHeight + 1)
            issues.push(item.tagName + ':' + item.className)
        }
        return { overflow: Math.max(0, document.documentElement.scrollWidth - innerWidth, bounds.right - innerWidth, -bounds.left, el.scrollWidth - el.clientWidth), issues }
      })
      view.states.push({ verdict, screenshot, ...geometry })
      assert.deepEqual(geometry, { overflow: 0, issues: [] })
    }
    assert.equal(view.requests.filter(r => r === 'POST runs/ab').length, 3)
    await card.locator('summary').click()
    await card.locator('article').waitFor({ state: 'detached' })
    await card.locator('summary').click()
    await card.getByLabel(/回放记录/).selectOption(fixture.ECONOMY.info.runId)
    await card.getByTestId('eval-verdict').filter({ hasText: 'PROMOTE' }).waitFor()
    await context.close()
  }
  for (const key of ['externalRequests', 'pageErrors', 'consoleErrors', 'contractErrors']) assert.deepEqual(report[key], [])
  report.status = 'PASS'
} finally {
  await browser.close()
  await fs.writeFile(path.join(out, 'report.json'), JSON.stringify(report, null, 2) + '\n')
  console.log(JSON.stringify(report))
}