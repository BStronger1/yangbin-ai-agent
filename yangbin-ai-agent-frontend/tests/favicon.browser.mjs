import assert from 'node:assert/strict'
import http from 'node:http'
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { chromium } from 'playwright'

// Real production assets over loopback HTTP. Only the anonymous auth response is
// a fixture; missing assets return 404 rather than the SPA's index.html.
const frontend = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const dist = path.resolve(process.env.FRONTEND_DIST || path.join(frontend, 'dist'))
const out = path.resolve(process.env.EVIDENCE_DIR || path.join(frontend, '../target/wave6-frontend-favicon'))
await fs.mkdir(out, { recursive: true })
const checks = [], errors = [], notFound = [], external = [], requests = [], failedRequests = []
const check = (name, condition = true) => { assert.ok(condition, name); checks.push(name); console.log('CHECK ' + name) }
const mime = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.ico': 'image/x-icon' }
const server = http.createServer(async (request, response) => {
  const name = new URL(request.url, 'http://127.0.0.1').pathname
  requests.push(name)
  if (name === '/api/auth/me') { response.writeHead(200, { 'Content-Type': 'application/json' }); response.end('{"user":null}'); return }
  const relative = name === '/login' || name === '/' ? 'index.html' : name.slice(1)
  const file = path.resolve(dist, relative)
  if (!file.startsWith(dist + path.sep)) { response.writeHead(403); response.end(); return }
  try {
    const body = await fs.readFile(file)
    response.writeHead(200, { 'Content-Type': mime[path.extname(file)] || 'application/octet-stream', 'Cache-Control': 'no-store' })
    response.end(body)
  } catch { response.writeHead(404, { 'Content-Type': 'text/plain' }); response.end('Missing static asset') }
})
await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
const origin = 'http://127.0.0.1:' + server.address().port
let browser, page, status = 'FAILED'
try {
  browser = await chromium.launch({ headless: true, ...(process.env.CHROME_EXECUTABLE_PATH ? { executablePath: process.env.CHROME_EXECUTABLE_PATH } : {}), args: ['--disable-background-networking', '--disable-component-update', '--no-first-run'] })
  const context = await browser.newContext({ serviceWorkers: 'block' })
  await context.route('**/*', route => {
    if (new URL(route.request().url()).origin !== origin) { external.push(route.request().url()); return route.abort() }
    return route.continue()
  })
  page = await context.newPage()
  page.on('console', message => { if (message.type() === 'error') errors.push(message.text()) })
  page.on('pageerror', error => errors.push(error.message))
  page.on('response', response => { if (response.status() === 404) notFound.push(response.url()) })
  page.on('requestfailed', request => failedRequests.push({ url: request.url(), error: request.failure()?.errorText }))
  for (const width of [1440, 390]) {
    await page.setViewportSize({ width, height: width === 1440 ? 1000 : 844 })
    const response = await page.goto(origin + '/login', { waitUntil: 'networkidle' })
    check(width + '-anonymous-login-200', response.status() === 200 && await page.getByRole('button', { name: '登录', exact: true }).isVisible())
    check(width + '-icon-links-explicit', await page.locator('link[rel="icon"][href="/favicon.ico"][type="image/x-icon"]').count() === 1 && await page.locator('link[rel="icon"][href="/favicon.svg"][type="image/svg+xml"]').count() === 1)
    const icons = await page.evaluate(async () => {
      const results = []
      for (const name of ['/favicon.ico', '/favicon.svg']) {
        // Distinct URLs force asset and decode checks through HTTP instead of
        // depending on the browser's special navigation-favicon cache.
        const response = await fetch(name + '?asset-check=1', { cache: 'no-store' }), bytes = new Uint8Array(await response.arrayBuffer())
        const image = new Image(); image.src = name + '?decode-check=1'; await image.decode()
        results.push({ name, status: response.status, type: response.headers.get('content-type'), header: Array.from(bytes.slice(0, 6)), text: new TextDecoder().decode(bytes), size: bytes.length, width: image.naturalWidth, height: image.naturalHeight })
      }
      return results
    })
    check(width + '-ico-real-binary-and-mime', icons[0].status === 200 && icons[0].type === 'image/x-icon' && JSON.stringify(icons[0].header) === '[0,0,1,0,4,0]' && icons[0].size > 100)
    check(width + '-svg-real-vector-and-mime', icons[1].status === 200 && icons[1].type === 'image/svg+xml' && icons[1].text.startsWith('<svg ') && !icons[1].text.includes('<html'))
    check(width + '-both-icons-browser-decode', icons.every(icon => icon.width > 0 && icon.height > 0))
    check(width + '-no-horizontal-overflow', await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth))
    await page.screenshot({ path: path.join(out, 'login-' + width + '.png'), fullPage: true })
  }
  check('real-ico-and-svg-http-requests', requests.includes('/favicon.ico') && requests.includes('/favicon.svg'))
  check('zero-404-responses', notFound.length === 0)
  check('zero-console-and-page-errors', errors.length === 0)
  check('zero-external-requests', external.length === 0)
  status = 'PASSED'
} catch (error) {
  await fs.writeFile(path.join(out, 'failure.json'), JSON.stringify({ error: String(error), checks, errors, notFound, external, failedRequests }, null, 2))
  throw error
} finally {
  await fs.writeFile(path.join(out, 'report.json'), JSON.stringify({ status, browserVersion: browser?.version(), passed: checks.length, checks, errors, notFound, external, requests, failedRequests, scope: 'Production Vite assets, real browser and loopback HTTP; anonymous auth fixture, no backend or model quality claim.' }, null, 2))
  await browser?.close()
  server.closeAllConnections()
  await new Promise(resolve => server.close(resolve))
}
