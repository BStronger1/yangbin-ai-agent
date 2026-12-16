import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { existsSync } from 'node:fs'
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { chromium } from 'playwright'

// Real Chrome, local built assets and deterministic API-contract fixtures only.
// Backend concurrency/authorization is verified by the Java suite, not this fixture.
const frontend = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const dist = path.join(frontend, 'dist')
const out = path.resolve(process.env.EVIDENCE_DIR || path.join(frontend, '../target/wave7-browser'))
await fs.mkdir(out, { recursive: true })
const catalog = JSON.parse(await fs.readFile(path.join(frontend, '../src/main/resources/work/catalog.json'), 'utf8'))
const chrome = process.env.CHROME_EXECUTABLE_PATH || 'C:/Program Files/Google/Chrome/Application/chrome.exe'
assert.ok(existsSync(chrome), 'Installed real Google Chrome is required; no browser download is allowed')
const errors = [], unknown = [], external = [], calls = [], checks = {}, screenshots = []
const mime = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.png': 'image/png', '.ico': 'image/x-icon' }
const server = createServer(async (req, res) => {
  try {
    const url = new URL(req.url, 'http://127.0.0.1')
    const relative = decodeURIComponent(url.pathname).replace(/^\/+/, '')
    let file = path.resolve(dist, relative)
    if (file !== dist && !file.startsWith(dist + path.sep)) { res.writeHead(403); res.end(); return }
    if (!relative || !(await fs.stat(file).catch(() => null))?.isFile()) file = path.join(dist, 'index.html')
    res.setHeader('Content-Type', mime[path.extname(file)] || 'application/octet-stream')
    res.end(await fs.readFile(file))
  } catch (e) { errors.push(`local asset server: ${e.message}`); res.writeHead(500); res.end() }
})
await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
const origin = `http://127.0.0.1:${server.address().port}`
const start = 1796342400000
const standard = [
  ['planner', []], ['researcher', ['planner']], ['analyst', ['planner']],
  ['synthesizer', ['researcher', 'analyst']], ['verifier', ['synthesizer']], ['reviser', ['verifier']],
].map(([role, dependsOn]) => ({ id: role, role, dependsOn }))
const goodReport = { invalidCitations: [], ungroundedSentences: [], faithfulnessScore: 1, citedSentenceCount: 1, supportedSentenceCount: 1, evidenceSpans: [{ sentence: '2025 年营收为 120 万元[资料1]。', citationIds: ['资料1'], supportScore: 1, supported: true, start: 0, end: 23, unsupportedNumericValues: [], misboundTableClaims: [] }] }
const badReport = { ...goodReport, ungroundedSentences: ['2024 年营收为 120 万元[资料1]。'], faithfulnessScore: 0, supportedSentenceCount: 0, evidenceSpans: [{ ...goodReport.evidenceSpans[0], supported: false, supportScore: 0, misboundTableClaims: ['2024|营收|120'] }] }
function makeRun(input, index) {
  return {
    runId: `dag-fixture-${index}`, requestId: input.requestId, ownerId: 'dag-owner', prompt: input.prompt,
    plan: { nodes: standard }, status: 'RUNNING', activeNodeCount: 2, startedAt: start, durationMs: 150, serialDurationMs: 250,
    nodes: standard.map((node, i) => ({ ...node, status: i === 0 ? 'SUCCEEDED' : i < 3 ? 'RUNNING' : 'PENDING', startedAt: i === 0 ? start : i < 3 ? start + 100 : 0, durationMs: i === 0 ? 100 : i < 3 ? 50 : 0, attempts: i < 3 ? 1 : 0, output: '', error: null })),
    verification: null, initialVerification: null, revisionTriggered: false, result: null, evidence: [],
  }
}
function complete(run) {
  run.status = 'SUCCEEDED'; run.activeNodeCount = 0; run.durationMs = 950; run.serialDurationMs = 1300
  run.nodes = run.nodes.map((node, i) => ({ ...node, status: 'SUCCEEDED', startedAt: start + [0, 100, 100, 600, 800, 850][i], durationMs: [100, 500, 400, 200, 50, 50][i], attempts: node.role === 'analyst' ? 2 : 1, error: null }))
  run.initialVerification = badReport; run.verification = goodReport; run.revisionTriggered = true
  run.result = '## 已核验的项目摘要\n\n2025 年营收为 120 万元[资料1]。\n\n仅修订了表格年份与数值绑定关系。'
}
const browser = await chromium.launch({ headless: true, executablePath: chrome, args: ['--disable-background-networking', '--disable-component-update', '--no-first-run'] })
let currentPage
try {
  for (const width of [1440, 390]) {
    const context = await browser.newContext({ viewport: { width, height: 1000 }, serviceWorkers: 'block' })
    // Preserve the Wave 7 polling compatibility contract; real SSE is covered by the Wave 12 suite.
    await context.addInitScript(() => { window.EventSource = undefined })
    const page = currentPage = await context.newPage()
    page.setDefaultTimeout(10000)
    page.on('pageerror', error => errors.push(`${width}: ${error.message}`))
    page.on('console', message => { if (message.type() === 'error') errors.push(`${width}: ${message.text()}`) })
    const stored = [], localCalls = [], skill = catalog.skills.find(item => item.id === 'weekly-report')
    const legacy = { id: 'legacy-work-1', skill, partner: null, skillId: skill.id, skillName: skill.name, title: 'Wave 6 既有周报', createdAt: start, status: 'SUCCEEDED', prompt: '已有材料', result: '既有单轮工作成果保持可读。' }
    const oldConversation = { id: 'old-assistant-1', partnerId: 'office', mode: 'work', title: '既有 Work 历史', revision: 1, total: 1, nextBefore: null, status: 'SUCCEEDED', turns: [{ id: 'old-turn-1', text: '既有单轮工作材料', status: 'SUCCEEDED', answer: '单轮历史成果仍然可读。', events: [], attachments: [], artifacts: [] }] }
    await context.route('**/*', async route => {
      const req = route.request(), url = new URL(req.url()), pathname = url.pathname, method = req.method()
      if (url.origin !== origin) { external.push(req.url()); return route.abort() }
      if (!pathname.startsWith('/api/')) return route.continue()
      const call = { width, method, path: pathname }; calls.push(call); localCalls.push(call)
      if (pathname === '/api/auth/me') return route.fulfill({ json: { user: { id: 'dag-owner', username: 'DAG 离线验收', role: 'user', csrf: 'dag-fixture-csrf' } } })
      if (pathname === '/api/ai/models') return route.fulfill({ json: { profiles: [], defaultModelId: 'system', systemEnabled: true, providers: [] } })
      if (pathname === '/api/ai/work/catalog') return route.fulfill({ json: catalog })
      if (['/api/ai/coding/recent', '/api/ai/work/evidence/recent-reports'].includes(pathname)) return route.fulfill({ json: [] })
      if (pathname === '/api/ai/assistant/partners/office/conversations') return route.fulfill({ json: url.searchParams.get('mode') === 'work' ? [oldConversation] : [] })
      if (pathname === '/api/ai/assistant/partners/office/conversations/old-assistant-1/page') return route.fulfill({ json: oldConversation })
      if (pathname === '/api/ai/work/runs') return route.fulfill({ json: [legacy] })
      if (pathname === '/api/ai/work/runs/legacy-work-1') return route.fulfill({ json: legacy })
      const base = '/api/ai/work/dag/runs'
      if (pathname === base && method === 'GET') return route.fulfill({ json: [...stored].reverse() })
      if (pathname === base && method === 'POST') {
        assert.equal(req.headers()['x-csrf-token'], 'dag-fixture-csrf')
        const input = req.postDataJSON(); call.input = input
        assert.ok(input.requestId && input.prompt); assert.equal(input.nodes, undefined); assert.equal(input.ownerId, undefined)
        let run = stored.find(item => item.requestId === input.requestId)
        if (!run) { run = makeRun(input, stored.length + 1); stored.push(run) }
        return route.fulfill({ status: 202, json: run })
      }
      if (pathname.startsWith(base + '/')) {
        const parts = pathname.slice(base.length + 1).split('/'), run = stored.find(item => item.runId === parts[0])
        assert.ok(run, `Unknown DAG run: ${parts[0]}`)
        if (parts[1] === 'nodes' && parts[3] === 'retry') {
          assert.equal(method, 'POST'); assert.equal(parts[2], 'analyst')
          assert.equal(run.nodes.find(node => node.id === 'analyst').status, 'FAILED')
          const succeededBefore = run.nodes.filter(node => node.status === 'SUCCEEDED').map(node => [node.id, node.attempts])
          complete(run)
          for (const [id, attempts] of succeededBefore) assert.equal(run.nodes.find(node => node.id === id).attempts, attempts)
        } else if (parts[1] === 'cancel') {
          assert.equal(method, 'POST'); run.status = 'CANCELLED'; run.activeNodeCount = 0
          run.nodes = run.nodes.map(node => ['PENDING', 'RUNNING'].includes(node.status) ? { ...node, status: 'CANCELLED' } : node)
        } else assert.equal(method, 'GET')
        return route.fulfill({ json: run })
      }
      unknown.push(`${method} ${pathname}`); return route.fulfill({ json: {} })
    })
    const mark = name => { checks[`${width}:${name}`] = true }
    const card = page.getByTestId('work-dag-card')
    const screenshot = async name => { const filename = `work-dag-${name}-${width}.png`; await page.screenshot({ path: path.join(out, filename), animations: 'disabled' }); screenshots.push(filename) }
    const checkOverflow = async name => {
      assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), `${width} ${name}: page overflow`)
      const boxes = await card.locator('.dag-node,.dag-quality,.dag-history,.dag-composer').evaluateAll(nodes => nodes.map(node => { const box = node.getBoundingClientRect(); return { left: box.left, right: box.right, overflow: node.scrollWidth - node.clientWidth } }))
      assert.ok(boxes.every(box => box.left >= -1 && box.right <= width + 1 && box.overflow <= 1), `${width} ${name}: component overflow ${JSON.stringify(boxes)}`)
      mark(`noOverflow:${name}`)
    }
    await page.goto(origin + '/assistant?mode=work')
    await page.getByTestId('assistant-prompt').waitFor()
    await page.getByTestId('assistant-prompt').fill('保持原单轮草稿')
    assert.equal(await card.count(), 0)
    assert.equal(localCalls.filter(call => call.path.includes('/dag/')).length, 0)
    mark('singleRoundRemainsDefaultWithoutDagRequests')
    await page.getByTestId('work-dag-entry').click()
    await card.waitFor()
    await card.getByText('提交一项任务，查看分支进度、引用质检与协作成果。').waitFor()
    mark('explicitDagEntryAndEmptyState')
    await card.getByTestId('dag-prompt').fill('依据账号知识库分析项目营收，校验年份与表格数字。')
    await card.getByTestId('dag-submit').click()
    await card.locator('[data-node-id="researcher"][data-status="RUNNING"]').waitFor()
    assert.equal(await card.getByTestId('dag-node').count(), 6)
    assert.equal(await card.getByTestId('dag-layer').count(), 5)
    assert.equal(await card.getByText('并行中', { exact: true }).count(), 2)
    const branches = card.locator('[data-layer="1"]')
    assert.equal(await branches.getByTestId('dag-node').count(), 2)
    const boxes = await branches.getByTestId('dag-node').evaluateAll(nodes => nodes.map(node => { const rect = node.getBoundingClientRect(); return { top: rect.top, left: rect.left, right: rect.right } }))
    assert.ok(Math.abs(boxes[0].top - boxes[1].top) < 1 && boxes[0].right < boxes[1].left)
    mark('sixNodesFiveTopologyLayersAndTwoVisibleParallelBranches')
    const first = stored[0]
    assert.equal(first.nodes[1].startedAt, first.nodes[2].startedAt)
    assert.match(await card.innerText(), /数值与表格关系核验 · 无模型调用/)
    assert.ok(await card.getByTestId('dag-submit').isDisabled())
    mark('runningStateDurationAndBoundedTemplate')
    await card.getByTestId('dag-topology').scrollIntoViewIfNeeded()
    await checkOverflow('parallel'); await screenshot('parallel')
    first.status = 'PARTIAL_FAILED'; first.activeNodeCount = 1
    first.nodes[2].status = 'FAILED'; first.nodes[2].error = '材料分析暂时失败，可局部重试。'
    await card.getByTestId('dag-run-status').getByText('部分失败', { exact: true }).waitFor()
    mark('automaticPollingObservesServerStatus')
    assert.ok(await card.locator('[data-retry-node="analyst"]').isDisabled())
    assert.ok(await card.getByTestId('dag-cancel').isVisible())
    assert.equal(await card.locator('[data-node-id="researcher"]').getAttribute('data-status'), 'RUNNING')
    first.nodes[1].status = 'SUCCEEDED'; first.nodes[1].durationMs = 500; first.activeNodeCount = 0
    await page.waitForFunction(() => !document.querySelector('[data-retry-node="analyst"]')?.disabled)
    mark('partialFailureKeepsPollingIndependentActiveBranchAndDelaysRetry')
    assert.equal(await card.locator('[data-retry-node]').count(), 1)
    assert.match(await card.innerText(), /不会重跑已成功上游；继续未执行下游/)
    mark('partialFailureProvidesOnlyFailedNodeRetry')
    await card.locator('[data-retry-node="analyst"]').click()
    await card.getByTestId('dag-revision-badge').getByText('已定点修订 1 次').waitFor()
    assert.equal(localCalls.filter(call => call.path.endsWith('/nodes/analyst/retry')).length, 1)
    assert.equal(localCalls.filter(call => call.path === '/api/ai/work/dag/runs' && call.method === 'POST').length, 1)
    assert.equal(first.nodes.find(node => node.id === 'planner').attempts, 1)
    assert.equal(first.nodes.find(node => node.id === 'researcher').attempts, 1)
    assert.equal(first.nodes.find(node => node.id === 'analyst').attempts, 2)
    assert.match(await card.locator('[data-node-id="analyst"]').innerText(), /第 2 次/)
    mark('localRetryRequestPreservesSucceededUpstreamAttempts')
    const quality = card.getByTestId('dag-quality')
    assert.match(await quality.innerText(), /100%/)
    assert.match(await quality.innerText(), /首次质检：未支撑 1 条，表格错绑 1 条/)
    assert.deepEqual(await quality.locator('.dag-quality-grid strong').allTextContents(), ['100%', '0', '0'])
    assert.match(await card.getByTestId('dag-speedup').innerText(), /1\.37×/)
    await card.getByTestId('dag-preview').locator('summary').click()
    assert.match(await card.locator('.dag-result').innerText(), /2025 年营收为 120 万元/)
    mark('qualityReportInitialMisboundFinalPassAndSingleRevisionBadge')
    await quality.scrollIntoViewIfNeeded(); await checkOverflow('quality'); await screenshot('quality')
    await page.getByRole('button', { name: '单轮工作', exact: true }).click()
    assert.equal(await page.getByTestId('assistant-prompt').inputValue(), '保持原单轮草稿')
    assert.equal(await card.count(), 0)
    mark('singleRoundDraftSurvivesModeSwitch')
    await page.getByTestId('work-dag-entry').click()
    await card.getByTestId('dag-revision-badge').waitFor()
    assert.equal(localCalls.filter(call => call.path === '/api/ai/work/dag/runs' && call.method === 'POST').length, 1)
    mark('historyRestoresWithoutResubmitting')
    await card.getByTestId('dag-prompt').fill('可随时取消的第二项协作任务')
    await card.getByTestId('dag-submit').click()
    await card.getByTestId('dag-cancel').waitFor()
    await card.getByTestId('dag-cancel').click()
    await card.getByTestId('dag-run-status').getByText('已取消', { exact: true }).waitFor()
    assert.equal(await card.locator('[data-status="CANCELLED"]').count(), 5)
    assert.equal(await card.locator('[data-status="SUCCEEDED"]').count(), 1)
    assert.equal(localCalls.filter(call => call.path.endsWith('/cancel')).length, 1)
    mark('cancellationShowsInterruptedAndUnstartedNodes')
    await card.getByLabel('协作记录', { exact: true }).selectOption(first.runId)
    await card.getByTestId('dag-revision-badge').waitFor()
    mark('selectsHistoricalDagRun')
    const emptyCitationRun = structuredClone(first)
    emptyCitationRun.runId = 'dag-empty-citations'; emptyCitationRun.requestId = 'empty-citations'
    emptyCitationRun.prompt = '无引用的历史文稿'; emptyCitationRun.revisionTriggered = false
    emptyCitationRun.verification = { ...goodReport, citedSentenceCount: 0, supportedSentenceCount: 0, evidenceSpans: [] }
    emptyCitationRun.initialVerification = emptyCitationRun.verification
    emptyCitationRun.nodes.at(-1).status = 'SKIPPED'; emptyCitationRun.nodes.at(-1).attempts = 0; emptyCitationRun.nodes.at(-1).startedAt = 0
    emptyCitationRun.result = '不含引用的文稿，不能当作已验证的结论。'; stored.push(emptyCitationRun)
    await page.getByRole('button', { name: '单轮工作', exact: true }).click()
    await page.getByTestId('work-dag-entry').click()
    await card.getByTestId('dag-no-citations').waitFor()
    assert.equal(await card.getByTestId('dag-revision-badge').count(), 0)
    assert.match(await card.locator('[data-node-id="reviser"]').innerText(), /已跳过/)
    assert.doesNotMatch(await card.getByTestId('dag-quality').innerText(), /100%/)
    mark('zeroCitationsNeverClaimSupportedAndConditionalRevisionSkipped')
    emptyCitationRun.status = 'PARTIAL_FAILED'; emptyCitationRun.revisionTriggered = true
    emptyCitationRun.initialVerification = badReport; emptyCitationRun.verification = badReport
    emptyCitationRun.nodes.at(-1).status = 'FAILED'; emptyCitationRun.nodes.at(-1).attempts = 1
    emptyCitationRun.nodes.at(-1).error = '定点修订未完成。'
    await card.getByRole('button', { name: '刷新', exact: true }).click()
    await card.getByText('已用完 1 次修订额度，请审阅现有成果。').waitFor()
    assert.ok(await card.locator('[data-retry-node="reviser"]').isDisabled())
    assert.equal(localCalls.filter(call => call.path.endsWith('/nodes/reviser/retry')).length, 0)
    mark('failedReviserCannotExceedSingleRevisionQuota')
    const skippedUpstreamRun = structuredClone(first)
    skippedUpstreamRun.runId = 'dag-skipped-upstream'; skippedUpstreamRun.requestId = 'skipped-upstream'
    skippedUpstreamRun.prompt = '自定义图：跳过修订后继续分析'; skippedUpstreamRun.status = 'PARTIAL_FAILED'; skippedUpstreamRun.revisionTriggered = false
    skippedUpstreamRun.nodes = [
      { ...first.nodes[3], dependsOn: [] }, { ...first.nodes[4] },
      { ...first.nodes[5], status: 'SKIPPED', attempts: 0 },
      { ...first.nodes[2], dependsOn: ['reviser'], status: 'FAILED', attempts: 1, error: '请局部重试分析。' },
    ]
    skippedUpstreamRun.plan = { nodes: skippedUpstreamRun.nodes.map(({ id, role, dependsOn }) => ({ id, role, dependsOn })) }
    stored.push(skippedUpstreamRun)
    await page.getByRole('button', { name: '单轮工作', exact: true }).click()
    await page.getByTestId('work-dag-entry').click()
    await card.locator('[data-retry-node="analyst"]').waitFor()
    assert.ok(await card.locator('[data-retry-node="analyst"]').isEnabled())
    mark('customDagAllowsRetryAfterSkippedConditionalDependency')
    // Default and explicit opt-in are checked independently for both Work entry points.
    await page.goto(origin + '/work/weekly-report?run=legacy-work-1')
    await page.getByText('既有单轮工作成果保持可读。', { exact: true }).waitFor()
    assert.equal(await card.count(), 0)
    await page.getByTestId('work-dag-entry').click()
    await card.getByTestId('dag-run-status').waitFor()
    mark('legacyWorkDeskCompatibleAndDagOptIn')
    await card.getByLabel('协作记录', { exact: true }).selectOption(first.runId)
    await card.getByTestId('dag-revision-badge').waitFor(); await checkOverflow('legacyDesk')
    await page.getByRole('button', { name: '单轮工作', exact: true }).click()
    await page.getByText('既有单轮工作成果保持可读。', { exact: true }).waitFor()
    await page.goto(origin + '/assistant?mode=work&conversation=old-assistant-1')
    await page.getByText('单轮历史成果仍然可读。', { exact: true }).first().waitFor()
    assert.equal(await card.count(), 0)
    assert.equal(localCalls.filter(call => call.path.endsWith('/jobs')).length, 0)
    mark('assistantHistoricalConversationUntouched')
    await page.goto(origin + '/assistant?mode=chat')
    await page.getByTestId('assistant-prompt').waitFor()
    assert.equal(await page.getByTestId('work-dag-entry').count(), 0)
    mark('chatModeUnchanged')
    await context.close()
  }
  assert.deepEqual(unknown, []); checks.noUnknownApis = true
  assert.deepEqual(external, []); checks.noExternalNetworkRequests = true
  assert.deepEqual(errors, []); checks.zeroConsoleAndPageErrors = true
} catch (error) {
  if (currentPage && !currentPage.isClosed()) {
    await fs.writeFile(path.join(out, 'failure.json'), JSON.stringify({ message: error.message, url: currentPage.url(), body: await currentPage.locator('body').innerText() }, null, 2))
    await currentPage.screenshot({ path: path.join(out, 'failure.png'), fullPage: true })
  }
  throw error
} finally {
  await fs.writeFile(path.join(out, 'report.json'), JSON.stringify({ ok: checks.zeroConsoleAndPageErrors === true, checks, checksPassed: Object.keys(checks).length, errors, unknown, external, screenshots, calls, chrome, browserVersion: browser.version(), nodeVersion: process.version, paidModelRequests: 0, scope: 'Real installed Chrome; built production assets on 127.0.0.1; deterministic WorkDagRun/CitationVerifier.Report API contract fixtures. Java tests separately establish actual parallel execution and backend authorization.' }, null, 2))
  await browser.close()
  await new Promise(resolve => server.close(resolve))
}
console.log(JSON.stringify({ ok: true, checksPassed: Object.keys(checks).length, errors: errors.length, externalRequests: external.length, evidenceDir: out }))
