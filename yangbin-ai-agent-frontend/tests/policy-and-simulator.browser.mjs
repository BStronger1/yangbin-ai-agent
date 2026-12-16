import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { chromium } from 'playwright'

// Production Vue in installed Chrome. Every page request is intercepted locally;
// Java/Node tests separately establish policy enforcement and simulator arithmetic.
const frontend = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const worktree = path.dirname(frontend), dist = path.join(frontend, 'dist')
const out = path.resolve(process.env.EVIDENCE_DIR || path.join(worktree, 'target/wave13-browser'))
assert.ok(out.startsWith(worktree + path.sep))
await fs.mkdir(out, { recursive: true })
process.env.TEMP = process.env.TMP = path.join(out, 'browser-tmp')
await fs.mkdir(process.env.TEMP, { recursive: true })
const chrome = process.env.CHROME_EXECUTABLE_PATH || 'C:/Program Files/Google/Chrome/Application/chrome.exe'
await fs.access(chrome)
const origin = 'http://127.0.0.1:19113', checks = {}, errors = [], external = [], unknown = [], posts = [], screenshots = []
const check = (name, value = true) => { assert.ok(value, name); checks[name] = true; console.log('CHECK ' + name) }
const disclaimer = '基于当前账号留存脱敏轨迹与冻结参考单价的离线预演，非供应商实时账单，不替代真实线上灰度'
const secret = 'PRIVATE_PATH_AND_RAW_POLICY_MUST_NOT_RENDER'
const blockedCodes = ['POLICY_PROTECTED_PATH', 'POLICY_SELF_MODIFICATION_BLOCKED', 'POLICY_TURN_FILE_LIMIT', 'POLICY_TURN_BYTE_LIMIT', 'POLICY_MCP_DISABLED', 'POLICY_INVALID', 'POLICY_TOO_LARGE', 'POLICY_LINK_REJECTED', 'POLICY_READ_ERROR', 'POLICY_INVALID_PATH', 'POLICY_LOCAL_UNSUPPORTED', 'POLICY_FUTURE_CODE']
let seq = 0
const event = fields => ({ seq: ++seq, turnId: 'policy-turn', ...fields })
const events = blockedCodes.flatMap((code, index) => {
  const common = { toolCallId: 'blocked-' + index, toolName: index === 4 ? 'external_mcp_call' : 'write_file', errorCode: code, policyViolation: { code, reason: secret }, error: secret }
  return [event({ type: 'tool_start', toolName: common.toolName, toolCallId: common.toolCallId, arguments: { path: secret } }),
    ...(index === 10 ? [] : [event({ ...common, type: 'tool_end', ok: false, mutationReceipt: { effect: 'NO_EFFECT', phase: 'VALIDATING' } })]),
    event({ ...common, type: 'tool_settlement', outcome: 'NO_EFFECT', dispatched: false, errorClass: 'POLICY_DENIED' })]
})
for (const [id, approved] of [['approval-pending', null], ['approval-allowed', true], ['approval-denied', false]]) {
  events.push(event({ type: 'approval_required', toolCallId: id, toolName: 'write_file', approvalId: id, policyApproval: { code: 'POLICY_APPROVAL_REQUIRED', reason: secret } }))
  if (approved !== null) events.push(event({ type: 'approval_resolved', toolName: 'write_file', toolCallId: id, approvalId: id, approved }))
  if (approved === true) events.push(event({ type: 'tool_end', toolName: 'write_file', toolCallId: id, ok: true, output: '经审批后的执行结果仍应可见。' }))
}
const project = { id: 'policy-project', name: '项目策略验收', source: 'server' }
const session = { id: 'policy-session', projectId: project.id, title: '策略保护验收', status: 'FAILED', revision: 1, turns: [{ id: 'policy-turn', prompt: '核对受保护的项目操作', status: 'FAILED' }, { id: 'legacy-turn', prompt: '历史任务', status: 'SUCCEEDED' }], events }
const simulation = (input, empty = false) => {
  const sampleCount = empty ? 0 : input.includeMultimodal ? 5 : 4, known = empty ? 0 : sampleCount - 1
  return { schemaVersion: 'router-simulator-v1', ...input, sampleCount, knownUsageCount: known, unknownUsageCount: empty ? 0 : 1, unknownModelCount: empty ? 0 : 1, missingConfidenceCount: empty ? 0 : 2, comparableSampleCount: empty ? 0 : 2,
    scenarios: ['always_pro', 'always_flash', 'current_observed', 'simulated_policy'].map((id, index) => ({ id, sampleCount, knownUsageCount: known, unknownUsageCount: empty ? 0 : 1, knownCostCount: empty ? 0 : known - (index === 2 ? 1 : 0), unknownCostCount: empty ? 0 : index === 2 ? 2 : 1,
      estimatedUsd: null, estimatedKnownUsd: empty ? null : [0.0036, 0.0005, 0.0012, input.budgetMode === 'quality' ? 0.0036 : 0.0018][index], estimatedSavingsPctVsPro: empty ? null : [0, 86.1, 50, input.budgetMode === 'quality' ? 0 : 50][index], comparableSampleCount: empty ? 0 : 2,
      tierDistribution: empty ? {} : { ...(index === 0 ? { pro: sampleCount } : index === 1 ? { flash: sampleCount } : index === 2 ? { flash: 1, pro: 1, local: 1, unknown: 1 } : { flash: 2, pro: 2 }), ...(input.includeMultimodal && index >= 2 ? { mm_cloud_vlm: 1 } : {}) },
      estimatedP50LatencyMs: empty ? null : [2400, null, 1200, 1800][index], latencySampleCount: empty ? 0 : index === 1 ? 0 : index === 2 ? 3 : sampleCount, latencyMethod: index === 2 ? 'observed_completed_trace_p50' : 'empirical_same_model_and_modality_p50_mapping; null_if_any_target_timing_missing; association_not_causal_SLA' })), source: { scope: 'current_account_retained_traces', priceVersion: 'frozen-reference-v1' }, disclaimer }
}
const browser = await chromium.launch({ executablePath: chrome, headless: true, args: ['--disable-background-networking', '--disable-component-update', '--disable-sync', '--no-first-run'] })
let status = 'FAILED', page
try {
  for (const width of [1440, 390]) {
    const context = await browser.newContext({ viewport: { width, height: width === 1440 ? 1000 : 844 }, serviceWorkers: 'block' })
    page = await context.newPage(); page.setDefaultTimeout(10000)
    page.on('pageerror', error => errors.push({ width, type: 'page', message: error.message }))
    page.on('console', message => { if (message.type() === 'error') errors.push({ width, type: 'console', message: message.text() }) })
    let mode = 'normal', delayedStarted, releaseDelayed
    await context.route('**/*', async route => {
      const request = route.request(), url = new URL(request.url()), name = url.pathname
      if (url.origin !== origin) { external.push(request.url()); return route.abort() }
      const reply = data => route.fulfill({ json: data })
      if (name.startsWith('/api/')) {
        if (request.method() !== 'GET') posts.push({ width, path: name, method: request.method(), body: request.postDataJSON() })
        if (name === '/api/auth/me') return reply({ user: { id: 'policy-owner', username: '离线验收', role: 'user', csrf: 'fixture' } })
        if (name === '/api/ai/governance') return reply({ day: '2026-12-06', timezone: 'UTC', limits: { dailyRequests: 100, dailyTokens: 10000, accountConcurrency: 2 }, requests: 4, budgetChargedTokens: 400, knownTokens: 300, unknownUsageRequests: 1, active: 0, remainingTokens: 9600 })
        if (name === '/api/ai/governance/events' || name === '/api/ai/governance/traces') return reply([])
        if (name === '/api/ai/governance/traces/query') return reply({ totalMatched: 0, returnedCount: 0, offset: 0, limit: 50, availableFacets: {}, items: [] })
        if (name === '/api/ai/governance/analytics') return reply({ byRouterTier: [], byTaskType: [], failureBreakdown: [], spanKindStats: [], dagSummary: { dagTaskCount: 0, avgConcurrency: 0, avgSavedDurationMs: 0 } })
        if (name === '/api/ai/manus/memory') return reply({ text: '' })
        if (name === '/api/ai/capabilities') return reply({ router: { enabled: false } })
        if (name === '/api/ai/governance/router/simulate') {
          assert.equal(request.method(), 'POST')
          const input = request.postDataJSON()
          assert.deepEqual(Object.keys(input).sort(), ['budgetMode', 'confidenceThreshold', 'includeMultimodal', 'windowDays'])
          assert.ok(['economy', 'balanced', 'quality'].includes(input.budgetMode))
          assert.ok(input.confidenceThreshold >= 0 && input.confidenceThreshold <= 1 && typeof input.confidenceThreshold === 'number')
          assert.equal(typeof input.includeMultimodal, 'boolean'); assert.ok(Number.isInteger(input.windowDays) && input.windowDays >= 1 && input.windowDays <= 30)
          if (mode === 'malformed') return reply({ schemaVersion: 'unknown', sampleCount: 10 })
          const payload = simulation(input, mode === 'empty')
          if (mode === 'delayed') { delayedStarted?.(); await new Promise(resolve => { releaseDelayed = resolve }) }
          return reply(payload)
        }
        if (name === '/api/ai/models') return reply({ profiles: [], providers: [], systemEnabled: true, defaultModelId: 'system' })
        if (name === '/api/ai/coding/capabilities') return reply({ available: true, shellEnabled: false })
        if (name === '/api/ai/coding/projects') return reply([project])
        if (name === '/api/ai/coding/sessions') return reply([session])
        if (name === '/api/ai/coding/sessions/' + session.id) return reply(session)
        if (name.endsWith('/recovery')) return reply({ required: false, operations: [] })
        if (name === '/api/ai/coding/recent' || name === '/api/ai/work/evidence/recent-reports') return reply([])
        unknown.push(request.method() + ' ' + name); return reply({})
      }
      const file = name.startsWith('/assets/') || name.startsWith('/favicon.') ? name.slice(1) : 'index.html'
      return route.fulfill({ body: await fs.readFile(path.join(dist, file)), contentType: ({ '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.ico': 'image/x-icon', '.svg': 'image/svg+xml' })[path.extname(file)] || 'application/octet-stream' })
    })
    await page.goto(origin + '/governance')
    const simulator = page.getByTestId('router-simulator'), run = simulator.getByRole('button', { name: '运行离线预演', exact: true })
    await simulator.waitFor(); await page.waitForFunction(() => !document.querySelector('main.workspace')?.textContent.includes('读取中…'))
    const idle = () => page.waitForFunction(() => document.querySelector('[data-testid="router-simulator"]')?.getAttribute('aria-busy') === 'false')
    check(`${width}-initial-state-has-no-invented-results`, await simulator.getByTestId('simulator-scenario').count() === 0 && (await simulator.innerText()).includes('尚未生成模拟结果'))
    check(`${width}-exact-disclaimer-always-visible`, (await simulator.getByTestId('simulator-disclaimer').innerText()) === disclaimer)
    await run.click(); await simulator.getByTestId('simulator-scenario').first().waitFor()
    check(`${width}-four-contract-scenarios`, JSON.stringify(await simulator.getByTestId('simulator-scenario').evaluateAll(nodes => nodes.map(node => node.dataset.scenario))) === JSON.stringify(['always_pro', 'always_flash', 'current_observed', 'simulated_policy']))
    check(`${width}-default-controls-post`, posts.at(-1).body.budgetMode === 'balanced' && posts.at(-1).body.confidenceThreshold === 0.7 && posts.at(-1).body.windowDays === 7 && posts.at(-1).body.includeMultimodal === false)
    check(`${width}-known-unknown-and-comparable-usage`, /已知 usage 3 条；未知 usage 1 条/.test(await simulator.getByTestId('simulator-usage-scope').innerText()) && /共同可比样本 2 条/.test(await simulator.innerText()))
    check(`${width}-partial-cost-is-not-full-bill`, (await simulator.innerText()).includes('$0.003600') && /全量估算费用（USD）\s*未知/.test(await simulator.innerText()) && (await simulator.innerText()).includes('非全量节省'))
    check(`${width}-observed-and-empirical-latency-distinct`, (await simulator.locator('[data-scenario="current_observed"]').innerText()).includes('实测端到端 P50\n1,200 ms') && (await simulator.locator('[data-scenario="simulated_policy"]').innerText()).includes('经验估算 P50（非因果 SLA）\n1,800 ms'))
    check(`${width}-missing-timing-pool-stays-unknown`, (await simulator.locator('[data-scenario="always_flash"]').innerText()).includes('缺少目标模型同模态时延样本') && await simulator.getByText('暂无可用估计', { exact: true }).count() === 1)
    check(`${width}-tier-distribution-bars`, await simulator.locator('.sim-tier-bar').count() === 4 && (await simulator.locator('[data-scenario="current_observed"]').innerText()).includes('未知 1'))
    const slider = simulator.getByRole('slider', { name: '路由置信度阈值' })
    await slider.focus(); await slider.press('Home'); check(`${width}-slider-zero-boundary`, await slider.inputValue() === '0')
    await slider.press('End'); check(`${width}-slider-one-boundary`, await slider.inputValue() === '1')
    await slider.press('ArrowLeft'); check(`${width}-slider-step-and-old-results-cleared`, await slider.inputValue() === '0.95' && await simulator.getByTestId('simulator-scenario').count() === 0)
    for (const budget of ['economy', 'quality', 'balanced']) {
      await simulator.getByLabel('预算模式', { exact: true }).selectOption(budget); await run.click(); await idle()
      check(`${width}-budget-${budget}`, posts.at(-1).body.budgetMode === budget && await simulator.getByTestId('simulator-scenario').count() === 4)
    }
    for (const days of ['1', '7', '14', '30']) {
      await simulator.getByLabel('轨迹时间窗口', { exact: true }).selectOption(days); await run.click(); await idle()
      check(`${width}-window-${days}`, posts.at(-1).body.windowDays === Number(days))
    }
    await simulator.getByLabel('纳入多模态轨迹').check(); await run.click(); await idle()
    check(`${width}-include-multimodal`, posts.at(-1).body.includeMultimodal === true && (await simulator.locator('[data-scenario="simulated_policy"]').innerText()).includes('云端视觉 1') && (await simulator.locator('[data-scenario="always_pro"]').innerText()).includes('Pro 5'))
    check(`${width}-multimodal-cost-and-latency-limits`, (await simulator.getByTestId('simulator-method').innerText()).includes('不保证视觉能力、额外费用或真实 Token 数不变') && (await simulator.getByTestId('simulator-method').innerText()).includes('缺少任何目标样本池则不输出整体估计'))
    check(`${width}-simulator-no-horizontal-overflow`, await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth && document.body.scrollWidth <= innerWidth))
    check(`${width}-all-controls-fit`, await simulator.locator('input,select,button,article').evaluateAll(nodes => nodes.every(node => { const box = node.getBoundingClientRect(); return box.left >= 0 && box.right <= innerWidth + 1 && node.scrollWidth <= node.clientWidth + 1 })))
    await simulator.scrollIntoViewIfNeeded()
    const shot = path.join(out, `simulator-${width}.png`); await page.screenshot({ path: shot, fullPage: true, animations: 'disabled' }); screenshots.push(shot)
    const cardShot = path.join(out, `simulator-card-${width}.png`); await simulator.screenshot({ path: cardShot, animations: 'disabled' }); screenshots.push(cardShot)
    mode = 'empty'; await simulator.getByLabel('纳入多模态轨迹').uncheck(); await run.click(); await simulator.getByTestId('simulator-empty').waitFor()
    check(`${width}-honest-empty-state`, await simulator.getByTestId('simulator-scenario').count() === 0 && (await simulator.innerText()).includes('不代表零费用或零延迟') && !(await simulator.innerText()).includes('$0.000000'))
    mode = 'malformed'; await run.click(); await simulator.getByRole('alert').waitFor()
    check(`${width}-malformed-response-safe-error`, (await simulator.getByRole('alert').innerText()).includes('未生成费用或延迟结论') && await simulator.getByTestId('simulator-scenario').count() === 0)
    mode = 'delayed'; const started = new Promise(resolve => { delayedStarted = resolve })
    await run.click(); await started
    check(`${width}-pending-prevents-duplicate-submit`, await simulator.getByRole('button', { name: '正在预演…', exact: true }).isDisabled())
    await simulator.getByLabel('预算模式', { exact: true }).selectOption('economy'); releaseDelayed()
    await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))))
    check(`${width}-changed-parameters-reject-stale-response`, await simulator.getByTestId('simulator-scenario').count() === 0)
    mode = 'normal'; await run.click(); await idle()
    await page.getByRole('button', { name: '刷新状态', exact: true }).click()
    await page.waitForFunction(() => !document.querySelector('main.workspace')?.textContent.includes('读取中…'))
    check(`${width}-refresh-clears-prior-simulation`, await simulator.getByTestId('simulator-scenario').count() === 0)
    await page.goto(origin + '/coding?session=' + session.id)
    const turn = page.locator('[data-turn="policy-turn"]'), cards = turn.getByTestId('coding-policy-card')
    await cards.first().waitFor()
    if (width === 390) await page.waitForFunction(() => document.querySelector('#studio-sidebar').getBoundingClientRect().right <= 0)
    check(`${width}-policy-one-card-per-call`, await cards.count() === 15)
    for (const code of blockedCodes.slice(0, -1)) check(`${width}-${code}`, await cards.locator(`xpath=self::*[@data-policy-code="${code}"]`).count() === 1)
    check(`${width}-settlement-only-policy-card`, (await turn.locator('[data-policy-code="POLICY_LOCAL_UNSUPPORTED"]').innerText()).includes('无法验证项目策略要求'))
    check(`${width}-unknown-code-safe-fallback`, (await turn.locator('[data-policy-code="POLICY_DENIED"]').innerText()).includes('项目安全策略已阻止'))
    check(`${width}-policy-no-effect-and-action-guidance`, await cards.getByText('未执行 · 无副作用', { exact: true }).count() === 12 && (await cards.first().innerText()).includes('项目维护者审核策略'))
    check(`${width}-approval-state-not-blanket-permission`, (await turn.innerText()).includes('项目策略要求审批') && (await turn.innerText()).includes('项目策略审批已通过') && (await turn.innerText()).includes('项目策略审批已拒绝') && (await turn.innerText()).includes('审批不会解除其他项目限制'))
    await turn.locator('.coding-tool-event summary').click()
    await turn.locator('.coding-tool-event').getByText('经审批后的执行结果仍应可见。', { exact: true }).waitFor({ state: 'visible' })
    check(`${width}-approved-execution-result-preserved`, (await turn.locator('.coding-tool-events').innerText()).includes('经审批后的执行结果仍应可见。') && await turn.locator('.coding-tool-event').count() === 1)
    check(`${width}-private-policy-payload-never-rendered`, !(await turn.innerText()).includes(secret) && await cards.locator('pre,button,input,script,img').count() === 0)
    check(`${width}-legacy-turn-compatible`, await page.locator('[data-turn="legacy-turn"]').getByTestId('coding-policy-card').count() === 0)
    await cards.first().evaluate(element => { const scroller = element.closest('.coding-conversation'); scroller.style.scrollBehavior = 'auto'; scroller.scrollTop += element.getBoundingClientRect().top - scroller.getBoundingClientRect().top - 12 })
    check(`${width}-coding-no-overflow`, await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth && document.body.scrollWidth <= innerWidth && document.querySelector('.coding-conversation').scrollWidth <= document.querySelector('.coding-conversation').clientWidth))
    check(`${width}-policy-cards-fit`, await cards.evaluateAll(nodes => nodes.every(node => { const box = node.getBoundingClientRect(); return box.left >= 0 && box.right <= innerWidth + 1 && node.scrollWidth <= node.clientWidth + 1 })))
    const codingShot = path.join(out, `policy-${width}.png`); await page.screenshot({ path: codingShot, animations: 'disabled' }); screenshots.push(codingShot)
    await context.close()
  }
  check('only-simulation-posts-no-model-or-mutation', posts.every(post => post.path === '/api/ai/governance/router/simulate'))
  check('zero-console-and-page-errors', errors.length === 0)
  check('zero-external-requests', external.length === 0)
  check('zero-unregistered-api', unknown.length === 0)
  status = 'PASSED'
} catch (error) {
  await fs.writeFile(path.join(out, 'failure.json'), JSON.stringify({ error: String(error), checks, errors, external, unknown, posts }, null, 2))
  if (page && !page.isClosed()) await page.screenshot({ path: path.join(out, 'failure.png'), fullPage: true }).catch(() => {})
  throw error
} finally {
  await fs.writeFile(path.join(out, 'report.json'), JSON.stringify({ status, browser: 'real installed Chrome', browserVersion: browser.version(), executable: chrome, nodeVersion: process.version, passed: Object.keys(checks).length, failed: status === 'PASSED' ? 0 : 1, skipped: 0, viewports: [1440, 390], checks, errors, external, unknown, posts, screenshots, modelCalls: 0, scope: 'Production Vue assets and local intercepted API fixtures. Real slider/select/checkbox controls, four scenario contracts, unknown and empty accounting, stale response protection, and safe policy-event cards. Java/Node tests separately verify calculations and enforcement.' }, null, 2))
  await browser.close()
}
console.log(JSON.stringify({ status, passed: Object.keys(checks).length, failed: 0, skipped: 0, evidenceDir: out }))
