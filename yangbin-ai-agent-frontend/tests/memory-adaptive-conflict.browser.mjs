import { chromium } from 'playwright'
import fs from 'node:fs/promises'
import path from 'node:path'
import assert from 'node:assert/strict'
import { fileURLToPath } from 'node:url'

const frontend = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const dist = path.join(frontend, 'dist')
const out = path.resolve(process.env.EVIDENCE_DIR || path.join(frontend, '../target/v100-iter07-browser'))
await fs.mkdir(out, { recursive: true })
const executablePath = process.env.CHROME_EXECUTABLE_PATH || 'C:/Program Files/Google/Chrome/Application/chrome.exe'
await fs.access(executablePath) // Require real installed Chrome; no bundled-browser fallback or downloads.
const browser = await chromium.launch({ executablePath, headless: true, args: ['--disable-background-networking', '--disable-component-update', '--disable-sync', '--no-first-run'] })
const checks = {}, pageErrors = [], consoleErrors = [], expectedHttpErrors = [], unknown = [], external = [], writes = []
const stamp = '2026-12-16T00:00:00Z'
try {
  for (const width of [1440, 390]) {
    const context = await browser.newContext({ viewport: { width, height: width === 390 ? 844 : 1000 }, serviceWorkers: 'block' })
    const page = await context.newPage()
    page.setDefaultTimeout(10000)
    let graphReads = 0, attempts = 0, reviewed = false
    const items = ['启用', '禁用'].map((action, index) => ({
      id: index ? 'right' : 'left', key: `消息压缩方案 ${index ? 'B' : 'A'}`, version: index + 2,
      content: `订单队列${action}压缩`, status: 'ACTIVE', kind: 'FACT', sourceType: 'USER_EXPLICIT', updatedAt: stamp
    }))
    const [left, right] = items
    const state = { enabled: true, autoExtract: false, revision: 1, items }
    const evidence = i => ({ excerpt: i.content, sourceType: i.sourceType, factTime: stamp })
    const graph = () => {
      const nodes = items.filter(i => i.status === 'ACTIVE').map(({ id, key, version }) => ({ id, key, version }))
      const consolidations = nodes.length === 2 && !reviewed ? [{
        candidateId: 'pair', reasonType: 'CONFLICTING_ACTIVE', keepItemId: left.id, archiveItemId: right.id,
        keepVersion: left.version, archiveVersion: right.version, leftEvidence: evidence(left), rightEvidence: evidence(right),
        reason: '两份来源对同一配置给出不同结论，请核对后选择。', entities: ['订单队列']
      }] : []
      return { nodes, edges: [], consolidations, healthSummary: { conflictCount: consolidations.length, obsoleteCount: 0, redundantCount: 0 } }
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
          const mode = { '订单': 'directLookup', '为什么': 'causalMultiHop', '最新': 'temporalUpdate' }[url.searchParams.get('q')]
          const [hop1Gain, hop2Gain, temporalBoost, causalBoost] = { directLookup: [.16, .015, 1, 1], causalMultiHop: [.46, .34, 1, 1.3], temporalUpdate: [.38, .09, 1.6, 1] }[mode]
          data = { items, characters: 40, budgetChars: 2048, gateProfile: { mode, hop1Gain, hop2Gain, temporalBoost, causalBoost } }
        } else if (name === '/api/ai/memory/resolve-conflict' && method === 'POST') {
          const input = request.postDataJSON()
          writes.push({ width, input })
          if (++attempts === 1) {
            status = 409; left.version++; left.content += '（修订）'; data = { message: 'version changed' }
          } else if (input.resolution === 'KEEP_BOTH_MARK_REVIEWED') {
            reviewed = true; data = { status: 'REVIEWED' }
          } else {
            const loser = items.find(i => i.id === input.loserItemId)
            Object.assign(loser, { status: 'ARCHIVED', version: loser.version + 1, supersededBy: input.winnerItemId })
            data = { status: 'ARCHIVED' }
          }
          state.revision++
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
    const openGraph = async () => { await page.getByTestId('memory-graph-tab').click(); await page.getByTestId('memory-graph-totals').waitFor(); await graphIdle() }
    const overflow = () => page.evaluate(() => {
      const dialog = document.querySelector('[data-testid="coding-memory"]'), scroll = document.querySelector('.memory-scroll'), panel = document.querySelector('[data-testid="memory-graph"]'), box = dialog.getBoundingClientRect()
      return document.documentElement.scrollWidth <= innerWidth && dialog.scrollWidth <= dialog.clientWidth && scroll.scrollWidth <= scroll.clientWidth && (!panel || panel.scrollWidth <= panel.clientWidth) && box.left >= 0 && box.right <= innerWidth
    })

    await page.goto('http://127.0.0.1:19511/coding')
    await page.getByTestId('coding-memory-open').click(); await page.getByTestId('memory-key').waitFor(); await idle()
    record('graphLazyLoadsOnlyWhenOpened', graphReads === 0)
    record('existingCandidatesAndSettings', await page.getByTestId('memory-candidates').count() === 1 && await page.getByTestId('memory-enabled').isChecked())
    const shot = name => page.screenshot({ path: path.join(out, `${width}-${name}.png`) })
    for (const [q, mode] of [['订单', 'directLookup'], ['最新', 'temporalUpdate'], ['为什么', 'causalMultiHop']]) {
      await page.getByTestId('memory-query').fill(q)
      await page.getByTestId('memory-search').click()
      await page.getByTestId('memory-gate').getByText(mode).waitFor()
      await idle(); record(mode, await overflow())
    }
    await shot('gate'); await openGraph()
    const button = name => page.getByRole('button', { name, exact: true })
    const pair = page.getByTestId('consolidation-pair')
    await pair.scrollIntoViewIfNeeded()
    record('comparison', (await pair.innerText()).includes(left.content) && (await pair.innerText()).includes(right.content) && await overflow())
    await shot('comparison')
    await button('保留双方并标记已审阅').click(); await page.getByTestId('memory-consolidate-cancel').click()
    await button('采信左侧').click(); record('explicit', attempts === 0 && await overflow())
    const reads = graphReads
    await button('确认裁决').click(); await page.getByTestId('memory-graph-error').getByText(/刷新/).waitFor()
    await graphIdle(); await idle(); await pair.getByText(/修订/).waitFor()
    record('stale', attempts === 1 && graphReads > reads && await overflow())
    assert.deepEqual(writes.at(-1).input, { projectId: 'project-a', winnerItemId: 'left', winnerVersion: 2,
      loserItemId: 'right', loserVersion: 3, resolution: 'KEEP_WINNER_ARCHIVE_LOSER', note: '' })
    await page.getByTestId('memory-graph-error').scrollIntoViewIfNeeded(); await shot('409')
    await button('保留双方并标记已审阅').click(); await button('确认裁决').click()
    await page.getByTestId('memory-graph-notice').getByText(/已标记审阅/).waitFor(); await idle(); await graphIdle()
    record('reviewed', attempts === 2 && writes.at(-1).input.resolution === 'KEEP_BOTH_MARK_REVIEWED'
      && items.every(i => i.status === 'ACTIVE') && await pair.count() === 0 && await overflow())
    // Another editor updates one side. The old pair's review no longer applies.
    reviewed = false; left.version++; left.content += ' v4'; state.revision++
    await page.getByTestId('memory-graph-refresh').click(); await pair.getByText(/修订.*v4/).waitFor(); await graphIdle()
    await button('采信右侧').click(); await page.getByLabel('备注（选填）').fill('核对完成')
    await button('确认裁决').click(); await page.getByTestId('memory-graph-notice').waitFor(); await idle(); await graphIdle()
    assert.deepEqual(writes.at(-1).input, { projectId: 'project-a', winnerItemId: 'right', winnerVersion: 3,
      loserItemId: 'left', loserVersion: 4, resolution: 'KEEP_WINNER_ARCHIVE_LOSER', note: '核对完成' })
    record('resolved', attempts === 3 && await pair.count() === 0 && await overflow())
    await shot('resolved'); await page.getByTestId('memory-archived').click()
    await page.getByText(left.content, { exact: true }).waitFor(); record('archive', await overflow())
    await context.close()
  }
  for (const errors of [pageErrors, consoleErrors, unknown, external]) assert.deepEqual(errors, [])
  const result = { chrome: browser.version(), checks, pageErrors, consoleErrors, expectedHttpErrors, unknown, external, writes }
  await fs.writeFile(path.join(out, 'report.json'), JSON.stringify(result, null, 2))
  console.log(JSON.stringify(result))
} finally { await browser.close() }
