import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { chromium } from 'playwright'

// Real Chrome renders the production build; every page request is intercepted.
// These synthetic fixtures test the UI contract, not live traffic or model gains.
const frontend = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const workspace = path.resolve(frontend, '..')
const dist = path.join(frontend, 'dist')
// Generate this contract fixture by running FlywheelExportTest before this suite.
const javaFixture = await fs.readFile(path.resolve(process.env.FLYWHEEL_FIXTURE_PATH || path.join(workspace, 'target/flywheel-java-fixture.json')))
const out = path.resolve(process.env.EVIDENCE_DIR || path.join(workspace, 'target/wave3-flywheel-browser'))
assert.ok(out.startsWith(workspace + path.sep), 'Evidence must remain inside the worktree')
await fs.mkdir(out, { recursive: true })
// Later Java runs regenerate random fixture IDs. Pin the exact bytes used by
// this browser run beside its download so the evidence stays self-contained.
await fs.writeFile(path.join(out, 'source-java-fixture.json'), javaFixture)
const javaFixtureSha256 = createHash('sha256').update(javaFixture).digest('hex')
process.env.TEMP = process.env.TMP = path.join(out, 'browser-tmp')
await fs.mkdir(process.env.TEMP, { recursive: true })
const origin = 'http://127.0.0.1:19063'
const chrome = process.env.CHROME_EXECUTABLE_PATH || 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe'
await fs.access(chrome)
const browser = await chromium.launch({ executablePath: chrome, headless: true, args: ['--disable-background-networking', '--disable-component-update', '--no-first-run', '--disable-sync', '--metrics-recording-only'] })
const context = await browser.newContext({ viewport: { width: 1440, height: 1000 }, serviceWorkers: 'block', acceptDownloads: true })
const page = await context.newPage()
page.setDefaultTimeout(10000)
const checks = {}, errors = [], external = [], unknown = [], calls = []
const check = (name, value = true) => { assert.ok(value, name); checks[name] = true; console.log('CHECK ' + name) }
page.on('pageerror', error => errors.push({ type: 'page', message: error.message }))
page.on('console', message => { if (message.type() === 'error') errors.push({ type: 'console', message: message.text() }) })
let downloads = 0
page.on('download', () => downloads++)
const unsafe = 'PRIVATE_PROMPT_MUST_NOT_RENDER'
const stats = {
  totalEscalationFeedback: 4, retainedFeedbackCount: 4, duplicateFeedbackCount: 0, invalidTransitionCount: 0,
  failedTraceCount: 1, escalatedTraceCount: 2, traceCount: 2,
  escalationHotspots: [
    { intent: 'coding_debug_repair', originalTier: 'flash', requestedTier: 'pro', count: 3 },
    { intent: 'ocr_text_screenshot', originalTier: 'mm_ocr_text', requestedTier: 'mm_local_vlm', count: 1 },
  ],
  intentDistribution: [{ intent: 'coding_debug_repair', count: 3 }, { intent: 'ocr_text_screenshot', count: 1 }],
  escalationRateByTier: [
    { intent: 'coding_debug_repair', originalTier: 'flash', feedbackCount: 3, escalationCount: 3, escalationRate: 1 },
    { intent: 'ocr_text_screenshot', originalTier: 'mm_ocr_text', feedbackCount: 1, escalationCount: 1, escalationRate: 1 },
  ],
  denominator: 'retained_feedback_entries', retention: { feedbackLimit: 500, traceLimit: 200 },
}
const feedbackEntries = Array.from({ length: 4 }, (_, i) => ({
  recordedAt: 1796331600000 + i, requestId: String(i + 1).repeat(64), traceId: String(i + 5).repeat(64), budgetMode: 'balanced',
  originalTier: i < 3 ? 'flash' : 'mm_ocr_text', requestedTier: i < 3 ? 'pro' : 'mm_local_vlm',
  intent: i < 3 ? 'coding_debug_repair' : 'ocr_text_screenshot',
}))
const canonical = value => Array.isArray(value) ? value.map(canonical) : value && typeof value === 'object' ? Object.fromEntries(Object.keys(value).sort().map(key => [key, canonical(value[key])])) : value
const failedTraces = [
  { traceId: '5'.repeat(64), requestId: '1'.repeat(64), status: 'FAILED', intent: 'coding_debug_repair', originalTier: 'flash', requestedTier: 'pro', stepCount: 3, failedStepCount: 1, escalationCount: 1 },
  { traceId: '8'.repeat(64), requestId: '4'.repeat(64), status: 'SUCCEEDED', intent: 'ocr_text_screenshot', originalTier: 'mm_ocr_text', requestedTier: 'mm_local_vlm', stepCount: 2, failedStepCount: 0, escalationCount: 1 },
]
const bundle = { schemaVersion: 'flywheel-v1', redacted: true, exportedAt: '2026-12-04T00:00:00Z', feedbackEntries, failedTraces, flywheelStats: stats }
bundle.fingerprintSha256 = createHash('sha256').update(JSON.stringify(canonical(bundle))).digest('hex')
let mode = 'populated', exportMode = 'valid', delayedExport = null, releaseExport = null
await page.addInitScript(() => {
  const open = XMLHttpRequest.prototype.open, send = XMLHttpRequest.prototype.send
  XMLHttpRequest.prototype.open = function(method, url, ...rest) { this.__fixtureUrl = String(url); return open.call(this, method, url, ...rest) }
  XMLHttpRequest.prototype.send = function(body) {
    if (window.__failFlywheelOnce && this.__fixtureUrl.includes('/flywheel/export')) {
      window.__failFlywheelOnce = false
      queueMicrotask(() => this.dispatchEvent(new ProgressEvent('error')))
      return
    }
    return send.call(this, body)
  }
})
await context.route('**/*', async route => {
  const request = route.request(), url = new URL(request.url()), name = url.pathname
  if (url.origin !== origin) { external.push(request.url()); return route.abort('blockedbyclient') }
  if (name.startsWith('/api/')) {
    calls.push({ method: request.method(), path: name, query: url.search })
    const reply = data => route.fulfill({ json: data })
    if (name === '/api/auth/me') return reply({ user: { id: 'flywheel-owner', username: '离线飞轮验收', role: 'user', csrf: 'fixture' } })
    if (name === '/api/ai/governance') {
      const data = { day: '2026-12-04', timezone: 'Asia/Singapore', limits: { dailyRequests: 100, dailyTokens: 200000, accountConcurrency: 2 }, requests: 4, budgetChargedTokens: 500, knownTokens: 500, unknownUsageRequests: 0, active: 0, remainingTokens: 199500 }
      if (mode !== 'legacy') data.flywheelStats = mode === 'empty' ? { ...stats, totalEscalationFeedback: 0, failedTraceCount: 0, escalatedTraceCount: 0, escalationHotspots: [], intentDistribution: [] } : mode === 'unsafe' ? {
        ...stats,
        escalationHotspots: [...stats.escalationHotspots, { intent: unsafe, originalTier: 'flash', requestedTier: 'pro', count: 99 }, { intent: 'coding_debug_repair', originalTier: unsafe, requestedTier: 'pro', count: 99 }, { intent: 'coding_debug_repair', originalTier: 'pro', requestedTier: 'flash', count: 99 }, { intent: 'coding_debug_repair', originalTier: 'flash', requestedTier: 'pro', count: unsafe }],
        intentDistribution: [...stats.intentDistribution, { intent: unsafe, count: 99 }, { intent: 'coding_debug_repair', count: unsafe }], prompt: unsafe,
      } : stats
      return reply(data)
    }
    if (name === '/api/ai/governance/events' || name === '/api/ai/governance/traces') return reply([])
    if (name === '/api/ai/governance/traces/query' || name === '/api/ai/governance/analytics') return reply({})
    if (name === '/api/ai/manus/memory') return reply({ text: '' })
    if (name === '/api/ai/capabilities') return reply({ router: { enabled: false } })
    if (name === '/api/ai/governance/flywheel/export') {
      assert.equal(request.method(), 'GET')
      assert.equal(url.search, '', 'Export must not send an account override')
      if (exportMode === 'java-fixture') return route.fulfill({ body: javaFixture, contentType: 'application/json' })
      if (exportMode === 'delayed') {
        delayedExport?.()
        await new Promise(resolve => { releaseExport = resolve })
      }
      return reply(exportMode === 'unredacted' ? { ...bundle, redacted: false } : exportMode === 'wrong-schema' ? { ...bundle, schemaVersion: 'unknown' } : exportMode === 'bad-fingerprint' ? { ...bundle, fingerprintSha256: unsafe } : exportMode === 'missing-records' ? { ...bundle, feedbackEntries: null } : bundle)
    }
    unknown.push(name)
    return reply({})
  }
  const file = name.startsWith('/assets/') ? path.resolve(dist, '.' + name) : path.join(dist, 'index.html')
  assert.ok(file.startsWith(dist + path.sep))
  return route.fulfill({ body: await fs.readFile(file), contentType: ({ '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml' })[path.extname(file)] || 'application/octet-stream' })
})
const card = page.getByTestId('flywheel-insights')
const button = () => card.getByRole('button', { name: '导出脱敏飞轮包（JSON）', exact: true })
const refresh = async () => {
  await page.getByRole('button', { name: '刷新状态', exact: true }).click()
  await page.waitForFunction(() => document.querySelector('[data-testid="flywheel-insights"]')?.getAttribute('aria-busy') === 'false')
}
let status = 'FAILED'
try {
  await page.goto(origin + '/governance')
  await card.getByTestId('flywheel-feedback-count').waitFor()
  check('card-heading-and-retention', /在线反馈与路由进化飞轮/.test(await card.innerText()) && /当前保留记录 · 最多 500 条/.test(await card.innerText()))
  check('account-scoped-feedback-count', await card.getByTestId('flywheel-feedback-count').innerText() === '4')
  const pathText = (await card.locator('.flywheel-path').allTextContents()).join(' ').replace(/\s+/g, ' ')
  check('text-and-multimodal-upgrade-paths', /flash → pro/.test(pathText) && /mm_ocr_text → mm_local_vlm/.test(pathText))
  check('hotspot-intent-counts', await card.getByTestId('flywheel-hotspots').locator('li').count() === 2 && /代码调试与修复/.test(await card.getByTestId('flywheel-intents').innerText()) && /截图文字识别/.test(await card.getByTestId('flywheel-intents').innerText()))
  for (const width of [1440, 390]) {
    await page.setViewportSize({ width, height: width === 390 ? 844 : 1000 })
    await page.evaluate(() => Promise.all(document.getAnimations().map(animation => animation.finished.catch(() => {}))))
    await card.scrollIntoViewIfNeeded()
    const bounds = await card.locator('button,li,strong,code').evaluateAll(nodes => nodes.map(node => { const rect = node.getBoundingClientRect(); return { left: rect.left, right: rect.right } }))
    check(`no-overflow-${width}`, await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth) && bounds.every(rect => rect.left >= 0 && rect.right <= width))
    check(`card-visible-${width}`, await card.isVisible() && await button().isVisible())
    await card.screenshot({ path: path.join(out, `flywheel-card-${width}.png`), animations: 'disabled' })
    await page.screenshot({ path: path.join(out, `governance-${width}.png`), fullPage: true, animations: 'disabled' })
    const pending = page.waitForEvent('download')
    await button().click()
    const download = await pending
    assert.equal(download.suggestedFilename(), 'router-feedback-flywheel.json')
    const exported = JSON.parse(await fs.readFile(await download.path(), 'utf8'))
    assert.deepEqual(exported, bundle)
    check(`download-json-${width}`)
    await download.saveAs(path.join(out, `download-${width}.json`))
    check(`export-status-${width}`, /脱敏飞轮包已导出，包含完整性指纹/.test(await card.innerText()))
  }
  const { fingerprintSha256, ...unsigned } = bundle
  check('download-integrity-fingerprint', createHash('sha256').update(JSON.stringify(canonical(unsigned))).digest('hex') === fingerprintSha256)
  check('export-read-only-without-owner-override', calls.filter(call => call.path.endsWith('/flywheel/export')).length === 2 && calls.filter(call => call.path.endsWith('/flywheel/export')).every(call => call.method === 'GET' && !call.query))
  for (const invalid of ['unredacted', 'wrong-schema', 'bad-fingerprint', 'missing-records']) {
    exportMode = invalid
    await button().click()
    await card.getByRole('alert').waitFor()
    check(`rejects-${invalid}`, downloads === 2 && /脱敏飞轮包导出失败/.test(await card.innerText()))
  }
  exportMode = 'valid'
  await page.evaluate(() => { window.__failFlywheelOnce = true })
  await button().click()
  await card.getByRole('alert').waitFor()
  check('network-failure-recoverable', downloads === 2 && await button().isEnabled())
  await refresh()
  exportMode = 'delayed'
  const exportStarted = new Promise(resolve => { delayedExport = resolve })
  await button().click()
  await exportStarted
  check('pending-export-disables-duplicate-click', await card.getByRole('button', { name: '正在导出…', exact: true }).isDisabled())
  await refresh()
  const staleCompleted = page.waitForResponse(response => response.url().endsWith('/flywheel/export'))
  releaseExport()
  await staleCompleted
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))))
  check('refresh-discards-stale-export', downloads === 2 && await button().isEnabled() && !/脱敏飞轮包已导出/.test(await card.innerText()))
  exportMode = 'valid'
  mode = 'unsafe'
  await refresh()
  check('unsafe-metadata-and-invalid-paths-hidden', !(await card.innerHTML()).includes(unsafe) && await card.getByTestId('flywheel-hotspots').locator('li').count() === 2 && await card.getByTestId('flywheel-intents').locator('li').count() === 2)
  mode = 'empty'
  await refresh()
  check('empty-feedback-state', await card.getByTestId('flywheel-feedback-count').innerText() === '0' && /暂无升档反馈/.test(await card.innerText()) && /暂无热点意图/.test(await card.innerText()))
  check('empty-account-can-export', await button().isEnabled())
  mode = 'legacy'
  await refresh()
  check('legacy-summary-compatible', /当前服务尚未提供反馈飞轮统计/.test(await card.innerText()) && await button().isDisabled() && await page.getByTestId('latency-profiler').isVisible() && await page.getByTestId('trace-waterfall').isVisible())
  // Actual Java fixture includes floating-point JSON spellings covered by its SHA.
  // The browser must preserve every byte so Python verifies the downloaded bundle.
  mode = 'populated'
  exportMode = 'java-fixture'
  await refresh()
  const javaPending = page.waitForEvent('download')
  await button().click()
  const javaDownload = await javaPending
  const downloadBytes = await fs.readFile(await javaDownload.path())
  check('java-export-byte-preserved-through-browser', javaFixture.equals(downloadBytes))
  await javaDownload.saveAs(path.join(out, 'download-java-contract.json'))
  check('zero-console-and-page-errors', errors.length === 0)
  check('zero-unregistered-api-calls', unknown.length === 0)
  check('zero-external-requests', external.length === 0)
  status = 'PASSED'
} catch (error) {
  await fs.writeFile(path.join(out, 'failure.json'), JSON.stringify({ error: String(error), url: page.url(), errors, unknown }, null, 2))
  await page.screenshot({ path: path.join(out, 'failure.png'), animations: 'disabled' })
  throw error
} finally {
  releaseExport?.()
  await fs.writeFile(path.join(out, 'report.json'), JSON.stringify({ status, browser: 'real Chrome', executable: chrome, chromeVersion: browser.version(), viewportWidths: [1440, 390], passed: Object.keys(checks).length, failed: status === 'PASSED' ? 0 : 1, skipped: 0, checks, errors, unknown, external, downloads, javaFixture: { source: 'source-java-fixture.json', download: 'download-java-contract.json', sha256: javaFixtureSha256 }, paidModelRequests: 0, scope: 'Production Vue build with local intercepted fixtures; backend/Python contracts verified separately.' }, null, 2))
  await browser.close()
}
console.log(JSON.stringify({ status, passed: Object.keys(checks).length, failed: 0, skipped: 0 }))
