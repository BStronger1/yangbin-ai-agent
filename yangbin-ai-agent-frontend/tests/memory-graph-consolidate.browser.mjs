import { chromium } from 'playwright'
import fs from 'node:fs/promises'
import path from 'node:path'
import assert from 'node:assert/strict'
import { fileURLToPath } from 'node:url'

const frontend = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const dist = path.join(frontend, 'dist')
const out = path.resolve(process.env.EVIDENCE_DIR || path.join(frontend, '../target/wave11-frontend-graph'))
await fs.mkdir(out, { recursive: true })
const executablePath = process.env.CHROME_EXECUTABLE_PATH || 'C:/Program Files/Google/Chrome/Application/chrome.exe'
await fs.access(executablePath) // Require real installed Chrome; no bundled-browser fallback or downloads.
const browser = await chromium.launch({ executablePath, headless: true, args: ['--disable-background-networking', '--disable-component-update', '--disable-sync', '--no-first-run'] })
const checks = {}, pageErrors = [], consoleErrors = [], expectedHttpErrors = [], unknown = [], external = [], writes = []
const stamp = '2026-12-06T00:00:00Z'
const xss = '<img src=x onerror="window.memoryGraphXss=true">'
let activePage

try {
  for (const width of [1440, 390]) {
    const context = await browser.newContext({ viewport: { width, height: width === 390 ? 844 : 1000 }, serviceWorkers: 'block' })
    const page = activePage = await context.newPage()
    page.setDefaultTimeout(12000)
    let legacyGraph = false, legacySearch = false, conflictNext = false, holdWrite = false, releaseWrite = null, graphReads = 0
    const items = [
      ['anchor', '订单服务', '订单服务依赖 Kafka', 1], ['bridge', 'Kafka 依赖', 'Kafka 使用元数据模式配置', 1],
      ['new', 'Kafka 元数据新版', 'Kafka 已迁移至 KRaft', 3], ['old', 'Kafka 元数据旧版', 'Kafka 使用 ZooKeeper', 2],
      ['duplicate-keep', '运行约束', 'Kafka 保留七天消息', 4], ['duplicate-old', '运行约束副本', 'Kafka 保留七天消息', 2],
      ['conflict-a', '冲突条目 A', 'Kafka 启用压缩', 1], ['conflict-b', '冲突条目 B', 'Kafka 禁用压缩', 1]
    ].map(([id, key, content, version]) => ({ id, key, content, version, status: 'ACTIVE', kind: 'FACT', createdAt: stamp, updatedAt: stamp }))
    const state = { enabled: true, autoExtract: false, revision: 1, items }
    const item = id => items.find(value => value.id === id)
    const graph = () => {
      const nodes = items.filter(value => value.status === 'ACTIVE').map(value => ({ id: value.id, key: value.key, kind: value.kind, version: value.version, entities: ['Kafka'], supersededBy: value.id === 'old' ? 'new' : null }))
      const edges = ['ENTITY', 'TEMPORAL', 'CAUSAL', 'SEMANTIC'].map((relation, index) => ({ from: nodes[index].id, to: nodes[index + 1].id, relation, weight: .9 }))
      const basic = { nodes, edges, nodeCount: nodes.length, edgeCount: edges.length }
      if (legacyGraph) return basic
      const consolidations = [
        ...(item('old').status === 'ACTIVE' ? [{ candidateId: 'obsolete', reasonType: 'SUPERSEDED_OBSOLETE', keepItemId: 'new', archiveItemId: 'old', keepVersion: item('new').version, archiveVersion: item('old').version, reason: `已由新版本替代 ${xss}`, entities: ['Kafka', xss] }] : []),
        ...(item('duplicate-old').status === 'ACTIVE' ? [{ candidateId: 'duplicate', reasonType: 'DUPLICATE_REDUNDANT', keepItemId: 'duplicate-keep', archiveItemId: 'duplicate-old', keepVersion: item('duplicate-keep').version, archiveVersion: item('duplicate-old').version, reason: '同类型同主题高度重复，建议核对后归档副本。', entities: ['Kafka'] }] : []),
        { candidateId: 'conflict', reasonType: 'CONFLICTING_ACTIVE', keepItemId: 'conflict-a', archiveItemId: 'conflict-b', keepVersion: 1, archiveVersion: 1, reason: '同一时间存在互斥设置，请核对。', entities: ['Kafka'] },
        { candidateId: 'incomplete', reasonType: 'DUPLICATE_REDUNDANT', keepItemId: 'duplicate-keep', archiveItemId: 'duplicate-old', reason: '缺少版本的旧响应必须只读。', entities: [] }
      ]
      return { ...basic, consolidations, relationCounts: { ENTITY: 1, TEMPORAL: 1, CAUSAL: 1, SEMANTIC: 1 }, healthSummary: { activeNodeCount: nodes.length, obsoleteCount: item('old').status === 'ACTIVE' ? 1 : 0, conflictCount: 1, redundantCount: item('duplicate-old').status === 'ACTIVE' ? 1 : 0 } }
    }
    page.on('pageerror', error => pageErrors.push(String(error)))
    page.on('console', message => {
      if (message.type() !== 'error') return
      // Chromium logs an expected HTTP 409 resource diagnostic; distinguish it from application errors.
      if (/Failed to load resource.*409/.test(message.text())) expectedHttpErrors.push(message.text())
      else consoleErrors.push(message.text())
    })
    await page.route('**/*', async route => {
      const request = route.request(), url = new URL(request.url()), name = url.pathname, method = request.method()
      if (url.origin !== 'http://127.0.0.1:19511') { external.push(request.url()); return route.abort('blockedbyclient') }
      if (name.startsWith('/api/')) {
        let data = {}, status = 200
        if (name === '/api/auth/me') data = { user: { id: 'wave11-owner', username: '离线图谱验收', role: 'admin', csrf: 'fixture' } }
        else if (name === '/api/ai/models') data = { profiles: [], providers: [], defaultModelId: 'system', systemEnabled: true }
        else if (name === '/api/ai/coding/capabilities') data = { available: true, shellEnabled: false }
        else if (name === '/api/ai/coding/projects') data = [{ id: 'project-a', name: '记忆整理验收项目' }]
        else if (['/api/ai/coding/recent', '/api/ai/work/evidence/recent-reports', '/api/ai/coding/sessions'].includes(name)) data = []
        else if (name === '/api/ai/coding/projects/project-a/memory/candidates') data = { revision: state.revision, candidates: [] }
        else if (name === '/api/ai/coding/projects/project-a/memory') data = structuredClone(state)
        else if (name === '/api/ai/coding/projects/project-a/memory/graph') { graphReads++; data = graph() }
        else if (name === '/api/ai/coding/projects/project-a/memory/search') {
          data = { items: ['anchor', 'bridge', 'new'].map((id, depth) => ({ ...item(id), ...(legacySearch ? {} : { hopDepth: depth, viaNodeId: depth ? depth === 1 ? 'anchor' : 'bridge' : null, evidencePath: ['anchor', 'bridge', 'new'].slice(0, depth + 1) }) })), characters: 40, budgetChars: 2048 }
        } else if (name === '/api/ai/coding/projects/project-a/memory/consolidate' && method === 'POST') {
          const input = request.postDataJSON()
          writes.push({ width, input })
          if (holdWrite) { holdWrite = false; await new Promise(resolve => { releaseWrite = resolve }) }
          if (conflictNext) { conflictNext = false; item(input.archiveId).version++; state.revision++; status = 409; data = { message: 'private server detail must not be shown' } }
          else if (item(input.archiveId).version !== input.archiveVersion || item(input.keepId).version !== input.keepVersion) { status = 409 }
          else { Object.assign(item(input.archiveId), { status: 'ARCHIVED', version: input.archiveVersion + 1, supersededBy: input.keepId }); state.revision++; data = { status: 'ARCHIVED' } }
        } else { unknown.push(`${method} ${name}`); status = 404; data = { message: 'unknown offline fixture API' } }
        return route.fulfill({ status, json: data })
      }
      const requested = path.resolve(dist, '.' + name)
      let file = requested.startsWith(dist + path.sep) ? requested : path.join(dist, 'index.html')
      try { if (!(await fs.stat(file)).isFile()) throw Error() } catch { file = path.join(dist, 'index.html') }
      return route.fulfill({ body: await fs.readFile(file), contentType: ({ '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.ico': 'image/x-icon' })[path.extname(file)] || 'application/octet-stream' })
    })
    const record = (name, value) => { checks[`${width}_${name}`] = !!value; assert.ok(value, `${width}: ${name}`) }
    const idle = () => page.waitForFunction(() => !document.querySelector('[data-testid="memory-refresh"]')?.disabled)
    const graphIdle = () => page.waitForFunction(() => !!document.querySelector('[data-testid="memory-graph-refresh"]') && !document.querySelector('[data-testid="memory-graph-refresh"]').disabled)
    const search = async () => { await page.getByTestId('memory-query').fill('订单'); await page.getByTestId('memory-search').click(); await page.getByText(/检索结果 ·/).waitFor(); await idle() }
    const openGraph = async () => { await page.getByTestId('memory-graph-tab').click(); await page.getByTestId('memory-graph-totals').waitFor(); await graphIdle() }
    const overflow = () => page.evaluate(() => {
      const dialog = document.querySelector('[data-testid="coding-memory"]'), scroll = document.querySelector('.memory-scroll'), panel = document.querySelector('[data-testid="memory-graph"]'), box = dialog.getBoundingClientRect()
      return document.documentElement.scrollWidth <= innerWidth && dialog.scrollWidth <= dialog.clientWidth && scroll.scrollWidth <= scroll.clientWidth && (!panel || panel.scrollWidth <= panel.clientWidth) && box.left >= 0 && box.right <= innerWidth
    })

    await page.goto('http://127.0.0.1:19511/coding')
    await page.getByTestId('coding-memory-open').click(); await page.getByTestId('memory-key').waitFor(); await idle()
    record('graphLazyLoadsOnlyWhenOpened', graphReads === 0)
    record('existingCandidatesAndSettings', await page.getByTestId('memory-candidates').count() === 1 && await page.getByTestId('memory-enabled').isChecked())
    await search()
    record('directHitBadge', await page.getByTestId('memory-hop-anchor').innerText() === '直接命中')
    record('oneHopBadge', await page.getByTestId('memory-hop-bridge').innerText() === '1 跳关联')
    record('twoHopBadge', await page.getByTestId('memory-hop-new').innerText() === '2 跳多跳')
    record('twoHopEvidencePath', (await page.getByTestId('memory-hop-new').getAttribute('title')).includes('anchor → bridge → new'))
    record('searchNoOverflow', await overflow())
    await page.screenshot({ path: path.join(out, `search-${width}.png`), fullPage: true })
    legacySearch = true; await search()
    record('legacySearchNoInventedHop', await page.locator('[data-testid^="memory-hop-"]').count() === 0 && await page.getByTestId('memory-item-new').isVisible())
    await openGraph()
    record('nodeAndEdgeCounts', (await page.getByTestId('memory-graph-totals').innerText()).includes('8 个节点') && (await page.getByTestId('memory-graph-totals').innerText()).includes('4 条关系'))
    for (const relation of ['ENTITY', 'TEMPORAL', 'CAUSAL', 'SEMANTIC']) record(`relation${relation}`, await page.getByTestId(`memory-relation-${relation}`).innerText() === '1')
    record('healthSummary', (await page.getByTestId('memory-health-summary').innerText()).includes('有效节点\n8') && (await page.getByTestId('memory-health-summary').innerText()).includes('过期旧事实\n1'))
    record('threeReasonTypes', (await page.getByTestId('consolidation-obsolete').innerText()).includes('过期旧事实') && (await page.getByTestId('consolidation-duplicate').innerText()).includes('重复冗余') && (await page.getByTestId('consolidation-conflict').innerText()).includes('潜在冲突'))
    record('conflictReadOnly', await page.getByTestId('consolidation-conflict').getByRole('button').count() === 0 && (await page.getByTestId('memory-conflict-guidance').innerText()).includes('此处不提供自动归并'))
    record('missingVersionReadOnly', await page.getByTestId('consolidation-incomplete').getByRole('button').count() === 0)
    record('xssEscaped', await page.evaluate(() => !window.memoryGraphXss && document.querySelectorAll('.memory-graph img,.memory-graph script').length === 0) && (await page.getByTestId('consolidation-obsolete').innerText()).includes(xss))
    record('graphNoOverflow', await overflow())
    await page.getByTestId('memory-graph').scrollIntoViewIfNeeded(); await page.screenshot({ path: path.join(out, `graph-${width}.png`), fullPage: true })
    const before = writes.length
    await page.getByTestId('consolidate-review-obsolete').click()
    record('reviewDoesNotWrite', writes.length === before && item('old').status === 'ACTIVE' && await page.getByTestId('memory-consolidate-confirmation').isVisible())
    record('confirmationNamesAndVersion', (await page.getByTestId('memory-consolidate-confirmation').innerText()).includes('Kafka 元数据新版') && (await page.getByTestId('memory-consolidate-confirmation').innerText()).includes('v2'))
    record('confirmationWithinViewport', await page.getByTestId('memory-consolidate-confirmation').evaluate(element => { const box = element.getBoundingClientRect(); return box.top >= 0 && box.bottom <= innerHeight }))
    record('confirmationNoOverflow', await overflow())
    await page.screenshot({ path: path.join(out, `confirmation-${width}.png`), fullPage: true })
    await page.getByTestId('memory-consolidate-cancel').click(); record('cancelNoWrite', writes.length === before)
    await page.getByTestId('consolidate-review-obsolete').click(); await page.keyboard.press('Escape')
    record('escapeCancelsOnlyConfirmation', writes.length === before && await page.getByTestId('memory-consolidate-confirmation').count() === 0 && await page.getByTestId('coding-memory').count() === 1)
    await page.getByTestId('consolidate-review-obsolete').click(); holdWrite = true; await page.getByTestId('memory-confirm-consolidate').click()
    await page.waitForFunction(() => document.querySelector('[data-testid="memory-confirm-consolidate"]')?.disabled)
    record('pendingWriteDisablesCloseAndConfirm', await page.getByLabel('关闭项目记忆').isDisabled() && await page.getByTestId('memory-confirm-consolidate').isDisabled())
    assert.equal(typeof releaseWrite, 'function'); releaseWrite(); await page.getByTestId('memory-graph-notice').waitFor(); await graphIdle()
    record('explicitVersionedArchivePayload', writes.at(-1).input.keepId === 'new' && writes.at(-1).input.archiveId === 'old' && writes.at(-1).input.archiveVersion === 2 && writes.at(-1).input.keepVersion === 3 && writes.at(-1).input.reasonType === 'SUPERSEDED_OBSOLETE')
    record('archivePreservesBodyAndAudit', item('old').status === 'ARCHIVED' && item('old').content === 'Kafka 使用 ZooKeeper' && item('old').supersededBy === 'new')
    record('successfulSuggestionRemoved', await page.getByTestId('consolidation-obsolete').count() === 0)
    await page.getByTestId('memory-archived').click(); record('archiveVisibleInExistingList', await page.getByTestId('memory-item-old').isVisible())
    await openGraph(); conflictNext = true; const readsBefore = graphReads
    await page.getByTestId('consolidate-review-duplicate').click(); await page.getByTestId('memory-confirm-consolidate').click(); await page.getByTestId('memory-graph-error').waitFor(); await graphIdle()
    record('conflict409SafeRefresh', graphReads > readsBefore && (await page.getByTestId('memory-graph-error').innerText()).includes('不会自动重复归并') && !(await page.getByTestId('memory-graph-error').innerText()).includes('private'))
    const writesAfterConflict = writes.length
    await page.waitForTimeout(150)
    record('conflictNoRetryOrArchive', writes.length === writesAfterConflict && item('duplicate-old').status === 'ACTIVE' && await page.getByTestId('memory-consolidate-confirmation').count() === 0)
    record('freshVersionAfter409', (await page.getByTestId('consolidation-duplicate').innerText()).includes('v3'))
    await page.getByTestId('memory-graph-error').scrollIntoViewIfNeeded(); await page.screenshot({ path: path.join(out, `conflict-${width}.png`), fullPage: true })
    await page.getByTestId('consolidate-review-duplicate').click(); await page.getByTestId('memory-confirm-consolidate').click(); await page.getByTestId('memory-graph-notice').waitFor(); await graphIdle()
    record('duplicateExplicitReconfirmation', writes.at(-1).input.archiveVersion === 3 && item('duplicate-old').status === 'ARCHIVED')
    legacyGraph = true; await page.getByTestId('memory-graph-refresh').click(); await page.getByTestId('memory-graph-legacy').waitFor(); await graphIdle()
    record('legacyGraphPreservesCounts', (await page.getByTestId('memory-graph-totals').innerText()).includes('6 个节点') && await page.getByTestId('memory-relation-CAUSAL').innerText() === '1')
    record('legacyGraphNoInventedDiagnostics', (await page.getByTestId('memory-health-summary').innerText()).includes('—') && await page.locator('[data-testid^="consolidate-review-"]').count() === 0)
    record('legacyNoOverflow', await overflow())
    record('memoryNotInBrowserStorage', await page.evaluate(() => !JSON.stringify({ ...localStorage, ...sessionStorage }).includes('ZooKeeper')))
    await context.close()
  }
  checks.realChrome = /Chrome\//.test(browser.version()) || /\d+\.\d+/.test(browser.version())
  checks.noPageErrors = pageErrors.length === 0; checks.noUnexpectedConsoleErrors = consoleErrors.length === 0
  checks.noUnknownApi = unknown.length === 0; checks.zeroExternalRequests = external.length === 0
  const report = { task: 'MEMORY-CONSOLIDATE-001', fixture: true, scope: 'Real Chrome UI contract with intercepted loopback requests; backend semantics separately covered by Java tests', browser: browser.version(), executablePath, widths: [1440, 390], paidModelCalls: 0, externalRequests: external, checks, pageErrors, consoleErrors, expectedHttpErrors, unknown, writeCount: writes.length, passed: Object.values(checks).filter(Boolean).length, total: Object.keys(checks).length }
  await fs.writeFile(path.join(out, 'browser-report.json'), JSON.stringify(report, null, 2)); console.log(JSON.stringify(report)); assert.ok(Object.values(checks).every(Boolean))
} catch (error) {
  if (activePage && !activePage.isClosed()) await activePage.screenshot({ path: path.join(out, 'failure.png'), fullPage: true })
  await fs.writeFile(path.join(out, 'browser-failure.json'), JSON.stringify({ error: String(error), checks, pageErrors, consoleErrors, expectedHttpErrors, unknown, external }, null, 2)); throw error
} finally { await browser.close() }
