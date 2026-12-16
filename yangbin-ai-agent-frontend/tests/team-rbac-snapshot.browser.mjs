import { chromium } from 'playwright'
import fs from 'node:fs/promises'
import path from 'node:path'
import assert from 'node:assert/strict'
import { fileURLToPath } from 'node:url'

const frontend = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const dist = path.join(frontend, 'dist')
const out = path.resolve(process.env.EVIDENCE_DIR || path.join(frontend, '../target/v110-f10-browser'))
await fs.mkdir(out, { recursive: true })
const executablePath = process.env.CHROME_EXECUTABLE_PATH || 'C:/Program Files/Google/Chrome/Application/chrome.exe'
await fs.access(executablePath)
const browser = await chromium.launch({ executablePath, headless: true, args: ['--disable-background-networking', '--disable-component-update', '--disable-sync', '--no-first-run'] })

const origin = 'http://127.0.0.1:19520'
const types = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.ico': 'image/x-icon', '.svg': 'image/svg+xml' }
const pageErrors = [], consoleErrors = [], external = [], unknown = []
const editorId = 'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb'

try {
  for (const width of [1440, 390]) {
    const context = await browser.newContext({ viewport: { width, height: width === 390 ? 844 : 1000 } })
    const page = await context.newPage()
    page.setDefaultTimeout(10000)
    page.on('pageerror', e => pageErrors.push(`${width}:${e}`))
    page.on('console', m => { if (m.type() === 'error') consoleErrors.push(`${width}:${m.text()}`) })

    const teams = []
    const snapshots = []

    await page.route('**/*', async route => {
      const req = route.request(), url = new URL(req.url()), p = url.pathname, m = req.method()
      if (url.origin !== origin) { external.push(req.url()); return route.abort('blockedbyclient') }
      if (p.startsWith('/api/')) {
        if (p === '/api/auth/me') return route.fulfill({ json: { user: { id: 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', username: 'team-owner', role: 'user', csrf: 'fixture' } } })
        if (p === '/api/ai/models') return route.fulfill({ json: { profiles: [], providers: [], defaultModelId: 'system', systemEnabled: true } })
        if (p === '/api/ai/teams' && m === 'GET') return route.fulfill({ json: teams })
        if (p === '/api/ai/teams' && m === 'POST') {
          const { name, maxDailyUsd } = req.postDataJSON()
          const item = { spaceId: `team-${teams.length + 1}`, name, ownerId: 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', maxDailyUsd, spentUsd: 0, members: { aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa: 'OWNER' }, assets: [] }
          teams.unshift(item)
          return route.fulfill({ json: item })
        }
        if (p.startsWith('/api/ai/teams/') && p.endsWith('/members') && m === 'POST') {
          const spaceId = p.split('/')[4]
          const { userId, role } = req.postDataJSON()
          const found = teams.find(t => t.spaceId === spaceId)
          found.members[userId] = role
          return route.fulfill({ json: found })
        }
        if (p === '/api/ai/snapshots' && m === 'GET') return route.fulfill({ json: snapshots.filter(s => !s.revoked) })
        if (p === '/api/ai/snapshots/trace' && m === 'POST') {
          const body = req.postDataJSON()
          const snap = {
            token: 'snap_tok_public_01',
            title: body.title,
            summary: body.summary.replace(/[a-z]+@yangbin\.example/gi, '[REDACTED_EMAIL]'),
            metrics: body.metrics || {},
            traces: body.traces || [],
            piiRedactedCount: 1,
            createdAtMs: Date.now(),
            expiresAtMs: Date.now() + 86400000,
            readOnly: true,
            revoked: false,
          }
          snapshots.unshift(snap)
          return route.fulfill({ json: snap })
        }
        if (p.startsWith('/api/ai/snapshots/') && m === 'DELETE') {
          const tok = p.split('/')[4]
          const found = snapshots.find(s => s.token === tok)
          if (found) found.revoked = true
          return route.fulfill({ json: { revoked: true, token: tok } })
        }
        if (p.startsWith('/api/ai/public/snapshots/')) {
          const tok = p.split('/')[5]
          const found = snapshots.find(s => s.token === tok && !s.revoked)
          if (!found) return route.fulfill({ status: 404, json: { message: '快照不存在、已过期或已被撤销。' } })
          return route.fulfill({ json: found })
        }
        unknown.push(`${m} ${p}`)
        return route.fulfill({ status: 404, json: { message: 'unknown' } })
      }
      const requested = path.resolve(dist, '.' + p)
      let file = requested.startsWith(dist + path.sep) ? requested : path.join(dist, 'index.html')
      try { if (!(await fs.stat(file)).isFile()) throw Error() } catch { file = path.join(dist, 'index.html') }
      return route.fulfill({ body: await fs.readFile(file), contentType: types[path.extname(file)] || 'application/octet-stream' })
    })

    // 1. Account Team RBAC + Snapshot creation
    await page.goto(`${origin}/account`)
    await page.getByTestId('team-rbac-card').waitFor()
    await page.getByTestId('team-create-btn').click()
    await page.getByTestId('team-space-row').waitFor()
    await page.getByTestId('team-member-id').fill(editorId)
    await page.getByTestId('team-invite-btn').click()
    await page.getByTestId('team-notice').getByText('EDITOR').waitFor()

    await page.getByTestId('snap-create-btn').click()
    await page.getByTestId('snap-row').waitFor()
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), false, `${width} account overflow`)
    await page.screenshot({ path: path.join(out, `${width}-team-account.png`), fullPage: false })

    // 2. Public read-only /s/:token rendering
    await page.goto(`${origin}/s/snap_tok_public_01`)
    await page.getByTestId('public-snap-card').waitFor()
    const summaryText = await page.getByTestId('public-snap-summary').textContent()
    assert.ok(summaryText.includes('[REDACTED_EMAIL]'))
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), false, `${width} public snap overflow`)
    await page.screenshot({ path: path.join(out, `${width}-public-snapshot.png`), fullPage: false })
    await context.close()
  }
} finally {
  await browser.close()
}

assert.deepEqual(pageErrors, [], `pageErrors: ${pageErrors}`)
assert.deepEqual(consoleErrors, [], `consoleErrors: ${consoleErrors}`)
assert.deepEqual(external, [], `external: ${external}`)
assert.deepEqual(unknown, [], `unknown: ${unknown}`)
console.log('CHROME_TEAM_SNAPSHOT_PASS: 1440+390 verified')
