import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { chromium } from 'playwright'

// Production UI contracts only. All network requests use local intercepted fixtures.
const frontend = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const dist = path.join(frontend, 'dist')
const out = path.resolve(process.env.EVIDENCE_DIR || path.join(frontend, '../target/mm003-browser/multimodal-router'))
await fs.mkdir(out, { recursive: true })
const origin = 'http://127.0.0.1:43875'
const catalog = JSON.parse(await fs.readFile(path.join(frontend, '../src/main/resources/work/catalog.json'), 'utf8'))
const checks = [], errors = [], unknown = [], external = [], feedback = [], routerRetries = [], jobs = [], governanceCalls = []
const base = {
  enabled: true, applied: true, shadowOnly: false, routingModality: 'multimodal',
  tier: 'mm_ocr_text', intent: 'ocr_text_screenshot', chosenModel: 'ocr+deepseek-v4.1-flash-1017', rawModel: 'ocr+deepseek-v4.1-flash-1017',
  budgetMode: 'economy', routerLatencyMs: 12.3, confidence: 0.9, jointConfidence: 0.85, estimatedSavingPct: 90,
  candidateProbs: { 'ocr+deepseek-v4.1-flash-1017': 0.7, 'Qwen/Qwen2.5-VL-7B-Instruct': 0.2, 'gpt-5.4': 0.08, abstain: 0.02 },
  requestId: 'a'.repeat(32), traceId: 'b'.repeat(32), text: 'PRIVATE_PROMPT_SENTINEL', images: ['PRIVATE_IMAGE_SENTINEL'],
}
let decision = { ...base }
let fixtureConversation, conversationMode = 'chat', sourceStatus = 'SUCCEEDED', retryRunning = false, finishRetryStream
const modelsByTier = { mm_ocr_text: 'ocr+deepseek-v4.1-flash-1017', mm_local_vlm: 'Qwen/Qwen2.5-VL-7B-Instruct', mm_cloud_vlm: 'gpt-5.4' }
function conversationFixture() {
  return fixtureConversation ||= { id: 'mm-router-conversation', partnerId: 'office', mode: conversationMode, title: '离线多模态路由', revision: 1, total: 1, nextBefore: null,
    turns: [{ id: 'turn', text: '请解读提供的截图', answer: '离线模拟：已核对截图内容。', status: sourceStatus,
      attachments: [{ id: 'source-image', name: 'source.png', mime: 'image/png', kind: 'upload' }], artifacts: [], events: [],
      ...(conversationMode === 'work' ? { brief: { goal: '核对图片内容', deliverable: '视觉报告', constraints: '仅使用提供材料' } } : {}), ...(decision ? { routerDecision: decision } : {}) }] }
}
let capability = { enabled: true, multimodalEnabled: true }
let routerStatus = { enabled: true, multimodalEnabled: true, shadowOnly: false, circuitOpen: false,
  totalDecisions: 100, appliedCount: 90, fallbackCount: 10, avgLatencyMs: 12.3, escalationFeedbackCount: 2,
  tierCounts: { local: 10, flash: 10, pro: 10, mm_ocr_text: 30, mm_local_vlm: 20, mm_cloud_vlm: 10, abstain: 10 } }
let statusReads = 0
const trace = { traceId: 'b'.repeat(32), status: 'SUCCEEDED', model: 'Qwen/Qwen2.5-VL-7B-Instruct', provider: 'fixture', durationMs: 40,
  routerTier: 'mm_local_vlm', taskType: 'model_call', failureCategory: 'NONE',
  spans: [{ spanId: 'router-span', kind: 'router', name: 'multimodal route', status: 'SUCCEEDED', offsetMs: 0, durationMs: 12.3,
    meta: { modality: 'multimodal', tier: 'mm_local_vlm', intent: 'single_chart_ui', applied: true, prompt: 'PRIVATE_TRACE_PROMPT', images: ['PRIVATE_TRACE_IMAGE'] } }] }
const browser = await chromium.launch({ headless: true, ...(process.env.CHROME_EXECUTABLE_PATH ? { executablePath: process.env.CHROME_EXECUTABLE_PATH } : {}) })
const context = await browser.newContext({ viewport: { width: 1440, height: 1000 }, serviceWorkers: 'block' })
const page = await context.newPage()
// One explicit synthetic transport error exercises Axios recovery without a real network call.
await page.addInitScript(() => {
  const open = XMLHttpRequest.prototype.open, send = XMLHttpRequest.prototype.send
  XMLHttpRequest.prototype.open = function(method, url, ...args) { this.__fixtureUrl = String(url); return open.call(this, method, url, ...args) }
  XMLHttpRequest.prototype.send = function(body) {
    if (window.__failRouterRetryOnce && this.__fixtureUrl.includes('/router-retry')) {
      window.__failRouterRetryOnce = false; window.__droppedRouterRetry = JSON.parse(body)
      queueMicrotask(() => this.dispatchEvent(new ProgressEvent('error'))); return
    }
    return send.call(this, body)
  }
})
page.setDefaultTimeout(12000)
page.on('pageerror', error => errors.push(String(error)))
page.on('console', message => { if (message.type() === 'error') errors.push(message.text()) })
await context.route('**/*', async route => {
  const request = route.request(), url = new URL(request.url()), name = url.pathname
  if (url.origin !== origin) { external.push(request.url()); return route.abort('blockedbyclient') }
  if (name.startsWith('/api/')) {
    const reply = data => route.fulfill({ json: data })
    if (name === '/api/auth/me') return reply({ user: { id: 'mm-router-owner', username: '离线路由验收', role: 'user', csrf: 'fixture' } })
    if (name === '/api/ai/models') return reply({ profiles: [], allProfiles: [], connections: [], providers: [], systemEnabled: true, defaultModelId: 'system' })
    if (name === '/api/ai/work/catalog') return reply(catalog)
    if (name === '/api/ai/work/library') return reply({ skills: [], partners: [] })
    if (name === '/api/ai/capabilities') return reply({ router: capability, tools: [], mcpTools: [] })
    if (name === '/api/ai/router/status') { statusReads++; return reply(routerStatus) }
    if (name === '/api/ai/router/feedback') { feedback.push(request.postDataJSON()); return reply({ status: 'recorded' }) }
    if (name === '/api/ai/governance') return reply({ day: '2026-12-02', requests: 1, active: 0, budgetChargedTokens: 100, knownTokens: 100, unknownUsageRequests: 0, limits: { dailyRequests: 500, dailyTokens: 10000, accountConcurrency: 2 } })
    if (name === '/api/ai/governance/traces') return reply([trace])
    // Wave8 governance reads these contracts alongside the historical trace list.
    if (request.method() === 'GET' && name === '/api/ai/governance/traces/query') {
      assert.deepEqual(Object.fromEntries(url.searchParams), { offset: '0', limit: '50' })
      governanceCalls.push({ method: request.method(), path: name, query: url.search })
      return reply({ totalMatched: 1, returnedCount: 1, offset: 0, limit: 50,
        availableFacets: { statuses: ['SUCCEEDED'], tiers: ['mm_local_vlm'], taskTypes: ['model_call'], failureCategories: ['NONE'], spanKinds: ['router'] }, items: [trace] })
    }
    if (request.method() === 'GET' && name === '/api/ai/governance/analytics') {
      assert.equal(url.search, '')
      governanceCalls.push({ method: request.method(), path: name, query: url.search })
      return reply({ totalSamples: 1,
        byRouterTier: [{ routerTier: 'mm_local_vlm', count: 1, successRate: 1, p50DurationMs: 40, p95DurationMs: 40, p50TtftMs: null, avgRouterDurationMs: 12.3 }],
        byTaskType: [{ taskType: 'model_call', count: 1, successRate: 1, p50DurationMs: 40, p95DurationMs: 40 }],
        failureBreakdown: [], spanKindStats: [{ spanKind: 'router', count: 1, failedCount: 0, durationSampleCount: 1, totalDurationMs: 12.3, avgDurationMs: 12.3 }],
        dagSummary: { dagTaskCount: 0, candidateDagTaskCount: 0, avgConcurrency: 0, avgSavedDurationMs: 0, observationalEstimate: true } })
    }
    if (name === '/api/ai/governance/traces/' + trace.traceId) return reply(trace)
    if (name === '/api/ai/manus/memory') return reply({ text: '' })
    if (name === '/api/ai/coding/capabilities') return reply({ available: false })
    if (name === '/api/ai/work/partners/office/files') return reply({ id: 'draft-image', name: 'unsubmitted.png', mime: 'image/png', kind: 'upload' })
    if (['/api/ai/governance/events', '/api/ai/work/partners', '/api/ai/coding/recent', '/api/ai/work/evidence/recent-reports', '/api/ai/coding/projects', '/api/ai/coding/sessions'].includes(name)) return reply([])
    if (name === '/api/ai/assistant/partners/office/jobs') { jobs.push(request.postDataJSON()); return reply(conversationFixture()) }
    if (name.endsWith('/router-retry')) {
      const input = request.postDataJSON(), conversation = conversationFixture()
      routerRetries.push({ path: name, mode: url.searchParams.get('mode'), input })
      assert.deepEqual(Object.keys(input).sort(), ['expectedRevision', 'requestId', 'turnId'])
      assert.match(input.requestId, /^[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}$/)
      if (conversation.turns.some(turn => turn.id === input.requestId)) return reply(conversation)
      assert.equal(input.expectedRevision, conversation.revision)
      assert.equal(url.searchParams.get('mode'), conversation.mode)
      const sourceTurn = conversation.turns.find(turn => turn.id === input.turnId)
      assert.ok(sourceTurn)
      const tier = { mm_ocr_text: 'mm_local_vlm', mm_local_vlm: 'mm_cloud_vlm' }[sourceTurn.routerDecision.tier]
      assert.ok(tier)
      conversation.turns.push({ ...sourceTurn, id: input.requestId, answer: retryRunning ? null : `已升级重答：${tier}`, status: retryRunning ? 'RUNNING' : 'SUCCEEDED',
        routerDecision: { ...sourceTurn.routerDecision, tier, chosenModel: modelsByTier[tier], applied: true, shadowOnly: false } })
      conversation.revision++; conversation.total++
      return reply(conversation)
    }
    if (name.endsWith('/events')) {
      await new Promise(resolve => { finishRetryStream = resolve })
      const conversation = conversationFixture(), last = conversation.turns.at(-1)
      last.status = 'SUCCEEDED'; last.answer = `已升级重答：${last.routerDecision.tier}`; conversation.revision++
      return route.fulfill({ contentType: 'text/event-stream', body: `event: state\ndata: ${JSON.stringify(conversation)}\n\nevent: done\ndata: {}\n\n` })
    }
    if (name.startsWith('/api/ai/assistant/partners/office/conversations')) {
      const conversation = conversationFixture()
      return reply(name.endsWith('/conversations') ? [conversation] : conversation)
    }
    unknown.push(request.method() + ' ' + name)
    return route.fulfill({ status: 404, json: { message: 'Undeclared fixture endpoint' } })
  }
  let file = path.join(dist, name)
  try { if (!(await fs.stat(file)).isFile()) throw Error() } catch { file = path.join(dist, 'index.html') }
  return route.fulfill({ body: await fs.readFile(file), contentType: ({ '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.png': 'image/png' })[path.extname(file)] || 'application/octet-stream' })
})
const mark = name => { checks.push(name); console.log('PASS ' + name) }
async function openBadge(overrides = {}, mode = 'chat', status = 'SUCCEEDED') {
  if (page.url().startsWith(origin)) await page.evaluate(() => sessionStorage.clear())
  decision = { ...base, ...overrides }
  fixtureConversation = null; conversationMode = mode; sourceStatus = status; retryRunning = false
  await page.goto(origin + '/assistant?mode=' + mode + '&conversation=mm-router-conversation')
  if (mode === 'work') await page.getByLabel('关闭成果面板', { exact: true }).click()
  await page.getByTestId('smart-router-badge').click()
  await page.getByTestId('smart-router-panel').waitFor()
}
async function governance() {
  await page.goto(origin + '/governance')
  await page.getByTestId('router-telemetry').waitFor()
  await page.waitForFunction(() => ![...document.querySelectorAll('button')].some(button => button.textContent.includes('读取中')))
  await page.waitForFunction(() => document.querySelector('[data-testid="governance-analytics"]')?.getAttribute('aria-busy') === 'false')
}
async function layout(label, width) {
  await page.setViewportSize({ width, height: width === 390 ? 844 : 1000 })
  if (width === 390) await page.waitForFunction(() => !document.querySelector('.studio-sidebar') || document.querySelector('.studio-sidebar').getBoundingClientRect().right <= 0)
  const bounds = await page.evaluate(() => ({ scrollWidth: document.documentElement.scrollWidth, width: innerWidth }))
  assert.ok(bounds.scrollWidth <= bounds.width, label + ': ' + JSON.stringify(bounds))
  for (const selector of ['[data-testid="smart-router-badge"]', '[data-testid="smart-router-panel"]', '[data-testid="router-telemetry"]']) {
    const locator = page.locator(selector)
    if (!await locator.count()) continue
    const box = await locator.boundingBox()
    assert.ok(box && box.x >= 0 && box.x + box.width <= width + 1, `${selector}: outside viewport`)
  }
  await page.screenshot({ path: path.join(out, `${label}-${width}.png`), animations: 'disabled', fullPage: true })
  mark(`${label} ${width}px has no horizontal overflow`)
}
try {
  await openBadge()
  assert.match(await page.getByTestId('smart-router-badge').innerText(), /✦ 多模态智能路由/)
  assert.match(await page.getByTestId('smart-router-badge').innerText(), /文字截图\/OCR/)
  assert.equal(await page.getByTestId('router-mode').innerText(), '已应用')
  const panel = page.getByTestId('smart-router-panel')
  assert.equal(await panel.getByTestId('router-candidate').count(), 4)
  for (const [tier, label, value] of [['mm_ocr_text', 'OCR+轻量文本', '70.0%'], ['mm_local_vlm', '本地 7B VLM', '20.0%'], ['mm_cloud_vlm', '云端旗舰 VLM', '8.0%'], ['abstain', 'Abstain', '2.0%']]) {
    const row = panel.locator(`[data-tier="${tier}"]`)
    assert.ok((await row.innerText()).includes(label))
    assert.equal(await row.getByRole('meter').getAttribute('aria-valuetext'), value)
  }
  assert.match(await panel.locator('[data-tier="mm_ocr_text"]').innerText(), /最终选择/)
  mark('applied multimodal badge shows three candidate tiers, Abstain, labels and probabilities')
  for (const width of [1440, 390]) await layout('multimodal-badge', width)

  await page.getByTestId('router-escalate').click()
  await page.waitForFunction(() => !document.querySelector('[data-testid="router-escalate"]').disabled)
  assert.deepEqual(feedback[0], { requestId: 'a'.repeat(32), traceId: 'b'.repeat(32), originalTier: 'mm_ocr_text', requestedTier: 'mm_local_vlm', intent: 'ocr_text_screenshot', budgetMode: 'economy', reason: 'user_escalate_retry' })
  mark('OCR upgrade sends the closed mm_ocr_text to mm_local_vlm feedback schema')
  assert.equal(routerRetries[0].path, '/api/ai/assistant/partners/office/conversations/mm-router-conversation/router-retry')
  assert.equal(routerRetries[0].mode, 'chat')
  assert.equal(routerRetries[0].input.turnId, 'turn')
  assert.equal(routerRetries[0].input.expectedRevision, 1)
  assert.equal(await page.locator('.coding-turn').count(), 2)
  assert.match(await page.getByTestId('smart-router-badge').last().innerText(), /本地 7B VLM/)
  mark('OCR retry uses the real endpoint with UUID and revision, and appends the returned local VLM turn')
  await openBadge({ tier: 'mm_local_vlm', chosenModel: 'Qwen/Qwen2.5-VL-7B-Instruct', promoted: true, intent: 'single_chart_ui', requestId: 'PRIVATE_ID', traceId: 'PRIVATE_TRACE', budgetMode: 'PRIVATE_BUDGET' })
  assert.match(await page.getByTestId('smart-router-badge').innerText(), /本地 7B VLM/)
  assert.match(await panel.innerText(), /级联升档/)
  await page.getByTestId('router-escalate').click()
  await page.waitForFunction(() => !document.querySelector('[data-testid="router-escalate"]').disabled)
  assert.deepEqual(feedback[1], { requestId: null, traceId: null, originalTier: 'mm_local_vlm', requestedTier: 'mm_cloud_vlm', intent: 'single_chart_ui', budgetMode: 'balanced', reason: 'user_escalate_retry' })
  assert.ok(!JSON.stringify(feedback).includes('PRIVATE_'))
  mark('local VLM upgrade sends mm_cloud_vlm and strips invalid IDs and raw prompt/image fields')
  assert.match(await page.getByTestId('smart-router-badge').last().innerText(), /云端旗舰 VLM/)
  assert.equal(routerRetries[1].input.expectedRevision, 1)
  mark('local VLM retry applies the returned cloud VLM answer without resending prompt or images')

  for (const [intent, label] of [['ocr_text_screenshot', '文字截图/OCR'], ['single_chart_ui', '单图表/UI视觉'], ['multi_image_complex', '多图深度推理'], ['visual_code_debug', '视觉代码调试'], ['out_of_scope_or_unsafe', '越界与安全拒答']]) {
    await openBadge({ intent })
    assert.ok((await page.getByTestId('smart-router-badge').innerText()).includes(label))
  }
  mark('all five multimodal intents display their Chinese labels')
  for (const overrides of [{ tier: 'mm_cloud_vlm' }, { tier: 'abstain', fallbackReason: 'router_abstain' }, { intent: 'out_of_scope_or_unsafe' }]) {
    await openBadge(overrides)
    assert.equal(await page.getByTestId('router-escalate').count(), 0)
  }
  mark('cloud VLM, Abstain and unsafe decisions have no further upgrade action')
  await openBadge({ routingModality: undefined, tier: 'mm_cloud_vlm', chosenModel: 'gpt-5.4' })
  assert.match(await page.getByTestId('smart-router-badge').innerText(), /多模态智能路由/)
  assert.match(await page.getByTestId('smart-router-badge').innerText(), /云端旗舰 VLM/)
  mark('mm_ tier prefix recognizes multimodal decisions without routingModality')
  await openBadge({ candidateProbs: { mm_ocr_text: 0.7, mm_local_vlm: 0.2, mm_cloud_vlm: 0.08, abstain: 0.02 } })
  assert.equal(await panel.locator('[data-tier="mm_ocr_text"]').getByRole('meter').getAttribute('aria-valuetext'), '70.0%')
  assert.equal(await panel.locator('[data-tier="mm_local_vlm"]').getByRole('meter').getAttribute('aria-valuetext'), '20.0%')
  assert.equal(await panel.locator('[data-tier="mm_cloud_vlm"]').getByRole('meter').getAttribute('aria-valuetext'), '8.0%')
  mark('multimodal candidate probabilities also accept tier-keyed compatibility responses')
  await openBadge({ tier: 'abstain', applied: false, fallbackReason: 'router_abstain' })
  assert.match(await page.getByTestId('smart-router-badge').innerText(), /多模态智能路由/)
  assert.match(await page.getByTestId('router-fallback').innerText(), /谨慎回退/)
  mark('routingModality preserves multimodal identity for Abstain fallbacks')
  await openBadge({ shadowOnly: true, applied: false, tier: 'mm_local_vlm', chosenModel: 'Qwen/Qwen2.5-VL-7B-Instruct' })
  assert.equal(await page.getByTestId('router-mode').innerText(), '影子观测')
  assert.match(await panel.locator('[data-tier="mm_local_vlm"]').innerText(), /观测选择/)
  assert.match(await panel.innerText(), /本轮仍使用默认模型/)
  assert.ok(!(await panel.innerText()).includes('最终选择\n'))
  const shadowRetryCount = routerRetries.length
  await page.getByTestId('router-escalate').click()
  await page.waitForFunction(() => !document.querySelector('[data-testid="router-escalate"]').disabled)
  assert.equal(routerRetries.length, shadowRetryCount)
  mark('shadow decisions are visibly observational and do not claim applied routing')

  await openBadge({ routingModality: undefined, tier: 'local', intent: 'general_chat_qa', chosenModel: 'Qwen/Qwen3-4B', candidateProbs: { 'Qwen/Qwen3-4B': 0.7, 'deepseek-v4.1-flash-1017': 0.2, 'deepseek-v4-pro-0813': 0.08, abstain: 0.02 } })
  assert.match(await page.getByTestId('smart-router-badge').innerText(), /✦ 64M 智能路由/)
  assert.equal(await panel.locator('[data-tier="local"]').getByRole('meter').getAttribute('aria-valuetext'), '70.0%')
  assert.equal(await panel.locator('[data-tier^="mm_"]').count(), 0)
  const textFeedbackIndex = feedback.length, textRetryCount = routerRetries.length
  await page.getByTestId('router-escalate').click()
  await page.waitForFunction(() => !document.querySelector('[data-testid="router-escalate"]').disabled)
  assert.equal(feedback[textFeedbackIndex].originalTier, 'local')
  assert.equal(feedback[textFeedbackIndex].requestedTier, 'flash')
  assert.equal(routerRetries.length, textRetryCount)
  mark('legacy text badge, model probability keys and local to flash feedback remain compatible')

  await openBadge()
  const chainStart = routerRetries.length
  await page.getByTestId('router-escalate').click()
  await page.getByText('已升级重答：mm_local_vlm', { exact: true }).waitFor()
  await page.getByTestId('smart-router-badge').last().click()
  await page.getByTestId('router-escalate').last().click()
  await page.getByText('已升级重答：mm_cloud_vlm', { exact: true }).waitFor()
  assert.equal(routerRetries[chainStart + 1].input.turnId, routerRetries[chainStart].input.requestId)
  assert.equal(routerRetries[chainStart + 1].input.expectedRevision, 2)
  assert.notEqual(routerRetries[chainStart + 1].input.requestId, routerRetries[chainStart].input.requestId)
  assert.equal(await page.locator('.coding-turn').count(), 3)
  await page.getByTestId('smart-router-badge').last().click()
  assert.equal(await page.locator('.coding-turn').last().getByTestId('router-escalate').count(), 0)
  mark('OCR to local to cloud retry chain preserves old turns, uses current revision, and stops at cloud')

  await openBadge()
  const blockedRetryCount = routerRetries.length, blockedFeedbackCount = feedback.length
  await page.getByTestId('assistant-prompt').fill('保留这段未发送的草稿')
  assert.equal(await page.getByTestId('router-escalate').isDisabled(), true)
  assert.match(await page.getByTestId('router-escalation-hint').innerText(), /未发送的草稿或附件/)
  assert.equal(await page.getByTestId('assistant-prompt').inputValue(), '保留这段未发送的草稿')
  await page.getByTestId('assistant-prompt').fill('')
  await page.locator('input[type="file"]').setInputFiles({ name: 'unsubmitted.png', mimeType: 'image/png', buffer: Buffer.from('fixture') })
  await page.getByLabel('移除 unsubmitted.png').waitFor()
  assert.equal(await page.getByTestId('router-escalate').isDisabled(), true)
  assert.equal(routerRetries.length, blockedRetryCount)
  assert.equal(feedback.length, blockedFeedbackCount)
  await page.getByLabel('移除 unsubmitted.png').click()
  assert.equal(await page.getByTestId('router-escalate').isEnabled(), true)
  mark('unsent draft and attachment disable retry with a clear explanation and no submission')

  await openBadge({}, 'chat', 'FAILED')
  assert.equal(await page.getByTestId('router-escalate').count(), 0)
  mark('failed multimodal source turns do not offer executable retry')
  await openBadge({}, 'work')
  const workRetryIndex = routerRetries.length
  await page.getByTestId('router-escalate').click()
  await page.getByText('已升级重答：mm_local_vlm', { exact: true }).first().waitFor()
  assert.equal(routerRetries[workRetryIndex].mode, 'work')
  assert.equal(await page.getByTestId('assistant-goal').inputValue(), '核对图片内容')
  mark('Work retry uses mode=work and preserves the source work brief')

  await openBadge()
  retryRunning = true
  await page.getByTestId('router-escalate').click()
  await page.getByTestId('assistant-cancel').waitFor()
  await page.waitForFunction(() => !document.querySelector('[data-testid="assistant-prompt"]').disabled)
  assert.equal(await page.getByTestId('router-escalate').isDisabled(), true)
  await page.getByTestId('assistant-prompt').fill('重答期间为下一轮写下的草稿')
  assert.ok(finishRetryStream, 'RUNNING retry opens the existing state subscription')
  finishRetryStream()
  await page.getByText('已升级重答：mm_local_vlm', { exact: true }).waitFor()
  assert.equal(await page.getByTestId('assistant-prompt').inputValue(), '重答期间为下一轮写下的草稿')
  assert.equal(await page.getByTestId('assistant-cancel').count(), 0)
  mark('RUNNING retry follows the existing state stream through completion and preserves the next draft')

  await openBadge()
  const recoveryIndex = routerRetries.length
  await page.evaluate(() => { window.__failRouterRetryOnce = true })
  await page.getByTestId('router-escalate').click()
  await page.getByRole('alert').filter({ hasText: '重答提交结果尚未确认' }).waitFor()
  const dropped = await page.evaluate(() => window.__droppedRouterRetry)
  const stored = await page.evaluate(() => JSON.parse(sessionStorage.getItem('workspace-v1:mm-router-owner:assistant-chat:office:pending:mm-router-conversation')))
  assert.equal(stored.kind, 'router-retry')
  assert.equal(stored.requestId, dropped.requestId)
  assert.equal(routerRetries.length, recoveryIndex)
  await page.reload()
  await page.getByRole('button', { name: '重试同一条消息', exact: true }).waitFor()
  await page.getByRole('button', { name: '重试同一条消息', exact: true }).click()
  await page.getByText('已升级重答：mm_local_vlm', { exact: true }).waitFor()
  assert.deepEqual(routerRetries[recoveryIndex].input, dropped)
  assert.equal(await page.locator('.assistant-pending').count(), 0)
  assert.deepEqual(jobs, [])
  mark('transport failure survives reload and retries the same UUID and payload on router-retry, never jobs')

  await governance()
  assert.match(await page.getByTestId('trace-match-count').innerText(), /匹配 1 条/)
  assert.match(await page.getByTestId('analytics-tier-table').innerText(), /mm_local_vlm/)
  assert.match(await page.getByTestId('analytics-tier-table').innerText(), /100\.0%/)
  assert.ok(governanceCalls.some(call => call.path === '/api/ai/governance/traces/query'))
  assert.ok(governanceCalls.some(call => call.path === '/api/ai/governance/analytics'))
  mark('governance query and analytics fixtures preserve the multimodal trace without fallback')
  assert.equal(await page.getByTestId('router-multimodal-status').innerText(), '多模态路由：已启用')
  for (const [tier, count] of [['mm_ocr_text', 30], ['mm_local_vlm', 20], ['mm_cloud_vlm', 10]]) {
    assert.match(await page.locator(`.telemetry-tier[data-tier="${tier}"]`).innerText(), new RegExp(`${count}\\s*· ${count}\\.0%`))
  }
  assert.equal(await page.locator('.telemetry-tier').count(), 7)
  mark('governance exposes multimodal status and shares the correct seven-tier denominator')
  await page.getByTestId('trace-row').click()
  const traceDetail = page.getByTestId('trace-detail')
  await traceDetail.waitFor()
  const chips = traceDetail.locator('.metadata-chip')
  assert.ok((await chips.allTextContents()).includes('modality: multimodal'))
  assert.ok((await chips.allTextContents()).includes('tier: mm_local_vlm'))
  assert.ok((await chips.allTextContents()).includes('intent: single_chart_ui'))
  assert.ok(!(await traceDetail.innerText()).includes('PRIVATE_'))
  mark('trace metadata displays backend modality and multimodal enums without prompt or image fields')
  for (const width of [1440, 390]) await layout('multimodal-governance', width)

  capability = { enabled: true }
  routerStatus = { enabled: true, tierCounts: { local: 1, flash: 2, pro: 1, abstain: 0 } }
  await governance()
  assert.equal(await page.getByTestId('router-multimodal-status').count(), 0)
  assert.equal(await page.locator('.telemetry-tier').count(), 4)
  assert.match(await page.locator('.telemetry-tier[data-tier="flash"]').innerText(), /50\.0%/)
  mark('older capabilities and telemetry omit multimodal UI without breaking text counts')

  capability = { enabled: true, multimodalEnabled: false }
  routerStatus = { ...routerStatus, tierCounts: { mm_ocr_text: 2, mm_local_vlm: 1, mm_cloud_vlm: 1 } }
  await governance()
  assert.equal(await page.getByTestId('router-multimodal-status').innerText(), '多模态路由：未启用')
  assert.equal(await page.locator('.telemetry-tier[data-tier^="mm_"]').count(), 3)
  mark('disabled multimodal routing still shows historical multimodal tier counts')
  capability = { enabled: true, multimodalEnabled: true }
  routerStatus = { enabled: true }
  await governance()
  assert.equal(await page.locator('.telemetry-tier[data-tier^="mm_"]').count(), 3)
  assert.match(await page.locator('.telemetry-tier[data-tier="mm_ocr_text"]').innerText(), /0\s*· 0\.0%/)
  mark('enabled multimodal routing tolerates missing tierCounts with zero bars')
  capability = undefined
  const priorReads = statusReads
  await governance()
  assert.equal(statusReads, priorReads)
  assert.equal(await page.getByTestId('router-multimodal-status').count(), 0)
  mark('legacy absent capability does not probe router status')
  assert.deepEqual(errors, [])
  assert.deepEqual(unknown, [])
  assert.deepEqual(external, [])
  mark('zero browser console/page errors, unknown endpoints or external requests')
} catch (error) {
  await fs.writeFile(path.join(out, 'failure.json'), JSON.stringify({ error: String(error), url: page.url(), body: await page.locator('body').innerText() }, null, 2))
  await page.screenshot({ path: path.join(out, 'failure.png'), fullPage: true })
  throw error
} finally {
  await fs.writeFile(path.join(out, 'report.json'), JSON.stringify({ passed: checks.length, checks, errors, unknown, external, feedback, routerRetries, jobs, governanceCalls, syntheticTransportFailures: 1, paidModelRequests: 0, scope: 'Offline production build with fully intercepted API fixtures; no actual model quality or backend inference assertion.' }, null, 2))
  await browser.close()
}
console.log(JSON.stringify({ passed: checks.length }))
