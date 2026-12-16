import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import http from 'node:http'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { chromium } from 'playwright'

// Production Vue build + real Chrome + real EventSource over loopback HTTP.
// All model/tool responses are deterministic local fixtures; no external APIs.
const frontend = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const out = path.resolve(process.env.EVIDENCE_DIR || path.join(frontend, '../target/wave4-streaming-browser'))
const dist = path.join(frontend, 'dist')
await fs.mkdir(out, { recursive: true })
process.env.TEMP = process.env.TMP = path.join(out, 'browser-tmp')
await fs.mkdir(process.env.TEMP, { recursive: true })
const catalog = JSON.parse(await fs.readFile(path.join(frontend, '../src/main/resources/work/catalog.json'), 'utf8'))
const checks = {}, errors = [], unknown = [], external = [], requests = [], connections = new Map(), chats = new Map(), sessions = new Map()
const project = { id: 'stream-project', name: '本地流式回归', source: 'server' }
let pollCount = 0
const check = (name, value = true) => { assert.ok(value, name); checks[name] = true; console.log('CHECK ' + name) }
const copy = value => structuredClone(value)
const heldPages = new Map()
function push(key, type, value) { for (const response of connections.get(key) || []) response.write(`event: ${type}\ndata: ${typeof value === 'string' ? value : JSON.stringify(value)}\n\n`) }
function close(key) { for (const response of connections.get(key) || []) response.end(); connections.delete(key) }
function connect(key, request, response) {
  response.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache', Connection: 'keep-alive' })
  response.write(': loopback stream\n\n')
  const existing = connections.get(key) || new Set(); existing.add(response); connections.set(key, existing)
  request.on('close', () => { existing.delete(response); if (!existing.size) connections.delete(key) })
}
function state(id, mode = 'chat') {
  const value = { id, partnerId: 'office', mode, title: '逐块输出校验', revision: 1, total: 1, nextBefore: null, streamProgress: { [id + '-turn']: { seq: 0 } }, turns: [{ id: id + '-turn', text: '请逐块输出内容', status: 'RUNNING', answer: '', events: [], artifacts: [], createdAt: '2026-12-04T00:00:00Z' }] }
  chats.set(id, value); return value
}
function coding(id) {
  const value = { id, projectId: project.id, title: '实时工具与审批', revision: 1, status: 'RUNNING', approvalMode: 'on-risk', turns: [{ id: id + '-turn', prompt: '检查项目文件', status: 'RUNNING' }], events: [] }
  sessions.set(id, value); return value
}
function codingEvent(session, fields) {
  const event = { turnId: session.turns[0].id, seq: (session.events.at(-1)?.seq || 0) + 1, ...fields }
  session.events.push(event); push(session.turns[0].id, 'turn_event', event); return event
}
function codingState(session, status, initial = false) {
  session.status = session.turns[0].status = status
  push(session.turns[0].id, 'turn_state', { ...session.turns[0], projectId: session.projectId, sessionId: session.id, revision: session.revision, seq: session.events.at(-1)?.seq || 0, ...(initial ? { initial: true, events: session.events } : {}) })
}
const server = http.createServer(async (request, response) => {
  const url = new URL(request.url, 'http://127.0.0.1'), name = url.pathname, method = request.method
  const json = value => { response.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' }); response.end(JSON.stringify(value)) }
  try {
    if (name.startsWith('/api/')) {
      requests.push(method + ' ' + name)
      if (name === '/api/auth/me') return json({ user: { id: 'wave4-owner', username: '离线验证', role: 'admin', csrf: 'fixture' } })
      if (name === '/api/ai/models') return json({ profiles: [], providers: [], systemEnabled: true, defaultModelId: 'system' })
      if (name === '/api/ai/work/catalog') return json(catalog)
      if (name === '/api/ai/work/partners') return json(catalog.partners.map(p => p.id))
      if (name === '/api/ai/work/partners/office/summon') return json({ partners: ['office'], skills: [] })
      if (name === '/api/ai/work/partners/office') return json({ partner: catalog.partners.find(p => p.id === 'office'), policy: { enabled: true } })
      if (name.endsWith('/resources')) return json([])
      if (name.endsWith('/conversations')) return json([...chats.values()].filter(value => !url.searchParams.get('mode') || value.mode === url.searchParams.get('mode')))
      const chat = name.match(/\/conversations\/([^/]+)\/(page|events)$/)
      if (chat) {
        const value = chats.get(chat[1]); assert.ok(value, 'known chat fixture')
        if (name.includes('/assistant/') && value.mode !== url.searchParams.get('mode')) { response.writeHead(400, { 'Content-Type': 'application/json' }); response.end('{"message":"mode mismatch"}'); return }
        if (chat[2] === 'page') {
          const held = heldPages.get(value.id)
          if (held && !held.release) { held.release = () => { heldPages.delete(value.id); json(held.value) }; return }
          return json(value)
        }
        connect(value.id, request, response); push(value.id, 'state', value); return
      }
      if (name === '/api/ai/coding/capabilities') return json({ available: true, shellEnabled: false })
      if (name === '/api/ai/coding/projects') return json([project])
      if (name.endsWith('/recovery')) return json({ required: false, operations: [] })
      if (name === '/api/ai/coding/sessions') return json([...sessions.values()])
      const codingStream = name.match(/\/projects\/([^/]+)\/turns\/([^/]+)\/events$/)
      if (codingStream) {
        const value = [...sessions.values()].find(s => s.turns[0].id === codingStream[2]); assert.equal(codingStream[1], project.id)
        connect(codingStream[2], request, response); codingState(value, value.status, true); return
      }
      const session = name.match(/\/coding\/sessions\/([^/]+)(.*)$/)
      if (session) {
        const value = sessions.get(session[1]); assert.ok(value, 'known coding fixture')
        if (!session[2]) return json(value)
        if (session[2] === '/events') { pollCount++; const after = Number(url.searchParams.get('after') || 0); return json({ after, cursor: value.events.at(-1)?.seq || 0, state: { ...value, events: value.events.filter(event => event.seq > after) } }) }
        if (session[2].startsWith('/approvals/')) { codingEvent(value, { type: 'approval_resolved', approvalId: 'approve-one', approved: true }); codingState(value, 'RUNNING'); return json(value) }
      }
      if (name === '/api/ai/coding/recent' || name === '/api/ai/work/evidence/recent-reports') return json([])
      unknown.push(method + ' ' + name); response.writeHead(404); response.end('{}'); return
    }
    if (name === '/favicon.ico') { response.writeHead(204); response.end(); return }
    const asset = name.startsWith('/assets/') ? name.slice(1) : 'index.html'
    const bytes = await fs.readFile(path.join(dist, asset))
    response.writeHead(200, { 'Content-Type': ({ '.js': 'text/javascript', '.css': 'text/css', '.html': 'text/html', '.svg': 'image/svg+xml' })[path.extname(asset)] || 'application/octet-stream' }); response.end(bytes)
  } catch (error) { errors.push({ type: 'fixture', message: String(error), path: name }); response.writeHead(500); response.end('{}') }
})
await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
const origin = 'http://127.0.0.1:' + server.address().port
const browser = await chromium.launch({ executablePath: process.env.CHROME_EXECUTABLE_PATH || 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe', headless: true, args: ['--disable-background-networking', '--disable-component-update', '--no-first-run'] })
const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } })
page.setDefaultTimeout(10000)
page.on('console', event => { if (event.type() === 'error') errors.push({ type: 'console', message: event.text() }) })
page.on('pageerror', error => errors.push({ type: 'page', message: error.message }))
await page.route('**/*', route => { if (new URL(route.request().url()).origin !== origin) { external.push(route.request().url()); return route.abort() } return route.continue() })
async function until(fn) { const start = Date.now(); while (!fn()) { assert.ok(Date.now() - start < 10000, 'fixture connection timeout'); await new Promise(resolve => setTimeout(resolve, 20)) } }
async function answer(text) { await page.waitForFunction(value => document.querySelector('[data-testid="streaming-reply"] .reply-markdown')?.textContent.trim() === value, text) }
async function noOverflow(name) { check(name, await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth && document.body.scrollWidth <= innerWidth && [...document.querySelectorAll('.streaming-reply,.coding-approval')].every(node => { const r = node.getBoundingClientRect(); return r.left >= 0 && r.right <= innerWidth + 1 && node.scrollWidth <= node.clientWidth + 1 }))) }
let result = 'FAILED'
try {
  for (const width of [1440, 390]) {
    await page.setViewportSize({ width, height: width === 1440 ? 1000 : 844 })
    for (const screen of ['chat', 'work', 'partner']) {
      const tag = screen + '-' + width, value = state(tag, screen === 'chat' ? 'chat' : 'work'), turn = value.turns[0]
      const url = screen === 'partner' ? '/partners/office?conversation=' + value.id : '/assistant?mode=' + value.mode + '&conversation=' + value.id
      await page.goto(origin + url); await until(() => connections.get(value.id)?.size)
      push(value.id, 'delta', { turnId: turn.id, seq: 1, delta: '第一块中文', elapsedMs: 23, ttftMs: 23, revision: 1 })
      await answer('第一块中文'); check(tag + '-first-delta-before-state', turn.answer === '')
      check(tag + '-ttft-and-cursor', await page.getByTestId('streaming-ttft').innerText() === '首字 23 ms' && await page.getByTestId('streaming-cursor').count() === 1)
      push(value.id, 'delta', { turnId: turn.id, seq: 1, delta: '第一块中文', elapsedMs: 23, revision: 1 })
      push(value.id, 'delta', { turnId: turn.id, seq: 2, delta: '；第二块。', elapsedMs: 51, revision: 1 })
      await answer('第一块中文；第二块。'); check(tag + '-ordered-deltas-deduplicated')
      turn.answer = '第一块中文'; value.streamProgress[turn.id] = { seq: 1, ttftMs: 23 }; push(value.id, 'state', value)
      await answer('第一块中文；第二块。'); check(tag + '-older-state-does-not-erase-delta')
      turn.answer = '服务端修订正文'; value.revision = 2; value.streamProgress[turn.id] = { seq: 2, ttftMs: 23 }; push(value.id, 'state', value)
      await answer('服务端修订正文'); check(tag + '-higher-revision-aligns-atomically')
      const olderRevision = copy(value); olderRevision.revision = 1; olderRevision.turns[0].answer = '过期快照'; push(value.id, 'state', olderRevision)
      push(value.id, 'delta', { turnId: turn.id, seq: 3, delta: '过期内容', elapsedMs: 80, revision: 1 })
      push(value.id, 'delta', { turnId: turn.id, seq: 3, delta: '；继续。', elapsedMs: 91, revision: 2 })
      await answer('服务端修订正文；继续。'); check(tag + '-stale-revision-rejected')
      turn.answer = '服务端修订正文；继续。'; value.streamProgress[turn.id] = { seq: 3, ttftMs: 23 }
      await page.reload(); await until(() => connections.get(value.id)?.size); await answer(turn.answer)
      check(tag + '-reload-restores-active-text-and-cursor', await page.getByTestId('streaming-ttft').innerText() === '首字 23 ms')
      close(value.id); await until(() => connections.get(value.id)?.size)
      push(value.id, 'delta', { turnId: turn.id, seq: 4, delta: '重连后增量。', elapsedMs: 100, revision: 2 })
      await answer('服务端修订正文；继续。重连后增量。'); check(tag + '-reconnect-snapshot-cursor-no-duplication')
      turn.answer = '服务端修订正文；继续。重连后增量。缺口快照恢复。'; value.streamProgress[turn.id] = { seq: 6, ttftMs: 23 }
      push(value.id, 'delta', { turnId: turn.id, seq: 6, delta: '快照恢复。', elapsedMs: 110, revision: 2 })
      await answer(turn.answer); check(tag + '-sequence-gap-recovers-authoritative-snapshot')
      const delayed = { value: copy(value) }; heldPages.set(value.id, delayed)
      push(value.id, 'delta', { turnId: turn.id, seq: 8, delta: '延迟快照', elapsedMs: 120, revision: 2 })
      await until(() => delayed.release)
      turn.answer = '最终服务端正文，无重复。'; turn.status = 'SUCCEEDED'; value.streamProgress = {}; push(value.id, 'state', value); push(value.id, 'done', '[DONE]')
      await answer(turn.answer); check(tag + '-terminal-authority-and-cursor-cleared', await page.getByTestId('streaming-cursor').count() === 0)
      const lateResponse = page.waitForResponse(response => response.url().includes('/conversations/' + value.id + '/page'))
      delayed.release(); await lateResponse; await page.waitForTimeout(100)
      check(tag + '-late-running-http-cannot-rollback-terminal', await page.locator('[data-testid="streaming-reply"] .reply-markdown').innerText() === turn.answer && await page.getByTestId('streaming-cursor').count() === 0)
      await noOverflow(tag + '-zero-overflow'); await page.screenshot({ path: path.join(out, tag + '.png'), animations: 'disabled' })
      check(tag + '-native-eventsource', await page.evaluate(() => Function.prototype.toString.call(EventSource).includes('[native code]')))
    }
    const legacy = state('legacy-' + width, 'legacy')
    await page.goto(origin + '/partners/office?conversation=' + legacy.id)
    await page.locator('[data-turn="' + legacy.turns[0].id + '"]').waitFor()
    legacy.turns[0].answer = '旧伙伴任务保持轮询兼容。'; legacy.turns[0].status = 'SUCCEEDED'; delete legacy.streamProgress
    await answer(legacy.turns[0].answer)
    check('partner-legacy-' + width + '-polling-compatible-without-assistant-subscription', !requests.some(item => item.endsWith('/conversations/' + legacy.id + '/events')))
    const tag = 'coding-' + width, value = coding(tag), turnId = value.turns[0].id
    await page.goto(origin + '/coding?session=' + value.id); await until(() => connections.get(turnId)?.size)
    const pollsAtConnect = pollCount
    codingEvent(value, { type: 'tool_start', toolName: 'read', toolCallId: 'read-one', arguments: { path: 'main.js' } })
    await page.getByText('调用 read', { exact: true }).waitFor(); check(tag + '-immediate-tool-event', pollCount === pollsAtConnect)
    const duplicate = codingEvent(value, { type: 'text_delta', delta: '实时编码结果。' }); push(turnId, 'turn_event', duplicate)
    await page.waitForFunction(() => document.querySelector('.coding-turn .reply-markdown')?.textContent.trim() === '实时编码结果。')
    check(tag + '-event-seq-deduplication')
    codingEvent(value, { type: 'approval_required', approvalId: 'approve-one', toolName: 'edit', reason: '确认本地补丁', arguments: { path: 'main.js' } }); codingState(value, 'WAITING_APPROVAL')
    await page.getByTestId('coding-approval').waitFor(); check(tag + '-immediate-approval-without-poll', pollCount === pollsAtConnect)
    await noOverflow(tag + '-approval-zero-overflow'); await page.screenshot({ path: path.join(out, tag + '-approval.png'), animations: 'disabled' })
    await page.getByTestId('approval-allow').click(); await page.getByTestId('coding-approval').waitFor({ state: 'detached' }); check(tag + '-approval-resolution-preserved')
    // An ordinary EOF exercises the browser's real EventSource error callback.
    close(turnId); await page.getByTestId('coding-stream-fallback').waitFor()
    value.events.push({ turnId, seq: value.events.at(-1).seq + 1, type: 'tool_end', toolName: 'read', toolCallId: 'read-one', ok: true, output: 'poll fallback result' })
    await page.getByText('完成 read', { exact: true }).waitFor(); check(tag + '-disconnect-falls-back-to-http', pollCount > pollsAtConnect)
    check(tag + '-fallback-does-not-reopen-failed-sse', !connections.get(turnId)?.size)
    value.status = value.turns[0].status = 'SUCCEEDED'
    await page.waitForFunction(() => [...document.querySelectorAll('.coding-agent-label small')].some(node => node.textContent === '已完成'))
    check(tag + '-polling-final-state'); await noOverflow(tag + '-zero-overflow')
    await page.screenshot({ path: path.join(out, tag + '-fallback.png'), animations: 'disabled' })

    const done = coding(tag + '-done'), doneId = done.turns[0].id
    done.events.push({ turnId: doneId, seq: 1, type: 'text_delta', delta: '订阅前已生成。' })
    await page.goto(origin + '/coding?session=' + done.id); await until(() => connections.get(doneId)?.size)
    await page.getByText('订阅前已生成。', { exact: true }).waitFor(); check(tag + '-initial-events-deduplicate-http-snapshot')
    await page.evaluate(async () => { await document.querySelector('#app').__vue_app__.config.globalProperties.$router.push('/assistant?mode=chat') })
    await page.getByTestId('assistant-prompt').waitFor(); check(tag + '-navigation-keeps-active-stream', connections.get(doneId)?.size === 1)
    codingEvent(done, { type: 'text_delta', delta: '通过 SSE 完成。' }); codingState(done, 'SUCCEEDED'); push(doneId, 'done', '[DONE]')
    await until(() => !connections.get(doneId)?.size)
    await page.evaluate(async id => { await document.querySelector('#app').__vue_app__.config.globalProperties.$router.push('/coding?session=' + id) }, done.id)
    await page.waitForFunction(() => [...document.querySelectorAll('.coding-agent-label small')].some(node => node.textContent === '已完成'))
    check(tag + '-sse-terminal-done-closes-subscription'); check(tag + '-navigation-restores-complete-event-history', await page.locator('.coding-turn .reply-markdown').innerText() === '订阅前已生成。通过 SSE 完成。')
    await page.reload(); await page.getByText('订阅前已生成。通过 SSE 完成。', { exact: true }).waitFor(); check(tag + '-reload-retains-completed-task')

    const unavailable = coding(tag + '-unavailable'), before = pollCount
    await page.evaluate(() => { window.__nativeEventSource = window.EventSource; window.EventSource = undefined })
    await page.evaluate(async id => { await document.querySelector('#app').__vue_app__.config.globalProperties.$router.push('/coding?session=' + id) }, unavailable.id)
    await until(() => pollCount > before)
    unavailable.events.push({ turnId: unavailable.turns[0].id, seq: 1, type: 'text_delta', delta: '没有 SSE 时正常轮询。' }); unavailable.status = unavailable.turns[0].status = 'SUCCEEDED'
    await page.getByText('没有 SSE 时正常轮询。', { exact: true }).waitFor(); check(tag + '-missing-eventsource-falls-back-to-polling')
    await page.evaluate(() => { window.EventSource = window.__nativeEventSource; delete window.__nativeEventSource })
  }
  check('zero-console-and-page-errors', errors.length === 0)
  check('zero-unexpected-api', unknown.length === 0)
  check('zero-external-requests', external.length === 0)
  check('no-model-or-task-submit', requests.every(request => !/\/(jobs|turns)$/.test(request)))
  result = 'PASSED'
} catch (error) {
  await fs.writeFile(path.join(out, 'failure.json'), JSON.stringify({ error: String(error), checks, errors, unknown, external, body: await page.locator('body').innerText().catch(() => '') }, null, 2))
  await page.screenshot({ path: path.join(out, 'failure.png'), fullPage: true }).catch(() => {})
  throw error
} finally {
  await fs.writeFile(path.join(out, 'report.json'), JSON.stringify({ result, browser: 'Real Chrome', transport: 'native EventSource over loopback HTTP', widths: [1440, 390], passed: Object.keys(checks).length, checks, errors, unknown, external, pollCount }, null, 2))
  await browser.close(); for (const key of connections.keys()) close(key); server.closeAllConnections(); await new Promise(resolve => server.close(resolve))
}
