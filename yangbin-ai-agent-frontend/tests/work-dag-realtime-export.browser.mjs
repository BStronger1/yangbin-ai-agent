import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { existsSync } from 'node:fs'
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { chromium } from 'playwright'

// Native EventSource consumes real chunked HTTP SSE from a loopback server.
// API fixtures are deterministic; Java tests cover the actual orchestrator and authorization.
const frontend = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const dist = path.join(frontend, 'dist')
const out = path.resolve(process.env.EVIDENCE_DIR || path.join(frontend, '../target/wave12-browser'))
await fs.mkdir(out, { recursive: true })
const catalog = JSON.parse(await fs.readFile(path.join(frontend, '../src/main/resources/work/catalog.json'), 'utf8'))
const chrome = process.env.CHROME_EXECUTABLE_PATH || 'C:/Program Files/Google/Chrome/Application/chrome.exe'
assert.ok(existsSync(chrome), 'Installed real Chrome is required; no downloads')
const errors = [], external = [], unknown = [], calls = [], checks = {}, screenshots = [], streams = new Map()
const mime = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon' }
const base = '/api/ai/work/dag/runs', start = 1796342400000
const standard = [['planner', []], ['researcher', ['planner']], ['analyst', ['planner']], ['synthesizer', ['researcher', 'analyst']], ['verifier', ['synthesizer']], ['reviser', ['verifier']]].map(([role, dependsOn]) => ({ id: role, role, dependsOn }))
const good = { invalidCitations: [], ungroundedSentences: [], faithfulnessScore: 1, citedSentenceCount: 1, supportedSentenceCount: 1, evidenceSpans: [{ sentence: '2025 年营收为 120 万元[资料1]。', citationIds: ['资料1'], supported: true, misboundTableClaims: [] }] }
const bad = { ...good, faithfulnessScore: 0, supportedSentenceCount: 0, ungroundedSentences: ['2024 年营收为 120 万元[资料1]。'], evidenceSpans: [{ ...good.evidenceSpans[0], supported: false, misboundTableClaims: ['2024|营收|120'] }] }
const reportBody = '## 已核验的项目摘要\n\n2025 年营收为 120 万元[资料1]。\n\n<script>window.__dagXss = 1</script><img src="/xss" onerror="window.__dagXss = 2"><svg onload="window.__dagXss = 3"></svg>\n\n[不安全链接](javascript:window.__dagXss=4)\n\n' + 'long-unbroken-report-text'.repeat(12)
const markdown = '# 多角色协作报告\n\n运行状态：SUCCEEDED\n\n## 最终综合正文\n\n2025 年营收为 120 万元[资料1]。\n\n## 引用质检报告\n\nfaithfulnessScore: 1\n已引用句数：1 / 支撑句数：1\n未支撑句：0；表格错绑：0\n定点修订：已触发；首轮：0；最终：1\n\n## 引用资料附录\n\n| 资料编号 | 标题 | 页码 | 模态 |\n| --- | --- | --- | --- |\n| 资料1 | 项目年报 | 3 | table |\n\n## 多角色节点执行账本\n\n| 节点 ID | 角色 | 状态 | 尝试次数 | 耗时 ms |\n| --- | --- | --- | --- | --- |\n| researcher | researcher | SUCCEEDED | 1 | 400 |\n'
let fixture
const clone = value => structuredClone(value)
const terminal = run => ['SUCCEEDED', 'PARTIAL_FAILED', 'FAILED', 'CANCELLED'].includes(run.status) && !run.activeNodeCount
function createRun(input) {
  return { runId: `dag-${fixture.width}-${fixture.runs.length + 1}`, requestId: input.requestId, ownerId: 'dag-owner', prompt: input.prompt, seq: 1, status: 'RUNNING', activeNodeCount: 1, startedAt: start, durationMs: 30, serialDurationMs: 30, nodes: standard.map((node, index) => ({ ...node, status: index === 0 ? 'RUNNING' : 'PENDING', attempts: index === 0 ? 1 : 0, startedAt: index === 0 ? start : 0, durationMs: 0, output: '', error: null })), verification: null, initialVerification: null, revisionTriggered: false, result: null }
}
function update(run, statuses, extra = {}) {
  run.seq++
  run.nodes = run.nodes.map((node, i) => ({ ...node, status: statuses[i], startedAt: statuses[i] === 'PENDING' ? 0 : start + 100, attempts: statuses[i] === 'PENDING' ? 0 : Math.max(node.attempts, 1), durationMs: statuses[i] === 'SUCCEEDED' ? 400 : 100 }))
  Object.assign(run, { activeNodeCount: statuses.filter(status => status === 'RUNNING').length }, extra)
}
function send(run, options = {}) {
  const snapshot = clone(run), seq = options.seq ?? snapshot.seq
  snapshot.seq = seq
  const frame = `id: ${seq}\nevent: dag_state\ndata: ${JSON.stringify({ seq, run: snapshot, terminal: options.terminal ?? terminal(snapshot) })}\n\n`
  for (const res of streams.get(run.runId) || []) res.write(frame)
  fixture.sent.push({ runId: run.runId, seq, terminal: options.terminal ?? terminal(snapshot) })
  if (options.done) for (const res of [...(streams.get(run.runId) || [])]) { res.write('event: done\ndata: [DONE]\n\n'); res.end() }
}
const json = (res, data, status = 200) => { res.writeHead(status, { 'Content-Type': 'application/json;charset=UTF-8' }); res.end(JSON.stringify(data)) }
async function body(req) { let text = ''; for await (const chunk of req) text += chunk; return JSON.parse(text || '{}') }
const server = createServer(async (req, res) => {
  try {
    const url = new URL(req.url, 'http://127.0.0.1'), pathname = url.pathname, method = req.method
    if (pathname.startsWith('/api/')) calls.push({ width: fixture.width, method, path: pathname })
    if (pathname === '/api/auth/me') return json(res, { user: { id: 'dag-owner', username: 'DAG 离线验收', role: 'user', csrf: 'dag-fixture-csrf' } })
    if (pathname === '/api/ai/models') return json(res, { profiles: [], defaultModelId: 'system', systemEnabled: true, providers: [] })
    if (pathname === '/api/ai/work/catalog') return json(res, catalog)
    if (['/api/ai/coding/recent', '/api/ai/work/evidence/recent-reports', '/api/ai/assistant/partners/office/conversations', '/api/ai/work/runs'].includes(pathname)) return json(res, [])
    if (pathname === base && method === 'GET') return json(res, [...fixture.runs].reverse())
    if (pathname === base && method === 'POST') {
      assert.equal(req.headers['x-csrf-token'], 'dag-fixture-csrf')
      const input = await body(req), run = createRun(input)
      assert.ok(input.requestId); assert.equal(input.ownerId, undefined)
      fixture.runs.push(run); return json(res, run, 202)
    }
    if (pathname.startsWith(base + '/')) {
      const [id, action, node, operation] = pathname.slice(base.length + 1).split('/'), run = fixture.runs.find(item => item.runId === id)
      assert.ok(run, `Unknown run ${id}`)
      if (action === 'events') {
        res.writeHead(200, { 'Content-Type': 'text/event-stream;charset=UTF-8', 'Cache-Control': 'no-cache', Connection: 'keep-alive' }); res.flushHeaders()
        const group = streams.get(id) || new Set(); streams.set(id, group); group.add(res); fixture.opened++
        const current = fixture
        res.on('close', () => { group.delete(res); current.closed++ })
        send(run, { done: terminal(run) }); return
      }
      if (action === 'export') {
        assert.equal(url.searchParams.get('format'), 'markdown'); assert.equal(method, 'GET')
        res.writeHead(200, { 'Content-Type': 'text/markdown;charset=UTF-8', 'Content-Disposition': 'attachment; filename="work-dag-safe.md"' }); res.end(Buffer.from(markdown, 'utf8')); return
      }
      if (action === 'cancel') {
        assert.equal(method, 'POST')
        update(run, run.nodes.map(node => ['PENDING', 'RUNNING'].includes(node.status) ? 'CANCELLED' : node.status), { status: 'CANCELLED' })
        return json(res, run)
      }
      if (action === 'nodes' && operation === 'retry') {
        assert.equal(method, 'POST'); assert.equal(node, 'analyst')
        update(run, ['SUCCEEDED', 'SUCCEEDED', 'RUNNING', 'PENDING', 'PENDING', 'PENDING'], { status: 'RUNNING' }); return json(res, run)
      }
      assert.equal(method, 'GET')
      fixture.gets++
      const snapshot = clone(run)
      if (fixture.holdRead) { fixture.holdRead = false; fixture.releaseRead = () => json(res, snapshot); return }
      return json(res, snapshot)
    }
    if (pathname.startsWith('/api/')) { unknown.push(`${method} ${pathname}`); return json(res, {}) }
    const relative = decodeURIComponent(pathname).replace(/^\/+/, '')
    let file = path.resolve(dist, relative)
    if (file !== dist && !file.startsWith(dist + path.sep)) { res.writeHead(403); res.end(); return }
    if (!relative || !(await fs.stat(file).catch(() => null))?.isFile()) file = path.join(dist, 'index.html')
    res.setHeader('Content-Type', mime[path.extname(file)] || 'application/octet-stream'); res.end(await fs.readFile(file))
  } catch (error) { errors.push(`server: ${error.message}`); if (!res.headersSent) res.writeHead(500); res.end() }
})
await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
const origin = `http://127.0.0.1:${server.address().port}`
const browser = await chromium.launch({ executablePath: chrome, headless: true, args: ['--disable-background-networking', '--disable-component-update', '--no-first-run'] })
let currentPage
const until = async (predicate, label) => { const end = Date.now() + 10000; while (!predicate()) { assert.ok(Date.now() < end, label); await new Promise(resolve => setTimeout(resolve, 20)) } }
try {
  for (const width of [1440, 390]) {
    fixture = { width, runs: [], opened: 0, closed: 0, sent: [], gets: 0, holdRead: false, releaseRead: null }
    const context = await browser.newContext({ viewport: { width, height: 1000 }, serviceWorkers: 'block', acceptDownloads: true })
    const page = currentPage = await context.newPage(); page.setDefaultTimeout(10000)
    page.on('pageerror', error => errors.push(`${width}: ${error.message}`))
    page.on('console', message => { if (message.type() === 'error') errors.push(`${width}: ${message.text()}`) })
    await context.route('**/*', route => { const url = new URL(route.request().url()); if (url.origin !== origin) { external.push(url.href); return route.abort() } return route.continue() })
    const mark = name => { checks[`${width}:${name}`] = true }
    const card = page.getByTestId('work-dag-card')
    const overflow = async label => {
      assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), `${width} page overflow ${label}`)
      const bounds = await card.locator('.dag-node,.dag-quality,.dag-report,.dag-result,.dag-report-actions').evaluateAll(nodes => nodes.filter(node => node.getBoundingClientRect().height).map(node => { const box = node.getBoundingClientRect(); return { left: box.left, right: box.right, overflow: node.scrollWidth - node.clientWidth } }))
      assert.ok(bounds.every(box => box.left >= -1 && box.right <= width + 1 && box.overflow <= 1), `${width} ${label}: ${JSON.stringify(bounds)}`); mark(`zeroOverflow:${label}`)
    }
    const screenshot = async label => { const name = `work-dag-realtime-${label}-${width}.png`; await page.screenshot({ path: path.join(out, name), animations: 'disabled' }); screenshots.push(name) }
    const submit = async text => { await card.getByTestId('dag-prompt').fill(text); await card.getByTestId('dag-submit').click(); await card.getByTestId('dag-connection').getByText('实时同步中', { exact: true }).waitFor(); return fixture.runs.at(-1) }
    await page.goto(origin + '/assistant?mode=work'); await page.getByTestId('work-dag-entry').click()
    const run = await submit('实时并行汇总资料，保留引用与质检结果。')
    assert.equal(fixture.opened, 1); assert.equal(fixture.gets, 0); mark('nativeEventSourceImmediateSnapshotWithoutPolling')
    update(run, ['SUCCEEDED', 'RUNNING', 'RUNNING', 'PENDING', 'PENDING', 'PENDING'], { activeNodeCount: 2 }); send(run)
    await card.locator('[data-node-id="researcher"][data-status="RUNNING"]').waitFor()
    await card.locator('[data-node-id="analyst"][data-status="RUNNING"]').waitFor()
    assert.equal(await card.getByText('并行中', { exact: true }).count(), 2); mark('parallelNodesAdvanceThroughRealHttpSse')
    const old = clone(run)
    old.nodes[1].status = 'PENDING'; old.nodes[2].status = 'PENDING'; send(old, { seq: 1 }); send(old, { seq: run.seq })
    await page.waitForTimeout(120)
    assert.equal(await card.locator('[data-status="RUNNING"]').count(), 2); mark('lowerAndDuplicateSequenceNeverRegress')
    await card.getByTestId('dag-topology').scrollIntoViewIfNeeded(); await overflow('parallel'); await screenshot('parallel')
    fixture.holdRead = true
    await card.getByRole('button', { name: '刷新', exact: true }).click(); await until(() => fixture.releaseRead, 'Held HTTP snapshot starts')
    update(run, ['SUCCEEDED', 'SUCCEEDED', 'SUCCEEDED', 'SUCCEEDED', 'RUNNING', 'PENDING'])
    run.nodes[3].output = '## 部分正文\n\n资料整理已完成，引用质检仍在运行。'
    send(run)
    await card.locator('[data-node-id="verifier"][data-status="RUNNING"]').waitFor()
    fixture.releaseRead(); fixture.releaseRead = null
    await page.waitForTimeout(120)
    assert.equal(await card.locator('[data-node-id="verifier"]').getAttribute('data-status'), 'RUNNING'); mark('lateHttpSnapshotCannotOverwriteNewerSse')
    assert.match(await card.getByTestId('dag-report').innerText(), /当前已有正文 · 协作仍在进行/)
    await card.getByTestId('dag-preview').locator('summary').click(); assert.match(await card.getByTestId('dag-preview').innerText(), /引用质检仍在运行/); mark('partialBodyPreviewWithoutClaimingCompletion')
    update(run, ['SUCCEEDED', 'SUCCEEDED', 'SUCCEEDED', 'SUCCEEDED', 'SUCCEEDED', 'RUNNING'], { verification: bad, initialVerification: bad, revisionTriggered: true }); send(run)
    await card.getByTestId('dag-quality').getByText('0%', { exact: true }).waitFor(); mark('qualityCertificateUpdatesInRealtime')
    update(run, ['SUCCEEDED', 'SUCCEEDED', 'SUCCEEDED', 'SUCCEEDED', 'SUCCEEDED', 'SUCCEEDED'], { status: 'SUCCEEDED', verification: good, result: reportBody, durationMs: 950, serialDurationMs: 1600 }); send(run, { done: true })
    await card.getByTestId('dag-run-status').getByText('已完成', { exact: true }).waitFor()
    await until(() => fixture.closed === fixture.opened, 'Terminal stream closes')
    assert.equal(streams.get(run.runId).size, 0); mark('terminalSnapshotAndDoneCloseSubscription')
    assert.match(await card.getByTestId('dag-quality').innerText(), /100%/)
    assert.match(await card.getByTestId('dag-quality').innerText(), /首次质检：未支撑 1 条，表格错绑 1 条/); mark('initialFinalQualityAndRevisionCertificate')
    assert.equal(await card.getByTestId('dag-preview').locator('script,img,svg,iframe,[onerror],[onload],a[href^="javascript:"]').count(), 0)
    assert.equal(await page.evaluate(() => window.__dagXss), undefined); mark('markdownPreviewSanitizesXss')
    const downloadEvent = page.waitForEvent('download'); await card.getByTestId('dag-export').click(); const download = await downloadEvent
    assert.match(download.suggestedFilename(), /^work-dag-[a-zA-Z0-9_-]+\.md$/)
    const downloaded = path.join(out, `report-${width}.md`); await download.saveAs(downloaded)
    assert.deepEqual(await fs.readFile(downloaded), Buffer.from(markdown, 'utf8')); mark('realUtf8MarkdownDownloadExactBytes')
    await card.getByTestId('dag-report').scrollIntoViewIfNeeded(); await overflow('report'); await screenshot('report')
    const fallback = await submit('验证实时连接中断后自动轮询。')
    update(fallback, ['SUCCEEDED', 'SUCCEEDED', 'FAILED', 'PENDING', 'PENDING', 'PENDING'], { status: 'PARTIAL_FAILED' })
    send(fallback, { terminal: false })
    await card.getByTestId('dag-run-status').getByText('部分失败', { exact: true }).waitFor()
    assert.equal(streams.get(fallback.runId).size, 1); assert.ok(await card.getByTestId('dag-cancel').isVisible())
    mark('zeroActiveTransientSnapshotKeepsAuthoritativeNonterminalSubscription')
    for (const res of streams.get(fallback.runId)) { res.write('event: done\ndata: [DONE]\n\n'); res.end() }
    await card.getByTestId('dag-connection').getByText('实时连接暂不可用，已自动改为定时同步。', { exact: true }).waitFor()
    update(fallback, ['SUCCEEDED', 'RUNNING', 'RUNNING', 'PENDING', 'PENDING', 'PENDING'], { status: 'RUNNING' })
    await card.locator('[data-node-id="analyst"][data-status="RUNNING"]').waitFor(); mark('brokenSseAutomaticallyFallsBackToHttpPolling')
    update(fallback, ['SUCCEEDED', 'SUCCEEDED', 'FAILED', 'PENDING', 'PENDING', 'PENDING'], { status: 'PARTIAL_FAILED' })
    fallback.nodes[2].error = '分析节点可局部重试。'
    await page.waitForFunction(() => !document.querySelector('[data-retry-node="analyst"]')?.disabled)
    await card.locator('[data-retry-node="analyst"]').click()
    await card.getByTestId('dag-connection').getByText('实时同步中', { exact: true }).waitFor(); mark('localRetryReopensRealtimeSubscription')
    const beforeCancel = fixture.opened
    await card.getByTestId('dag-cancel').click()
    await card.getByTestId('dag-run-status').getByText('已取消', { exact: true }).waitFor()
    await until(() => fixture.closed === beforeCancel, 'Cancel releases subscription')
    assert.equal(streams.get(fallback.runId).size, 0); mark('cancelClosesEventSourceWithoutLeak')
    const switching = await submit('切换页面时关闭订阅，保留后台任务。')
    await card.getByLabel('协作记录', { exact: true }).selectOption(run.runId)
    await card.getByTestId('dag-run-status').getByText('已完成', { exact: true }).waitFor()
    await until(() => streams.get(switching.runId).size === 0, 'Changing selection closes subscription')
    assert.equal(switching.status, 'RUNNING'); mark('selectingHistoryDisconnectsWithoutCancellingBackgroundRun')
    await card.getByLabel('协作记录', { exact: true }).selectOption(switching.runId)
    await card.getByTestId('dag-connection').getByText('实时同步中', { exact: true }).waitFor()
    await page.getByRole('button', { name: '单轮工作', exact: true }).click()
    await until(() => fixture.closed === fixture.opened, 'Unmount releases subscriptions')
    assert.equal(switching.status, 'RUNNING'); mark('unmountClosesSubscriptionWithoutCancellingDag')
    const legacy = clone(run); legacy.runId = `legacy-${width}`; legacy.prompt = '历史无导出字段任务'; legacy.result = '历史正文仍可安全预览。'; delete legacy.seq
    fixture.runs.push(legacy)
    await page.getByTestId('work-dag-entry').click(); await card.getByTestId('dag-preview').locator('summary').click()
    assert.match(await card.getByTestId('dag-preview').innerText(), /历史正文仍可安全预览/)
    assert.ok(await card.getByTestId('dag-export').isEnabled()); mark('historicalSnapshotWithoutSeqOrExportFieldsCompatible')
    await overflow('legacy')
    await context.close()
    assert.equal(fixture.opened, fixture.closed); mark('allNativeEventSourcesClosed')
  }
  assert.deepEqual(unknown, []); checks.noUnknownApiRequests = true
  assert.deepEqual(external, []); checks.zeroExternalNetworkRequests = true
  assert.deepEqual(errors, []); checks.zeroConsoleAndPageErrors = true
} catch (error) {
  if (currentPage && !currentPage.isClosed()) {
    await fs.writeFile(path.join(out, 'failure.json'), JSON.stringify({ message: error.message, stack: error.stack, body: await currentPage.locator('body').innerText() }, null, 2))
    await currentPage.screenshot({ path: path.join(out, 'failure.png'), fullPage: true })
  }
  throw error
} finally {
  await fs.writeFile(path.join(out, 'report.json'), JSON.stringify({ ok: checks.zeroConsoleAndPageErrors === true, checks, checksPassed: Object.keys(checks).length, errors, unknown, external, screenshots, calls, chrome, browserVersion: browser.version(), nodeVersion: process.version, nativeHttpSse: true, paidModelRequests: 0, scope: 'Real installed Chrome, production build, actual loopback HTTP SSE and download bytes, deterministic API fixtures; Java tests independently establish actual DAG execution, authorization and export renderer.' }, null, 2))
  await browser.close()
  for (const group of streams.values()) for (const res of group) res.end()
  server.closeAllConnections(); await new Promise(resolve => server.close(resolve))
}
console.log(JSON.stringify({ ok: true, checksPassed: Object.keys(checks).length, errors: errors.length, externalRequests: external.length, evidenceDir: out }))
