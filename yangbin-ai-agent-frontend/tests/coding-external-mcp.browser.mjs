import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { chromium } from 'playwright'

// Installed Chrome + production Vue build. All HTTP traffic is fulfilled locally.
const frontend = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const dist = path.resolve(process.env.FRONTEND_DIST || path.join(frontend, 'dist'))
const out = path.resolve(process.env.EVIDENCE_DIR || path.join(frontend, '../target/wave9-external-mcp-browser'))
await fs.mkdir(out, { recursive: true })
process.env.TEMP = process.env.TMP = path.join(out, 'browser-tmp')
await fs.mkdir(process.env.TEMP, { recursive: true })
const chrome = process.env.CHROME_EXECUTABLE_PATH || 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe'
await fs.access(chrome)
const browser = await chromium.launch({ executablePath: chrome, headless: true, args: ['--disable-background-networking', '--disable-component-update', '--disable-sync', '--no-first-run'] })
const context = await browser.newContext({ serviceWorkers: 'block' })
const page = await context.newPage()
page.setDefaultTimeout(12000)
const origin = 'http://127.0.0.1:19069', checks = {}, errors = [], unknown = [], external = [], posts = []
const check = (name, value = true) => { assert.ok(value, name); checks[name] = true; console.log('CHECK ' + name) }
page.on('pageerror', error => errors.push({ type: 'page', message: error.message }))
page.on('console', message => { if (message.type() === 'error') errors.push({ type: 'console', message: message.text() }) })
const project = { id: 'mcp-project', name: '外部工具审批验证', source: 'server' }
const serverId = '40000000-0000-4000-8000-000000000009'
const toolName = 'create_note_' + 'long_name_'.repeat(8)
const xss = '<img src=x onerror=window.__mcpXss=1><script>window.__mcpXss=1</script>'
const canary = 'fixture-secret-do-not-display'
const args = { serverId, toolName, arguments: { message: xss + 'abcdefghij'.repeat(160), authorization: canary, ownerId: 'foreign-owner', url: 'http://127.0.0.1/private' } }
let seq = 0, session
const event = fields => ({ seq: ++seq, turnId: 'mcp-turn', toolName: 'external_mcp_call', toolCallId: 'call-one', ...fields })
function reset(width) {
  seq = 0
  session = { id: 's-mcp-' + width, projectId: project.id, title: '账号外部工具受控调用', status: 'WAITING_APPROVAL', approvalMode: 'ask', revision: 1,
    turns: [{ id: 'mcp-turn', prompt: '调用账号授权的笔记工具', status: 'WAITING_APPROVAL' }],
    events: [event({ type: 'approval_required', approvalId: 'approve-one', arguments: args, externalMcp: { serverId, toolName, approvalStatus: 'pending' } })] }
}
await context.route('**/*', async route => {
  const request = route.request(), url = new URL(request.url()), name = url.pathname, method = request.method()
  if (url.origin !== origin) { external.push(request.url()); return route.abort() }
  if (name.startsWith('/api/')) {
    let data = {}
    if (method === 'POST') posts.push({ path: name, body: request.postDataJSON() })
    if (name === '/api/auth/me') data = { user: { id: 'fixture-owner', username: '离线验证', role: 'admin', csrf: 'fixture' } }
    else if (name === '/api/ai/models') data = { profiles: [], providers: [], systemEnabled: true, defaultModelId: 'system' }
    else if (name === '/api/ai/coding/capabilities') data = { available: true, shellEnabled: false }
    else if (name === '/api/ai/coding/projects') data = [project]
    else if (name === '/api/ai/coding/sessions') data = [session]
    else if (name === '/api/ai/coding/sessions/' + session.id) data = session
    else if (name.endsWith('/approvals/approve-one') && method === 'POST') {
      const approved = request.postDataJSON().approved
      // CodingService persists its decision before receiving the runtime's resolution.
      session.events.push({ seq: ++seq, turnId: 'mcp-turn', type: 'approval_resolved', approvalId: 'approve-one', approved })
      if (approved) session.events.push(event({ type: 'tool_start', arguments: args, externalMcp: { serverId, toolName, approvalStatus: 'approved' } }))
      session.events.push(event({ type: 'tool_end', ok: approved, error: approved ? undefined : '用户拒绝外部工具调用',
        mutationReceipt: { effect: approved ? 'APPLIED' : 'NO_EFFECT' },
        externalMcp: { serverId, toolName, serverName: '本地笔记桩 ' + xss, approvalStatus: approved ? 'approved' : 'rejected', durationMs: approved ? 37 : 0, truncated: approved,
          result: approved ? { content: [{ type: 'text', text: xss + '创建完成。'.repeat(2000) }], authorization: canary } : null } }))
      session.status = 'SUCCEEDED'; session.turns[0].status = 'SUCCEEDED'; session.revision++
      data = session
    } else if (name.endsWith('/recovery')) data = { required: false, operations: [] }
    else if (name.includes('/turns/') && name.endsWith('/events')) return route.fulfill({ contentType: 'text/event-stream', body: ': local fixture\n\n' })
    else if (name.endsWith('/events')) data = { ...session, events: session.events.filter(item => item.seq > Number(url.searchParams.get('after') || 0)) }
    else if (name === '/api/ai/coding/recent' || name === '/api/ai/work/evidence/recent-reports') data = []
    else { unknown.push(method + ' ' + name); return route.fulfill({ status: 404, json: { message: '未登记的本地接口' } }) }
    return route.fulfill({ json: data })
  }
  const file = name.startsWith('/assets/') ? name.slice(1) : name === '/favicon.ico' ? 'favicon.ico' : 'index.html'
  return route.fulfill({ body: await fs.readFile(path.join(dist, file)), contentType: ({ '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.ico': 'image/x-icon' })[path.extname(file)] || 'application/octet-stream' })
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
    const box = element.getBoundingClientRect()
    return box.left >= 0 && box.right <= innerWidth + 1 && element.scrollWidth <= element.clientWidth + 1
  }))
}
let status = 'FAILED'
try {
  for (const width of [1440, 390]) {
    await page.setViewportSize({ width, height: width === 1440 ? 1000 : 844 })
    for (const approved of [false, true]) {
      reset(width)
      await page.goto(origin + '/coding?session=' + session.id)
      const key = `${width}-${approved ? 'allow' : 'deny'}`
      const approval = page.getByTestId('coding-approval'), card = page.getByTestId('coding-external-mcp')
      await approval.waitFor()
      if (width === 390) await page.waitForFunction(() => document.querySelector('#studio-sidebar').getBoundingClientRect().right <= 0)
      check(key + '-pending-card-and-risk', (await card.innerText()).includes('等待审批') && (await approval.innerText()).includes('外部副作用'))
      check(key + '-target-visible', (await approval.innerText()).includes(serverId) && (await approval.innerText()).includes(toolName))
      check(key + '-summary-bounded-redacted', (await approval.locator('pre').innerText()).length < 900 && !(await approval.innerText()).includes(canary) && !(await approval.innerText()).includes('foreign-owner') && !(await approval.innerText()).includes('127.0.0.1/private'))
      check(key + '-approval-xss-escaped', await approval.locator('img,script').count() === 0 && (await approval.innerText()).includes('<img'))
      await reveal(approval)
      check(key + '-approval-no-overflow', await bounded(approval) && await bounded(approval.locator('pre')))
      await page.screenshot({ path: path.join(out, key + '-pending.png'), animations: 'disabled' })
      await page.getByTestId('approval-allow').scrollIntoViewIfNeeded()
      check(key + '-decision-buttons-reachable', await page.getByTestId('approval-allow').isVisible() && await page.getByTestId('approval-deny').isVisible())
      await page.screenshot({ path: path.join(out, key + '-decision.png'), animations: 'disabled' })
      const before = posts.length
      await page.getByTestId(approved ? 'approval-allow' : 'approval-deny').click()
      await approval.waitFor({ state: 'detached' })
      check(key + '-one-explicit-decision', posts.length === before + 1 && posts.at(-1).body.approved === approved)
      check(key + '-paired-one-result-card', await card.count() === 1 && await card.getAttribute('data-approval') === (approved ? 'approved' : 'rejected'))
      check(key + '-resolution-visible', (await card.innerText()).includes(approved ? '已允许' : '已拒绝'))
      if (approved) {
        check(key + '-name-duration-truncation', (await card.innerText()).includes('本地笔记桩') && (await card.innerText()).includes('37 ms') && (await card.innerText()).includes('结果已截断'))
        check(key + '-bounded-result', (await card.getByTestId('external-mcp-result').innerText()).length <= 6010)
      } else check(key + '-no-effect-no-result', (await card.innerText()).includes('NO_EFFECT') && await card.getByTestId('external-mcp-result').count() === 0)
      await card.locator('summary').click()
      check(key + '-no-credentials-or-xss', !(await card.innerText()).includes(canary) && await card.locator('img,script').count() === 0 && await page.evaluate(() => window.__mcpXss === undefined))
      await reveal(card)
      check(key + '-card-no-overflow', await bounded(card) && await bounded(card.locator('pre')))
      check(key + '-page-no-overflow', await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth && document.body.scrollWidth <= innerWidth && document.querySelector('.coding-conversation').scrollWidth <= document.querySelector('.coding-conversation').clientWidth))
      await page.screenshot({ path: path.join(out, key + '-result.png'), animations: 'disabled' })
    }
    for (const outcome of ['allow', 'unknown']) {
      reset(width)
      session.status = session.turns[0].status = 'SUCCEEDED'
      session.events = [event({ type: 'tool_start', arguments: args, externalMcp: { serverId, toolName, approvalStatus: outcome === 'allow' ? 'allow' : 'approved' } }),
        event({ type: 'tool_end', ok: outcome === 'allow', error: '外部 MCP 调用超时', mutationReceipt: { effect: outcome === 'allow' ? 'COMMITTED' : 'UNKNOWN' },
          externalMcp: { serverId, toolName, approvalStatus: outcome === 'allow' ? 'allow' : 'approved', durationMs: 30000, result: outcome === 'allow' ? 'safe result' : undefined } })]
      await page.goto(origin + '/coding?session=' + session.id)
      const card = page.getByTestId('coding-external-mcp')
      await card.waitFor()
      check(`${width}-${outcome}-state`, (await card.innerText()).includes(outcome === 'allow' ? '任务已授权' : '执行结果未知'))
      check(`${width}-${outcome}-no-false-no-effect`, !(await card.innerText()).includes('NO_EFFECT'))
      check(`${width}-${outcome}-no-extra-approval`, await page.getByTestId('coding-approval').count() === 0)
      await reveal(card)
      check(`${width}-${outcome}-bounded`, await bounded(card))
    }
  }
  check('only-approval-posts', posts.length === 4 && posts.every(post => post.path.endsWith('/approvals/approve-one')))
  check('zero-console-page-errors', errors.length === 0)
  check('zero-unexpected-api', unknown.length === 0)
  check('zero-external-requests', external.length === 0)
  status = 'PASSED'
} catch (error) {
  await fs.writeFile(path.join(out, 'failure.json'), JSON.stringify({ error: String(error), checks, errors, unknown, external }, null, 2))
  await page.screenshot({ path: path.join(out, 'failure.png'), fullPage: true }).catch(() => {})
  throw error
} finally {
  await fs.writeFile(path.join(out, 'report.json'), JSON.stringify({ status, browser: await browser.version(), executablePath: chrome, checks, passed: Object.keys(checks).length, failed: status === 'PASSED' ? 0 : 1, skipped: 0, errors, unknown, external, posts, modelCalls: 0, viewports: [1440, 390], scope: 'Real installed Chrome + production Vue; local intercepted API fixtures. Java/Node bridge integration is covered separately.' }, null, 2))
  await browser.close()
}
console.log(JSON.stringify({ status, passed: Object.keys(checks).length, failed: 0, skipped: 0 }))
