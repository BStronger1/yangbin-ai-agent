import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { chromium } from 'playwright'

const frontend = fileURLToPath(new URL('../', import.meta.url))
const dist = path.join(frontend, 'dist')
const target = path.resolve(frontend, '../target')
const out = path.join(target, 'v110-f01-browser')
const catalog = JSON.parse(await fs.readFile(path.resolve(frontend, '../src/main/resources/work/catalog.json'), 'utf8'))
const fixture = JSON.parse(await fs.readFile(path.join(target, 'v110-f01-fixture.json'), 'utf8'))
const types = { '.html':'text/html', '.js':'text/javascript', '.css':'text/css', '.svg':'image/svg+xml', '.png':'image/png', '.ico':'image/x-icon' }
const origin = 'http://127.0.0.1:19201'
const executablePath = process.env.CHROME_EXECUTABLE_PATH
assert.ok(executablePath, 'Set CHROME_EXECUTABLE_PATH to installed Chrome')
await fs.mkdir(out, { recursive: true })

const report = {
  status: 'FAIL',
  startedAt: new Date().toISOString(),
  pageErrors: [],
  consoleErrors: [],
  externalRequests: [],
  viewports: [],
}

const browser = await chromium.launch({
  executablePath,
  headless: true,
  args: ['--disable-background-networking', '--disable-component-update', '--disable-sync', '--no-first-run'],
})

try {
  for (const width of [1440, 390]) {
    const context = await browser.newContext({ viewport: { width, height: 960 } })
    const page = await context.newPage()
    page.setDefaultTimeout(8000)
    page.on('pageerror', e => report.pageErrors.push(e.message))
    page.on('console', msg => { if (msg.type() === 'error') report.consoleErrors.push(msg.text()) })

    let items = structuredClone(fixture.initial)
    await context.route('**/*', async route => {
      const req = route.request()
      const url = new URL(req.url())
      const name = url.pathname
      if (url.origin !== origin) {
        report.externalRequests.push(url.origin)
        return route.abort('blockedbyclient')
      }
      const reply = (json, status = 200) => route.fulfill({ json, status, headers: { 'Cache-Control': 'no-store' } })
      if (name.startsWith('/api/')) {
        if (name === '/api/auth/me') return reply({ user: { id: 'a'.repeat(32), role: 'user', username: 'f01', csrf: 'csrf' } })
        if (name === '/api/ai/capabilities') return reply({ router: { enabled: false } })
        if (name === '/api/ai/work/catalog') return reply(catalog)
        if (name.includes('/models')) return reply({ profiles: [], defaultModelId: 'system', systemEnabled: true, providers: [] })
        if (name.includes('/conversations')) return reply([])
        if (name === '/api/ai/coding/recent' || name === '/api/ai/work/evidence/recent-reports') return reply([])
        if (name === '/api/ai/artifacts' && req.method() === 'GET') return reply(items)
        if (name.endsWith('/patch') && req.method() === 'POST') {
          const input = req.postDataJSON()
          const targetItem = items[0]
          const prev = targetItem.revisions.at(-1).content
          const updatedContent = prev.replace(input.target, input.replacement)
          const nextRev = targetItem.currentRevision + 1
          targetItem.currentRevision = nextRev
          targetItem.revisions.push({
            revision: nextRev,
            content: updatedContent,
            sha256: 'patched',
            summary: input.summary || '局部修订',
            createdAtMs: Date.now(),
          })
          return reply(targetItem)
        }
        if (name.endsWith('/diff')) return reply(fixture.diff12)
        return reply({})
      }
      const file = path.extname(name) ? path.resolve(dist, '.' + name) : path.join(dist, 'index.html')
      return route.fulfill({ path: file, contentType: types[path.extname(file)] || 'application/octet-stream' })
    })

    await page.goto(origin + '/assistant?mode=chat')
    await page.getByTestId('assistant-artifacts-toggle').click()
    const drawer = page.getByTestId('artifact-canvas-drawer')
    await drawer.waitFor()

    const iframe = page.getByTestId('artifact-sandbox-frame')
    assert.equal(await iframe.getAttribute('sandbox'), 'allow-scripts')
    assert.equal(await iframe.getAttribute('referrerpolicy'), 'no-referrer')

    await page.getByTestId('artifact-tab-source').click()
    await page.getByTestId('artifact-source-view').waitFor()
    await page.getByTestId('artifact-tab-diff').click()
    await page.getByTestId('artifact-diff-view').waitFor()
    await page.getByTestId('artifact-tab-preview').click()

    await page.getByTestId('artifact-patch-target').fill('Latency')
    await page.getByTestId('artifact-patch-replacement').fill('Router Latency')
    await page.getByTestId('artifact-patch-submit').click()
    await drawer.getByText('已生成版本 v3').waitFor()

    await page.evaluate(() => document.fonts.ready)
    await page.screenshot({ path: path.join(out, `${width}-artifacts.png`), animations: 'disabled' })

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
