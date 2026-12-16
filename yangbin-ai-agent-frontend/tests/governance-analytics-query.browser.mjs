import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { chromium } from 'playwright'

// Production Vue assets in real installed Chrome. All browser requests are intercepted;
// fixtures establish UI behavior, while Java tests establish calculations and owner isolation.
const frontend = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const worktree = path.dirname(frontend)
const dist = path.join(frontend, 'dist')
const out = path.resolve(process.env.EVIDENCE_DIR || path.join(frontend, 'tmp/wave8-governance-analytics'))
assert.ok(out.startsWith(worktree + path.sep), 'Keep evidence within the assigned worktree')
await fs.mkdir(out, { recursive: true })
process.env.TEMP = process.env.TMP = path.join(out, 'browser-tmp')
await fs.mkdir(process.env.TEMP, { recursive: true })
// Generate these once with GovernanceAnalyticsAndQueryTest and -Dwave8.exportBrowserFixture=true.
const javaJson = await fs.readFile(path.join(worktree, 'target/analytics-java-fixture.json'))
const javaCsv = await fs.readFile(path.join(worktree, 'target/analytics-java-fixture.csv'))
await fs.writeFile(path.join(out, 'source-java-fixture.json'), javaJson)
await fs.writeFile(path.join(out, 'source-java-fixture.csv'), javaCsv)
const chrome = process.env.CHROME_EXECUTABLE_PATH || 'C:/Program Files/Google/Chrome/Application/chrome.exe'
await fs.access(chrome)
const origin = 'http://127.0.0.1:19088'
const canonical = value => Array.isArray(value) ? value.map(canonical) : value && typeof value === 'object' ? Object.fromEntries(Object.keys(value).sort().map(key => [key, canonical(value[key])])) : value
const spans = [
  { spanId: 'router', kind: 'router', name: 'route', offsetMs: 0, durationMs: 50, status: 'SUCCEEDED', meta: { tier: 'flash', latencyMs: 50 } },
  { spanId: 'planner', kind: 'llm', name: 'dag_planner', offsetMs: 50, durationMs: 100, status: 'SUCCEEDED', meta: {} },
  { spanId: 'researcher', kind: 'llm', name: 'dag_researcher', offsetMs: 150, durationMs: 600, status: 'SUCCEEDED', meta: { ttftMs: 75 } },
  { spanId: 'analyst', kind: 'llm', name: 'dag_analyst', offsetMs: 150, durationMs: 400, status: 'SUCCEEDED', meta: {} },
  { spanId: 'verify', kind: 'verify', name: 'dag_verifier', offsetMs: 750, durationMs: 200, status: 'FAILED', meta: {} },
  { spanId: 'pii', kind: 'pii_guard', name: 'safety_guard', offsetMs: 950, durationMs: 100, status: 'SUCCEEDED', meta: {} },
  { spanId: 'visual', kind: 'visual_check', name: 'visual_check', offsetMs: 1050, durationMs: 150, status: 'SUCCEEDED', meta: {} },
]
const traces = [
  { traceId: 'a'.repeat(32), status: 'FAILED', routerTier: 'flash', taskType: 'work', failureCategory: 'verification_failed', durationMs: 1200, model: 'fixture-model', provider: 'local', spans },
  { traceId: 'b'.repeat(32), status: 'SUCCEEDED', routerTier: 'flash', taskType: 'coding', durationMs: 400, model: 'fixture-model', spans: [{ ...spans[4], offsetMs: 300, durationMs: 100, name: 'verify', status: 'SUCCEEDED' }] },
  { traceId: 'c'.repeat(32), status: 'FAILED', routerTier: 'local', taskType: 'rag', failureCategory: 'retrieval_error', durationMs: 80, model: 'fixture-model', spans: [{ spanId: 'rag', kind: 'rag', name: 'retrieve', offsetMs: 0, durationMs: 80, status: 'FAILED' }] },
  { traceId: 'd'.repeat(32), status: 'UNKNOWN', taskType: 'model_call', durationMs: 0, spans: [] },
]
const analytics = {
  totalSamples: 4,
  byRouterTier: [
    { routerTier: 'flash', count: 2, successRate: 0.5, p50DurationMs: 800, p95DurationMs: 1160, p50TtftMs: 75, avgRouterDurationMs: 50 },
    { routerTier: 'local', count: 1, successRate: 0, p50DurationMs: 80, p95DurationMs: 80, p50TtftMs: null, avgRouterDurationMs: null },
    { routerTier: 'unknown', count: 1, successRate: 0, p50DurationMs: null, p95DurationMs: null, p50TtftMs: null, avgRouterDurationMs: null },
  ],
  byTaskType: [{ taskType: 'work', count: 1, successRate: 0, p50DurationMs: 1200 }],
  failureBreakdown: [{ failureCategory: 'verification_failed', count: 1 }, { failureCategory: 'retrieval_error', count: 1 }],
  spanKindStats: [
    { spanKind: 'llm', count: 13, durationSampleCount: 3, totalDurationMs: 1100, failedCount: 0, avgDurationMs: 366.7 },
    { spanKind: 'verify', count: 2, failedCount: 1, avgDurationMs: 150 },
    { spanKind: 'pii_guard', count: 1, failedCount: 0, avgDurationMs: 100 },
    { spanKind: 'visual_check', count: 1, failedCount: 0, avgDurationMs: 150 },
    { spanKind: 'rag', count: 1, failedCount: 1, avgDurationMs: 80 },
  ],
  dagSummary: { dagTaskCount: 1, candidateDagTaskCount: 1, avgConcurrency: 1.4444444444444444, avgSavedDurationMs: 400, observationalEstimate: true },
}
const bundle = { schemaVersion: 'analytics-v1', redacted: true, analytics, fingerprintSpec: 'SHA-256 of UTF-8 compact JSON, recursively sorted object keys, excluding fingerprintSha256' }
bundle.fingerprintSha256 = createHash('sha256').update(JSON.stringify(canonical(bundle))).digest('hex')
const jsonText = JSON.stringify(canonical(bundle))
const csvText = '"section","dimension","count","successRate"\r\n"routerTier","flash","2","0.5"\r\n"safety-fixture","\'=SUM(1,1)","0",""\r\n'
const errors = [], external = [], unknown = [], calls = [], checks = {}, screenshots = []
const check = (name, value = true) => { assert.ok(value, name); checks[name] = true; console.log('CHECK ' + name) }
const browser = await chromium.launch({ executablePath: chrome, headless: true, args: ['--disable-background-networking', '--disable-component-update', '--no-first-run', '--disable-sync', '--metrics-recording-only'] })
let status = 'FAILED', currentPage, downloads = 0
try {
  for (const width of [1440, 390]) {
    const context = await browser.newContext({ viewport: { width, height: 1000 }, serviceWorkers: 'block', acceptDownloads: true })
    const page = currentPage = await context.newPage()
    page.setDefaultTimeout(10000)
    page.on('pageerror', error => errors.push(`${width}: ${error.message}`))
    page.on('console', message => { if (message.type() === 'error') errors.push(`${width}: ${message.text()}`) })
    page.on('download', () => downloads++)
    // Inject HTTP status contracts at the XHR boundary, without producing intentional
    // browser network-console errors. The main scenarios still intercept real requests.
    await page.addInitScript(() => {
      const open = XMLHttpRequest.prototype.open, send = XMLHttpRequest.prototype.send
      XMLHttpRequest.prototype.open = function(method, url, ...rest) { this.__wave8url = String(url); return open.call(this, method, url, ...rest) }
      XMLHttpRequest.prototype.send = function(body) {
        if (window.__wave8QueryStatus && this.__wave8url.includes('/governance/traces/query')) {
          const status = window.__wave8QueryStatus; window.__wave8QueryStatus = 0
          Object.defineProperties(this, { status: { value: status }, statusText: { value: 'Synthetic status contract' }, responseText: { value: '{}' }, responseURL: { value: this.__wave8url }, readyState: { value: 4 } })
          this.getAllResponseHeaders = () => 'content-type: application/json\r\n'
          queueMicrotask(() => this.dispatchEvent(new ProgressEvent('loadend')))
          return
        }
        return send.call(this, body)
      }
    })
    let mode = 'normal', exportMode = 'valid', delayedQuery, releaseQuery, delayedExport, releaseExport
    const currentTraces = () => mode === 'empty' ? [] : mode === 'pagination' ? Array.from({ length: 53 }, (_, index) => ({ ...traces[1], traceId: String(index).padStart(32, '0') })) : mode === 'legacy' ? traces.map(({ routerTier, failureCategory, ...item }) => item) : traces
    await context.route('**/*', async route => {
      const request = route.request(), url = new URL(request.url()), name = url.pathname
      if (url.origin !== origin) { external.push(request.url()); return route.abort('blockedbyclient') }
      const reply = data => route.fulfill({ json: data })
      if (name.startsWith('/api/')) {
        calls.push({ width, method: request.method(), path: name, query: url.search })
        if (name === '/api/auth/me') return reply({ user: { id: 'analytics-owner', username: '离线诊断验收', role: 'user', csrf: 'fixture' } })
        if (name === '/api/ai/governance') return reply({ day: '2026-12-04', timezone: 'UTC', limits: { dailyRequests: 100, dailyTokens: 10000, accountConcurrency: 2 }, requests: 4, budgetChargedTokens: 400, knownTokens: 400, unknownUsageRequests: 0, active: 0, remainingTokens: 9600 })
        if (name === '/api/ai/governance/events') return reply([])
        if (name === '/api/ai/manus/memory') return reply({ text: '' })
        if (name === '/api/ai/capabilities') return reply({ router: { enabled: false } })
        if (name === '/api/ai/governance/traces') return reply(currentTraces())
        if (name === '/api/ai/governance/traces/query') {
          assert.ok(!url.searchParams.has('ownerId') && !url.searchParams.has('owner'))
          if (mode === 'legacy') return reply({}) // Historical responses omit new contract fields.
          const input = Object.fromEntries(url.searchParams), source = currentTraces()
          const selected = source.filter(item => (!input.status || item.status === input.status) && (!input.routerTier || (item.routerTier || 'unknown') === input.routerTier) && (!input.spanKind || item.spans.some(span => span.kind === input.spanKind)) && (!input.taskType || item.taskType === input.taskType) && (!input.failureCategory || item.failureCategory === input.failureCategory) && Number(item.durationMs) >= Number(input.minDurationMs || 0))
          const limit = Number(input.limit || 50), offset = Number(input.offset || 0)
          if (mode === 'delayed' && input.status === 'FAILED') { delayedQuery?.(); await new Promise(resolve => { releaseQuery = resolve }) }
          return reply({ totalMatched: selected.length, returnedCount: selected.slice(offset, offset + limit).length, offset, limit, availableFacets: { statuses: ['SUCCEEDED', 'FAILED', 'UNKNOWN'], tiers: ['flash', 'local', 'unknown'], taskTypes: ['work', 'coding', 'rag', 'model_call'], failureCategories: ['verification_failed', 'retrieval_error'], spanKinds: ['llm', 'verify', 'pii_guard', 'rag', 'visual_check'] }, items: selected.slice(offset, offset + limit) })
        }
        if (name === '/api/ai/governance/analytics') return reply(mode === 'legacy' ? {} : mode === 'empty' ? { byRouterTier: [], byTaskType: [], failureBreakdown: [], spanKindStats: [], dagSummary: { dagTaskCount: 0, avgConcurrency: 0, avgSavedDurationMs: 0 } } : analytics)
        if (name === '/api/ai/governance/analytics/export') {
          assert.equal(request.method(), 'GET'); assert.deepEqual([...url.searchParams.keys()], ['format'])
          if (exportMode === 'java') return route.fulfill({ body: url.searchParams.get('format') === 'csv' ? javaCsv : javaJson, contentType: url.searchParams.get('format') === 'csv' ? 'text/csv' : 'application/json' })
          if (exportMode === 'delayed') { delayedExport?.(); await new Promise(resolve => { releaseExport = resolve }) }
          if (url.searchParams.get('format') === 'csv') return route.fulfill({ body: csvText, contentType: 'text/csv;charset=utf-8' })
          return route.fulfill({ body: exportMode === 'invalid' ? JSON.stringify({ ...bundle, redacted: false }) : jsonText, contentType: 'application/json;charset=utf-8' })
        }
        if (name.startsWith('/api/ai/governance/traces/')) return reply(currentTraces().find(item => name.endsWith('/' + item.traceId)) || {})
        unknown.push(`${request.method()} ${name}`); return reply({})
      }
      const relative = decodeURIComponent(name).replace(/^\/+/, '')
      let file = path.resolve(dist, relative)
      assert.ok(file === dist || file.startsWith(dist + path.sep))
      if (!(await fs.stat(file).catch(() => null))?.isFile()) file = path.join(dist, 'index.html')
      return route.fulfill({ body: await fs.readFile(file), contentType: ({ '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.ico': 'image/x-icon', '.svg': 'image/svg+xml' })[path.extname(file)] || 'application/octet-stream' })
    })
    const engine = page.getByTestId('governance-analytics'), card = page.getByTestId('trace-waterfall'), rows = card.getByTestId('trace-row')
    const idle = () => page.waitForFunction(() => document.querySelector('[data-testid="governance-analytics"]')?.getAttribute('aria-busy') === 'false')
    const refresh = async () => { await page.getByRole('button', { name: '刷新状态', exact: true }).click(); await page.waitForFunction(() => !document.querySelector('main.workspace')?.textContent.includes('读取中…')); await idle() }
    const matches = async count => { await idle(); assert.match(await engine.getByTestId('trace-match-count').innerText(), new RegExp(`匹配 ${count} 条`)) }
    await page.goto(origin + '/governance')
    await engine.getByTestId('analytics-tier-table').waitFor(); await matches(4)
    check(`initial-query-and-cards-${width}`, await rows.count() === 4 && /50.0%/.test(await engine.innerText()) && /verification_failed/.test(await engine.getByTestId('analytics-failures').innerText()) && /400 ms/.test(await engine.getByTestId('analytics-dag').innerText()))
    for (const [label, value, remaining] of [['任务状态', 'FAILED', 2], ['路由档位', 'flash', 1], ['Span 阶段', 'pii_guard', 1]]) { await engine.getByLabel(label, { exact: true }).selectOption(value); await matches(remaining) }
    await engine.getByLabel('最小耗时（ms）', { exact: true }).fill('1000'); await matches(1)
    await engine.getByLabel('任务类型', { exact: true }).selectOption('work'); await matches(1)
    await engine.getByLabel('失败根因', { exact: true }).selectOption('verification_failed'); await matches(1)
    check(`six-dimensional-query-${width}`, calls.some(call => call.width === width && call.path.endsWith('/query') && ['status=FAILED', 'routerTier=flash', 'spanKind=pii_guard', 'minDurationMs=1000', 'taskType=work', 'failureCategory=verification_failed'].every(part => call.query.includes(part))))
    await rows.first().click(); await card.getByTestId('dag-parallel-badge').waitFor()
    check(`parallel-dag-markers-${width}`, await card.getByTestId('parallel-span-badge').count() === 2)
    const geometry = await card.locator('[data-testid="waterfall-span"]').evaluateAll(nodes => nodes.filter(node => /dag_researcher|dag_analyst/.test(node.textContent)).map(node => ({ left: node.querySelector('.waterfall-bar').style.left, width: node.querySelector('.waterfall-bar').style.width })))
    assert.ok(geometry.length === 2 && geometry.every(item => Number.parseFloat(item.left) === 12.5) && Number.parseFloat(geometry[0].width) === 50 && Math.abs(Number.parseFloat(geometry[1].width) - 100 / 3) < 0.001); check(`real-offset-parallel-geometry-${width}`)
    check(`running-spans-do-not-inflate-duration-share-${width}`, /63.6%/.test(await engine.getByTestId('analytics-spans').innerText()))
    check(`stage-share-and-observational-label-${width}`, /并行阶段可重叠/.test(await engine.getByTestId('analytics-spans').innerText()) && /观测估算值/.test(await engine.getByTestId('analytics-dag').innerText()))
    check(`no-horizontal-overflow-${width}`, await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth))
    const boxes = await engine.locator('select,input,button,table,.diagnostic-card').evaluateAll(nodes => nodes.map(node => { const box = node.getBoundingClientRect(); return { left: box.left, right: box.right } }))
    check(`controls-within-viewport-${width}`, boxes.every(box => box.left >= 0 && box.right <= width))
    await engine.scrollIntoViewIfNeeded()
    const screenshot = path.join(out, `governance-analytics-${width}.png`); await page.screenshot({ path: screenshot, fullPage: true, animations: 'disabled' }); screenshots.push(screenshot)
    await card.getByTestId('trace-detail').scrollIntoViewIfNeeded()
    const waterfallScreenshot = path.join(out, `governance-dag-waterfall-${width}.png`); await page.screenshot({ path: waterfallScreenshot, animations: 'disabled' }); screenshots.push(waterfallScreenshot)
    for (const format of ['csv', 'json']) {
      const pending = page.waitForEvent('download'); await engine.getByRole('button', { name: `导出脱敏 ${format.toUpperCase()}`, exact: true }).click(); const download = await pending
      assert.equal(download.suggestedFilename(), `governance-analytics.${format}`)
      const bytes = await fs.readFile(await download.path(), 'utf8'); assert.equal(bytes, format === 'csv' ? csvText : jsonText)
      await download.saveAs(path.join(out, `download-${width}.${format}`)); check(`download-${format}-exact-bytes-${width}`)
      if (format === 'json') { const { fingerprintSha256, ...unsigned } = JSON.parse(bytes); check(`json-sha256-consistent-${width}`, createHash('sha256').update(JSON.stringify(canonical(unsigned))).digest('hex') === fingerprintSha256) }
      else check(`csv-formula-escape-preserved-${width}`, bytes.includes('"\'=SUM(1,1)"'))
    }
    exportMode = 'java'
    for (const format of ['csv', 'json']) {
      const pending = page.waitForEvent('download'); await engine.getByRole('button', { name: `导出脱敏 ${format.toUpperCase()}`, exact: true }).click(); const download = await pending
      const bytes = await fs.readFile(await download.path()); check(`real-java-${format}-byte-preserved-${width}`, bytes.equals(format === 'csv' ? javaCsv : javaJson))
      await download.saveAs(path.join(out, `download-java-${width}.${format}`))
      if (format === 'json') {
        const text = bytes.toString('utf8'), { fingerprintSha256 } = JSON.parse(text)
        const unsigned = text.replace(/,"fingerprintSha256":"[a-f0-9]{64}"/, '')
        check(`real-java-json-sha256-${width}`, createHash('sha256').update(unsigned).digest('hex') === fingerprintSha256)
      }
    }
    exportMode = 'invalid'; const beforeInvalid = downloads
    await engine.getByRole('button', { name: '导出脱敏 JSON', exact: true }).click(); await engine.getByRole('alert').waitFor()
    check(`reject-unredacted-report-${width}`, downloads === beforeInvalid)
    exportMode = 'valid'
    await engine.getByLabel('最小耗时（ms）', { exact: true }).fill('86400001'); await engine.getByText('最小耗时须为 0 至 86400000 之间的整数。', { exact: true }).waitFor()
    check(`bound-validation-${width}`)
    await engine.getByRole('button', { name: '重置筛选', exact: true }).click(); await matches(4)
    check(`reset-clears-filters-and-detail-${width}`, await card.getByTestId('trace-detail').count() === 0 && await engine.getByLabel('任务状态', { exact: true }).inputValue() === '' && await engine.getByLabel('最小耗时（ms）', { exact: true }).inputValue() === '')
    await page.evaluate(() => { window.__wave8QueryStatus = 500 })
    await engine.getByRole('button', { name: '重置筛选', exact: true }).click(); await matches(4)
    check(`legacy-dynamic-route-500-contract-fallback-${width}`, /历史接口兼容/.test(await engine.innerText()) && await rows.count() === 4)
    await page.evaluate(() => { window.__wave8QueryStatus = 503 })
    await engine.getByRole('button', { name: '重置筛选', exact: true }).click(); await matches(0)
    check(`query-503-contract-zero-count-and-error-${width}`, /轨迹查询暂不可用/.test(await engine.innerText()) && await rows.count() === 0)
    await engine.getByRole('button', { name: '重置筛选', exact: true }).click(); await matches(4)
    await engine.getByLabel('Span 阶段', { exact: true }).selectOption('visual_check'); await matches(1)
    await engine.getByLabel('Span 阶段', { exact: true }).selectOption('rag'); await matches(1)
    check(`visual-check-and-rag-filters-${width}`, (await rows.first().innerText()).includes('c'.repeat(32)))
    await engine.getByRole('button', { name: '重置筛选', exact: true }).click(); await matches(4)
    await card.getByRole('button', { name: '仅看异常（失败/未知）', exact: true }).click(); check(`legacy-abnormal-toggle-${width}`, await rows.count() === 3)
    await card.getByRole('button', { name: '全部任务', exact: true }).click()
    mode = 'pagination'; await refresh(); await matches(53)
    check(`pagination-first-page-${width}`, await rows.count() === 50)
    await engine.getByRole('button', { name: '下一页', exact: true }).click(); await idle()
    check(`pagination-second-page-${width}`, await rows.count() === 3 && await engine.getByRole('button', { name: '下一页', exact: true }).isDisabled())
    await engine.getByRole('button', { name: '上一页', exact: true }).click(); await idle(); check(`pagination-previous-page-${width}`, await rows.count() === 50)
    mode = 'delayed'; await refresh(); const pendingQuery = new Promise(resolve => { delayedQuery = resolve })
    await engine.getByLabel('任务状态', { exact: true }).selectOption('FAILED'); await pendingQuery
    await engine.getByLabel('任务状态', { exact: true }).selectOption('SUCCEEDED'); await matches(1)
    releaseQuery(); await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))))
    check(`stale-query-cannot-overwrite-${width}`, (await rows.first().innerText()).includes('b'.repeat(32)))
    mode = 'normal'; await engine.getByRole('button', { name: '重置筛选', exact: true }).click(); await matches(4)
    exportMode = 'delayed'; const pendingExport = new Promise(resolve => { delayedExport = resolve })
    await engine.getByRole('button', { name: '导出脱敏 JSON', exact: true }).click(); await pendingExport
    check(`pending-export-disables-double-submit-${width}`, await engine.getByRole('button', { name: '正在导出…', exact: true }).isDisabled())
    const beforeStale = downloads; await refresh(); releaseExport()
    await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))))
    check(`refresh-discards-stale-export-${width}`, downloads === beforeStale)
    exportMode = 'valid'; mode = 'empty'; await refresh(); await matches(0)
    check(`empty-ledger-honest-zero-${width}`, /暂无失败样本/.test(await engine.innerText()) && /0.00×/.test(await engine.innerText()))
    mode = 'legacy'; await refresh(); await matches(4)
    check(`historical-api-fields-compatible-${width}`, /历史接口兼容/.test(await engine.innerText()) && /当前服务尚未提供聚合诊断/.test(await engine.innerText()) && await rows.count() === 4 && await engine.getByRole('button', { name: '导出脱敏 JSON', exact: true }).isDisabled())
    await engine.getByLabel('任务状态', { exact: true }).selectOption('FAILED'); await matches(2)
    await rows.first().click(); await card.getByTestId('trace-detail').waitFor()
    check(`historical-local-filter-and-replay-${width}`, await card.getByTestId('waterfall-span').count() === spans.length)
    check(`historical-no-overflow-${width}`, await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth))
    await context.close()
  }
  check('owner-parameters-never-sent', calls.every(call => !/owner/i.test(call.query)))
  check('zero-console-and-page-errors', errors.length === 0)
  check('zero-external-requests', external.length === 0)
  check('zero-unregistered-api-calls', unknown.length === 0)
  status = 'PASSED'
} catch (error) {
  await fs.writeFile(path.join(out, 'failure.json'), JSON.stringify({ error: String(error), errors, unknown, external, checks }, null, 2))
  if (currentPage && !currentPage.isClosed()) await currentPage.screenshot({ path: path.join(out, 'failure.png'), fullPage: true })
  throw error
} finally {
  await fs.writeFile(path.join(out, 'report.json'), JSON.stringify({ status, task: 'OBS-QUERY-001', browser: 'real Chrome', executable: chrome, browserVersion: browser.version(), nodeVersion: process.version, viewportWidths: [1440, 390], passed: Object.keys(checks).length, failed: status === 'PASSED' ? 0 : 1, skipped: 0, checks, errors, unknown, external, calls, downloads, screenshots, javaFixtureSha256: { json: createHash('sha256').update(javaJson).digest('hex'), csv: createHash('sha256').update(javaCsv).digest('hex') }, syntheticHttpStatusContracts: [500, 503], paidModelRequests: 0, scope: 'Production Vue assets and fully intercepted local API fixtures. HTTP 500/503 negative statuses are synthetic XHR response contracts; no console errors are suppressed. Actual Java JSON/CSV export bytes pass unchanged through real Chrome downloads. No live models or deployment. Java suites separately validate query isolation, percentile math, CSV neutralization and canonical export hashing.' }, null, 2))
  await browser.close()
}
console.log(JSON.stringify({ status, passed: Object.keys(checks).length, failed: 0, skipped: 0, evidenceDir: out }))
