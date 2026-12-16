import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { chromium } from 'playwright'

// Production Vue assets in real Chrome; every application request is intercepted
// locally. These checks verify UI contracts, not upstream model security.
const frontend = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const workspace = path.resolve(frontend, '..')
const dist = path.join(frontend, 'dist')
const out = path.resolve(process.env.EVIDENCE_DIR || path.join(workspace, 'target/wave2-pii-browser'))
assert.ok(out.startsWith(workspace + path.sep), 'Evidence must stay inside the worktree')
await fs.mkdir(out, { recursive: true })
process.env.TEMP = process.env.TMP = path.join(out, 'browser-tmp')
await fs.mkdir(process.env.TEMP, { recursive: true })
const origin = 'http://127.0.0.1:19062'
const chrome = process.env.CHROME_EXECUTABLE_PATH || 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe'
await fs.access(chrome)
const browser = await chromium.launch({ executablePath: chrome, headless: true, args: ['--disable-background-networking', '--disable-component-update', '--no-first-run', '--disable-sync', '--metrics-recording-only'] })
const context = await browser.newContext({ viewport: { width: 1440, height: 1000 }, serviceWorkers: 'block' })
const page = await context.newPage()
page.setDefaultTimeout(10000)
const checks = {}, errors = [], external = [], unknown = []
const check = (name, value = true) => { assert.ok(value, name); checks[name] = true; console.log('CHECK ' + name) }
page.on('pageerror', error => errors.push({ type: 'page', message: error.message }))
page.on('console', message => { if (message.type() === 'error') errors.push({ type: 'console', message: message.text() }) })
const stamp = '2026-12-04T00:00:00Z'
const privateMarker = 'PRIVATE_SUMMARY_MUST_NOT_RENDER'
const categories = ['private_key', 'api_key', 'bearer_token', 'jwt', 'china_mobile', 'china_resident_id', 'payment_card', 'email']
const redacted = { action: 'redacted', categories: ['china_mobile', 'email', 'email', privateMarker], redactedCount: 2, sanitizedText: privateMarker, findings: [{ maskedSample: privateMarker }] }
const audited = { action: 'audit_flagged', categories, redactedCount: 0, detectedCount: 8 }
const blocked = { action: 'blocked', categories: ['api_key'], redactedCount: 0 }
const turns = [
  { id: 'redacted', text: '请整理已脱敏的联系信息。', answer: '已根据安全处理后的资料整理完成。', piiGuardSummary: redacted },
  { id: 'audit', text: '查看本轮审计状态。', answer: '本轮已按审计模式处理。', piiGuardSummary: audited },
  { id: 'blocked', text: '核对发送前保护。', status: 'FAILED', error: '检测到敏感信息，已阻止发送，请移除后重试。', piiGuardSummary: blocked },
  { id: 'legacy', text: '历史记录没有保护字段。', answer: '历史回复仍正常显示。' },
  { id: 'pass', text: '普通公开内容。', answer: '公开内容回复。', piiGuardSummary: { action: 'pass', categories: [], redactedCount: 0 } },
  { id: 'invalid', text: '兼容未知保护状态。', answer: '保留正常回复。', piiGuardSummary: { action: privateMarker, categories: [privateMarker], redactedCount: privateMarker } },
].map(turn => ({ status: 'SUCCEEDED', createdAt: stamp, events: [], attachments: [], artifacts: [], ...turn }))
const conversation = mode => ({ id: 'pii-' + mode, partnerId: 'office', mode, title: '发送前保护回执', revision: 1, total: turns.length, nextBefore: null, turns })
const catalog = JSON.parse(await fs.readFile(path.join(workspace, 'src/main/resources/work/catalog.json'), 'utf8'))
const trace = { traceId: 'pii-protected-trace', status: 'SUCCEEDED', model: 'local-fixture', provider: 'local', durationMs: 35, spans: [
  ...[redacted, audited, blocked].map((meta, i) => ({ spanId: 'pii-' + i, kind: 'pii_guard', name: 'outbound', status: i === 2 ? 'FAILED' : 'SUCCEEDED', offsetMs: i * 5, durationMs: 5, meta })),
  { spanId: 'llm', kind: 'llm', name: 'model', status: 'SUCCEEDED', offsetMs: 15, durationMs: 20, meta: { inputTokens: 20, outputTokens: 10, privateText: privateMarker } },
] }
let legacyGovernance = false
await context.route('**/*', async route => {
  const request = route.request(), url = new URL(request.url()), name = url.pathname
  if (url.origin !== origin) { external.push(request.url()); return route.abort() }
  if (name.startsWith('/api/')) {
    let data
    if (name === '/api/auth/me') data = { user: { id: 'pii-fixture-owner', username: '离线验证', role: 'user', csrf: 'fixture' } }
    else if (name === '/api/ai/models') data = { profiles: [], providers: [], systemEnabled: true, defaultModelId: 'system' }
    else if (name === '/api/ai/work/catalog') data = catalog
    else if (name === '/api/ai/work/partners') data = catalog.partners.map(p => p.id)
    else if (name === '/api/ai/work/partners/office') data = { partner: catalog.partners.find(p => p.id === 'office'), policy: { enabled: true, mode: 'ALLOW' } }
    else if (name === '/api/ai/work/partners/office/summon') data = { partners: ['office'], skills: [] }
    else if (name === '/api/ai/work/partners/office/resources') data = []
    else if (name === '/api/ai/work/partners/office/conversations') data = [conversation('partner')]
    else if (name === '/api/ai/work/partners/office/conversations/pii-partner/page') data = conversation('partner')
    else if (name === '/api/ai/assistant/partners/office/conversations') data = [conversation(url.searchParams.get('mode'))]
    else if (/^\/api\/ai\/assistant\/partners\/office\/conversations\/pii-(chat|work)\/page$/.test(name)) data = conversation(url.searchParams.get('mode'))
    else if (name === '/api/ai/governance') data = { day: '2026-12-04', timezone: 'UTC', requests: 1, budgetChargedTokens: 30, knownTokens: 30, unknownUsageRequests: 0, active: 0, remainingTokens: 1000, limits: { dailyRequests: 100, dailyTokens: 1030, accountConcurrency: 2 } }
    else if (name === '/api/ai/governance/events') data = []
    else if (name === '/api/ai/manus/memory') data = { text: '' }
    else if (name === '/api/ai/capabilities') data = { router: { enabled: false } }
    else if (name === '/api/ai/governance/traces') data = legacyGovernance ? [{ ...trace, spans: [trace.spans.at(-1)] }] : [trace]
    else if (name === '/api/ai/governance/traces/query' || name === '/api/ai/governance/analytics') data = {}
    else if (name === '/api/ai/governance/traces/' + trace.traceId) data = legacyGovernance ? { ...trace, spans: [trace.spans.at(-1)] } : trace
    else { unknown.push(request.method() + ' ' + name); return route.fulfill({ status: 404, json: { message: '未登记的本机测试接口' } }) }
    return route.fulfill({ json: data })
  }
  const asset = name.startsWith('/assets/') ? name.slice(1) : 'index.html'
  return route.fulfill({ body: await fs.readFile(path.join(dist, asset)), contentType: ({ '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml' })[path.extname(asset)] || 'application/octet-stream' })
})

async function reveal(locator) {
  await locator.evaluate(element => {
    const scroller = element.closest('.coding-conversation,.task-stream')
    if (scroller) { scroller.style.scrollBehavior = 'auto'; scroller.scrollTop += element.getBoundingClientRect().top - scroller.getBoundingClientRect().top - 18 }
    else element.scrollIntoView({ block: 'center', behavior: 'instant' })
  })
}
async function bounded(locator) {
  return locator.evaluateAll(elements => elements.every(element => {
    const bounds = element.getBoundingClientRect()
    return bounds.left >= 0 && bounds.right <= innerWidth + 1 && element.scrollWidth <= element.clientWidth + 1
  }))
}
async function settledMobile() {
  await page.waitForFunction(() => !document.querySelector('#studio-sidebar') || document.querySelector('#studio-sidebar').getBoundingClientRect().right <= 0)
}
async function checkTurns(surface) {
  const badge = id => page.locator(`[data-turn="${id}"]`).getByTestId('pii-guard-badge')
  await badge('redacted').waitFor({ state: 'attached' })
  check(surface + '-redacted-count-and-categories', /已自动脱敏 2 处敏感信息/.test(await badge('redacted').innerText()) && /手机号、邮箱/.test(await badge('redacted').innerText()))
  check(surface + '-audit-is-not-described-as-redacted', /安全审计命中/.test(await badge('audit').innerText()) && /已按审计模式放行/.test(await badge('audit').innerText()) && !/已自动脱敏/.test(await badge('audit').innerText()))
  check(surface + '-blocked-visible-on-failed-turn', /已阻止发送敏感信息/.test(await badge('blocked').innerText()) && /未发送至模型/.test(await badge('blocked').innerText()))
  check(surface + '-legacy-pass-unknown-compatible', await badge('legacy').count() === 0 && await badge('pass').count() === 0 && await badge('invalid').count() === 0)
  check(surface + '-only-safe-summary-fields', !(await page.locator('body').innerText()).includes(privateMarker) && !(await page.locator('body').innerHTML()).includes(privateMarker))
  check(surface + '-badge-accessible-status', await badge('redacted').getAttribute('role') === 'status')
  check(surface + '-all-badges-no-overflow', await bounded(page.getByTestId('pii-guard-badge')) && await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth))
  await reveal(badge('redacted'))
  await page.screenshot({ path: path.join(out, surface + '.png'), animations: 'disabled' })
}

let status = 'FAILED'
try {
  for (const width of [1440, 390]) {
    await page.setViewportSize({ width, height: width === 1440 ? 1000 : 844 })
    for (const mode of ['chat', 'work']) {
      await page.goto(origin + '/assistant?mode=' + mode + '&conversation=pii-' + mode)
      await page.getByTestId('assistant-prompt').waitFor()
      if (width === 390) {
        await settledMobile()
        const closeResults = page.getByRole('button', { name: '关闭成果面板', exact: true })
        if (await closeResults.isVisible()) await closeResults.click()
      }
      await checkTurns(mode + '-' + width)
    }
    await page.goto(origin + '/partners/office?conversation=pii-partner')
    await page.getByTestId('partner-model-select').waitFor()
    await checkTurns('partner-' + width)
    await page.goto(origin + '/governance')
    const panel = page.getByTestId('trace-waterfall')
    await panel.getByTestId('trace-row').click()
    await panel.getByTestId('pii-guard-badge').nth(2).waitFor({ state: 'attached' })
    if (width === 390) await settledMobile()
    check('governance-' + width + '-three-protection-actions', await panel.getByTestId('pii-guard-badge').count() === 3 && /PII 保护/.test(await panel.innerText()))
    check('governance-' + width + '-safe-metadata', !(await panel.innerHTML()).includes(privateMarker) && /inputTokens: 20/.test(await panel.innerText()))
    check('governance-' + width + '-no-overflow', await bounded(panel.getByTestId('pii-guard-badge')) && await bounded(panel.getByTestId('trace-detail')) && await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth))
    await panel.getByTestId('trace-detail').scrollIntoViewIfNeeded()
    await page.screenshot({ path: path.join(out, 'governance-' + width + '.png'), animations: 'disabled' })
  }
  legacyGovernance = true
  await page.reload()
  await page.getByTestId('trace-row').click()
  await page.getByTestId('waterfall-span').waitFor()
  check('legacy-governance-without-pii-compatible', await page.getByTestId('pii-guard-badge').count() === 0 && /inputTokens: 20/.test(await page.getByTestId('trace-detail').innerText()))
  check('zero-console-and-page-errors', errors.length === 0)
  check('zero-unregistered-api-calls', unknown.length === 0)
  check('zero-external-requests', external.length === 0)
  status = 'PASSED'
} catch (error) {
  await fs.writeFile(path.join(out, 'failure.json'), JSON.stringify({ error: String(error), url: page.url(), errors, unknown }, null, 2))
  await page.screenshot({ path: path.join(out, 'failure.png'), animations: 'disabled' })
  throw error
} finally {
  await fs.writeFile(path.join(out, 'report.json'), JSON.stringify({ status, browser: 'real Chrome', chromeVersion: browser.version(), viewportWidths: [1440, 390], passed: Object.keys(checks).length, failed: status === 'PASSED' ? 0 : 1, skipped: 0, checks, errors, unknown, external, paidModelRequests: 0, scope: 'Local intercepted fixtures and production Vue build; backend outbound security verified separately.' }, null, 2))
  await browser.close()
}
console.log(JSON.stringify({ status, passed: Object.keys(checks).length, failed: 0, skipped: 0 }))
