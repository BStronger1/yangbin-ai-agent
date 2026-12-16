import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import http from 'node:http'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { chromium } from 'playwright'

// Production Vue build in real Chrome, served over actual loopback HTTP. The API
// fixture forwards discovery/calls to a second loopback JSON-RPC server. Java
// governance and real dynamic DOM findings are covered by their separate suites.
const frontend = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const dist = path.join(frontend, 'dist')
const out = path.resolve(process.env.EVIDENCE_DIR || path.join(frontend, '../target/wave5-frontend-browser'))
await fs.mkdir(out, { recursive: true })
const checks = [], errors = [], external = [], unknown = [], rpcRequests = [], apiCalls = []
const check = (name, condition = true) => { assert.ok(condition, name); checks.push(name); console.log('CHECK ' + name) }
const json = (res, data, status = 200) => { res.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' }); res.end(JSON.stringify(data)) }
async function body(req) { const chunks = []; for await (const chunk of req) chunks.push(chunk); return JSON.parse(Buffer.concat(chunks).toString() || '{}') }
async function listen(server) { await new Promise(resolve => server.listen(0, '127.0.0.1', resolve)); return 'http://127.0.0.1:' + server.address().port }
const stamp = '2026-12-04T08:00:00Z'
const toolDefinitions = [
  { name: 'read_info', description: '读取本地测试资料，不改变状态。', inputSchema: { type: 'object', properties: { query: { type: 'string' } } } },
  { name: 'write_note', description: '写入测试笔记；默认不允许调用。', inputSchema: { type: 'object', properties: { note: { type: 'string' } } } }
]
const rpcServer = http.createServer(async (req, res) => {
  const input = await body(req)
  assert.equal(input.jsonrpc, '2.0')
  rpcRequests.push({ method: input.method, name: input.params?.name, authenticated: req.headers.authorization === 'Bearer fixture-local-only-token' })
  if (input.method === 'tools/list') return json(res, { jsonrpc: '2.0', id: input.id, result: { tools: toolDefinitions } })
  if (input.method === 'tools/call') return json(res, { jsonrpc: '2.0', id: input.id, result: { content: [{ type: 'text', text: '回环资料：' + (input.params?.arguments?.query || '默认查询') }], isError: false } })
  return json(res, { jsonrpc: '2.0', id: input.id, error: { code: -32601, message: 'unknown method' } })
})
const rpcOrigin = await listen(rpcServer)
let servers = [], nextId = 1, credentialReuse = 0
const project = { id: 'wave5-project', name: '动态视觉项目', source: 'server' }
const before = { phase: 'before', target: rpcOrigin + '/preview', mode: 'dynamic_loopback_browser', engine: 'browser_dom_audit', passed: false, overflowCount: 1, consoleErrorCount: 2, brokenImageCount: 2, occlusionCount: 2,
  issues: [{ code: 'ELEMENT_OCCLUDED', message: '提交按钮被 fixed 导航遮挡（390px）' }, { code: 'ELEMENT_INVISIBLE', message: '搜索输入框不可见（1440px）' }],
  visualReviewNotes: ['视觉复核认为整体美观，但布局断言仍未通过。'],
  viewports: [{ width: 1440, height: 900, overflow: false, consoleErrors: 1, brokenImages: 1, occlusionCount: 1 }, { width: 390, height: 844, overflow: true, overflowPx: 120, consoleErrors: 1, brokenImages: 1, occlusionCount: 1 }] }
const after = { ...before, phase: 'after', passed: true, overflowCount: 0, consoleErrorCount: 0, brokenImageCount: 0, occlusionCount: 0, issues: [], visualReviewNotes: ['可适当增加按钮周围留白。'], viewports: before.viewports.map(row => ({ ...row, overflow: false, overflowPx: 0, consoleErrors: 0, brokenImages: 0, occlusionCount: 0 })) }
const turn = { id: 'wave5-turn', prompt: '检查并修复本地动态应用。', status: 'SUCCEEDED', text: '本地检查已结束。', visualSelfHeal: { before, beforeChecks: 1, afterChecks: 0, healed: false } }
const session = { id: 'wave5-session', projectId: project.id, title: '动态视觉检查', status: 'SUCCEEDED', revision: 1, turns: [turn], events: [], approvalMode: 'auto' }
const profiles = [{ id: 'local-fixture', name: '本地测试模型', model: 'fixture', provider: 'openai', hasKey: true, codingSupported: true }]
const appServer = http.createServer(async (req, res) => {
  try {
    const url = new URL(req.url, 'http://127.0.0.1'), name = url.pathname
    if (name.startsWith('/api/')) {
      let data = {}
      if (name === '/api/auth/me') data = { user: { id: 'wave5-owner', username: '回环验收', role: 'admin', csrf: 'fixture' } }
      else if (name === '/api/ai/mcp/servers' && req.method === 'GET') data = { servers, maxServers: 10, allowLoopback: true }
      else if (name === '/api/ai/mcp/servers' && req.method === 'POST') {
        const input = await body(req), old = servers.find(server => server.id === input.id)
        if (old?.hasToken && !input.bearerToken && !input.clearCredentials) credentialReuse++
        data = { id: input.id || 'server-' + nextId++, name: input.name, endpointUrl: input.endpointUrl, enabled: input.enabled, hasToken: input.clearCredentials ? false : !!input.bearerToken || old?.hasToken || false, headerNames: [], allowedTools: input.allowedTools || old?.allowedTools || [], tools: old?.tools || [], discoveredAt: old?.discoveredAt || null }
        servers = servers.filter(server => server.id !== data.id); servers.push(data)
      } else if (name.startsWith('/api/ai/mcp/servers/')) {
        const [, , , , , id, operation] = name.split('/'), server = servers.find(item => item.id === id)
        if (!server) return json(res, { message: '服务不存在' }, 404)
        if (req.method === 'DELETE') { servers = servers.filter(item => item.id !== id); data = { deleted: true } }
        else if (operation === 'discover') {
          const response = await fetch(rpcOrigin + '/mcp', { method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: server.hasToken ? 'Bearer fixture-local-only-token' : '' }, body: JSON.stringify({ jsonrpc: '2.0', id: rpcRequests.length + 1, method: 'tools/list', params: {} }) })
          server.tools = (await response.json()).result.tools; server.discoveredAt = stamp; data = server
        } else if (operation === 'call') {
          const input = await body(req)
          if (!server.enabled || !server.allowedTools.includes(input.name)) return json(res, { message: '工具未授权' }, 403)
          apiCalls.push({ name: input.name })
          const response = await fetch(rpcOrigin + '/mcp', { method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: server.hasToken ? 'Bearer fixture-local-only-token' : '' }, body: JSON.stringify({ jsonrpc: '2.0', id: rpcRequests.length + 1, method: 'tools/call', params: input }) })
          data = { serverId: id, name: input.name, success: true, status: 'SUCCEEDED', result: (await response.json()).result, durationMs: 5, traceId: 'trace-local-' + apiCalls.length }
        } else { unknown.push(req.method + ' ' + name) }
      } else if (name === '/api/ai/mcp') data = { status: 'DISCOVERED', tools: [], timeoutMs: 30000, checkedAt: stamp, note: '内置工具保持原有配置。' }
      else if (name === '/api/ai/mcp/history') data = []
      else if (name === '/api/ai/work/catalog') data = { partners: [], skills: [] }
      else if (name === '/api/ai/models') data = { profiles, allProfiles: profiles, providers: [], connections: [], systemEnabled: true, defaultModelId: 'local-fixture' }
      else if (name === '/api/ai/capabilities') data = { tools: [], mcpTools: [], rag: false }
      else if (name === '/api/ai/coding/capabilities') data = { available: true, shellEnabled: false }
      else if (name === '/api/ai/coding/projects') data = [project]
      else if (name === '/api/ai/coding/sessions') data = [session]
      else if (name === '/api/ai/coding/sessions/wave5-session') data = session
      else if (name === '/api/ai/coding/sessions/wave5-session/events') data = { state: session, after: 0, cursor: 0 }
      else if (name === '/api/ai/coding/sessions/wave5-session/diff') data = []
      else if (['/api/ai/coding/recent', '/api/ai/work/evidence/recent-reports'].includes(name)) data = []
      else { unknown.push(req.method + ' ' + name) }
      return json(res, data)
    }
    if (name === '/favicon.ico') { res.writeHead(204); return res.end() }
    let file = path.resolve(dist, '.' + decodeURIComponent(name))
    if (!file.startsWith(dist + path.sep)) file = path.join(dist, 'index.html')
    try { if (!(await fs.stat(file)).isFile()) throw Error() } catch { file = path.join(dist, 'index.html') }
    res.writeHead(200, { 'Content-Type': ({ '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml' })[path.extname(file)] || 'application/octet-stream' })
    res.end(await fs.readFile(file))
  } catch (error) { errors.push(String(error)); json(res, { message: '本地测试服务异常' }, 500) }
})
const origin = await listen(appServer)
let browser, page
try {
  const chromePath = process.env.CHROME_EXECUTABLE_PATH || 'C:/Program Files/Google/Chrome/Application/chrome.exe'
  await fs.access(chromePath)
  browser = await chromium.launch({ headless: true, executablePath: chromePath, args: ['--disable-background-networking', '--disable-component-update', '--disable-sync', '--no-first-run', '--disable-default-apps'] })
  const context = await browser.newContext({ viewport: { width: 1440, height: 900 }, serviceWorkers: 'block' })
  await context.route('**/*', route => {
    if (new URL(route.request().url()).origin !== origin) { external.push(route.request().url()); return route.abort('blockedbyclient') }
    return route.continue()
  })
  page = await context.newPage(); page.setDefaultTimeout(12000)
  page.on('pageerror', error => errors.push(String(error)))
  page.on('console', message => { if (message.type() === 'error') errors.push(message.text()) })
  async function layout(width, label, selectors) {
    await page.setViewportSize({ width, height: width === 390 ? 844 : 900 })
    if (width === 390) await page.waitForFunction(() => !document.querySelector('#studio-sidebar') || document.querySelector('#studio-sidebar').getBoundingClientRect().right <= 0)
    check(`${label}-${width}-page-no-overflow`, await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth))
    for (const selector of selectors) check(`${label}-${width}-${selector}-fits`, await page.locator(selector).first().evaluate(el => { const r = el.getBoundingClientRect(); return r.left >= 0 && r.right <= innerWidth && el.scrollWidth <= el.clientWidth + 1 }))
    if (label.startsWith('visual-')) await page.getByTestId('visual-before').scrollIntoViewIfNeeded()
    await page.screenshot({ path: path.join(out, `${label}-${width}.png`), fullPage: true })
    if (label === 'visual-dynamic-healed') {
      await page.getByTestId('visual-after').scrollIntoViewIfNeeded()
      await page.screenshot({ path: path.join(out, `${label}-after-${width}.png`), fullPage: true })
    }
  }
  for (const width of [1440, 390]) {
    await page.setViewportSize({ width, height: width === 390 ? 844 : 900 })
    await page.goto(origin + '/mcp'); await page.getByTestId('external-mcp').waitFor()
    const serviceName = '本地资料服务 ' + width
    await page.getByLabel('外部 MCP 服务名称', { exact: true }).fill(serviceName)
    await page.getByLabel('外部 MCP 端点 URL', { exact: true }).fill(rpcOrigin + '/mcp')
    await page.getByLabel('外部 MCP Bearer Token', { exact: true }).fill('fixture-local-only-token')
    await page.getByRole('button', { name: '保存服务', exact: true }).click()
    await page.getByRole('button', { name: '发现工具 ' + serviceName, exact: true }).waitFor()
    check(`add-${width}-credential-not-echoed`, await page.getByLabel('外部 MCP Bearer Token', { exact: true }).inputValue() === '' && !(await page.locator('body').innerText()).includes('fixture-local-only-token'))
    await page.getByRole('button', { name: '发现工具 ' + serviceName, exact: true }).click()
    await page.getByLabel('允许工具 read_info', { exact: true }).waitFor()
    check(`discovery-${width}-two-tools`, await page.locator('.external-tool').count() === 2)
    check(`default-${width}-empty-whitelist-blocks-call`, await page.getByRole('button', { name: '执行一次试调' }).isDisabled())
    await page.getByLabel('允许工具 read_info', { exact: true }).check()
    check(`unsaved-${width}-whitelist-still-blocks-call`, await page.getByRole('button', { name: '执行一次试调' }).isDisabled())
    await page.getByRole('button', { name: '保存工具白名单', exact: true }).click()
    await page.waitForFunction(() => ![...document.querySelectorAll('button')].find(button => button.textContent === '执行一次试调')?.disabled)
    check(`whitelist-${width}-only-allowed-option`, await page.getByLabel('外部 MCP 试调工具').locator('option').allTextContents().then(values => values.includes('read_info') && !values.includes('write_note')))
    await page.getByLabel('外部 MCP 试调参数').fill('[]')
    await page.getByRole('button', { name: '执行一次试调' }).click()
    await page.getByTestId('external-mcp-error').filter({ hasText: 'JSON 对象' }).waitFor()
    check(`arguments-${width}-nonobject-blocked`, apiCalls.length === (width === 1440 ? 0 : 1))
    await page.getByLabel('外部 MCP 试调参数').fill(JSON.stringify({ query: '动态预览验收' }))
    await page.getByRole('button', { name: '执行一次试调' }).click()
    await page.getByTestId('external-mcp-result').filter({ hasText: '回环资料：动态预览验收' }).waitFor()
    check(`call-${width}-actual-loopback-jsonrpc`, rpcRequests.at(-1).method === 'tools/call' && rpcRequests.at(-1).name === 'read_info')
    await layout(width, 'mcp-discovered-call', ['[data-testid="external-mcp"]', '.external-editor', '[data-testid="external-tools"]', '[data-testid="external-mcp-result"]'])
    await page.getByLabel('启用外部 MCP 服务', { exact: true }).uncheck()
    await page.getByRole('button', { name: '保存服务', exact: true }).click()
    await page.getByRole('button', { name: '发现工具 ' + serviceName, exact: true }).waitFor()
    check(`disabled-${width}-discovery-and-call-blocked`, await page.getByRole('button', { name: '发现工具 ' + serviceName, exact: true }).isDisabled() && await page.getByRole('button', { name: '执行一次试调' }).isDisabled())
    await page.getByLabel('启用外部 MCP 服务', { exact: true }).check()
    await page.getByRole('button', { name: '保存服务', exact: true }).click()
    await page.getByRole('status').filter({ hasText: '服务配置已保存' }).waitFor()
    check(`update-${width}-blank-token-reuses-credential`, servers.at(-1).hasToken)
    await page.reload(); await page.getByRole('button', { name: '编辑 ' + serviceName, exact: true }).click()
    check(`reload-${width}-whitelist-persisted`, await page.getByLabel('允许工具 read_info', { exact: true }).isChecked() && await page.getByLabel('外部 MCP Bearer Token', { exact: true }).inputValue() === '')
    await layout(width, 'mcp-persisted', ['[data-testid="external-mcp"]', '.external-editor', '[data-testid="external-tools"]'])
    await page.getByLabel('外部 MCP Bearer Token', { exact: true }).fill('must-not-be-sent-when-clearing')
    await page.getByLabel('清除外部 MCP 凭据', { exact: true }).check()
    await page.getByRole('button', { name: '保存服务', exact: true }).click()
    await page.getByRole('status').filter({ hasText: '服务配置已保存' }).waitFor()
    check(`clear-${width}-credential-removed`, servers.at(-1).hasToken === false && await page.getByLabel('外部 MCP Bearer Token', { exact: true }).inputValue() === '')
    page.once('dialog', dialog => dialog.accept())
    await page.getByRole('button', { name: '删除 ' + serviceName, exact: true }).click()
    await page.getByText('尚未挂载外部服务。', { exact: true }).waitFor()
    check(`delete-${width}-removed`, servers.length === 0)
  }
  await page.goto(origin + '/coding?session=wave5-session')
  await page.getByTestId('coding-visual-check').waitFor()
  check('dynamic-mode-badge', (await page.getByTestId('visual-mode-before').innerText()).includes('动态本地预览'))
  check('occlusion-and-invisible-alerts', (await page.getByLabel('元素遮挡告警').innerText()).includes('fixed') && (await page.getByLabel('元素遮挡告警').innerText()).includes('不可见'))
  check('vlm-note-is-nonauthoritative', (await page.getByLabel('VLM 视觉复核提示').innerText()).includes('确定性 DOM') && await page.getByTestId('coding-visual-status').innerText() === '待修复')
  check('dynamic-counts-preserved', (await page.getByTestId('visual-before').locator('dd').allTextContents()).join(',') === '1,2,2,2')
  for (const width of [1440, 390]) await layout(width, 'visual-dynamic-before', ['[data-testid="coding-visual-check"]', '[data-testid="visual-before"]', '[aria-label="VLM 视觉复核提示"]'])
  turn.visualSelfHeal = { before, after, beforeChecks: 1, afterChecks: 1, healed: true }
  await page.reload(); await page.getByTestId('coding-visual-status').filter({ hasText: '已自愈通过' }).waitFor()
  check('dynamic-after-deterministic-pass', (await page.getByTestId('visual-after').locator('dd').allTextContents()).every(value => value === '0'))
  for (const width of [1440, 390]) await layout(width, 'visual-dynamic-healed', ['[data-testid="coding-visual-check"]', '[data-testid="visual-before"]', '[data-testid="visual-after"]'])
  turn.visualSelfHeal = { before: { ...before, mode: 'dynamic_loopback_static_fallback', engine: 'static_dom_audit', occlusionCount: null, issues: [], visualReviewNotes: [], viewports: [] }, beforeChecks: 1, afterChecks: 0, healed: false }
  await page.reload(); await page.getByTestId('visual-before').filter({ hasText: '浏览器不可用' }).waitFor()
  check('fallback-honest-about-no-render', (await page.getByTestId('visual-before').innerText()).includes('未验证像素布局') && (await page.getByTestId('visual-before').innerText()).includes('未检测'))
  for (const width of [1440, 390]) await layout(width, 'visual-dynamic-fallback', ['[data-testid="coding-visual-check"]'])
  turn.visualSelfHeal = { before: { ...before, mode: 'static_file_browser', target: 'index.html', issues: [], visualReviewNotes: [] }, beforeChecks: 1, afterChecks: 0, healed: false }
  await page.reload(); await page.getByTestId('visual-mode-before').filter({ hasText: '静态文件' }).waitFor()
  check('legacy-static-mode-compatible')
  delete turn.visualSelfHeal
  async function liveCase(name, first, last, expected) {
    session.events = [{ type: 'visual_check', turnId: turn.id, seq: 1, ...first }, { type: 'visual_check', turnId: turn.id, seq: 2, ...last }]
    await page.reload(); await page.getByTestId('coding-visual-status').filter({ hasText: expected ? '已自愈通过' : '待修复' }).waitFor()
    check(name, await page.getByTestId('coding-visual-status').innerText() === (expected ? '已自愈通过' : '待修复'))
  }
  await liveCase('live-matching-dynamic-evidence-heals', before, after, true)
  await liveCase('live-mode-mismatch-stays-pending', before, { ...after, mode: 'static_file_browser' }, false)
  await liveCase('live-height-mismatch-stays-pending', before, { ...after, viewports: after.viewports.map(row => ({ ...row, height: row.height + 10 })) }, false)
  await liveCase('live-occlusion-cannot-pass-via-flag', before, { ...after, occlusionCount: 1 }, false)
  await liveCase('live-error-issue-cannot-pass-via-flag', before, { ...after, issues: [{ code: 'ELEMENT_OCCLUDED', severity: 'error', message: '按钮仍被遮挡' }] }, false)
  const legacyBefore = { ...before, mode: undefined, engine: 'browser_dom_audit', viewports: before.viewports.map(({ height, ...row }) => row) }
  await liveCase('live-legacy-default-dimensions-mode-compatible', legacyBefore, { ...after, mode: 'static_file_browser', viewports: after.viewports.map(row => ({ ...row, height: 900 })) }, true)
  await liveCase('live-legacy-static-height844-is-not-default', legacyBefore, { ...after, mode: 'static_file_browser' }, false)
  await liveCase('live-dynamic-default-mobile-height844-compatible', { ...before, viewports: before.viewports.map(({ height, ...row }) => row) }, after, true)
  check('all-jsonrpc-requests-authenticated', rpcRequests.length === 4 && rpcRequests.every(request => request.authenticated))
  check('credential-reused-on-updates', credentialReuse >= 6)
  check('zero-console-or-page-errors', errors.length === 0)
  check('zero-unknown-api-requests', unknown.length === 0)
  check('zero-external-network-requests', external.length === 0)
  const report = { status: 'PASSED', checkCount: checks.length, checks, errors, unknown, external, rpcRequests, modelCalls: 0, realLoopbackHttp: true, browserVersion: browser.version(), executablePath: chromePath, scope: 'Production Vue + real Chrome + loopback HTTP API fixture and real loopback JSON-RPC stub; no live Java, paid model, or external service' }
  await fs.writeFile(path.join(out, 'RESULT.json'), JSON.stringify(report, null, 2))
  console.log(JSON.stringify({ status: 'PASSED', checks: checks.length, errors: errors.length, rpcRequests: rpcRequests.length }))
} catch (error) {
  await fs.writeFile(path.join(out, 'FAILURE.json'), JSON.stringify({ status: 'FAILED', error: String(error), checks, errors, external, unknown, body: await page?.locator('body').innerText().catch(String) }, null, 2))
  await page?.screenshot({ path: path.join(out, 'failure.png'), fullPage: true }).catch(() => {})
  throw error
} finally {
  await browser?.close()
  await Promise.all([appServer, rpcServer].map(server => new Promise(resolve => { server.closeAllConnections(); server.close(resolve) })))
}
