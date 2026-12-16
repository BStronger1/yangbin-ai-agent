import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { chromium } from 'playwright'

// Real Chrome and the production Vue build, with local intercepted API fixtures.
// This checks rendering and request contracts; it does not claim model or RAG quality.
const frontend = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const dist = path.resolve(process.env.FRONTEND_DIST || path.join(frontend, 'dist'))
const out = path.resolve(process.env.EVIDENCE_DIR || path.join(frontend, '../target/wave1-verifier-rag-browser'))
const origin = 'http://127.0.0.1:19061'
await fs.mkdir(out, { recursive: true })
process.env.TEMP = process.env.TMP = path.join(out, 'browser-tmp')
await fs.mkdir(process.env.TEMP, { recursive: true })
const chrome = process.env.CHROME_EXECUTABLE_PATH || 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe'
await fs.access(chrome)
const browser = await chromium.launch({ executablePath: chrome, headless: true, args: ['--disable-background-networking', '--disable-component-update', '--no-first-run'] })
const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } })
page.setDefaultTimeout(10000)
const checks = {}, errors = [], unknown = [], posts = [], external = []
const check = (name, value = true) => { assert.ok(value, name); checks[name] = true; console.log('CHECK ' + name) }
page.on('pageerror', error => errors.push({ type: 'page', message: error.message }))
page.on('console', message => { if (message.type() === 'error') errors.push({ type: 'console', message: message.text() }) })
const high = { verifierVersion: 'exec-verifier-v1', score: 92, tier: 'HIGH', recommended: true, signals: ['目标测试通过：8 项，+24 分', '修改文件集合共识较高，+4 分'], warnings: [], features: { testsRun: 8, failures: 0, fileCount: 2 } }
const medium = { ...high, score: 66, tier: 'MEDIUM', recommended: false, signals: ['补丁包含有效改动，+20 分'], warnings: ['尚未执行目标测试'] }
const low = { ...high, score: 23, tier: 'LOW', recommended: false, signals: ['测试失败：2 项，-35 分', '写入回执 UNKNOWN，-30 分'], warnings: ['存在 UNKNOWN 写入，需要核对实际结果', '基础括号检查仅为 lexical heuristic，不代表语法验证'] }
const reject = { ...high, score: 5, tier: 'REJECT', recommended: false, signals: ['未检测到有效补丁'], warnings: ['空补丁不能推荐'] }
const project = { id: 'verifier-project', name: '候选验证项目', source: 'server' }
const session = { id: 's-verifier', projectId: project.id, title: '补丁评估与账号资料检索', status: 'SUCCEEDED', revision: 1, turns: [
  { id: 'high-turn', candidateId: 'candidate-high', prompt: '检查修复与引用依据', status: 'SUCCEEDED', verifierScore: high },
  { id: 'low-turn', candidateId: 'candidate-low', prompt: '核对失败测试与 UNKNOWN 写入', status: 'FAILED', verifierScore: low },
  { id: 'legacy-turn', prompt: '历史任务没有评分字段', status: 'SUCCEEDED' },
  { id: 'empty-turn', prompt: '只读分析未生成候选', status: 'SUCCEEDED', verifierScore: reject },
], events: [] }
const historical = { id: 's-historical', projectId: project.id, title: '同项目历史候选', status: 'SUCCEEDED', turns: [{ id: 'medium-turn', candidateId: 'candidate-medium', status: 'SUCCEEDED', verifierScore: medium }] }
const foreign = { id: 's-other', projectId: 'other-project', status: 'SUCCEEDED', turns: [{ id: 'foreign-turn', candidateId: 'foreign-candidate', status: 'SUCCEEDED', verifierScore: high }] }
const title = '沙箱运行指南 <img src=x onerror=alert(1)> ' + 'very-long-document-title-'.repeat(8)
const query = 'ERR_BWRAP_04 ' + 'very-long-search-keyword-'.repeat(8)
const hits = [{ citation: '[知识库: sandbox-guide:2]', documentId: 'sandbox-guide', title, modality: 'text', pageNo: 7, score: 0.93, excerpt: '确认只读挂载和命名空间权限；引用片段仅用于技术说明。' }, { citation: '[知识库: private-table:1]', documentId: 'private-table', title: '当前账号配置表', modality: 'table', pageNo: 2, score: 0.82, excerpt: '允许的执行参数与对应说明。' }]
let seq = 0
const event = fields => ({ seq: ++seq, turnId: 'high-turn', ...fields })
session.events.push(
  event({ type: 'text_delta', delta: '候选已评估，请结合测试证据审阅。' }),
  event({ type: 'tool_start', toolName: 'knowledge_search', toolCallId: 'rag-success', arguments: { query, topK: 5, modality: 'all' } }),
  event({ type: 'tool_end', toolName: 'knowledge_search', toolCallId: 'rag-success', ok: true, output: JSON.stringify({ hits }), knowledgeSearch: { query, topK: 5, modality: 'all', hits } }),
  event({ type: 'tool_start', toolName: 'knowledge_search', toolCallId: 'rag-empty', arguments: { query: '无匹配资料', topK: 3, modality: 'figure' } }),
  event({ type: 'tool_end', toolName: 'knowledge_search', toolCallId: 'rag-empty', ok: true, output: JSON.stringify({ hits: [] }) }),
  event({ type: 'tool_start', toolName: 'knowledge_search', toolCallId: 'rag-timeout', arguments: { query: '超时查询', modality: 'ocr_page' } }),
  event({ type: 'tool_end', toolName: 'knowledge_search', toolCallId: 'rag-timeout', ok: false, error: '知识库查询超时，请稍后重试。' }),
  event({ type: 'tool_start', toolName: 'knowledge_search', toolCallId: 'rag-old', arguments: { query: '历史截断回执', modality: 'text' } }),
  event({ type: 'tool_end', toolName: 'knowledge_search', toolCallId: 'rag-old', ok: true, output: '{"hits":[' }),
)
let response = { candidates: [
  { candidateId: 'candidate-high', turnId: 'high-turn', sessionId: session.id, verifierScore: high, summary: '2 个修改文件，目标测试通过', differenceSignals: ['比候选 candidate-low 高 69 分'] },
  { candidateId: 'candidate-medium', turnId: 'medium-turn', sessionId: historical.id, verifierScore: medium, summary: '历史候选，未执行目标测试', differenceSignals: ['比推荐候选少 26 分'] },
  { candidateId: 'candidate-low', turnId: 'low-turn', sessionId: session.id, verifierScore: low, summary: '测试失败且写入待核对', differenceSignals: ['存在测试失败与 UNKNOWN 写入'] },
], recommendedCandidateId: 'candidate-high', differenceSignals: ['候选间的目标测试状态不同', '修改文件集合存在部分重叠'] }
await page.route('**/*', async route => {
  const request = route.request(), url = new URL(request.url()), name = url.pathname, method = request.method()
  if (url.origin !== origin) { external.push(request.url()); return route.abort() }
  if (name.startsWith('/api/')) {
    let data = {}
    if (method === 'POST') posts.push({ path: name, body: request.postDataJSON() })
    if (name === '/api/auth/me') data = { user: { id: 'fixture-owner', username: '离线验证', role: 'admin', csrf: 'fixture' } }
    else if (name === '/api/ai/models') data = { profiles: [], providers: [], systemEnabled: true, defaultModelId: 'system' }
    else if (name === '/api/ai/coding/capabilities') data = { available: true, shellEnabled: false }
    else if (name === '/api/ai/coding/projects') data = [project]
    else if (name === '/api/ai/coding/sessions') data = [session, historical, foreign]
    else if (name === '/api/ai/coding/sessions/' + session.id) data = session
    else if (name === '/api/ai/coding/projects/' + project.id + '/candidates/compare' && method === 'POST') data = response
    else if (name.endsWith('/recovery')) data = { required: false, operations: [] }
    else if (name.endsWith('/events')) return route.fulfill({ contentType: 'text/event-stream', body: ': local fixture\n\n' })
    else if (name === '/api/ai/coding/recent' || name === '/api/ai/work/evidence/recent-reports') data = []
    else { unknown.push(method + ' ' + name); return route.fulfill({ status: 404, json: { message: '未登记的本机测试接口' } }) }
    return route.fulfill({ json: data })
  }
  const file = name.startsWith('/assets/') ? name.slice(1) : 'index.html'
  return route.fulfill({ body: await fs.readFile(path.join(dist, file)), contentType: ({ '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml' })[path.extname(file)] || 'application/octet-stream' })
})

async function reveal(locator) {
  await locator.evaluate(element => {
    const scroller = element.closest('.coding-conversation')
    scroller.style.scrollBehavior = 'auto'
    scroller.scrollTop += element.getBoundingClientRect().top - scroller.getBoundingClientRect().top - 12
  })
}
async function bounded(locator) {
  return locator.evaluateAll(elements => elements.every(element => {
    const bounds = element.getBoundingClientRect()
    return bounds.left >= 0 && bounds.right <= innerWidth + 1 && element.scrollWidth <= element.clientWidth + 1
  }))
}
let status = 'FAILED'
try {
  await page.goto(origin + '/coding?session=' + session.id)
  await page.getByTestId('verifier-compare').waitFor()
  const first = page.locator('[data-turn="high-turn"]'), lowTurn = page.locator('[data-turn="low-turn"]'), legacy = page.locator('[data-turn="legacy-turn"]')
  check('legacy-turn-without-score-stays-compatible', await legacy.getByTestId('coding-verifier-card').count() === 0)
  check('score-gauge-and-tier', (await first.getByTestId('verifier-score').innerText()).includes('92') && await first.getByTestId('verifier-tier').innerText() === 'HIGH')
  check('score-signals-and-warnings-visible', (await lowTurn.innerText()).includes('测试失败：2 项') && (await lowTurn.innerText()).includes('UNKNOWN 写入') && (await lowTurn.innerText()).includes('lexical heuristic'))
  check('cross-session-candidates-counted-without-other-project', (await page.getByTestId('verifier-compare').locator('..').innerText()).includes('3 个候选可比较'))
  check('empty-scored-turn-does-not-invent-candidate', await page.locator('[data-turn="empty-turn"]').getByTestId('verifier-tier').innerText() === 'REJECT' && (await page.getByTestId('verifier-compare').locator('..').innerText()).includes('3 个候选可比较'))
  const rag = first.getByTestId('coding-knowledge-search')
  check('knowledge-start-end-paired-once', await rag.count() === 4)
  check('knowledge-query-modality-and-count', (await rag.first().innerText()).includes(query) && (await rag.first().innerText()).includes('全部模态') && (await rag.first().innerText()).includes('2 条命中'))
  check('knowledge-citations-titles-pages', (await rag.first().innerText()).includes(title) && (await rag.first().innerText()).includes('第 7 页') && (await rag.first().innerText()).includes('[知识库: sandbox-guide:2]') && await rag.first().getByTestId('knowledge-hit').count() === 2)
  check('knowledge-content-rendered-as-text', await rag.locator('img,script').count() === 0)
  check('empty-knowledge-result-friendly', (await rag.nth(1).innerText()).includes('没有找到匹配资料') && (await rag.nth(1).innerText()).includes('图像'))
  check('knowledge-timeout-friendly', (await rag.nth(2).innerText()).includes('知识库查询超时') && (await rag.nth(2).innerText()).includes('OCR 页面'))
  check('historical-truncated-json-safe', (await rag.nth(3).innerText()).includes('检索回执不完整'))
  for (const width of [1440, 390]) {
    await page.setViewportSize({ width, height: width === 1440 ? 1000 : 844 })
    if (width === 390) await page.waitForFunction(() => document.querySelector('#studio-sidebar').getBoundingClientRect().right <= 0)
    await reveal(first.getByTestId('coding-verifier-card'))
    check(width + '-score-card-no-overflow', await bounded(page.getByTestId('coding-verifier-card')))
    await page.screenshot({ path: path.join(out, 'score-' + width + '.png'), animations: 'disabled' })
    await page.getByTestId('verifier-compare').click()
    await page.getByTestId('verifier-ranked-candidate').first().waitFor()
    const ranked = page.getByTestId('verifier-ranked-candidate')
    check(width + '-comparison-ranked-and-recommended', JSON.stringify(await ranked.evaluateAll(elements => elements.map(element => element.dataset.candidateId))) === JSON.stringify(['candidate-high', 'candidate-medium', 'candidate-low']) && (await ranked.first().innerText()).includes('推荐候选'))
    check(width + '-comparison-difference-signals', (await page.getByTestId('verifier-comparison').innerText()).includes('候选间的目标测试状态不同') && (await ranked.last().innerText()).includes('存在测试失败与 UNKNOWN 写入'))
    await ranked.last().locator('summary').click()
    check(width + '-comparison-risk-details', await ranked.last().getByText('存在 UNKNOWN 写入，需要核对实际结果', { exact: true }).isVisible())
    await reveal(page.getByTestId('verifier-comparison'))
    check(width + '-comparison-no-overflow', await bounded(page.getByTestId('verifier-comparison')) && await bounded(ranked))
    await page.screenshot({ path: path.join(out, 'comparison-' + width + '.png'), animations: 'disabled' })
    await page.getByRole('button', { name: '收起对比', exact: true }).click()
    check(width + '-comparison-collapse', await page.getByTestId('verifier-comparison').count() === 0)
    await reveal(rag.first())
    check(width + '-knowledge-card-no-overflow', await bounded(rag) && await bounded(page.getByTestId('knowledge-hit')))
    check(width + '-page-no-horizontal-overflow', await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth && document.body.scrollWidth <= innerWidth))
    await page.screenshot({ path: path.join(out, 'knowledge-' + width + '.png'), animations: 'disabled' })
  }
  check('compare-read-only-api-contract', posts.length === 2 && posts.every(post => post.path.endsWith('/candidates/compare') && JSON.stringify(post.body) === '{}'))
  session.turns[0].verifierScore = reject
  response = { candidates: [{ ...response.candidates[0], verifierScore: reject }], recommendedCandidateId: null, differenceSignals: ['空补丁不可推荐'] }
  await page.reload()
  await first.getByTestId('verifier-tier').waitFor()
  check('reject-tier-and-empty-patch-warning', await first.getByTestId('verifier-tier').innerText() === 'REJECT' && (await first.innerText()).includes('空补丁不能推荐'))
  await page.getByTestId('verifier-compare').click()
  await page.getByTestId('verifier-ranked-candidate').waitFor()
  check('no-recommendation-explicit', (await page.getByTestId('verifier-comparison').innerText()).includes('当前没有可推荐的候选'))
  await page.getByRole('button', { name: '新任务', exact: true }).click()
  await page.waitForURL(url => url.pathname === '/coding' && !url.searchParams.has('session'))
  await page.getByTestId('verifier-compare').waitFor()
  check('selected-project-can-compare-before-new-turn', await page.locator('.coding-welcome').getByTestId('verifier-compare').count() === 1)
  check('comparison-does-not-leak-across-view-lifetime', await page.getByTestId('verifier-comparison').count() === 0)
  check('new-task-comparison-entry-no-overflow', await bounded(page.getByTestId('coding-verifier-card')) && await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth))
  check('no-auto-apply-or-model-posts', posts.every(post => post.path.endsWith('/candidates/compare')))
  check('zero-console-and-page-errors', errors.length === 0)
  check('zero-unexpected-api', unknown.length === 0)
  check('zero-external-requests', external.length === 0)
  status = 'PASSED'
} catch (error) {
  await fs.writeFile(path.join(out, 'failure.json'), JSON.stringify({ error: String(error), checks, errors, unknown, external, posts, body: await page.locator('body').innerText().catch(() => '') }, null, 2))
  await page.screenshot({ path: path.join(out, 'failure.png'), fullPage: true }).catch(() => {})
  throw error
} finally {
  await fs.writeFile(path.join(out, 'report.json'), JSON.stringify({ status, browser: await browser.version(), executablePath: chrome, checks, passed: Object.keys(checks).length, failed: status === 'PASSED' ? 0 : 1, skipped: 0, errors, unknown, external, posts, modelCalls: 0, viewports: [1440, 390], scope: 'Real installed Chrome, production Vue build, intercepted loopback-only backend fixtures; no live Java/RAG/model integration.' }, null, 2))
  await browser.close()
}
console.log(JSON.stringify({ status, passed: Object.keys(checks).length, failed: 0, skipped: 0 }))
