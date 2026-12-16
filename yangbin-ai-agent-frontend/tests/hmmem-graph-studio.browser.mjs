import { chromium } from 'playwright'
import fs from 'node:fs/promises'
import path from 'node:path'
import assert from 'node:assert/strict'
import { fileURLToPath } from 'node:url'

const frontend = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const dist = path.join(frontend, 'dist')
const out = path.resolve(process.env.EVIDENCE_DIR || path.join(frontend, '../target/v110-f08-browser'))
await fs.mkdir(out, { recursive: true })
const executablePath = process.env.CHROME_EXECUTABLE_PATH || 'C:/Program Files/Google/Chrome/Application/chrome.exe'
await fs.access(executablePath)
const browser = await chromium.launch({ executablePath, headless: true, args: ['--disable-background-networking', '--disable-component-update', '--disable-sync', '--no-first-run'] })

const origin = 'http://127.0.0.1:19518'
const stamp = '2026-12-16T00:00:00Z'
const types = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.ico': 'image/x-icon', '.svg': 'image/svg+xml' }
const pageErrors = [], consoleErrors = [], external = [], unknown = []

try {
  for (const width of [1440, 390]) {
    const context = await browser.newContext({ viewport: { width, height: width === 390 ? 844 : 1000 } })
    const page = await context.newPage()
    page.setDefaultTimeout(10000)
    page.on('pageerror', e => pageErrors.push(`${width}:${e}`))
    page.on('console', m => { if (m.type() === 'error') consoleErrors.push(`${width}:${m.text()}`) })

    let hierarchy = [
      { memoryId: 'hm-global-1', projectId: 'project-a', tier: 'GLOBAL_PERSONA', key: 'Java21与CleanCode偏好', summary: '统一优先不可变记录与 fail-closed 默认值', salience: 0.92, sourceTurnId: 'turn-101', pinned: true },
      { memoryId: 'hm-proj-1', projectId: 'project-a', tier: 'PROJECT', key: 'WAL幂等存储约束', summary: '所有新增状态域统一注册至 AccountStorageRegistry', salience: 0.85, sourceTurnId: 'turn-115', pinned: false },
      { memoryId: 'hm-sess-1', projectId: 'project-a', tier: 'SESSION', key: 'Chrome多端视口基线', summary: '每个功能均在 1440px 与 390px 完成截图验真', salience: 0.78, sourceTurnId: 'turn-128', pinned: false },
    ]
    let vaultCalls = 0
    const baseItems = hierarchy.map((h, i) => ({ id: h.memoryId, key: h.key, version: i + 1, content: h.summary, status: 'ACTIVE', kind: 'FACT', sourceType: 'USER_EXPLICIT', updatedAt: stamp }))

    await page.route('**/*', async route => {
      const req = route.request(), url = new URL(req.url()), p = url.pathname, m = req.method()
      if (url.origin !== origin) { external.push(req.url()); return route.abort('blockedbyclient') }
      if (p.startsWith('/api/')) {
        if (p === '/api/auth/me') return route.fulfill({ json: { user: { id: 'f08-owner', username: 'HMMEM图谱验收', role: 'admin', csrf: 'fixture' } } })
        if (p === '/api/ai/models') return route.fulfill({ json: { profiles: [], providers: [], defaultModelId: 'system', systemEnabled: true } })
        if (p === '/api/ai/coding/capabilities') return route.fulfill({ json: { available: true, shellEnabled: false } })
        if (p === '/api/ai/coding/projects') return route.fulfill({ json: [{ id: 'project-a', name: 'HMMEM 3-Tier 图谱项目' }] })
        if (['/api/ai/coding/recent', '/api/ai/work/evidence/recent-reports', '/api/ai/coding/sessions'].includes(p)) return route.fulfill({ json: [] })
        if (p === '/api/ai/coding/projects/project-a/memory/candidates') return route.fulfill({ json: { revision: 1, candidates: [] } })
        if (p === '/api/ai/coding/projects/project-a/memory') return route.fulfill({ json: { enabled: true, autoExtract: false, revision: 1, items: baseItems } })
        if (p === '/api/ai/coding/projects/project-a/memory/graph') {
          return route.fulfill({
            json: {
              nodes: baseItems.map(({ id, key, version }) => ({ id, key, version })),
              edges: [{ from: 'hm-global-1', to: 'hm-proj-1', relation: 'CAUSAL' }],
              consolidations: [],
              healthSummary: { activeNodeCount: 3, conflictCount: 0, obsoleteCount: 0, redundantCount: 0 },
            },
          })
        }
        if (p === '/api/ai/memory/hierarchy') return route.fulfill({ json: hierarchy })
        if (p.startsWith('/api/ai/memory/hierarchy/') && p.endsWith('/promote') && m === 'POST') {
          const id = decodeURIComponent(p.split('/')[4])
          const { targetTier } = req.postDataJSON()
          hierarchy = hierarchy.map(x => x.memoryId === id ? { ...x, tier: targetTier } : x)
          return route.fulfill({ json: hierarchy.find(x => x.memoryId === id) })
        }
        if (p.startsWith('/api/ai/memory/hierarchy/') && p.endsWith('/pin') && m === 'POST') {
          const id = decodeURIComponent(p.split('/')[4])
          const pinned = url.searchParams.get('pinned') === 'true'
          hierarchy = hierarchy.map(x => x.memoryId === id ? { ...x, pinned } : x)
          return route.fulfill({ json: hierarchy.find(x => x.memoryId === id) })
        }
        if (p === '/api/ai/memory/vault/export') {
          vaultCalls++
          const fmt = url.searchParams.get('format') || 'markdown'
          return route.fulfill({ json: { format: fmt, content: fmt === 'jsonld' ? '{"@context":"https://schema.org","@graph":[]}' : '# HMMEM Obsidian Vault\n- [[Java21与CleanCode偏好]]' } })
        }
        unknown.push(`${m} ${p}`)
        return route.fulfill({ status: 404, json: { message: 'unknown' } })
      }
      const requested = path.resolve(dist, '.' + p)
      let file = requested.startsWith(dist + path.sep) ? requested : path.join(dist, 'index.html')
      try { if (!(await fs.stat(file)).isFile()) throw Error() } catch { file = path.join(dist, 'index.html') }
      return route.fulfill({ body: await fs.readFile(file), contentType: types[path.extname(file)] || 'application/octet-stream' })
    })

    await page.goto(`${origin}/coding`)
    await page.getByTestId('coding-memory-open').click()
    await page.getByTestId('memory-graph-tab').click()
    await page.getByTestId('hmmem-studio-toggle').click()
    await page.getByTestId('studio-node-hm-global-1').waitFor()
    assert.equal(await page.locator('[data-testid^="studio-node-"]').count(), 3)

    // Scope filter to PROJECT and verify count drops to 1, then restore ALL.
    await page.getByTestId('scope-filter-PROJECT').click()
    assert.equal(await page.locator('[data-testid^="studio-node-"]').count(), 1)
    await page.getByTestId('scope-filter-ALL').click()
    assert.equal(await page.locator('[data-testid^="studio-node-"]').count(), 3)

    // Select project node, promote to GLOBAL_PERSONA and toggle pin.
    await page.getByTestId('studio-node-hm-proj-1').click()
    await page.getByTestId('studio-promote-global').click()
    await page.getByTestId('memory-graph-notice').getByText('GLOBAL_PERSONA').waitFor()
    await page.getByTestId('studio-pin-btn').click()
    await page.getByTestId('memory-graph-notice').getByText('置顶').waitFor()

    // Trigger Obsidian + JSON-LD export.
    await page.getByTestId('export-obsidian-btn').click()
    await page.getByTestId('export-jsonld-btn').click()
    assert.equal(vaultCalls, 2)

    // Overflow check.
    const overflow = await page.evaluate(() => document.documentElement.scrollWidth > innerWidth)
    assert.equal(overflow, false, `${width} horizontal overflow`)
    await page.screenshot({ path: path.join(out, `${width}-hmmem-studio.png`) })
    await context.close()
  }
} finally {
  await browser.close()
}

assert.deepEqual(pageErrors, [], `pageErrors: ${pageErrors}`)
assert.deepEqual(consoleErrors, [], `consoleErrors: ${consoleErrors}`)
assert.deepEqual(external, [], `external requests: ${external}`)
assert.deepEqual(unknown, [], `unknown APIs: ${unknown}`)
console.log('CHROME_HMMEM_STUDIO_PASS: 1440+390 verified')
