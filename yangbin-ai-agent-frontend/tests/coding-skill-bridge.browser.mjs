import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { chromium } from 'playwright'

// Real installed Chrome and production Vue assets. API fixtures never leave loopback.
const frontend = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const dist = path.resolve(process.env.FRONTEND_DIST || path.join(frontend, 'dist'))
const out = path.resolve(process.env.EVIDENCE_DIR || path.join(frontend, '../target/wave10-skill-browser'))
await fs.mkdir(out, { recursive: true })
process.env.TEMP = process.env.TMP = path.join(out, 'browser-tmp')
await fs.mkdir(process.env.TEMP, { recursive: true })
const chrome = process.env.CHROME_EXECUTABLE_PATH || 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe'
await fs.access(chrome)
const browser = await chromium.launch({ executablePath: chrome, headless: true, args: ['--disable-background-networking', '--disable-component-update', '--disable-sync', '--no-first-run'] })
const context = await browser.newContext({ serviceWorkers: 'block' })
const page = await context.newPage()
page.setDefaultTimeout(12000)
const origin = 'http://127.0.0.1:19070', checks = {}, errors = [], external = [], unknown = [], posts = []
const check = (name, value = true) => { assert.ok(value, name); checks[name] = true; console.log('CHECK ' + name) }
page.on('pageerror', error => errors.push({ type: 'page', message: error.message }))
page.on('console', message => { if (message.type() === 'error') errors.push({ type: 'console', message: message.text() }) })
const project = { id: 'skill-project', name: '只读技能桥接验证', source: 'server' }
const xss = '<img src=x onerror=window.__skillXss=1><script>window.__skillXss=1</script>'
const hits = [
  { id: 'builtin-review', name: '代码审查 ' + xss, category: '工程 ' + xss, summary: '先核对输入与权限，再验证证据。' + xss,
    instructionsExcerpt: '只读取相关代码，不运行技能附带脚本。\n' + xss + 'unbroken-guidance-'.repeat(120), source: 'built-in' },
  { id: 'private-review', name: '当前账号的审阅流程', category: '个人技能', summary: 'summary'.repeat(100), instructionsExcerpt: '已脱敏的私有指引片段。', source: 'private' },
]
let seq = 0
const event = fields => ({ seq: ++seq, turnId: 'skill-turn', toolName: 'skill_lookup', ...fields })
const events = []
const call = (id, end) => {
  events.push(event({ type: 'tool_start', toolCallId: id, arguments: { limit: 5 } }))
  if (end) events.push(event({ type: 'tool_end', toolCallId: id, ...end }))
}
call('success', { ok: true, skillLookup: { hits, notice: 'FAKE_PERMISSION_GRANT' } })
call('empty', { ok: true, skillLookup: { hits: [] } })
call('timeout', { ok: false, error: 'private-host-error-should-not-display' })
call('malformed', { ok: true, output: '{"hits":[' })
call('pending')
call('legacy-output', { ok: true, output: JSON.stringify({ hits: [{ ...hits[1], name: '旧版 JSON 回执技能' }] }) })
call('bounded', { ok: true, skillLookup: { hits: Array.from({ length: 12 }, (_, i) => ({ ...hits[1], id: 'cap-' + i, name: '长名称' + 'x'.repeat(400), category: 'y'.repeat(400), source: 'untrusted-source' })) } })
const session = { id: 's-skill', projectId: project.id, title: '技能只读查询', status: 'SUCCEEDED', revision: 1,
  turns: [{ id: 'skill-turn', prompt: '查询当前账号可用的代码审阅技能', status: 'SUCCEEDED' }, { id: 'legacy-turn', prompt: '历史任务', status: 'SUCCEEDED' }], events }
await context.route('**/*', async route => {
  const request = route.request(), url = new URL(request.url()), name = url.pathname, method = request.method()
  if (url.origin !== origin) { external.push(request.url()); return route.abort() }
  if (name.startsWith('/api/')) {
    let data = {}
    if (method !== 'GET') posts.push({ path: name, method })
    if (name === '/api/auth/me') data = { user: { id: 'fixture-owner', username: '离线验证', role: 'admin', csrf: 'fixture' } }
    else if (name === '/api/ai/models') data = { profiles: [], providers: [], systemEnabled: true, defaultModelId: 'system' }
    else if (name === '/api/ai/coding/capabilities') data = { available: true, shellEnabled: false }
    else if (name === '/api/ai/coding/projects') data = [project]
    else if (name === '/api/ai/coding/sessions') data = [session]
    else if (name === '/api/ai/coding/sessions/' + session.id) data = session
    else if (name.endsWith('/recovery')) data = { required: false, operations: [] }
    else if (name.endsWith('/events')) return route.fulfill({ contentType: 'text/event-stream', body: ': local fixture\n\n' })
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
    await page.goto(origin + '/coding?session=' + session.id)
    const turn = page.locator('[data-turn="skill-turn"]'), cards = turn.getByTestId('coding-skill-lookup')
    await cards.first().waitFor()
    if (width === 390) await page.waitForFunction(() => document.querySelector('#studio-sidebar').getBoundingClientRect().right <= 0)
    check(width + '-paired-one-card-per-call', await cards.count() === 7)
    check(width + '-legacy-turn-compatible', await page.locator('[data-turn="legacy-turn"]').getByTestId('coding-skill-lookup').count() === 0)
    check(width + '-names-and-sources', (await cards.first().innerText()).includes('代码审查') && (await cards.first().innerText()).includes('当前账号的审阅流程') && JSON.stringify(await cards.first().getByTestId('skill-source').allTextContents()) === JSON.stringify(['Built-in', 'Private']))
    check(width + '-read-only-boundary', (await cards.first().innerText()).includes('技能指引仅作参考，不授予工具权限') && !(await cards.first().innerText()).includes('FAKE_PERMISSION_GRANT'))
    check(width + '-empty-friendly', (await cards.nth(1).innerText()).includes('没有找到匹配技能'))
    check(width + '-failure-generic', (await cards.nth(2).innerText()).includes('查询未完成') && !(await cards.nth(2).innerText()).includes('private-host-error'))
    check(width + '-malformed-safe', (await cards.nth(3).innerText()).includes('技能回执不完整'))
    check(width + '-pending-state', (await cards.nth(4).innerText()).includes('正在查询'))
    check(width + '-legacy-json-output', (await cards.nth(5).innerText()).includes('旧版 JSON 回执技能'))
    check(width + '-hit-limit-and-unknown-source', await cards.nth(6).getByTestId('skill-hit').count() === 8 && (await cards.nth(6).innerText()).includes('来源未记录') && !(await cards.nth(6).innerText()).includes('Private'))
    check(width + '-summary-truncated', await cards.first().getByTestId('skill-summary').nth(1).evaluate(el => el.textContent.length <= 241 && el.textContent.endsWith('…')))
    await cards.first().locator('.skill-instructions summary').first().click()
    check(width + '-instructions-expand-and-truncate', await cards.first().getByTestId('skill-instructions').first().isVisible() && await cards.first().getByTestId('skill-instructions').first().evaluate(el => el.textContent.length <= 1201 && el.textContent.endsWith('…')))
    check(width + '-html-escaped', (await cards.first().innerText()).includes('<img') && await cards.locator('img,script,iframe,a').count() === 0 && await page.evaluate(() => window.__skillXss === undefined))
    check(width + '-no-execution-or-approval-actions', await cards.locator('button,input,form').count() === 0 && await page.getByTestId('coding-approval').count() === 0)
    check(width + '-no-duplicate-generic-log', await turn.locator('.coding-tool-events').count() === 0)
    await reveal(cards.first())
    check(width + '-cards-no-overflow', await bounded(cards) && await bounded(cards.getByTestId('skill-hit')))
    check(width + '-page-no-overflow', await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth && document.body.scrollWidth <= innerWidth && document.querySelector('.coding-conversation').scrollWidth <= document.querySelector('.coding-conversation').clientWidth))
    await page.screenshot({ path: path.join(out, 'skills-' + width + '.png'), animations: 'disabled' })
    await cards.first().locator('.skill-instructions summary').first().click()
    check(width + '-instructions-collapse', !await cards.first().getByTestId('skill-instructions').first().isVisible())
  }
  check('no-mutation-or-model-posts', posts.length === 0)
  check('zero-console-and-page-errors', errors.length === 0)
  check('zero-unexpected-api', unknown.length === 0)
  check('zero-external-requests', external.length === 0)
  status = 'PASSED'
} catch (error) {
  await fs.writeFile(path.join(out, 'failure.json'), JSON.stringify({ error: String(error), checks, errors, unknown, external, posts }, null, 2))
  await page.screenshot({ path: path.join(out, 'failure.png'), fullPage: true }).catch(() => {})
  throw error
} finally {
  await fs.writeFile(path.join(out, 'report.json'), JSON.stringify({ status, browser: await browser.version(), checks, passed: Object.keys(checks).length, failed: status === 'PASSED' ? 0 : 1, skipped: 0, errors, unknown, external, posts, modelCalls: 0, viewports: [1440, 390], scope: 'Real installed Chrome + production Vue; locally intercepted API fixtures. Java/Node JSONL integration is covered by CodingSkillBridgeTest.' }, null, 2))
  await browser.close()
}
console.log(JSON.stringify({ status, passed: Object.keys(checks).length, failed: 0, skipped: 0 }))
